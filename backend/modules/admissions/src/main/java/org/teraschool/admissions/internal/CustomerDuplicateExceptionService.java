package org.teraschool.admissions.internal;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerDuplicateExceptions;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 重复录入例外审计查询：读取 audit.customer_event 的 DUPLICATE_OVERRIDE 事件，区分手工建档与批量导入。
 *
 * <p>权限沿用录入例外动作 CUSTOMER_DUPLICATE_OVERRIDE，只返回当前账号可读学校的数据； 查询与导出都显式按 tenant_id、school_id
 * 过滤，跨租户不可见。
 */
@Service
class CustomerDuplicateExceptionService implements CustomerDuplicateExceptions {
  private static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter TIME_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(LOCAL_ZONE);
  private static final int MAX_SPAN_DAYS = 366;
  private static final int MAX_PAGE_SIZE = 100;
  private static final int OPERATOR_LIMIT = 200;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final OrganizationQueries organization;

  CustomerDuplicateExceptionService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      OrganizationQueries organization) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.organization = organization;
  }

  @Override
  public DuplicateExceptionPage search(
      UUID schoolId, String from, String to, UUID operatorId, String source, int page, int size) {
    if (page < 0) throw new IllegalArgumentException("页码不能为负数");
    if (size < 1 || size > MAX_PAGE_SIZE) throw new IllegalArgumentException("每页条数需在 1 到 100 之间");
    var window = window(schoolId, from, to, operatorId, source);
    var scope = actors.requireResourceScope("CUSTOMER");
    var action = actors.requireAction("CUSTOMER_DUPLICATE_OVERRIDE");
    if (!scope.readableSchoolIds().contains(schoolId) || !action.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校客户重复录入例外查询权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var verifiedAction = actors.requireActionInTransaction("CUSTOMER_DUPLICATE_OVERRIDE");
          if (!verified.readableSchoolIds().contains(schoolId)
              || !verifiedAction.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校客户重复录入例外查询权限");
          var events = events(window, scope.tenantId(), page * size, size + 1);
          var hasMore = events.size() > size;
          var items = hasMore ? events.subList(0, size) : events;
          return new DuplicateExceptionPage(
              items, operators(window, scope.tenantId()), page, size, hasMore);
        });
  }

  @Override
  public DuplicateExceptionExport exportCsv(
      UUID schoolId, String from, String to, UUID operatorId, String source) {
    var window = window(schoolId, from, to, operatorId, source);
    var scope = actors.requireResourceScope("CUSTOMER");
    var action = actors.requireAction("CUSTOMER_DUPLICATE_OVERRIDE");
    if (!scope.readableSchoolIds().contains(schoolId) || !action.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校客户重复录入例外查询权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var verifiedAction = actors.requireActionInTransaction("CUSTOMER_DUPLICATE_OVERRIDE");
          if (!verified.readableSchoolIds().contains(schoolId)
              || !verifiedAction.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校客户重复录入例外查询权限");
          var events = events(window, scope.tenantId(), 0, CsvExport.MAX_ROWS + 1);
          CsvExport.requireComplete(events.size());
          var csv = new StringBuilder("\uFEFF");
          csv.append("时间,客户编号,客户姓名,操作人,原因,来源\n");
          for (var event : events) csv.append(csvRow(event));
          return new DuplicateExceptionExport(
              "重复客户例外-"
                  + window.begin().toLocalDate()
                  + "-"
                  + window.end().minusDays(1).toLocalDate()
                  + ".csv",
              csv.toString());
        });
  }

  private Window window(UUID schoolId, String from, String to, UUID operatorId, String source) {
    if (schoolId == null) throw new IllegalArgumentException("学校无效");
    var normalizedSource = source == null || source.isBlank() ? null : source.strip().toUpperCase();
    if (normalizedSource != null
        && !"MANUAL".equals(normalizedSource)
        && !"IMPORT".equals(normalizedSource))
      throw new IllegalArgumentException("来源只能是 MANUAL 或 IMPORT");
    var today = LocalDate.now(LOCAL_ZONE);
    var end = date(to, today, "结束日期");
    var begin = date(from, end.minusDays(29), "开始日期");
    if (begin.isAfter(end)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
    if (ChronoUnit.DAYS.between(begin, end) + 1 > MAX_SPAN_DAYS)
      throw new IllegalArgumentException("查询区间不能超过 366 天");
    return new Window(
        schoolId,
        operatorId,
        normalizedSource,
        begin.atStartOfDay(LOCAL_ZONE).toOffsetDateTime(),
        end.plusDays(1).atStartOfDay(LOCAL_ZONE).toOffsetDateTime());
  }

  private static LocalDate date(String value, LocalDate fallback, String label) {
    if (value == null || value.isBlank()) return fallback;
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException(label + "格式应为 YYYY-MM-DD");
    }
  }

  private List<DuplicateExceptionEvent> events(
      Window window, UUID tenantId, int offset, int limit) {
    var query = new StringBuilder(EVENT_SELECT);
    var bindings = new ArrayList<Object>();
    where(window, tenantId, query, bindings);
    query.append(" order by e.happened_at desc,e.id desc limit ? offset ?");
    bindings.add(Math.min(limit, CsvExport.MAX_ROWS + 1));
    bindings.add(offset);
    return sql.fetch(query.toString(), bindings.toArray())
        .map(
            row ->
                new DuplicateExceptionEvent(
                    row.get("id", UUID.class),
                    row.get("happened_at", OffsetDateTime.class).toInstant(),
                    row.get("customer_id", UUID.class),
                    row.get("customer_name", String.class),
                    row.get("actor_id", UUID.class),
                    operatorName(row.get("actor_id", UUID.class)),
                    row.get("detail", String.class),
                    Boolean.TRUE.equals(row.get("imported", Boolean.class)) ? "IMPORT" : "MANUAL"));
  }

  private List<DuplicateExceptionOperator> operators(Window window, UUID tenantId) {
    var query = new StringBuilder("select distinct e.actor_id from audit.customer_event e");
    var bindings = new ArrayList<Object>();
    where(window, tenantId, query, bindings);
    query.append(" order by e.actor_id limit ?");
    bindings.add(OPERATOR_LIMIT);
    return sql
        .fetch(query.toString(), bindings.toArray())
        .map(row -> row.get("actor_id", UUID.class))
        .stream()
        .map(id -> new DuplicateExceptionOperator(id, operatorName(id)))
        .toList();
  }

  private static void where(
      Window window, UUID tenantId, StringBuilder query, List<Object> bindings) {
    query.append(" where e.tenant_id=? and e.school_id=? and e.action='DUPLICATE_OVERRIDE'");
    query.append(
        " and e.happened_at>=cast(? as timestamptz) and e.happened_at<cast(? as timestamptz)");
    bindings.add(tenantId);
    bindings.add(window.schoolId());
    bindings.add(window.begin());
    bindings.add(window.end());
    if (window.operatorId() != null) {
      query.append(" and e.actor_id=?");
      bindings.add(window.operatorId());
    }
    if ("IMPORT".equals(window.source())) query.append(IMPORT_FILTER);
    else if ("MANUAL".equals(window.source())) query.append(MANUAL_FILTER);
  }

  private static final String IMPORT_EXISTS =
      "(exists(select 1 from admissions.duplicate_review v where v.customer_id=e.customer_id and v.batch_id is not null) or exists(select 1 from admissions.customer_import_row r where r.tenant_id=e.tenant_id"
          + " and r.customer_id=e.customer_id and r.message like '重复手机号已按例外创建%'))";

  private static final String IMPORT_FILTER = " and " + IMPORT_EXISTS;

  private static final String MANUAL_FILTER = " and not " + IMPORT_EXISTS;

  /** 手工与导入事件共用同一张审计表，导入行消息是区分两者的既有落点。 */
  private static final String EVENT_SELECT =
      "select e.id,e.happened_at,e.customer_id,c.name as customer_name,e.actor_id,e.detail,"
          + IMPORT_EXISTS
          + " as imported from audit.customer_event e left join admissions.customer c"
          + " on c.tenant_id=e.tenant_id and c.id=e.customer_id";

  private String operatorName(UUID accountId) {
    if (accountId == null) return null;
    var name = organization.employeeDisplayName(accountId);
    return name == null || name.isBlank() ? null : name;
  }

  private static String csvRow(DuplicateExceptionEvent event) {
    return CsvExport.cell(TIME_FORMAT.format(event.happenedAt()))
        + ","
        + CsvExport.cell(event.customerId() == null ? "" : event.customerId().toString())
        + ","
        + CsvExport.cell(event.customerName())
        + ","
        + CsvExport.cell(
            event.operatorName() == null
                ? event.operatorId() == null ? "" : event.operatorId().toString()
                : event.operatorName())
        + ","
        + CsvExport.cell(event.reason())
        + ","
        + CsvExport.cell("IMPORT".equals(event.source()) ? "批量导入" : "手工建档")
        + "\n";
  }

  /** 查询窗口已解析成绝对时间，供分页与导出共用。 */
  private record Window(
      UUID schoolId, UUID operatorId, String source, OffsetDateTime begin, OffsetDateTime end) {}
}
