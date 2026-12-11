package org.teraschool.admissions.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerStatistics;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 客户资源与转化统计。
 *
 * <p>数据范围与客户列表同一口径：非公海客户要求负责人属于可见账号集合并满足部门/团队数据范围， 公海客户要求满足公海来源范围，因此统计不会越过当前账号的可见范围。
 */
@Service
class CustomerStatisticsService implements CustomerStatistics.Queries, CustomerStatistics.Exports {
  /** 招生业务按学校本地日期统计，时区固定为 Asia/Shanghai。 */
  static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");

  /** 单次统计最多覆盖 366 个日历日（含首尾）。 */
  private static final int MAX_SPAN_DAYS = 366;

  private static final String TOTAL_LABEL = "合计";

  /** 分组维度的取值表达式、标签表达式与所需左连接。 */
  private record Dimension(String keyExpression, String labelExpression, String join) {}

  private static final Dimension CHANNEL =
      new Dimension(
          "c.channel_id",
          "coalesce(channel_entity.name,'未登记渠道')",
          "left join admissions.channel channel_entity on channel_entity.tenant_id=c.tenant_id"
              + " and channel_entity.id=c.channel_id and channel_entity.school_id=c.school_id");

  private static final Dimension OWNER =
      new Dimension(
          "c.owner_id",
          "coalesce(owner_employee.name,'未分配')",
          "left join organization.employee owner_employee on owner_employee.tenant_id=c.tenant_id"
              + " and owner_employee.school_id=c.school_id"
              + " and owner_employee.account_id=c.owner_id");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final CustomerService customers;

  CustomerStatisticsService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      CustomerService customers) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.customers = customers;
  }

  @Override
  public CustomerStatistics statistics(UUID schoolId, String from, String to, String groupBy) {
    return compute(schoolId, from, to, groupBy, false);
  }

  @Override
  public CustomerStatistics.Export exportCsv(
      UUID schoolId, String from, String to, String groupBy) {
    var result = compute(schoolId, from, to, groupBy, true);
    var csv = new StringBuilder("\uFEFF");
    csv.append("分组,登记数,有效咨询数,转学员数,转化率\n");
    for (var group : result.groups()) csv.append(row(group));
    csv.append(row(result.total()));
    return new CustomerStatistics.Export(
        "客户转化统计-" + result.from() + "-" + result.to() + ".csv", csv.toString());
  }

  /** 数值列不加引号，标签列统一走 CSV 转义，避免名称里的逗号与公式前缀破坏表格。 */
  private static String row(CustomerStatistics.Group group) {
    return CsvExport.cell(group.label())
        + ","
        + group.registered()
        + ","
        + group.effectiveConsult()
        + ","
        + group.converted()
        + ","
        + group.conversionRate().toPlainString()
        + "\n";
  }

  private CustomerStatistics compute(
      UUID schoolId, String from, String to, String groupBy, boolean auditExport) {
    if (schoolId == null) throw new IllegalArgumentException("学校无效");
    var dimensionName = dimensionName(groupBy);
    var dimension = dimension(dimensionName);
    var today = LocalDate.now(LOCAL_ZONE);
    var begin = date(from, today.withDayOfMonth(1), "统计开始日期");
    var end = date(to, today, "统计结束日期");
    if (begin.isAfter(end)) throw new IllegalArgumentException("统计开始日期不能晚于结束日期");
    if (ChronoUnit.DAYS.between(begin, end) + 1 > MAX_SPAN_DAYS)
      throw new IllegalArgumentException("统计区间不能超过 366 天");
    var scope = actors.requireResourceScope("CUSTOMER");
    var action = actors.requireAction("CUSTOMER_READ");
    if (!scope.readableSchoolIds().contains(schoolId) || !action.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校客户查看权限");
    var beginAt = begin.atStartOfDay(LOCAL_ZONE).toOffsetDateTime();
    var endAt = end.plusDays(1).atStartOfDay(LOCAL_ZONE).toOffsetDateTime();
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var verifiedAction = actors.requireActionInTransaction("CUSTOMER_READ");
          if (!verified.readableSchoolIds().contains(schoolId)
              || !verifiedAction.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校客户查看权限");
          var groups = grouped(verified, dimension, schoolId, beginAt, endAt);
          if (auditExport) auditExport(verified, schoolId, dimensionName, begin, end);
          return new CustomerStatistics(
              dimensionName, begin.toString(), end.toString(), groups, total(groups));
        });
  }

  /** 导出与查询同事务写入审计，保证「有导出文件就一定有审计」；动作形状要求客户与申请均为空。 */
  private void auditExport(
      ResourceScope scope, UUID schoolId, String dimensionName, LocalDate begin, LocalDate end) {
    sql.execute(
        "insert into audit.customer_event(tenant_id,actor_id,actor_type,school_id,customer_id,request_id,action,detail,trace_id) "
            + "values (?,?,'USER',?,null,null,'STATISTICS_EXPORTED',?,?)",
        scope.tenantId(),
        scope.accountId(),
        schoolId,
        "分组=" + dimensionName + " 区间=" + begin + "~" + end,
        RequestTrace.id());
  }

  private List<CustomerStatistics.Group> grouped(
      ResourceScope scope,
      Dimension dimension,
      UUID schoolId,
      OffsetDateTime begin,
      OffsetDateTime end) {
    var query = new StringBuilder("select ");
    var bindings = new ArrayList<Object>();
    query
        .append(dimension.keyExpression())
        .append(" as group_key,")
        .append(dimension.labelExpression())
        .append(" as group_label,")
        .append(
            "count(*) filter (where c.created_at>=?::timestamptz and c.created_at<?::timestamptz)")
        .append(" as registered,")
        .append(
            "count(*) filter (where c.effective_consult_at>=?::timestamptz"
                + " and c.effective_consult_at<?::timestamptz) as effective_consult,")
        .append(
            "count(distinct link.customer_id) filter (where link.created_at>=?::timestamptz"
                + " and link.created_at<?::timestamptz) as converted ");
    bindings.add(begin);
    bindings.add(end);
    bindings.add(begin);
    bindings.add(end);
    bindings.add(begin);
    bindings.add(end);
    query
        .append("from admissions.customer c left join admissions.customer_student_link link")
        .append(" on link.tenant_id=c.tenant_id and link.customer_id=c.id ")
        .append(dimension.join())
        .append(" where c.tenant_id=? and c.school_id=? and c.merged_into_id is null");
    bindings.add(scope.tenantId());
    bindings.add(schoolId);
    var owners = customers.ownerAccounts(scope, schoolId, false);
    query.append(" and (");
    if (!owners.isEmpty()) {
      query
          .append("(not c.in_pool and c.owner_id in (")
          .append(String.join(",", Collections.nCopies(owners.size(), "?")))
          .append(')');
      bindings.addAll(owners);
      customers.appendCustomerDataScope(query, bindings, scope, false, "c");
      query.append(") or ");
    }
    query.append("(c.in_pool");
    customers.appendPoolCustomerScope(query, bindings, "c", scope, "CUSTOMER_POOL_READ");
    query.append(")) group by 1,2 order by 3 desc,2,1");
    var rows = sql.fetch(query.toString(), bindings.toArray());
    var groups = new ArrayList<CustomerStatistics.Group>(rows.size());
    for (Record row : rows) {
      long registered = value(row, "registered");
      long effectiveConsult = value(row, "effective_consult");
      long converted = value(row, "converted");
      groups.add(
          new CustomerStatistics.Group(
              row.get("group_key", UUID.class),
              row.get("group_label", String.class),
              registered,
              effectiveConsult,
              converted,
              conversionRate(converted, registered)));
    }
    return groups;
  }

  private static long value(Record row, String field) {
    var value = row.get(field, Long.class);
    return value == null ? 0 : value;
  }

  /** 合计行为各组求和；每组客户彼此不重复，可直接相加。 */
  private static CustomerStatistics.Group total(List<CustomerStatistics.Group> groups) {
    long registered = 0;
    long effectiveConsult = 0;
    long converted = 0;
    for (var group : groups) {
      registered += group.registered();
      effectiveConsult += group.effectiveConsult();
      converted += group.converted();
    }
    return new CustomerStatistics.Group(
        null,
        TOTAL_LABEL,
        registered,
        effectiveConsult,
        converted,
        conversionRate(converted, registered));
  }

  /** 转化率 = 转学员数 / 登记数，保留四位小数；没有登记时返回 0.0000。 */
  private static BigDecimal conversionRate(long converted, long registered) {
    if (registered == 0) return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
    return BigDecimal.valueOf(converted)
        .divide(BigDecimal.valueOf(registered), 4, RoundingMode.HALF_UP);
  }

  private static String dimensionName(String groupBy) {
    if (groupBy == null || groupBy.isBlank()) return "CHANNEL";
    return switch (groupBy) {
      case "CHANNEL" -> "CHANNEL";
      case "OWNER" -> "OWNER";
      default -> throw new IllegalArgumentException("分组维度只能是 CHANNEL 或 OWNER");
    };
  }

  private static Dimension dimension(String dimensionName) {
    return "OWNER".equals(dimensionName) ? OWNER : CHANNEL;
  }

  private static LocalDate date(String value, LocalDate fallback, String field) {
    if (value == null || value.isBlank()) return fallback;
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException(field + "格式应为 YYYY-MM-DD");
    }
  }
}
