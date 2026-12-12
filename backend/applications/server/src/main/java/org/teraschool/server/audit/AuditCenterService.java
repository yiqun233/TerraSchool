package org.teraschool.server.audit;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 审计中心查询实现：跨 13 个业务域的审计表做只读检索，另提供客户变更、联系方式查看、学员变更、进班转退、 课次操作与数据导出六类专题视图。
 *
 * <p>所有入口统一要求 AUDIT_READ 动作，学校范围取该动作的逐校授权；schoolId 必须落在授权学校内，未指定时按 全部授权学校过滤。租户与学校都在 SQL
 * 里显式绑定，跨租户不可见。导出最多 5000 行，并写 audit.query_event 留痕；客户电话等敏感值默认脱敏，仅当具备 CUSTOMER_PHONE_READ 时返回明文并补写
 * PHONE_VIEWED 审计。
 */
@Service
class AuditCenterService implements AuditCenterQueries {
  private static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter TIME_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(LOCAL_ZONE);
  private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
  private static final int MAX_SPAN_DAYS = 366;
  private static final int MAX_PAGE_SIZE = 200;
  private static final int MEMBERSHIP_LIMIT = 200;
  private static final int PHONE_VIEW_LIMIT = 20;
  private static final String ACTION = "AUDIT_READ";

  private static final List<String> DOMAINS =
      List.of(
          "CUSTOMER",
          "STUDENT",
          "TEACHING",
          "ENROLLMENT",
          "FUNDS",
          "PERIOD",
          "APPROVAL",
          "ORGANIZATION",
          "AUTHORIZATION",
          "ACCOUNT",
          "DOCUMENT",
          "SURVEY",
          "TRIAL");

  /** 统一事件查询的 13 条分支；列顺序固定为时间、编号、域、动作、主体类型、主体标识、操作人、学校、变更字段、说明、追踪号。 */
  private static final Map<String, String> EVENT_ARMS = eventArms();

  private static final String LESSON_ACTIONS =
      "'LESSON_CREATED','LESSON_PUBLISHED','LESSON_RESCHEDULED','LESSON_SWAPPED',"
          + "'SWAP_SCHEME_EXECUTED','LESSONS_REASSIGNED','TEACHER_REASSIGNED',"
          + "'LESSON_RESOURCES_ASSIGNED','LESSON_NOTE_UPDATED','LESSON_DELETED','LESSON_CLOSED',"
          + "'LESSON_MAKEUP_CREATED','LESSON_MAKEUP_PUBLISHED','ATTENDANCE_CONFIRMED',"
          + "'ATTENDANCE_SAVED','OPENING_CONSUMPTION_POSTED'";

  private static final Map<String, String> EXPORT_TYPES =
      Map.of("STUDENT", "学员", "ENROLLMENT", "报名", "RECEIPTS", "收款", "LESSONS", "课表");
  private static final Map<String, String> EXPORT_STATUS =
      Map.of(
          "PENDING", "排队中",
          "RUNNING", "生成中",
          "COMPLETED", "已完成",
          "FAILED", "失败",
          "CANCELLED", "已取消",
          "EXPIRED", "已过期");
  private static final Map<String, String> LEFT_KINDS =
      Map.of(
          "WITHDRAWN", "退班",
          "TRANSFERRED", "转班",
          "CLASS_CLOSED", "结班",
          "CLASS_CANCELED", "取消班级",
          "MERGED", "班级合并");
  private static final Set<String> SENSITIVE_FIELDS =
      Set.of("phone", "cert_code", "contact_phone", "email", "birthday");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  AuditCenterService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  /** CSV 统一 UTF-8 BOM 与换行，避免表格软件按本地编码打开乱码。 */
  private static final String BOM = String.valueOf((char) 0xFEFF);

  private static final String NEWLINE = String.valueOf((char) 10);

  // ---------------------------------------------------------------- 学校范围

  @Override
  public List<SchoolOption> visibleSchools() {
    var actor = actors.requireAction(ACTION);
    var names = schools.names(actor.schools());
    var options = new ArrayList<SchoolOption>();
    for (var id : actor.schools()) {
      options.add(new SchoolOption(id, names.getOrDefault(id, id.toString())));
    }
    options.sort((left, right) -> left.name().compareTo(right.name()));
    return options;
  }

  // ---------------------------------------------------------------- 统一事件

  @Override
  public Page<Event> events(
      String domain,
      String action,
      String subjectId,
      UUID actorId,
      UUID schoolId,
      String from,
      String to,
      int page,
      int size) {
    checkPage(page, size);
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows =
              eventRows(
                  window,
                  visible,
                  domain,
                  action,
                  subjectId,
                  actorId,
                  schoolId == null,
                  page * size,
                  size + 1);
          var hasMore = rows.size() > size;
          return new Page<>(
              List.copyOf(rows.subList(0, Math.min(rows.size(), size))), page, size, hasMore);
        });
  }

  @Override
  public Export exportEvents(
      String domain,
      String action,
      String subjectId,
      UUID actorId,
      UUID schoolId,
      String from,
      String to) {
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows =
              eventRows(
                  window,
                  visible,
                  domain,
                  action,
                  subjectId,
                  actorId,
                  schoolId == null,
                  0,
                  CsvExport.MAX_ROWS + 1);
          CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder(BOM);
          csv.append("时间,业务域,动作,主体类型,主体,操作人,学校,变更字段,说明,追踪号").append(NEWLINE);
          for (var row : rows)
            csv.append(CsvExport.cell(row.happenedAt()))
                .append(",")
                .append(CsvExport.cell(row.domainLabel()))
                .append(",")
                .append(CsvExport.cell(row.actionLabel()))
                .append(",")
                .append(CsvExport.cell(row.subjectType()))
                .append(",")
                .append(
                    CsvExport.cell(row.subjectName() == null ? row.subjectId() : row.subjectName()))
                .append(",")
                .append(CsvExport.cell(operator(row.actorId(), row.actorName())))
                .append(",")
                .append(CsvExport.cell(row.schoolName()))
                .append(",")
                .append(CsvExport.cell(row.changedFields()))
                .append(",")
                .append(CsvExport.cell(row.note()))
                .append(",")
                .append(CsvExport.cell(row.traceId()))
                .append(NEWLINE);
          recordExportInTx(window, schoolId, "EVENTS", rows.size());
          return new Export(fileName("审计事件", window), csv.toString());
        });
  }

  private List<Event> eventRows(
      Window window,
      Set<UUID> visible,
      String domain,
      String action,
      String subjectId,
      UUID actorId,
      boolean tenantWide,
      int offset,
      int limit) {
    if (visible.isEmpty()) return List.of();
    var code = domain == null || domain.isBlank() ? null : domain.strip().toUpperCase();
    if (code != null && !DOMAINS.contains(code)) throw new IllegalArgumentException("业务域无效");
    var schoolIn = inClause(visible.size());
    var arms = new ArrayList<String>();
    var bindings = new ArrayList<Object>();
    for (var candidate : DOMAINS) {
      if (code != null && !code.equals(candidate)) continue;
      // 授权与账号变更没有学校列，只在未按学校筛选时纳入。
      arms.add(EVENT_ARMS.get(candidate));
    }
    if (arms.isEmpty()) return List.of();
    var text =
        new StringBuilder("select * from (")
            .append(String.join(" union all ", arms))
            .append(") x where x.tenant_id=?")
            .append(" and x.happened_at>=cast(? as timestamptz)")
            .append(" and x.happened_at<cast(? as timestamptz)");
    bindings.add(window.tenantId());
    bindings.add(window.begin());
    bindings.add(window.end());
    if (tenantWide) {
      text.append(" and (x.school_id in (").append(schoolIn).append(") or x.school_id is null)");
    } else {
      text.append(" and x.school_id in (").append(schoolIn).append(")");
    }
    bindings.addAll(visible);
    if (action != null && !action.isBlank()) {
      text.append(" and x.action=?");
      bindings.add(action.strip().toUpperCase());
    }
    if (subjectId != null && !subjectId.isBlank()) {
      text.append(" and x.subject_id=?");
      bindings.add(subjectId.strip());
    }
    if (actorId != null) {
      text.append(" and x.actor_id=cast(? as uuid)");
      bindings.add(actorId);
    }
    text.append(" order by x.happened_at desc,x.id desc limit ? offset ?");
    bindings.add(Math.min(limit, CsvExport.MAX_ROWS + 1));
    bindings.add(offset);
    var rows = sql.fetch(text.toString(), bindings.toArray());
    var actorIds = new LinkedHashSet<UUID>();
    var subjects = new LinkedHashMap<String, Set<String>>();
    for (var row : rows) {
      var actor = row.get("actor_id", UUID.class);
      if (actor != null) actorIds.add(actor);
      var type = row.get("subject_type", String.class);
      var id = row.get("subject_id", String.class);
      if (type != null && id != null && !id.isBlank())
        subjects.computeIfAbsent(type, key -> new LinkedHashSet<>()).add(id);
    }
    var actorNames = actorNames(window.tenantId(), actorIds);
    var subjectNames = subjectNames(window.tenantId(), subjects);
    var schoolNames = schools.names(visible);
    var phoneSchools = phoneReadSchools();
    var items = new ArrayList<Event>(rows.size());
    var phoneViews = new LinkedHashMap<UUID, UUID>();
    for (var row : rows) {
      var schoolId = row.get("school_id", UUID.class);
      var subjectType = row.get("subject_type", String.class);
      var subject = row.get("subject_id", String.class);
      var eventDomain = row.get("domain", String.class);
      var note = row.get("note", String.class);
      var plain = schoolId != null && phoneSchools.contains(schoolId);
      var subjectName = subjectNames.get(subjectType + "|" + subject);
      if (!plain && note != null) note = maskText(note);
      if (plain && note != null && "CUSTOMER".equals(eventDomain) && subjectName != null) {
        var customerId = uuidOrNull(subject);
        if (customerId != null && hasLongDigits(note)) phoneViews.put(customerId, schoolId);
      }
      items.add(
          new Event(
              row.get("id", UUID.class),
              TIME_FORMAT.format(row.get("happened_at", OffsetDateTime.class).toInstant()),
              eventDomain,
              AuditActionLabels.domainLabel(eventDomain),
              row.get("action", String.class),
              AuditActionLabels.label(row.get("action", String.class)),
              subjectType,
              subject,
              subjectName,
              row.get("actor_id", UUID.class),
              actorNames.get(row.get("actor_id", UUID.class)),
              schoolId,
              schoolId == null ? null : schoolNames.get(schoolId),
              row.get("changed_fields", String.class),
              note,
              text(row.get("trace_id", UUID.class))));
    }
    recordPhoneViews(window, phoneViews);
    return items;
  }

  // ---------------------------------------------------------------- 客户资源修改

  @Override
  public Page<CustomerChange> customerChanges(
      UUID customerId, UUID actorId, UUID schoolId, String from, String to, int page, int size) {
    checkPage(page, size);
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows =
              customerChangeRows(window, visible, customerId, actorId, page * size, size + 1);
          var hasMore = rows.size() > size;
          return new Page<>(
              List.copyOf(rows.subList(0, Math.min(rows.size(), size))), page, size, hasMore);
        });
  }

  @Override
  public Export exportCustomerChanges(
      UUID customerId, UUID actorId, UUID schoolId, String from, String to) {
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows =
              customerChangeRows(window, visible, customerId, actorId, 0, CsvExport.MAX_ROWS + 1);
          CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder(BOM);
          csv.append("时间,客户,动作,操作人,学校,字段,变更前,变更后,说明").append(NEWLINE);
          for (var row : rows)
            for (var change : row.changes())
              csv.append(CsvExport.cell(row.happenedAt()))
                  .append(",")
                  .append(CsvExport.cell(display(row.customerName(), row.customerId())))
                  .append(",")
                  .append(CsvExport.cell(row.actionLabel()))
                  .append(",")
                  .append(CsvExport.cell(operator(row.actorId(), row.actorName())))
                  .append(",")
                  .append(CsvExport.cell(row.schoolName()))
                  .append(",")
                  .append(CsvExport.cell(change.label()))
                  .append(",")
                  .append(CsvExport.cell(change.before()))
                  .append(",")
                  .append(CsvExport.cell(change.after()))
                  .append(",")
                  .append(CsvExport.cell(row.note()))
                  .append(NEWLINE);
          recordExportInTx(window, schoolId, "CUSTOMER", rows.size());
          return new Export(fileName("客户资源修改", window), csv.toString());
        });
  }

  private List<CustomerChange> customerChangeRows(
      Window window, Set<UUID> visible, UUID customerId, UUID actorId, int offset, int limit) {
    if (visible.isEmpty()) return List.of();
    var schoolIn = inClause(visible.size());
    var bindings = new ArrayList<Object>();
    var text =
        new StringBuilder(
            "select x.id,x.happened_at,x.customer_id,x.customer_name,x.action,x.actor_id,x.school_id,"
                + "x.note,x.trace_id,kv.key as field,kv.value->>'before' as before_value,"
                + "kv.value->>'after' as after_value"
                + " from (select e.id,e.happened_at,e.customer_id,c.name as customer_name,e.action,e.actor_id,"
                + "e.school_id,e.change_detail,e.detail as note,e.trace_id"
                + " from audit.customer_event e left join admissions.customer c"
                + " on c.tenant_id=e.tenant_id and c.id=e.customer_id"
                + " where e.tenant_id=? and e.change_detail is not null"
                + " and e.happened_at>=cast(? as timestamptz) and e.happened_at<cast(? as timestamptz)"
                + " and e.school_id in ("
                + schoolIn
                + ")");
    bindings.add(window.tenantId());
    bindings.add(window.begin());
    bindings.add(window.end());
    bindings.addAll(visible);
    if (customerId != null) {
      text.append(" and e.customer_id=?");
      bindings.add(customerId);
    }
    if (actorId != null) {
      text.append(" and e.actor_id=?");
      bindings.add(actorId);
    }
    text.append(" order by e.happened_at desc,e.id desc limit ? offset ?) x");
    bindings.add(Math.min(limit, CsvExport.MAX_ROWS + 1));
    bindings.add(offset);
    text.append(
        " left join lateral jsonb_each(x.change_detail) kv on true"
            + " order by x.happened_at desc,x.id desc,kv.key");
    var rows = sql.fetch(text.toString(), bindings.toArray());
    var grouped = new LinkedHashMap<UUID, List<RawChange>>();
    for (var row : rows) {
      var id = row.get("id", UUID.class);
      grouped
          .computeIfAbsent(id, key -> new ArrayList<>())
          .add(
              new RawChange(
                  id,
                  row.get("happened_at", OffsetDateTime.class),
                  row.get("customer_id", UUID.class),
                  row.get("customer_name", String.class),
                  row.get("action", String.class),
                  row.get("actor_id", UUID.class),
                  row.get("school_id", UUID.class),
                  null,
                  row.get("note", String.class),
                  row.get("trace_id", UUID.class),
                  row.get("field", String.class),
                  row.get("before_value", String.class),
                  row.get("after_value", String.class)));
    }
    var actorIds = new LinkedHashSet<UUID>();
    for (var group : grouped.values())
      if (group.get(0).actorId() != null) actorIds.add(group.get(0).actorId());
    var actorNames = actorNames(window.tenantId(), actorIds);
    var schoolNames = schools.names(visible);
    var phoneSchools = phoneReadSchools();
    var items = new ArrayList<CustomerChange>(grouped.size());
    var phoneViews = new LinkedHashMap<UUID, UUID>();
    for (var group : grouped.values()) {
      var first = group.get(0);
      var plain = first.schoolId() != null && phoneSchools.contains(first.schoolId());
      var changes = new ArrayList<FieldChange>();
      for (var raw : group) {
        if (raw.field() == null) continue;
        changes.add(
            new FieldChange(
                raw.field(),
                fieldLabel(raw.field()),
                maskField(raw.field(), raw.before(), plain),
                maskField(raw.field(), raw.after(), plain)));
        if (!plain
            && SENSITIVE_FIELDS.contains(raw.field())
            && first.subjectId() != null
            && raw.after() != null) phoneViews.put(first.subjectId(), first.schoolId());
      }
      if (plain && first.subjectId() != null && !changes.isEmpty()) {
        for (var change : changes)
          if (SENSITIVE_FIELDS.contains(change.field()))
            phoneViews.put(first.subjectId(), first.schoolId());
      }
      items.add(
          new CustomerChange(
              first.id(),
              TIME_FORMAT.format(first.happenedAt().toInstant()),
              first.subjectId(),
              first.subjectName(),
              first.action(),
              AuditActionLabels.label(first.action()),
              first.actorId(),
              actorNames.get(first.actorId()),
              first.schoolId(),
              first.schoolId() == null ? null : schoolNames.get(first.schoolId()),
              List.copyOf(changes),
              plain ? first.note() : maskText(first.note()),
              text(first.traceId())));
    }
    recordPhoneViews(window, phoneViews);
    return items;
  }

  // ---------------------------------------------------------------- 联系方式查看

  @Override
  public Page<ContactAccess> contactAccess(
      UUID customerId, UUID actorId, UUID schoolId, String from, String to, int page, int size) {
    checkPage(page, size);
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows = contactAccessRows(window, visible, customerId, actorId, page * size, size + 1);
          var hasMore = rows.size() > size;
          return new Page<>(
              List.copyOf(rows.subList(0, Math.min(rows.size(), size))), page, size, hasMore);
        });
  }

  @Override
  public Export exportContactAccess(
      UUID customerId, UUID actorId, UUID schoolId, String from, String to) {
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows =
              contactAccessRows(window, visible, customerId, actorId, 0, CsvExport.MAX_ROWS + 1);
          CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder(BOM);
          csv.append("时间,客户,操作人,学校,动作,结果").append(NEWLINE);
          for (var row : rows)
            csv.append(CsvExport.cell(row.happenedAt()))
                .append(",")
                .append(CsvExport.cell(display(row.customerName(), row.customerId())))
                .append(",")
                .append(CsvExport.cell(operator(row.actorId(), row.actorName())))
                .append(",")
                .append(CsvExport.cell(row.schoolName()))
                .append(",")
                .append(CsvExport.cell(row.actionLabel()))
                .append(",")
                .append(CsvExport.cell(row.result()))
                .append(NEWLINE);
          recordExportInTx(window, schoolId, "CONTACT", rows.size());
          return new Export(fileName("联系方式查看", window), csv.toString());
        });
  }

  /** 联系方式查看只返回结论，永不返回电话正文；导出同样不含明文号码。 */
  private List<ContactAccess> contactAccessRows(
      Window window, Set<UUID> visible, UUID customerId, UUID actorId, int offset, int limit) {
    if (visible.isEmpty()) return List.of();
    var schoolIn = inClause(visible.size());
    var bindings = new ArrayList<Object>();
    var text =
        new StringBuilder(
            "select e.id,e.happened_at,e.customer_id,c.name as customer_name,e.action,e.actor_id,"
                + "e.school_id,e.duplicate_confirmed,e.trace_id"
                + " from audit.customer_event e left join admissions.customer c"
                + " on c.tenant_id=e.tenant_id and c.id=e.customer_id"
                + " where e.tenant_id=? and e.action in ('PHONE_VIEWED','DUPLICATE_DETECTED')"
                + " and e.happened_at>=cast(? as timestamptz) and e.happened_at<cast(? as timestamptz)"
                + " and e.school_id in ("
                + schoolIn
                + ")");
    bindings.add(window.tenantId());
    bindings.add(window.begin());
    bindings.add(window.end());
    bindings.addAll(visible);
    if (customerId != null) {
      text.append(" and e.customer_id=?");
      bindings.add(customerId);
    }
    if (actorId != null) {
      text.append(" and e.actor_id=?");
      bindings.add(actorId);
    }
    text.append(" order by e.happened_at desc,e.id desc limit ? offset ?");
    bindings.add(Math.min(limit, CsvExport.MAX_ROWS + 1));
    bindings.add(offset);
    var rows = sql.fetch(text.toString(), bindings.toArray());
    var actorIds = new LinkedHashSet<UUID>();
    for (var row : rows) {
      var actor = row.get("actor_id", UUID.class);
      if (actor != null) actorIds.add(actor);
    }
    var actorNames = actorNames(window.tenantId(), actorIds);
    var schoolNames = schools.names(visible);
    var items = new ArrayList<ContactAccess>(rows.size());
    for (var row : rows) {
      var action = row.get("action", String.class);
      var duplicate = Boolean.TRUE.equals(row.get("duplicate_confirmed", Boolean.class));
      var schoolId = row.get("school_id", UUID.class);
      items.add(
          new ContactAccess(
              row.get("id", UUID.class),
              TIME_FORMAT.format(row.get("happened_at", OffsetDateTime.class).toInstant()),
              row.get("customer_id", UUID.class),
              row.get("customer_name", String.class),
              action,
              AuditActionLabels.label(action),
              row.get("actor_id", UUID.class),
              actorNames.get(row.get("actor_id", UUID.class)),
              schoolId,
              schoolId == null ? null : schoolNames.get(schoolId),
              "DUPLICATE_DETECTED".equals(action) ? duplicate ? "确认为重复" : "未重复" : "查看完整电话",
              text(row.get("trace_id", UUID.class))));
    }
    return items;
  }

  // ---------------------------------------------------------------- 学员档案变更

  @Override
  public Page<StudentChange> studentChanges(
      UUID studentId, UUID actorId, UUID schoolId, String from, String to, int page, int size) {
    checkPage(page, size);
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows = studentChangeRows(window, visible, studentId, actorId, page * size, size + 1);
          var hasMore = rows.size() > size;
          return new Page<>(
              List.copyOf(rows.subList(0, Math.min(rows.size(), size))), page, size, hasMore);
        });
  }

  @Override
  public Export exportStudentChanges(
      UUID studentId, UUID actorId, UUID schoolId, String from, String to) {
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows =
              studentChangeRows(window, visible, studentId, actorId, 0, CsvExport.MAX_ROWS + 1);
          CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder(BOM);
          csv.append("时间,学员,动作,操作人,学校,字段,变更前,变更后,变更字段集合").append(NEWLINE);
          for (var row : rows) {
            if (row.changes().isEmpty()) {
              csv.append(CsvExport.cell(row.happenedAt()))
                  .append(",")
                  .append(CsvExport.cell(display(row.studentName(), row.studentId())))
                  .append(",")
                  .append(CsvExport.cell(row.actionLabel()))
                  .append(",")
                  .append(CsvExport.cell(operator(row.actorId(), row.actorName())))
                  .append(",")
                  .append(CsvExport.cell(row.schoolName()))
                  .append(",,")
                  .append(",")
                  .append(CsvExport.cell(row.changedFields()))
                  .append(NEWLINE);
              continue;
            }
            for (var change : row.changes())
              csv.append(CsvExport.cell(row.happenedAt()))
                  .append(",")
                  .append(CsvExport.cell(display(row.studentName(), row.studentId())))
                  .append(",")
                  .append(CsvExport.cell(row.actionLabel()))
                  .append(",")
                  .append(CsvExport.cell(operator(row.actorId(), row.actorName())))
                  .append(",")
                  .append(CsvExport.cell(row.schoolName()))
                  .append(",")
                  .append(CsvExport.cell(change.label()))
                  .append(",")
                  .append(CsvExport.cell(change.before()))
                  .append(",")
                  .append(CsvExport.cell(change.after()))
                  .append(",")
                  .append(CsvExport.cell(row.changedFields()))
                  .append(NEWLINE);
          }
          recordExportInTx(window, schoolId, "STUDENT", rows.size());
          return new Export(fileName("学员资料变更", window), csv.toString());
        });
  }

  private List<StudentChange> studentChangeRows(
      Window window, Set<UUID> visible, UUID studentId, UUID actorId, int offset, int limit) {
    if (visible.isEmpty()) return List.of();
    var schoolIn = inClause(visible.size());
    var bindings = new ArrayList<Object>();
    var text =
        new StringBuilder(
            "select x.id,x.happened_at,x.student_id,x.student_name,x.action,x.actor_id,x.school_id,"
                + "x.changed_fields,x.trace_id,kv.key as field,kv.value->>'before' as before_value,"
                + "kv.value->>'after' as after_value"
                + " from (select e.id,e.happened_at,e.resource_id as student_id,s.name as student_name,"
                + "e.action,e.actor_id,e.school_id,e.changed_fields,e.detail,e.trace_id"
                + " from audit.student_event e left join archive.student s"
                + " on s.tenant_id=e.tenant_id and s.id=e.resource_id"
                + " where e.tenant_id=? and e.action='STUDENT_UPDATED'"
                + " and e.happened_at>=cast(? as timestamptz) and e.happened_at<cast(? as timestamptz)"
                + " and e.school_id in ("
                + schoolIn
                + ")");
    bindings.add(window.tenantId());
    bindings.add(window.begin());
    bindings.add(window.end());
    bindings.addAll(visible);
    if (studentId != null) {
      text.append(" and e.resource_id=?");
      bindings.add(studentId);
    }
    if (actorId != null) {
      text.append(" and e.actor_id=?");
      bindings.add(actorId);
    }
    text.append(" order by e.happened_at desc,e.id desc limit ? offset ?) x");
    bindings.add(Math.min(limit, CsvExport.MAX_ROWS + 1));
    bindings.add(offset);
    text.append(
        " left join lateral jsonb_each(x.detail) kv on true"
            + " order by x.happened_at desc,x.id desc,kv.key");
    var rows = sql.fetch(text.toString(), bindings.toArray());
    var grouped = new LinkedHashMap<UUID, List<RawChange>>();
    for (var row : rows) {
      var id = row.get("id", UUID.class);
      grouped
          .computeIfAbsent(id, key -> new ArrayList<>())
          .add(
              new RawChange(
                  id,
                  row.get("happened_at", OffsetDateTime.class),
                  row.get("student_id", UUID.class),
                  row.get("student_name", String.class),
                  row.get("action", String.class),
                  row.get("actor_id", UUID.class),
                  row.get("school_id", UUID.class),
                  row.get("changed_fields", String.class),
                  null,
                  row.get("trace_id", UUID.class),
                  row.get("field", String.class),
                  row.get("before_value", String.class),
                  row.get("after_value", String.class)));
    }
    var actorIds = new LinkedHashSet<UUID>();
    for (var group : grouped.values())
      if (group.get(0).actorId() != null) actorIds.add(group.get(0).actorId());
    var actorNames = actorNames(window.tenantId(), actorIds);
    var schoolNames = schools.names(visible);
    var items = new ArrayList<StudentChange>(grouped.size());
    for (var group : grouped.values()) {
      var first = group.get(0);
      var changes = new ArrayList<FieldChange>();
      for (var raw : group) {
        if (raw.field() == null) continue;
        // 学员证件号、电话、邮箱、生日属于敏感信息，审计查询一律脱敏返回。
        changes.add(
            new FieldChange(
                raw.field(),
                fieldLabel(raw.field()),
                maskField(raw.field(), raw.before(), false),
                maskField(raw.field(), raw.after(), false)));
      }
      if (changes.isEmpty() && first.changedFields() != null && !first.changedFields().isBlank()) {
        for (var field : first.changedFields().split(",")) {
          var key = field.strip();
          if (!key.isEmpty()) changes.add(new FieldChange(key, fieldLabel(key), null, null));
        }
      }
      items.add(
          new StudentChange(
              first.id(),
              TIME_FORMAT.format(first.happenedAt().toInstant()),
              first.subjectId(),
              first.subjectName(),
              first.action(),
              AuditActionLabels.label(first.action()),
              first.actorId(),
              actorNames.get(first.actorId()),
              first.schoolId(),
              first.schoolId() == null ? null : schoolNames.get(first.schoolId()),
              first.changedFields(),
              List.copyOf(changes),
              text(first.traceId())));
    }
    return items;
  }

  // ---------------------------------------------------------------- 进班与转退班

  private record MembershipRow(
      UUID enrollmentId,
      UUID classId,
      String className,
      UUID schoolId,
      LocalDate joinedOn,
      LocalDate leftOn,
      String leftKind,
      String leftReason,
      boolean active) {}

  private record TransferRow(
      UUID enrollmentId,
      UUID fromClassId,
      UUID toClassId,
      String reason,
      UUID actorId,
      OffsetDateTime createdAt) {}

  private record WithdrawalRow(
      UUID enrollmentId, UUID classId, String reason, UUID actorId, OffsetDateTime createdAt) {}

  private record MemberEvent(
      String action, UUID resourceId, UUID actorId, OffsetDateTime happenedAt) {}

  private record ClassInfo(UUID id, String name, UUID schoolId) {}

  @Override
  public List<StudentMembership> studentMemberships(
      UUID studentId, UUID schoolId, String from, String to) {
    if (studentId == null) throw new IllegalArgumentException("请指定学员");
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var memberships = membershipRows(window, visible, studentId);
          var transfers = transferRows(window, visible, studentId);
          var withdrawals = withdrawalRows(window, visible, studentId);
          var enrollmentIds = new LinkedHashSet<UUID>();
          var classIds = new LinkedHashSet<UUID>();
          for (var membership : memberships) {
            enrollmentIds.add(membership.enrollmentId());
            classIds.add(membership.classId());
          }
          for (var transfer : transfers) {
            classIds.add(transfer.fromClassId());
            classIds.add(transfer.toClassId());
          }
          for (var withdrawal : withdrawals) classIds.add(withdrawal.classId());
          var events = memberEvents(window, visible, enrollmentIds, classIds);
          var classes = classInfo(window.tenantId(), classIds);
          var studentName = studentName(window.tenantId(), studentId);
          var actorIds = new LinkedHashSet<UUID>();
          for (var transfer : transfers)
            if (transfer.actorId() != null) actorIds.add(transfer.actorId());
          for (var withdrawal : withdrawals)
            if (withdrawal.actorId() != null) actorIds.add(withdrawal.actorId());
          for (var event : events) if (event.actorId() != null) actorIds.add(event.actorId());
          var actorNames = actorNames(window.tenantId(), actorIds);
          var schoolNames = schools.names(visible);
          var rows = new LinkedHashMap<String, StudentMembership>();
          for (var membership : memberships) {
            var info = classes.get(membership.classId());
            var className = info == null ? membership.className() : info.name();
            var school = membership.schoolId();
            var schoolName = school == null ? null : schoolNames.get(school);
            if (membership.joinedOn() != null
                && !membership.joinedOn().isBefore(window.beginDate())
                && !membership.joinedOn().isAfter(window.endDate())) {
              var addActor =
                  actorForClassEvent(events, membership.classId(), membership.joinedOn());
              putRow(
                  rows,
                  key(membership.enrollmentId(), "进班", membership.classId(), membership.joinedOn()),
                  new StudentMembership(
                      atDate(membership.joinedOn()),
                      studentId,
                      studentName,
                      membership.classId(),
                      className,
                      "进班",
                      membership.active() ? "在班" : "已离班",
                      "进班",
                      null,
                      addActor,
                      actorNames.get(addActor),
                      school,
                      schoolName));
            }
            if (membership.leftOn() == null) continue;
            var leftOn = membership.leftOn();
            if (leftOn.isBefore(window.beginDate()) || leftOn.isAfter(window.endDate())) continue;
            var kind = leaveKind(membership.leftKind());
            var leaveActor = actorForEnrollmentEvent(events, membership.enrollmentId(), leftOn);
            putRow(
                rows,
                key(membership.enrollmentId(), kind, membership.classId(), leftOn),
                new StudentMembership(
                    atDate(leftOn),
                    studentId,
                    studentName,
                    membership.classId(),
                    className,
                    kind,
                    "已离班",
                    kind,
                    membership.leftReason(),
                    leaveActor,
                    actorNames.get(leaveActor),
                    school,
                    schoolName));
          }
          for (var transfer : transfers) {
            var fromInfo = classes.get(transfer.fromClassId());
            var toInfo = classes.get(transfer.toClassId());
            var school =
                toInfo == null
                    ? (fromInfo == null ? null : fromInfo.schoolId())
                    : toInfo.schoolId();
            var merged =
                (fromInfo == null ? "原班级" : fromInfo.name())
                    + " → "
                    + (toInfo == null ? "新班级" : toInfo.name());
            putRow(
                rows,
                key(
                    transfer.enrollmentId(),
                    "转班",
                    transfer.fromClassId(),
                    transfer.createdAt().atZoneSameInstant(LOCAL_ZONE).toLocalDate()),
                new StudentMembership(
                    TIME_FORMAT.format(transfer.createdAt().toInstant()),
                    studentId,
                    studentName,
                    transfer.fromClassId(),
                    merged,
                    "转班",
                    "已转班",
                    "整班转班",
                    transfer.reason(),
                    transfer.actorId(),
                    actorNames.get(transfer.actorId()),
                    school,
                    school == null ? null : schoolNames.get(school)));
          }
          for (var withdrawal : withdrawals) {
            var info = classes.get(withdrawal.classId());
            var school = info == null ? null : info.schoolId();
            putRow(
                rows,
                key(
                    withdrawal.enrollmentId(),
                    "退班",
                    withdrawal.classId(),
                    withdrawal.createdAt().atZoneSameInstant(LOCAL_ZONE).toLocalDate()),
                new StudentMembership(
                    TIME_FORMAT.format(withdrawal.createdAt().toInstant()),
                    studentId,
                    studentName,
                    withdrawal.classId(),
                    info == null ? null : info.name(),
                    "退班",
                    "已退班",
                    "审批退班",
                    withdrawal.reason(),
                    withdrawal.actorId(),
                    actorNames.get(withdrawal.actorId()),
                    school,
                    school == null ? null : schoolNames.get(school)));
          }
          var items = new ArrayList<StudentMembership>(rows.values());
          items.sort((left, right) -> right.happenedAt().compareTo(left.happenedAt()));
          return List.copyOf(items.subList(0, Math.min(items.size(), MEMBERSHIP_LIMIT)));
        });
  }

  @Override
  public Export exportStudentMemberships(UUID studentId, UUID schoolId, String from, String to) {
    var window = window(schoolId, from, to);
    var rows = studentMemberships(studentId, schoolId, from, to);
    CsvExport.requireComplete(rows.size());
    var csv = new StringBuilder(BOM);
    csv.append("时间,学员,班级,类型,状态,方式,原因,操作人,学校").append(NEWLINE);
    for (var row : rows) {
      csv.append(CsvExport.cell(row.happenedAt()))
          .append(",")
          .append(CsvExport.cell(row.studentName()))
          .append(",")
          .append(CsvExport.cell(row.className()))
          .append(",")
          .append(CsvExport.cell(row.kind()))
          .append(",")
          .append(CsvExport.cell(row.status()))
          .append(",")
          .append(CsvExport.cell(row.method()))
          .append(",")
          .append(CsvExport.cell(row.reason()))
          .append(",")
          .append(CsvExport.cell(operator(row.actorId(), row.actorName())))
          .append(",")
          .append(CsvExport.cell(row.schoolName()))
          .append(NEWLINE);
    }
    recordExport(window, schoolId, "MEMBERSHIP", rows.size());
    return new Export("进班及转退历史-" + from + "-" + to + ".csv", csv.toString());
  }

  // ---------------------------------------------------------------- 课次操作

  @Override
  public Page<LessonOperation> lessonOperations(
      UUID lessonId,
      UUID classId,
      String action,
      UUID schoolId,
      String from,
      String to,
      int page,
      int size) {
    checkPage(page, size);
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows =
              lessonOperationRows(
                  window, visible, lessonId, classId, action, page * size, size + 1);
          var hasMore = rows.size() > size;
          return new Page<>(
              List.copyOf(rows.subList(0, Math.min(rows.size(), size))), page, size, hasMore);
        });
  }

  @Override
  public Export exportLessonOperations(
      UUID lessonId, UUID classId, String action, UUID schoolId, String from, String to) {
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows =
              lessonOperationRows(
                  window, visible, lessonId, classId, action, 0, CsvExport.MAX_ROWS + 1);
          CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder(BOM);
          csv.append("时间,课次日期,课次主题,班级,动作,操作人,学校,变更字段").append(NEWLINE);
          for (var row : rows) {
            csv.append(CsvExport.cell(row.happenedAt()))
                .append(",")
                .append(CsvExport.cell(row.lessonDate()))
                .append(",")
                .append(CsvExport.cell(row.lessonTopic()))
                .append(",")
                .append(CsvExport.cell(row.className()))
                .append(",")
                .append(CsvExport.cell(row.actionLabel()))
                .append(",")
                .append(CsvExport.cell(operator(row.actorId(), row.actorName())))
                .append(",")
                .append(CsvExport.cell(row.schoolName()))
                .append(",")
                .append(CsvExport.cell(row.changedFields()))
                .append(NEWLINE);
          }
          recordExportInTx(window, schoolId, "LESSON", rows.size());
          return new Export(fileName("课次操作", window), csv.toString());
        });
  }

  private List<LessonOperation> lessonOperationRows(
      Window window,
      Set<UUID> visible,
      UUID lessonId,
      UUID classId,
      String action,
      int offset,
      int limit) {
    if (visible.isEmpty()) return List.of();
    var schoolIn = inClause(visible.size());
    var bindings = new ArrayList<Object>();
    var text =
        new StringBuilder(
            "select e.id,e.happened_at,e.resource_id,l.id as lesson_id,l.topic,l.lesson_date,"
                + "coalesce(l.class_id,c2.id) as class_id,coalesce(c.name,c2.name) as class_name,"
                + "e.action,e.actor_id,e.school_id,e.changed_fields,e.trace_id"
                + " from audit.teaching_event e"
                + " left join teaching.lesson l on l.tenant_id=e.tenant_id and l.id=e.resource_id"
                + " left join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " left join teaching.class c2 on c2.tenant_id=e.tenant_id and c2.id=e.resource_id"
                + " where e.tenant_id=? and e.happened_at>=cast(? as timestamptz)"
                + " and e.happened_at<cast(? as timestamptz) and e.school_id in ("
                + schoolIn
                + ")");
    bindings.add(window.tenantId());
    bindings.add(window.begin());
    bindings.add(window.end());
    bindings.addAll(visible);
    if (action != null && !action.isBlank()) {
      text.append(" and e.action=?");
      bindings.add(action.strip().toUpperCase());
    } else {
      text.append(" and e.action in (").append(LESSON_ACTIONS).append(")");
    }
    if (lessonId != null) {
      text.append(" and e.resource_id=?");
      bindings.add(lessonId);
    }
    if (classId != null) {
      text.append(" and (l.class_id=? or e.resource_id=?)");
      bindings.add(classId);
      bindings.add(classId);
    }
    text.append(" order by e.happened_at desc,e.id desc limit ? offset ?");
    bindings.add(Math.min(limit, CsvExport.MAX_ROWS + 1));
    bindings.add(offset);
    var rows = sql.fetch(text.toString(), bindings.toArray());
    var actorIds = new LinkedHashSet<UUID>();
    for (var row : rows) {
      var actor = row.get("actor_id", UUID.class);
      if (actor != null) actorIds.add(actor);
    }
    var actorNames = actorNames(window.tenantId(), actorIds);
    var schoolNames = schools.names(visible);
    var items = new ArrayList<LessonOperation>(rows.size());
    for (var row : rows) {
      var school = row.get("school_id", UUID.class);
      var actionCode = row.get("action", String.class);
      items.add(
          new LessonOperation(
              row.get("id", UUID.class),
              TIME_FORMAT.format(row.get("happened_at", OffsetDateTime.class).toInstant()),
              row.get("lesson_id", UUID.class),
              row.get("topic", String.class),
              text(row.get("lesson_date", LocalDate.class)),
              row.get("class_id", UUID.class),
              row.get("class_name", String.class),
              actionCode,
              AuditActionLabels.label(actionCode),
              row.get("actor_id", UUID.class),
              actorNames.get(row.get("actor_id", UUID.class)),
              school,
              school == null ? null : schoolNames.get(school),
              row.get("changed_fields", String.class),
              text(row.get("trace_id", UUID.class))));
    }
    return items;
  }

  // ---------------------------------------------------------------- 数据导出审计

  @Override
  public Page<ExportTask> exportTasks(
      UUID schoolId, UUID actorId, String status, String from, String to, int page, int size) {
    checkPage(page, size);
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows = exportTaskRows(window, visible, actorId, status, page * size, size + 1);
          var hasMore = rows.size() > size;
          return new Page<>(
              List.copyOf(rows.subList(0, Math.min(rows.size(), size))), page, size, hasMore);
        });
  }

  @Override
  public Export exportTasksCsv(UUID schoolId, UUID actorId, String status, String from, String to) {
    var window = window(schoolId, from, to);
    return query(
        window,
        visible -> {
          var rows = exportTaskRows(window, visible, actorId, status, 0, CsvExport.MAX_ROWS + 1);
          CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder(BOM);
          csv.append("时间,发起人,学校,类型,状态,行数,完成时间,来源").append(NEWLINE);
          for (var row : rows) {
            csv.append(CsvExport.cell(row.createdAt()))
                .append(",")
                .append(CsvExport.cell(operator(row.ownerAccountId(), row.ownerName())))
                .append(",")
                .append(CsvExport.cell(row.schoolName()))
                .append(",")
                .append(CsvExport.cell(row.exportTypeLabel()))
                .append(",")
                .append(CsvExport.cell(row.statusLabel()))
                .append(",")
                .append(CsvExport.cell(row.rowCount() == null ? "" : row.rowCount().toString()))
                .append(",")
                .append(CsvExport.cell(row.finishedAt()))
                .append(",")
                .append(CsvExport.cell("AUDIT".equals(row.source()) ? "审计查询导出" : "业务数据导出"))
                .append(NEWLINE);
          }
          recordExportInTx(window, schoolId, "EXPORT_TASK", rows.size());
          return new Export(fileName("数据导出审计", window), csv.toString());
        });
  }

  private List<ExportTask> exportTaskRows(
      Window window, Set<UUID> visible, UUID actorId, String status, int offset, int limit) {
    if (visible.isEmpty()) return List.of();
    var schoolIn = inClause(visible.size());
    var bindings = new ArrayList<Object>();
    var text =
        new StringBuilder(
            "select x.id,x.created_at,x.finished_at,x.owner_account_id,x.school_id,x.export_type,"
                + "x.status,x.row_count,x.source from ("
                + "select t.id,t.created_at,t.finished_at,t.owner_account_id,t.school_id,t.export_type,"
                + "t.status,t.row_count,'TASK' as source from infra.export_task t"
                + " where t.tenant_id=? and t.created_at>=cast(? as timestamptz)"
                + " and t.created_at<cast(? as timestamptz) and t.school_id in ("
                + schoolIn
                + ")"
                + " union all select q.id,q.happened_at as created_at,q.happened_at as finished_at,"
                + "q.actor_id as owner_account_id,q.school_id,'AUDIT' as export_type,'COMPLETED' as status,"
                + "q.row_count,'AUDIT' as source from audit.query_event q"
                + " where q.tenant_id=? and q.action='AUDIT_EXPORTED'"
                + " and q.happened_at>=cast(? as timestamptz) and q.happened_at<cast(? as timestamptz)"
                + " and (q.school_id is null or q.school_id in ("
                + schoolIn
                + "))) x where 1=1");
    bindings.add(window.tenantId());
    bindings.add(window.begin());
    bindings.add(window.end());
    bindings.addAll(visible);
    bindings.add(window.tenantId());
    bindings.add(window.begin());
    bindings.add(window.end());
    bindings.addAll(visible);
    if (status != null && !status.isBlank()) {
      text.append(" and x.status=?");
      bindings.add(status.strip().toUpperCase());
    }
    if (actorId != null) {
      text.append(" and x.owner_account_id=?");
      bindings.add(actorId);
    }
    text.append(" order by x.created_at desc,x.id desc limit ? offset ?");
    bindings.add(Math.min(limit, CsvExport.MAX_ROWS + 1));
    bindings.add(offset);
    var rows = sql.fetch(text.toString(), bindings.toArray());
    var actorIds = new LinkedHashSet<UUID>();
    for (var row : rows) {
      var owner = row.get("owner_account_id", UUID.class);
      if (owner != null) actorIds.add(owner);
    }
    var actorNames = actorNames(window.tenantId(), actorIds);
    var schoolNames = schools.names(visible);
    var items = new ArrayList<ExportTask>(rows.size());
    for (var row : rows) {
      var school = row.get("school_id", UUID.class);
      var type = row.get("export_type", String.class);
      var state = row.get("status", String.class);
      var finished = row.get("finished_at", OffsetDateTime.class);
      items.add(
          new ExportTask(
              row.get("id", UUID.class),
              row.get("owner_account_id", UUID.class),
              actorNames.get(row.get("owner_account_id", UUID.class)),
              school,
              school == null ? null : schoolNames.get(school),
              type,
              EXPORT_TYPES.getOrDefault(type, type),
              state,
              EXPORT_STATUS.getOrDefault(state, state),
              row.get("row_count", Integer.class),
              TIME_FORMAT.format(row.get("created_at", OffsetDateTime.class).toInstant()),
              finished == null ? null : TIME_FORMAT.format(finished.toInstant()),
              row.get("source", String.class)));
    }
    return items;
  }

  // ---------------------------------------------------------------- 内部支撑

  private record Window(
      UUID tenantId,
      UUID accountId,
      Set<UUID> schools,
      LocalDate beginDate,
      LocalDate endDate,
      OffsetDateTime begin,
      OffsetDateTime end) {}

  private record RawChange(
      UUID id,
      OffsetDateTime happenedAt,
      UUID subjectId,
      String subjectName,
      String action,
      UUID actorId,
      UUID schoolId,
      String changedFields,
      String note,
      UUID traceId,
      String field,
      String before,
      String after) {}

  private static final Map<String, String> FIELD_LABELS = fieldLabels();

  private Window window(UUID schoolId, String from, String to) {
    var actor = actors.requireAction(ACTION);
    if (schoolId != null && !actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无该校审计查询权限");
    }
    var endDate = to == null || to.isBlank() ? LocalDate.now(LOCAL_ZONE) : date(to, "结束日期");
    var beginDate = from == null || from.isBlank() ? endDate.minusDays(29) : date(from, "开始日期");
    if (beginDate.isAfter(endDate)) {
      throw new IllegalArgumentException("开始日期不能晚于结束日期");
    }
    if (ChronoUnit.DAYS.between(beginDate, endDate) + 1 > MAX_SPAN_DAYS) {
      throw new IllegalArgumentException("查询区间不能超过 366 天");
    }
    var scope = schoolId == null ? Set.copyOf(actor.schools()) : Set.of(schoolId);
    return new Window(
        actor.tenantId(),
        actor.accountId(),
        scope,
        beginDate,
        endDate,
        beginDate.atStartOfDay(LOCAL_ZONE).toOffsetDateTime(),
        endDate.plusDays(1).atStartOfDay(LOCAL_ZONE).toOffsetDateTime());
  }

  private <T> T query(Window window, Function<Set<UUID>, T> work) {
    return tx.execute(
        window.tenantId(),
        () -> {
          schools.lockTenant(window.tenantId());
          var current = actors.requireActionInTransaction(ACTION);
          var visible = new TreeSet<UUID>(window.schools());
          visible.retainAll(current.schools());
          return work.apply(Set.copyOf(visible));
        });
  }

  private void checkPage(int page, int size) {
    if (page < 0) throw new IllegalArgumentException("页码不能为负数");
    if (size < 1 || size > MAX_PAGE_SIZE) throw new IllegalArgumentException("每页条数需在 1 到 200 之间");
  }

  private LocalDate date(String value, String label) {
    try {
      return LocalDate.parse(value.strip(), DATE_FORMAT);
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException(label + "格式应为 YYYY-MM-DD");
    }
  }

  private static String atDate(LocalDate date) {
    return TIME_FORMAT.format(date.atStartOfDay(LOCAL_ZONE).toOffsetDateTime().toInstant());
  }

  private static String key(UUID enrollmentId, String kind, UUID classId, LocalDate date) {
    return enrollmentId + "|" + kind + "|" + classId + "|" + date;
  }

  private static void putRow(
      Map<String, StudentMembership> rows, String key, StudentMembership row) {
    rows.put(key, row);
  }

  private static String leaveKind(String leftKind) {
    if (leftKind == null) return "离班";
    return LEFT_KINDS.getOrDefault(leftKind, "离班");
  }

  private static UUID actorForClassEvent(List<MemberEvent> events, UUID classId, LocalDate date) {
    for (var event : events) {
      if (!"CLASS_MEMBER_ADDED".equals(event.action())) continue;
      if (!classId.equals(event.resourceId())) continue;
      if (event.happenedAt().atZoneSameInstant(LOCAL_ZONE).toLocalDate().equals(date)) {
        return event.actorId();
      }
    }
    return null;
  }

  private static UUID actorForEnrollmentEvent(
      List<MemberEvent> events, UUID enrollmentId, LocalDate date) {
    for (var event : events) {
      if (!enrollmentId.equals(event.resourceId())) continue;
      if (event.happenedAt().atZoneSameInstant(LOCAL_ZONE).toLocalDate().equals(date)) {
        return event.actorId();
      }
    }
    for (var event : events) {
      if (enrollmentId.equals(event.resourceId())) return event.actorId();
    }
    return null;
  }

  private Map<UUID, String> actorNames(UUID tenant, Collection<UUID> accountIds) {
    var result = new LinkedHashMap<UUID, String>();
    if (accountIds.isEmpty()) return result;
    var bindings = new ArrayList<Object>();
    bindings.add(tenant);
    bindings.addAll(accountIds);
    var rows =
        sql.fetch(
            "select account_id,min(name) as name from organization.employee"
                + " where tenant_id=? and account_id in ("
                + inClause(accountIds.size())
                + ") group by account_id",
            bindings.toArray());
    for (var row : rows) {
      var account = row.get("account_id", UUID.class);
      var name = row.get("name", String.class);
      if (account != null && name != null && !name.isBlank()) result.put(account, name);
    }
    return result;
  }

  private String studentName(UUID tenant, UUID studentId) {
    if (studentId == null) return null;
    var rows =
        sql.fetch("select name from archive.student where tenant_id=? and id=?", tenant, studentId);
    return rows.isEmpty() ? null : rows.get(0).get("name", String.class);
  }

  private Map<UUID, ClassInfo> classInfo(UUID tenant, Collection<UUID> classIds) {
    var result = new LinkedHashMap<UUID, ClassInfo>();
    if (classIds.isEmpty()) return result;
    var bindings = new ArrayList<Object>();
    bindings.add(tenant);
    bindings.addAll(classIds);
    var rows =
        sql.fetch(
            "select id,name,school_id from teaching.class where tenant_id=? and id in ("
                + inClause(classIds.size())
                + ")",
            bindings.toArray());
    for (var row : rows) {
      var id = row.get("id", UUID.class);
      result.put(
          id, new ClassInfo(id, row.get("name", String.class), row.get("school_id", UUID.class)));
    }
    return result;
  }

  private Map<String, String> subjectNames(UUID tenant, Map<String, Set<String>> subjects) {
    var result = new LinkedHashMap<String, String>();
    for (var entry : subjects.entrySet()) {
      var type = entry.getKey();
      var ids = new LinkedHashSet<UUID>();
      for (var raw : entry.getValue()) {
        var id = uuidOrNull(raw);
        if (id != null) ids.add(id);
      }
      if (ids.isEmpty()) continue;
      var in = inClause(ids.size());
      String text;
      switch (type) {
        case "CUSTOMER" ->
            text =
                "select id,name from admissions.customer where tenant_id=? and id in (" + in + ")";
        case "STUDENT" ->
            text = "select id,name from archive.student where tenant_id=? and id in (" + in + ")";
        case "LESSON" ->
            text =
                "select id,topic as name from teaching.lesson where tenant_id=? and id in ("
                    + in
                    + ")";
        case "CLASS" ->
            text = "select id,name from teaching.class where tenant_id=? and id in (" + in + ")";
        case "ENROLLMENT" ->
            text =
                "select en.id,s.name from enrollment.enrollment en"
                    + " join archive.student s on s.tenant_id=en.tenant_id and s.id=en.student_id"
                    + " where en.tenant_id=? and en.id in ("
                    + in
                    + ")";
        case "DOCUMENT" ->
            text =
                "select id,title as name from organization.document where tenant_id=? and id in ("
                    + in
                    + ")";
        case "SURVEY" ->
            text =
                "select id,name from organization.survey_template where tenant_id=? and id in ("
                    + in
                    + ")";
        case "TRIAL_COURSE" ->
            text =
                "select id,name from admissions.trial_course where tenant_id=? and id in ("
                    + in
                    + ")";
        case "ACCOUNT" ->
            text =
                "select account_id as id,min(name) as name from organization.employee"
                    + " where tenant_id=? and account_id in ("
                    + in
                    + ") group by account_id";
        default -> text = null;
      }
      if (text == null) continue;
      var bindings = new ArrayList<Object>();
      bindings.add(tenant);
      bindings.addAll(ids);
      for (var row : sql.fetch(text, bindings.toArray())) {
        var id = row.get("id", UUID.class);
        var name = row.get("name", String.class);
        if (id != null && name != null && !name.isBlank()) result.put(type + "|" + id, name);
      }
    }
    return result;
  }

  private List<MembershipRow> membershipRows(Window window, Set<UUID> visible, UUID studentId) {
    var bindings = new ArrayList<Object>();
    bindings.add(window.tenantId());
    bindings.add(studentId);
    bindings.addAll(visible);
    bindings.add(window.beginDate());
    bindings.add(window.endDate());
    bindings.add(window.beginDate());
    bindings.add(window.endDate());
    var rows =
        sql.fetch(
            "select ec.enrollment_id,ec.class_id,c.name as class_name,c.school_id,ec.joined_on,"
                + "ec.left_on,ec.left_kind,ec.left_reason,ec.active"
                + " from teaching.enrollment_class ec"
                + " join enrollment.enrollment en on en.tenant_id=ec.tenant_id and en.id=ec.enrollment_id"
                + " join teaching.class c on c.tenant_id=ec.tenant_id and c.id=ec.class_id"
                + " where ec.tenant_id=? and en.student_id=? and c.school_id in ("
                + inClause(visible.size())
                + ")"
                + " and (ec.joined_on between cast(? as date) and cast(? as date)"
                + " or (ec.left_on is not null and ec.left_on between cast(? as date) and cast(? as date)))"
                + " order by ec.joined_on desc limit 200",
            bindings.toArray());
    var items = new ArrayList<MembershipRow>(rows.size());
    for (var row : rows) {
      items.add(
          new MembershipRow(
              row.get("enrollment_id", UUID.class),
              row.get("class_id", UUID.class),
              row.get("class_name", String.class),
              row.get("school_id", UUID.class),
              row.get("joined_on", LocalDate.class),
              row.get("left_on", LocalDate.class),
              row.get("left_kind", String.class),
              row.get("left_reason", String.class),
              Boolean.TRUE.equals(row.get("active", Boolean.class))));
    }
    return items;
  }

  private List<TransferRow> transferRows(Window window, Set<UUID> visible, UUID studentId) {
    var bindings = new ArrayList<Object>();
    bindings.add(window.tenantId());
    bindings.add(studentId);
    bindings.addAll(visible);
    bindings.add(window.begin());
    bindings.add(window.end());
    var rows =
        sql.fetch(
            "select t.enrollment_id,t.from_class_id,t.to_class_id,t.reason,t.actor_id,t.created_at"
                + " from teaching.class_transfer t"
                + " join enrollment.enrollment en on en.tenant_id=t.tenant_id and en.id=t.enrollment_id"
                + " join teaching.class c on c.tenant_id=t.tenant_id and c.id=t.from_class_id"
                + " where t.tenant_id=? and en.student_id=? and c.school_id in ("
                + inClause(visible.size())
                + ")"
                + " and t.created_at>=cast(? as timestamptz) and t.created_at<cast(? as timestamptz)"
                + " order by t.created_at desc limit 200",
            bindings.toArray());
    var items = new ArrayList<TransferRow>(rows.size());
    for (var row : rows) {
      items.add(
          new TransferRow(
              row.get("enrollment_id", UUID.class),
              row.get("from_class_id", UUID.class),
              row.get("to_class_id", UUID.class),
              row.get("reason", String.class),
              row.get("actor_id", UUID.class),
              row.get("created_at", OffsetDateTime.class)));
    }
    return items;
  }

  private List<WithdrawalRow> withdrawalRows(Window window, Set<UUID> visible, UUID studentId) {
    var bindings = new ArrayList<Object>();
    bindings.add(window.tenantId());
    bindings.add(studentId);
    bindings.addAll(visible);
    bindings.add(window.begin());
    bindings.add(window.end());
    var rows =
        sql.fetch(
            "select w.enrollment_id,w.class_id,w.reason,w.actor_id,w.created_at"
                + " from teaching.class_withdrawal w"
                + " join enrollment.enrollment en on en.tenant_id=w.tenant_id and en.id=w.enrollment_id"
                + " join teaching.class c on c.tenant_id=w.tenant_id and c.id=w.class_id"
                + " where w.tenant_id=? and en.student_id=? and c.school_id in ("
                + inClause(visible.size())
                + ")"
                + " and w.created_at>=cast(? as timestamptz) and w.created_at<cast(? as timestamptz)"
                + " order by w.created_at desc limit 200",
            bindings.toArray());
    var items = new ArrayList<WithdrawalRow>(rows.size());
    for (var row : rows) {
      items.add(
          new WithdrawalRow(
              row.get("enrollment_id", UUID.class),
              row.get("class_id", UUID.class),
              row.get("reason", String.class),
              row.get("actor_id", UUID.class),
              row.get("created_at", OffsetDateTime.class)));
    }
    return items;
  }

  private List<MemberEvent> memberEvents(
      Window window, Set<UUID> visible, Collection<UUID> enrollmentIds, Collection<UUID> classIds) {
    var ids = new LinkedHashSet<UUID>();
    ids.addAll(enrollmentIds);
    ids.addAll(classIds);
    if (ids.isEmpty()) return List.of();
    var bindings = new ArrayList<Object>();
    bindings.add(window.tenantId());
    bindings.addAll(visible);
    bindings.add(window.begin());
    bindings.add(window.end());
    bindings.addAll(ids);
    var rows =
        sql.fetch(
            "select e.action,e.resource_id,e.actor_id,e.happened_at from audit.teaching_event e"
                + " where e.tenant_id=? and e.school_id in ("
                + inClause(visible.size())
                + ")"
                + " and e.action in ('CLASS_MEMBER_ADDED','ENROLLMENT_CLASS_TRANSFERRED',"
                + "'ENROLLMENT_CLASS_WITHDRAWN')"
                + " and e.happened_at>=cast(? as timestamptz) and e.happened_at<cast(? as timestamptz)"
                + " and e.resource_id in ("
                + inClause(ids.size())
                + ") order by e.happened_at desc limit 400",
            bindings.toArray());
    var items = new ArrayList<MemberEvent>(rows.size());
    for (var row : rows) {
      items.add(
          new MemberEvent(
              row.get("action", String.class),
              row.get("resource_id", UUID.class),
              row.get("actor_id", UUID.class),
              row.get("happened_at", OffsetDateTime.class)));
    }
    return items;
  }

  private Set<UUID> phoneReadSchools() {
    try {
      return actors.requireActionInTransaction("CUSTOMER_PHONE_READ").schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  /** 返回明文电话时逐客户补写 PHONE_VIEWED 审计，detail 不含号码本身。 */
  private void recordPhoneViews(Window window, Map<UUID, UUID> views) {
    var count = 0;
    for (var entry : views.entrySet()) {
      if (count >= PHONE_VIEW_LIMIT) break;
      sql.execute(
          "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,action,detail,"
              + "trace_id) values (?,?,?,?,'PHONE_VIEWED',?,?)",
          window.tenantId(),
          window.accountId(),
          entry.getValue(),
          entry.getKey(),
          "审计中心查看完整电话",
          traceId());
      count++;
    }
  }

  private void recordExportInTx(Window window, UUID schoolId, String domain, int rows) {
    sql.execute(
        "insert into audit.query_event(tenant_id,actor_id,school_id,action,domain,row_count,"
            + "range_from,range_to,trace_id) values (?,?,?,'AUDIT_EXPORTED',?,?,"
            + "cast(? as timestamptz),cast(? as timestamptz),?)",
        window.tenantId(),
        window.accountId(),
        schoolId,
        domain,
        rows,
        window.begin(),
        window.end(),
        traceId());
  }

  private void recordExport(Window window, UUID schoolId, String domain, int rows) {
    tx.execute(
        window.tenantId(),
        () -> {
          recordExportInTx(window, schoolId, domain, rows);
          return null;
        });
  }

  private static UUID traceId() {
    var trace = RequestTrace.id();
    return trace == null ? UUID.randomUUID() : trace;
  }

  private static String inClause(int size) {
    return String.join(",", java.util.Collections.nCopies(size, "?"));
  }

  private static UUID uuidOrNull(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      return UUID.fromString(value.strip());
    } catch (IllegalArgumentException error) {
      return null;
    }
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  private static String operator(UUID accountId, String name) {
    if (name != null && !name.isBlank()) return name;
    return accountId == null ? null : "账号 " + accountId;
  }

  private static String display(String name, UUID id) {
    if (name != null && !name.isBlank()) return name;
    return id == null ? null : id.toString();
  }

  private static String fileName(String prefix, Window window) {
    return prefix + "-" + window.beginDate() + "-" + window.endDate() + ".csv";
  }

  private static String fieldLabel(String field) {
    return FIELD_LABELS.getOrDefault(field, field);
  }

  /** 电话与证件号按后四位保留，其余打码；仅用于审计展示。 */
  private static String maskPhone(String value) {
    var digits = value.strip();
    if (digits.length() <= 4) return "***";
    if (digits.length() <= 8) {
      return digits.charAt(0) + "****" + digits.substring(digits.length() - 2);
    }
    return digits.substring(0, 3) + "****" + digits.substring(digits.length() - 4);
  }

  private static String maskCertificate(String value) {
    var digits = value.strip();
    if (digits.length() <= 4) return "****";
    return "****" + digits.substring(digits.length() - 4);
  }

  private static String maskEmail(String value) {
    var mail = value.strip();
    var at = mail.indexOf('@');
    if (at <= 0) return "***";
    return mail.charAt(0) + "***" + mail.substring(at);
  }

  private static String maskField(String field, String value, boolean plain) {
    if (value == null || value.isBlank()) return value;
    if (plain) return value;
    return switch (field) {
      case "phone", "contact_phone", "mobile" -> maskPhone(value);
      case "cert_code", "id_card" -> maskCertificate(value);
      case "email" -> maskEmail(value);
      case "birthday" -> value.length() <= 7 ? "***" : value.substring(0, 7) + "***";
      default -> maskText(value);
    };
  }

  /** 文本里连续 7 位以上数字视为电话，保留首三末四。 */
  private static String maskText(String value) {
    if (value == null || value.isEmpty()) return value;
    var out = new StringBuilder(value.length());
    var index = 0;
    while (index < value.length()) {
      var current = value.charAt(index);
      if (current < '0' || current > '9') {
        out.append(current);
        index++;
        continue;
      }
      var end = index;
      while (end < value.length() && value.charAt(end) >= '0' && value.charAt(end) <= '9') end++;
      if (end - index >= 7) {
        out.append(value, index, index + 3).append("****").append(value, end - 4, end);
      } else {
        out.append(value, index, end);
      }
      index = end;
    }
    return out.toString();
  }

  private static boolean hasLongDigits(String value) {
    if (value == null) return false;
    var run = 0;
    for (var index = 0; index < value.length(); index++) {
      var current = value.charAt(index);
      if (current >= '0' && current <= '9') {
        run++;
        if (run >= 7) return true;
      } else {
        run = 0;
      }
    }
    return false;
  }

  private static Map<String, String> eventArms() {
    var arms = new LinkedHashMap<String, String>();
    arms.put(
        "CUSTOMER",
        "select e.tenant_id,e.happened_at,e.id,'CUSTOMER' as domain,e.action,"
            + "'CUSTOMER' as subject_type,cast(coalesce(e.customer_id,e.request_id) as text) as subject_id,"
            + "e.actor_id,e.school_id,cast(null as text) as changed_fields,e.detail as note,"
            + "e.trace_id from audit.customer_event e");
    arms.put(
        "STUDENT",
        "select e.tenant_id,e.happened_at,e.id,'STUDENT',e.action,'STUDENT',"
            + "cast(e.resource_id as text),e.actor_id,e.school_id,e.changed_fields,"
            + "cast(null as text),e.trace_id from audit.student_event e");
    arms.put(
        "TEACHING",
        "select e.tenant_id,e.happened_at,e.id,'TEACHING',e.action,"
            + "case when e.action like 'ENROLLMENT_CLASS_%' then 'ENROLLMENT'"
            + " when e.action like 'CLASS_%' then 'CLASS' else 'LESSON' end,"
            + "cast(e.resource_id as text),e.actor_id,e.school_id,e.changed_fields,"
            + "cast(null as text),e.trace_id from audit.teaching_event e");
    arms.put(
        "ENROLLMENT",
        "select e.tenant_id,e.happened_at,e.id,'ENROLLMENT',e.action,'ENROLLMENT',"
            + "cast(e.resource_id as text),e.actor_id,e.school_id,e.changed_fields,"
            + "cast(null as text),e.trace_id from audit.enrollment_event e");
    arms.put(
        "FUNDS",
        "select e.tenant_id,e.happened_at,e.id,'FUNDS',e.action,'FUNDS',"
            + "cast(e.resource_id as text),e.actor_id,e.school_id,e.changed_fields,"
            + "cast(e.amount as text),e.trace_id from audit.funds_event e");
    arms.put(
        "PERIOD",
        "select e.tenant_id,e.happened_at,e.id,'PERIOD',e.action,'PERIOD',"
            + "cast(e.resource_id as text),e.actor_id,e.school_id,e.period,"
            + "e.reason,e.trace_id from audit.period_event e");
    arms.put(
        "APPROVAL",
        "select e.tenant_id,e.happened_at,e.id,'APPROVAL',e.action,'APPROVAL',"
            + "cast(e.resource_id as text),e.actor_id,e.school_id,e.changed_fields,"
            + "cast(e.amount as text),e.trace_id from audit.approval_event e");
    arms.put(
        "ORGANIZATION",
        "select e.tenant_id,e.happened_at,e.id,'ORGANIZATION',e.action,'ORGANIZATION',"
            + "cast(e.resource_id as text),e.actor_id,e.school_id,e.old_name,e.new_name,"
            + "e.trace_id from audit.business_event e");
    arms.put(
        "AUTHORIZATION",
        "select e.tenant_id,e.happened_at,e.id,'AUTHORIZATION','AUTHORIZATION_CHANGED',"
            + "'ACCOUNT',cast(e.target_account_id as text),e.actor_id,cast(null as uuid),"
            + "(cast(e.previous_version as text)||'->'||cast(e.next_version as text)),"
            + "cast(null as text),e.trace_id from audit.authorization_event e");
    arms.put(
        "ACCOUNT",
        "select e.tenant_id,e.happened_at,e.id,'ACCOUNT',e.action,'ACCOUNT',"
            + "cast(e.account_id as text),e.actor_id,cast(null as uuid),"
            + "('enabled='||cast(e.active as text)),cast(null as text),e.trace_id"
            + " from audit.account_lifecycle_event e");
    arms.put(
        "DOCUMENT",
        "select e.tenant_id,e.occurred_at as happened_at,e.id,'DOCUMENT',e.action,'DOCUMENT',"
            + "cast(e.document_id as text),e.actor_id,e.school_id,cast(null as text),"
            + "cast(null as text),cast(null as uuid) from audit.document_event e");
    arms.put(
        "SURVEY",
        "select e.tenant_id,e.happened_at,e.id,'SURVEY',e.action,'SURVEY',"
            + "cast(e.survey_id as text),e.actor_id,e.school_id,cast(null as text),e.detail,"
            + "e.trace_id from audit.survey_event e");
    arms.put(
        "TRIAL",
        "select e.tenant_id,e.happened_at,e.id,'TRIAL',e.action,'TRIAL_COURSE',"
            + "cast(e.trial_course_id as text),e.actor_id,e.school_id,e.changed_fields,"
            + "e.detail,e.trace_id from audit.trial_event e");
    return arms;
  }

  private static Map<String, String> fieldLabels() {
    var labels = new HashMap<String, String>();
    labels.put("name", "姓名");
    labels.put("name_english", "英文名");
    labels.put("sex", "性别");
    labels.put("birthday", "生日");
    labels.put("cert_type", "证件类型");
    labels.put("cert_code", "证件号");
    labels.put("phone", "电话");
    labels.put("contact_phone", "联系电话");
    labels.put("email", "邮箱");
    labels.put("campus_id", "校区");
    labels.put("status", "状态");
    labels.put("student_status", "签约状态");
    labels.put("customer_type_code", "客户类型");
    labels.put("no_sign_reason_code", "未签约原因");
    labels.put("owner_id", "负责人");
    labels.put("in_pool", "公海状态");
    labels.put("source_id", "来源");
    labels.put("channel_id", "渠道");
    labels.put("contacts", "联系人");
    labels.put("content", "跟进内容");
    labels.put("outcome", "跟进结果");
    labels.put("duration", "时长");
    labels.put("next_followup_at", "下次跟进时间");
    labels.put("occurred", "发生时间");
    labels.put("class_id", "班级");
    labels.put("from_class_id", "原班级");
    labels.put("to_class_id", "新班级");
    labels.put("reason", "原因");
    labels.put("hours", "课时");
    labels.put("price", "价格");
    return labels;
  }
}
