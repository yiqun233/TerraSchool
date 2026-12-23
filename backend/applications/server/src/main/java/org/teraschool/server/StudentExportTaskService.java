package org.teraschool.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentCsvExport;
import org.teraschool.archive.api.StudentQueries;
import org.teraschool.enrollment.api.EnrollmentQueries;
import org.teraschool.funds.api.FundsQueries;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ExportColumns;
import org.teraschool.identity.api.ListViewPreferences;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.server.reports.ReportService;
import org.teraschool.teaching.api.TeachingQueries;

/** 持久任务控制面。任务事实保存在租户隔离表中，调度表不承载业务状态或结果。 */
@Service
class StudentExportTaskService {
  private static final int MAX_AUTOMATIC_ATTEMPTS = 3;
  private static final int MAX_MANUAL_RETRIES = 3;
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final JdbcTemplate app;
  private final JdbcTemplate identity;
  private final StudentQueries students;
  private final EnrollmentQueries enrollments;
  private final FundsQueries funds;
  private final TeachingQueries teaching;
  private final ListViewPreferences preferences;
  private final ExportColumns exportColumns;
  private final ReportService reports;
  private final int retentionHours;
  private final String pdfChromiumPath;

  StudentExportTaskService(
      CurrentActor actors,
      TenantTransactions tx,
      @Qualifier("appDataSource") DataSource appSource,
      @Qualifier("identityDataSource") DataSource identitySource,
      StudentQueries students,
      EnrollmentQueries enrollments,
      FundsQueries funds,
      TeachingQueries teaching,
      ListViewPreferences preferences,
      ExportColumns exportColumns,
      ReportService reports,
      Environment environment) {
    this.actors = actors;
    this.tx = tx;
    this.app = new JdbcTemplate(appSource);
    this.identity = new JdbcTemplate(identitySource);
    this.students = students;
    this.enrollments = enrollments;
    this.funds = funds;
    this.teaching = teaching;
    this.preferences = preferences;
    this.exportColumns = exportColumns;
    this.reports = reports;
    pdfChromiumPath = environment.getProperty("teraschool.export.pdf.chromium-path");
    retentionHours =
        environment.getProperty("teraschool.export.retention-hours", Integer.class, 24);
    if (retentionHours < 1 || retentionHours > 168)
      throw new IllegalArgumentException("导出文件保留时长须在 1 到 168 小时之间");
  }

  StudentExportTask create(CreateStudentExport command) {
    if (command == null) throw new IllegalArgumentException("导出参数必填");
    return create(new CreateExport("STUDENT", command.schoolId(), command.requestId(), null, null));
  }

  StudentExportTask create(CreateExport command) {
    if (command == null || command.schoolId() == null || command.requestId() == null)
      throw new IllegalArgumentException("学校与请求标识必填");
    String type = normalizeType(command.exportType());
    String format = normalizeFormat(command.format());
    var dates = normalizeDates(type, command.from(), command.to());
    var search = normalizeStudentSearch(type, command.search());
    var status = normalizeStudentStatus(type, command.status());
    var studentIds = normalizeStudentIds(type, command.studentIds());
    var reportParams =
        ReportService.isReportExportType(type)
            ? ReportService.normalizeReportParams(command.reportParams())
            : "";
    var principal = SecurityContextHolder.getContext().getAuthentication();
    if (principal == null || !principal.isAuthenticated())
      throw new AccessDeniedException("需要有效身份");
    var scope = actors.requireResourceScope(resource(type));
    requireSchool(scope, command.schoolId());
    authorize(type, command.schoolId(), false);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction(resource(type));
          requireSchool(verified, command.schoolId());
          authorize(type, command.schoolId(), true);
          var requestedColumns = normalizeColumns(type, command.schoolId(), command.columns());
          requireColumnsAvailable(type, command.schoolId(), requestedColumns);
          boolean legacyParameters =
              command.columns() == null
                  && search.isEmpty()
                  && status.isEmpty()
                  && studentIds.isEmpty();
          var id = UUID.randomUUID();
          // 同一 request_id 重放时沿用首次裁剪结果：不再按当前角色配置重新裁剪，也不重复写审计。
          var replay =
              app.queryForList(
                  "select export_columns from infra.export_task"
                      + " where tenant_id=? and owner_account_id=? and request_id=?",
                  scope.tenantId(),
                  scope.accountId(),
                  command.requestId());
          var columns =
              replay.isEmpty()
                  ? exportColumns
                      .apply(
                          scope.tenantId(),
                          scope.accountId(),
                          command.schoolId(),
                          type,
                          requestedColumns,
                          id)
                      .columns()
                  : storedColumns(type, (String) replay.getFirst().get("export_columns"));
          var requestHash =
              legacyParameters
                  ? legacyRequestHash(type, format, command.schoolId(), dates)
                  : hash(
                      String.join(
                          "\n",
                          type,
                          command.schoolId().toString(),
                          format,
                          Objects.toString(dates.from(), ""),
                          Objects.toString(dates.to(), ""),
                          // 指纹只认请求参数：用裁剪结果会让「同 request_id 换列」被重放吞掉
                          String.join("\u001f", requestedColumns),
                          search,
                          status,
                          studentIds.stream()
                              .map(UUID::toString)
                              .collect(java.util.stream.Collectors.joining(",")),
                          reportParams));
          app.update(
              "insert into infra.export_task(id,tenant_id,owner_account_id,school_id,principal_name,request_id,request_hash,status,expires_at,export_type,date_from,date_to,export_format,export_columns,student_search,student_status,selected_student_ids,report_params)"
                  + " values (?,?,?,?,?,?,?,'PENDING',now()+(? * interval '1 hour'),?,?,?,?,?,?,?,?,?) on conflict (tenant_id,owner_account_id,request_id) do nothing",
              id,
              scope.tenantId(),
              scope.accountId(),
              command.schoolId(),
              principal.getName(),
              command.requestId(),
              requestHash,
              retentionHours,
              type,
              dates.from(),
              dates.to(),
              format,
              String.join(",", columns),
              search,
              status,
              studentIds.stream()
                  .map(UUID::toString)
                  .collect(java.util.stream.Collectors.joining(",")),
              reportParams);
          var row =
              app.queryForMap(
                  "select id,school_id,export_type,export_format,status,attempt_count,row_count,export_columns,snapshot_at,error_code,created_at,started_at,finished_at,request_hash"
                      + " from infra.export_task where tenant_id=? and owner_account_id=? and request_id=? for update",
                  scope.tenantId(),
                  scope.accountId(),
                  command.requestId());
          if (!requestHash.equals(row.get("request_hash")))
            throw new IllegalStateException("请求标识已用于不同导出参数");
          return view(row);
        });
  }

  ExportColumnSettings columns(String exportType, UUID schoolId) {
    String type = normalizeType(exportType);
    if (schoolId == null) throw new IllegalArgumentException("学校必填");
    var scope = actors.requireResourceScope(resource(type));
    requireSchool(scope, schoolId);
    authorize(type, schoolId, false);
    var available = availableColumns(type, schoolId);
    var dates = normalizeDates(type, null, null);
    return new ExportColumnSettings(
        type,
        ExportColumnCatalog.columns(type),
        available,
        preferences.get(ExportColumnCatalog.viewKey(type)),
        dates.from(),
        dates.to());
  }

  ExportPreview preview(CreateExportPreview input) {
    if (input == null || input.schoolId() == null) throw new IllegalArgumentException("学校与导出条件必填");
    String type = normalizeType(input.exportType());
    var dates = normalizeDates(type, input.from(), input.to());
    var search = normalizeStudentSearch(type, input.search());
    var status = normalizeStudentStatus(type, input.status());
    var studentIds = normalizeStudentIds(type, input.studentIds());
    var scope = actors.requireResourceScope(resource(type));
    requireSchool(scope, input.schoolId());
    authorize(type, input.schoolId(), false);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction(resource(type));
          requireSchool(verified, input.schoolId());
          authorize(type, input.schoolId(), true);
          var requestedColumns = normalizeColumns(type, input.schoolId(), input.columns());
          requireColumnsAvailable(type, input.schoolId(), requestedColumns);
          // 预览只做裁剪，未创建导出任务故不写裁剪审计。
          var columns =
              exportColumns
                  .apply(
                      scope.tenantId(),
                      scope.accountId(),
                      input.schoolId(),
                      type,
                      requestedColumns,
                      null)
                  .columns();
          long count =
              switch (type) {
                case "STUDENT" ->
                    students.countExportRows(input.schoolId(), search, status, studentIds);
                case "ENROLLMENT" ->
                    app.queryForObject(
                        "select count(*) from enrollment.enrollment where school_id=?",
                        Long.class,
                        input.schoolId());
                case "RECEIPTS" ->
                    countReceiptExportRows(input.schoolId(), dates.from(), dates.to());
                case "LESSONS" ->
                    app.queryForObject(
                        "select count(*) from teaching.lesson l join teaching.class c on c.id=l.class_id where c.school_id=? and l.lesson_date between ? and ?",
                        Long.class,
                        input.schoolId(),
                        dates.from(),
                        dates.to());
                default -> {
                  if (!ReportService.isReportExportType(type))
                    throw new IllegalArgumentException("不支持的导出类型");
                  yield reports.rowCount(
                      type,
                      input.schoolId(),
                      dates.from(),
                      dates.to(),
                      ReportService.normalizeReportParams(input.reportParams()));
                }
              };
          return new ExportPreview(
              count,
              columns.size(),
              org.teraschool.platform.api.CsvExport.MAX_ROWS,
              count > org.teraschool.platform.api.CsvExport.MAX_ROWS);
        });
  }

  private long countReceiptExportRows(UUID schoolId, String from, String to) {
    var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
    var query =
        "select count(*) from funds.receipt r where r.school_id=? and r.occurred_on between ? and ?"
            + codedValueFilter("r.purpose", amountTypes);
    var bindings = new ArrayList<Object>();
    bindings.add(schoolId);
    bindings.add(LocalDate.parse(from));
    bindings.add(LocalDate.parse(to));
    if (!amountTypes.unrestricted()) bindings.addAll(new TreeSet<>(amountTypes.itemCodes()));
    var result = app.queryForObject(query, Long.class, bindings.toArray());
    return result == null ? 0L : result;
  }

  private String codedValueFilter(
      String column, org.teraschool.identity.api.CodedValueScope scope) {
    if (scope.unrestricted()) return "";
    if (scope.itemCodes().isEmpty()) return " and false";
    return " and "
        + column
        + " in ("
        + String.join(",", Collections.nCopies(scope.itemCodes().size(), "?"))
        + ")";
  }

  private Set<String> availableColumns(String type, UUID schoolId) {
    if (!"STUDENT".equals(type))
      return ExportColumnCatalog.columns(type).stream()
          .map(ExportColumnCatalog.Column::key)
          .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    return students.exportableFields(schoolId).stream()
        .map(org.teraschool.archive.api.StudentExportField::key)
        .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
  }

  private void requireColumnsAvailable(String type, UUID schoolId, List<String> columns) {
    if (!availableColumns(type, schoolId).containsAll(columns))
      throw new AccessDeniedException("所选导出列权限已变更");
  }

  private List<String> normalizeColumns(String type, UUID schoolId, List<String> requested) {
    var available = availableColumns(type, schoolId);
    List<String> selected;
    if (requested != null) {
      selected = List.copyOf(requested);
    } else if (ReportService.isReportExportType(type)) {
      selected =
          reports.templateColumns(schoolId, ReportService.reportKeyOf(type)).stream()
              .filter(org.teraschool.server.reports.Reports.TemplateColumn::visible)
              .sorted(
                  Comparator.comparingInt(
                      org.teraschool.server.reports.Reports.TemplateColumn::order))
              .map(org.teraschool.server.reports.Reports.TemplateColumn::key)
              .filter(available::contains)
              .toList();
    } else {
      selected =
          preferences.get(ExportColumnCatalog.viewKey(type)).effective().columns().stream()
              .filter(ListViewPreferences.Column::visible)
              .sorted(Comparator.comparingInt(ListViewPreferences.Column::order))
              .map(ListViewPreferences.Column::key)
              .filter(available::contains)
              .toList();
    }
    if (requested == null && selected.isEmpty())
      selected =
          ExportColumnCatalog.columns(type).stream()
              .map(ExportColumnCatalog.Column::key)
              .filter(available::contains)
              .toList();
    if (selected.isEmpty() || selected.size() > ExportColumnCatalog.columns(type).size())
      throw new IllegalArgumentException("至少选择一列且不能超过可用列数");
    var seen = new HashSet<String>();
    for (var key : selected) {
      ExportColumnCatalog.require(type, key);
      if (!seen.add(key)) throw new IllegalArgumentException("导出列不能重复");
      if (!available.contains(key)) throw new AccessDeniedException("所选导出列超出当前字段权限");
    }
    return List.copyOf(selected);
  }

  private static String normalizeStudentSearch(String type, String search) {
    var value = search == null ? "" : search.strip();
    if (!"STUDENT".equals(type) && !value.isEmpty())
      throw new IllegalArgumentException("该导出类型不支持学员检索条件");
    if (value.length() > 50) throw new IllegalArgumentException("检索条件过长");
    return value;
  }

  private static String normalizeStudentStatus(String type, String status) {
    var value = status == null ? "" : status.strip().toUpperCase(Locale.ROOT);
    if (!"STUDENT".equals(type) && !value.isEmpty())
      throw new IllegalArgumentException("该导出类型不支持学员状态条件");
    if (!value.isEmpty() && !Set.of("ACTIVE", "INACTIVE").contains(value))
      throw new IllegalArgumentException("学员状态无效");
    return value;
  }

  private static List<UUID> normalizeStudentIds(String type, List<UUID> studentIds) {
    var ids = studentIds == null ? List.<UUID>of() : studentIds;
    if (!"STUDENT".equals(type) && !ids.isEmpty())
      throw new IllegalArgumentException("该导出类型不支持学员勾选条件");
    if (ids.size() > org.teraschool.platform.api.CsvExport.MAX_ROWS)
      throw new IllegalArgumentException("所选学员超出导出上限");
    if (new HashSet<>(ids).size() != ids.size()) throw new IllegalArgumentException("所选学员不能重复");
    return ids.stream().sorted().toList();
  }

  private static String legacyRequestHash(
      String type, String format, UUID schoolId, DateRange dates) {
    return "STUDENT".equals(type) && "CSV".equals(format)
        ? hash("student-csv-v1\n" + schoolId)
        : "CSV".equals(format)
            ? hash(type + "-csv-v1\n" + schoolId + "\n" + dates.from() + "\n" + dates.to())
            : hash(
                type
                    + "-"
                    + format.toLowerCase(Locale.ROOT)
                    + "-v1\n"
                    + schoolId
                    + "\n"
                    + dates.from()
                    + "\n"
                    + dates.to());
  }

  StudentExportTask get(UUID id) {
    var scope = findScope(id);
    return tx.execute(scope.tenantId(), () -> view(taskRow(scope, id, false)));
  }

  List<StudentExportTask> list(String exportType, UUID schoolId) {
    String type = normalizeType(exportType);
    var scope = actors.requireResourceScope(resource(type));
    requireSchool(scope, schoolId);
    authorize(type, schoolId, false);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction(resource(type));
          requireSchool(verified, schoolId);
          authorize(type, schoolId, true);
          return app.query(
              "select id,school_id,export_type,export_format,status,attempt_count,row_count,export_columns,snapshot_at,error_code,created_at,started_at,finished_at"
                  + " from infra.export_task where tenant_id=? and owner_account_id=? and school_id=? and export_type=?"
                  + " order by created_at desc limit 20",
              (row, index) ->
                  new StudentExportTask(
                      row.getObject("id", UUID.class),
                      row.getObject("school_id", UUID.class),
                      row.getString("export_type"),
                      row.getString("export_format"),
                      row.getString("status"),
                      row.getInt("attempt_count"),
                      row.getObject("row_count") == null
                          ? null
                          : ((Number) row.getObject("row_count")).intValue(),
                      columnCount(row.getString("export_type"), row.getString("export_columns")),
                      instant(row.getTimestamp("snapshot_at")),
                      row.getString("error_code"),
                      instant(row.getTimestamp("created_at")),
                      instant(row.getTimestamp("started_at")),
                      instant(row.getTimestamp("finished_at"))),
              scope.tenantId(),
              scope.accountId(),
              schoolId,
              type);
        });
  }

  byte[] download(UUID id) {
    var scope = findScope(id);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = taskRow(scope, id, false);
          // 有效期按数据库时钟检查，不能依赖后台清理及时将状态改为 EXPIRED。
          if (!"COMPLETED".equals(row.get("status")) || !Boolean.TRUE.equals(row.get("unexpired")))
            throw new IllegalStateException("导出尚未完成或已过期");
          String type = (String) row.get("export_type");
          var dataScope = actors.requireResourceScopeInTransaction(resource(type));
          requireSchool(dataScope, (UUID) row.get("school_id"));
          authorize(type, (UUID) row.get("school_id"), true);
          if (!actors
              .requireActionInTransaction("EXPORT_DOWNLOAD")
              .schools()
              .contains((UUID) row.get("school_id")))
            throw new AccessDeniedException("无该学校导出文件下载权限");
          var rawFields = row.get("exposed_fields");
          var exposed =
              rawFields == null || ((String) rawFields).isBlank()
                  ? Set.<String>of()
                  : Set.copyOf(Arrays.asList(((String) rawFields).split(",")));
          if ("STUDENT".equals(type)) {
            var ids = parseStudentIds((String) row.get("snapshot_student_ids"));
            if (row.get("snapshot_student_ids") == null
                || ids.size() != ((Number) row.get("row_count")).longValue())
              throw new AccessDeniedException("无法核实原始学员范围，请重新生成");
            students.authorizeCsvDownload(
                (UUID) row.get("school_id"),
                (String) row.get("student_search"),
                (String) row.get("student_status"),
                ids,
                ((Number) row.get("row_count")).longValue(),
                exposed);
          }
          var content =
              app.queryForObject(
                  "select content from infra.export_task where id=? and tenant_id=? and owner_account_id=?",
                  byte[].class,
                  id,
                  scope.tenantId(),
                  scope.accountId());
          if (content == null) throw new IllegalStateException("导出文件已失效");
          return content;
        });
  }

  StudentExportTask cancel(UUID id) {
    var scope = findScope(id);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = taskRow(scope, id, true);
          if ("PENDING".equals(row.get("status"))) {
            app.update(
                "update infra.export_task set status='CANCELLED',finished_at=now() where id=? and tenant_id=? and status='PENDING'",
                id,
                scope.tenantId());
          } else if (!"CANCELLED".equals(row.get("status"))) {
            throw new IllegalStateException("仅待执行的导出任务可取消");
          }
          return view(taskRow(scope, id, false));
        });
  }

  StudentExportTask retry(UUID id) {
    var scope = findScope(id);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = taskRow(scope, id, true);
          if (!"FAILED".equals(row.get("status"))) throw new IllegalStateException("仅失败任务可重试");
          String type = (String) row.get("export_type");
          var dataScope = actors.requireResourceScopeInTransaction(resource(type));
          requireSchool(dataScope, (UUID) row.get("school_id"));
          authorize(type, (UUID) row.get("school_id"), true);
          var retries = ((Number) row.get("manual_retry_count")).intValue();
          if (retries >= MAX_MANUAL_RETRIES) throw new IllegalStateException("手动重试次数已达上限");
          app.update(
              "update infra.export_task set status='PENDING',attempt_count=0,manual_retry_count=manual_retry_count+1,error_code=null,row_count=null,snapshot_at=null,content=null,snapshot_student_ids=null,exposed_fields='',finished_at=null,run_token=null,lease_until=null,next_attempt_at=now()"
                  + " where id=? and tenant_id=? and status='FAILED'",
              id,
              scope.tenantId());
          return view(taskRow(scope, id, false));
        });
  }

  private Map<String, Object> taskRow(ResourceScope scope, UUID id, boolean lock) {
    var rows =
        app.queryForList(
            "select id,school_id,export_type,export_format,date_from,date_to,status,attempt_count,row_count,export_columns,student_search,student_status,selected_student_ids,snapshot_student_ids,snapshot_at,error_code,created_at,started_at,finished_at,exposed_fields,manual_retry_count,expires_at>clock_timestamp() as unexpired"
                + " from infra.export_task where id=? and tenant_id=? and owner_account_id=?"
                + (lock ? " for update" : ""),
            id,
            scope.tenantId(),
            scope.accountId());
    if (rows.size() != 1) throw new AccessDeniedException("无该导出任务访问权限");
    var row = rows.getFirst();
    String type = (String) row.get("export_type");
    var currentScope = actors.requireResourceScopeInTransaction(resource(type));
    requireSchool(currentScope, (UUID) row.get("school_id"));
    authorize(type, (UUID) row.get("school_id"), true);
    return row;
  }

  private static void requireSchool(ResourceScope scope, UUID schoolId) {
    if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的学员读取权限");
  }

  private static StudentExportTask view(Map<String, Object> row) {
    return new StudentExportTask(
        (UUID) row.get("id"),
        (UUID) row.get("school_id"),
        (String) row.get("export_type"),
        (String) row.get("export_format"),
        (String) row.get("status"),
        ((Number) row.get("attempt_count")).intValue(),
        row.get("row_count") == null ? null : ((Number) row.get("row_count")).intValue(),
        columnCount((String) row.get("export_type"), (String) row.get("export_columns")),
        instant(row.get("snapshot_at")),
        (String) row.get("error_code"),
        instant(row.get("created_at")),
        instant(row.get("started_at")),
        instant(row.get("finished_at")));
  }

  private static List<String> storedColumns(String type, String raw) {
    if (raw == null || raw.isBlank())
      return ExportColumnCatalog.columns(type).stream()
          .map(ExportColumnCatalog.Column::key)
          .toList();
    return List.of(raw.split(","));
  }

  private static int columnCount(String type, String raw) {
    return raw == null || raw.isBlank()
        ? ExportColumnCatalog.columns(type).size()
        : raw.split(",").length;
  }

  private static Instant instant(Object value) {
    if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant();
    if (value instanceof Instant instant) return instant;
    return null;
  }

  void dispatchPending() {
    var tenants = identity.queryForList("select id from identity.tenant where active", UUID.class);
    for (var tenant : tenants) {
      for (int i = 0; i < 10; i++) {
        var task = tx.execute(tenant, () -> claim(tenant));
        if (task == null) break;
        execute(task);
      }
    }
  }

  private Claimed claim(UUID tenant) {
    app.update(
        "update infra.export_task set status='EXPIRED',content=null,snapshot_student_ids=null,exposed_fields='',row_count=null,error_code=null"
            + " where tenant_id=? and status='COMPLETED' and expires_at<=now()",
        tenant);
    app.update(
        "update infra.export_task set status='FAILED',error_code='EXPORT_RETRY_EXHAUSTED',finished_at=now(),run_token=null,lease_until=null"
            + " where tenant_id=? and status='RUNNING' and lease_until<now() and attempt_count>=?",
        tenant,
        MAX_AUTOMATIC_ATTEMPTS);
    var rows =
        app.query(
            "select id,owner_account_id,school_id,principal_name,attempt_count,export_type,export_format,date_from,date_to,export_columns,student_search,student_status,selected_student_ids,report_params from infra.export_task"
                + " where tenant_id=? and ((status='PENDING' and next_attempt_at<=now()) or (status='RUNNING' and lease_until<now())) and attempt_count<?"
                + " order by created_at limit 1 for update skip locked",
            (r, n) ->
                new Claimed(
                    r.getObject(1, UUID.class),
                    tenant,
                    r.getObject(2, UUID.class),
                    r.getObject(3, UUID.class),
                    r.getString(4),
                    r.getInt(5) + 1,
                    r.getString(6),
                    r.getString(7),
                    r.getString(8),
                    r.getString(9),
                    r.getString(10),
                    r.getString(11),
                    r.getString(12),
                    r.getString(13),
                    r.getString(14),
                    UUID.randomUUID()),
            tenant,
            MAX_AUTOMATIC_ATTEMPTS);
    if (rows.isEmpty()) return null;
    var task = rows.getFirst();
    app.update(
        "update infra.export_task set status='RUNNING',attempt_count=?,run_token=?,lease_until=now()+interval '15 minutes',started_at=coalesce(started_at,now()),error_code=null"
            + " where id=? and tenant_id=?",
        task.attempt(),
        task.runToken(),
        task.id(),
        tenant);
    return task;
  }

  private void execute(Claimed task) {
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
            task.principalName(),
            "",
            List.of(
                new org.springframework.security.core.authority.SimpleGrantedAuthority(
                    "AUTHENTICATED"))));
    SecurityContextHolder.setContext(context);
    try {
      var columns =
          task.columns() == null || task.columns().isBlank()
              ? ExportColumnCatalog.columns(task.exportType()).stream()
                  .map(ExportColumnCatalog.Column::key)
                  .toList()
              : List.of(task.columns().split(","));
      String snapshotIds;
      String exposedFields;
      int rowCount;
      String csv;
      if (ReportService.isReportExportType(task.exportType())) {
        csv =
            reports.exportCsv(
                task.exportType(),
                task.schoolId(),
                task.from(),
                task.to(),
                task.reportParams(),
                columns);
        snapshotIds = null;
        exposedFields = "";
      } else if ("STUDENT".equals(task.exportType())) {
        StudentCsvExport export =
            students.exportCsvArtifact(
                task.schoolId(),
                task.search(),
                task.status(),
                parseStudentIds(task.studentIds()),
                columns);
        snapshotIds =
            export.recordIds().stream()
                .map(UUID::toString)
                .collect(java.util.stream.Collectors.joining(","));
        csv = export.content();
        var actuallyExposed = new LinkedHashSet<>(export.exposedFields());
        actuallyExposed.retainAll(ExportColumnCatalog.sensitiveFields(task.exportType(), columns));
        exposedFields = String.join(",", actuallyExposed);
      } else {
        csv =
            switch (task.exportType()) {
              case "ENROLLMENT" -> enrollments.exportCsv(task.schoolId());
              case "RECEIPTS" -> funds.exportReceiptsCsv(task.schoolId(), task.from(), task.to());
              case "LESSONS" -> teaching.exportLessonsCsv(task.schoolId(), task.from(), task.to());
              default -> throw new IllegalStateException("未知导出类型");
            };
        snapshotIds = null;
        exposedFields = "";
      }
      // 记录数据取完的数据库时点，避免把后续 XLSX/PDF 编码时间误报为取数时间。
      var snapshotAt = app.queryForObject("select clock_timestamp()", java.sql.Timestamp.class);
      // 报表 CSV 的表头已按列模板别名生成，不能再按固定列定义重排。
      if (!ReportService.isReportExportType(task.exportType()))
        csv = ExportColumnCatalog.project(task.exportType(), csv, columns);
      rowCount = ExportWorkbook.dataRowCount(csv);
      byte[] content =
          switch (task.format()) {
            case "XLSX" -> ExportWorkbook.fromCsv(csv, task.exportType());
            case "PDF" -> ExportPdf.fromCsv(csv, pdfChromiumPath);
            default -> csv.getBytes(StandardCharsets.UTF_8);
          };
      tx.execute(
          task.tenantId(),
          () -> {
            app.update(
                "update infra.export_task set status='COMPLETED',snapshot_student_ids=?,content=?,exposed_fields=?,row_count=?,snapshot_at=?,finished_at=now(),expires_at=now()+(? * interval '1 hour'),lease_until=null,next_attempt_at=now()"
                    + " where id=? and tenant_id=? and run_token=? and status='RUNNING'",
                snapshotIds,
                content,
                exposedFields,
                rowCount,
                snapshotAt,
                retentionHours,
                task.id(),
                task.tenantId(),
                task.runToken());
            return null;
          });
    } catch (Exception failure) {
      tx.execute(
          task.tenantId(),
          () -> {
            boolean terminal =
                failure instanceof AccessDeniedException
                    || failure instanceof org.teraschool.platform.api.ExportLimitExceeded
                    || failure instanceof IllegalArgumentException;
            boolean exhausted = task.attempt() >= MAX_AUTOMATIC_ATTEMPTS;
            String state = terminal || exhausted ? "FAILED" : "PENDING";
            int backoffSeconds = Math.min(60, 3 << Math.max(0, task.attempt() - 1));
            app.update(
                "update infra.export_task set status=?,error_code=?,finished_at=case when ?='FAILED' then now() else null end,lease_until=null,next_attempt_at=now()+(? * interval '1 second')"
                    + " where id=? and tenant_id=? and run_token=? and status='RUNNING'",
                state,
                state.equals("FAILED")
                    ? (failure instanceof AccessDeniedException
                        ? "EXPORT_ACCESS_REVOKED"
                        : failure instanceof org.teraschool.platform.api.ExportLimitExceeded
                            ? "EXPORT_LIMIT_EXCEEDED"
                            : "EXPORT_EXECUTION_FAILED")
                    : null,
                state,
                backoffSeconds,
                task.id(),
                task.tenantId(),
                task.runToken());
            return null;
          });
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }

  private static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private record Claimed(
      UUID id,
      UUID tenantId,
      UUID ownerId,
      UUID schoolId,
      String principalName,
      int attempt,
      String exportType,
      String format,
      String from,
      String to,
      String columns,
      String search,
      String status,
      String studentIds,
      String reportParams,
      UUID runToken) {}

  private static List<UUID> parseStudentIds(String value) {
    if (value == null || value.isBlank()) return List.of();
    return Arrays.stream(value.split(",")).map(UUID::fromString).toList();
  }

  private record DateRange(String from, String to) {}

  private void authorize(String type, UUID schoolId, boolean inTransaction) {
    String action =
        ReportService.isReportExportType(type)
            ? "REPORT_EXPORT"
            : switch (type) {
              case "STUDENT" -> "STUDENT_EXPORT";
              case "ENROLLMENT" -> "ENROLLMENT_EXPORT";
              case "RECEIPTS" -> "RECEIPTS_EXPORT";
              case "LESSONS" -> "LESSONS_EXPORT";
              default -> throw new IllegalArgumentException("未知导出类型");
            };

    var schools =
        inTransaction
            ? actors.requireActionInTransaction(action).schools()
            : actors.requireAction(action).schools();
    if (!schools.contains(schoolId)) throw new AccessDeniedException("无该学校的导出权限");
  }

  private static String normalizeType(String type) {
    if (type == null) throw new IllegalArgumentException("导出类型必填");
    String value = type.trim().toUpperCase(Locale.ROOT);
    if (Set.of("STUDENT", "ENROLLMENT", "RECEIPTS", "LESSONS").contains(value)) return value;
    if (ReportService.isReportExportType(value)) return value;
    throw new IllegalArgumentException("不支持的导出类型");
  }

  private static String normalizeFormat(String format) {
    if (format == null || format.isBlank()) return "CSV";
    String value = format.trim().toUpperCase(Locale.ROOT);
    if (!Set.of("CSV", "XLSX", "PDF").contains(value))
      throw new IllegalArgumentException("不支持的导出格式");
    return value;
  }

  private static DateRange normalizeDates(String type, String from, String to) {
    LocalDate today = LocalDate.now();
    if (Set.of("STUDENT", "ENROLLMENT").contains(type)) {
      if ((from != null && !from.isBlank()) || (to != null && !to.isBlank()))
        throw new IllegalArgumentException("该导出类型暂不支持日期筛选");
      return new DateRange(null, null);
    }
    if (ReportService.isReportExportType(type)) {
      boolean room = "REPORT_ROOM".equals(type);
      LocalDate start =
          from == null || from.isBlank()
              ? (room ? today : today.minusDays(29))
              : LocalDate.parse(from);
      LocalDate end =
          to == null || to.isBlank() ? (room ? start.plusDays(6) : today) : LocalDate.parse(to);
      if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
      return new DateRange(start.toString(), end.toString());
    }
    LocalDate start =
        from == null || from.isBlank()
            ? ("RECEIPTS".equals(type) ? today.minusDays(30) : today)
            : LocalDate.parse(from);
    LocalDate end =
        to == null || to.isBlank()
            ? ("RECEIPTS".equals(type) ? today : start.plusDays(60))
            : LocalDate.parse(to);
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    return new DateRange(start.toString(), end.toString());
  }

  private static String resource(String type) {
    return switch (normalizeType(type)) {
      case "STUDENT" -> "STUDENT";
      case "ENROLLMENT" -> "ENROLLMENT";
      case "RECEIPTS" -> "FUNDS";
      case "LESSONS" -> "TEACHING";
      default -> {
        if (ReportService.isReportExportType(type)) yield "REPORT";
        throw new IllegalArgumentException("不支持的导出类型");
      }
    };
  }

  private ResourceScope findScope(UUID id) {
    for (String kind : List.of("STUDENT", "ENROLLMENT", "FUNDS", "TEACHING", "REPORT")) {
      try {
        var scope = actors.requireResourceScope(kind);
        var exists =
            tx.execute(
                scope.tenantId(),
                () -> {
                  var rows =
                      app.queryForList(
                          "select export_type,school_id from infra.export_task where id=? and tenant_id=? and owner_account_id=?",
                          id,
                          scope.tenantId(),
                          scope.accountId());
                  return rows.size() == 1
                      && resource((String) rows.getFirst().get("export_type")).equals(kind)
                      && scope.readableSchoolIds().contains(rows.getFirst().get("school_id"));
                });
        if (exists) return scope;
      } catch (AccessDeniedException ignored) {
        // Continue trying other resource families; task ownership and its own resource scope decide
        // access.
      }
    }
    throw new AccessDeniedException("无该导出任务访问权限");
  }
}
