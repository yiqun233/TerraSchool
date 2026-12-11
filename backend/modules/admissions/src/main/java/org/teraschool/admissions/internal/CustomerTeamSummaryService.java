package org.teraschool.admissions.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import org.teraschool.admissions.api.CustomerTeamSummary;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 主管团队工作跟踪看板：按客户负责人聚合区间内的登记、有效咨询、转学员与跟进。
 *
 * <p>数据范围与 {@link CustomerStatisticsService} 完全一致：非公海客户要求负责人属于可见账号集合并满足部门/团队数据范围，
 * 公海客户要求满足公海来源范围，因此顾问只看自己、主管看团队、租户管理员只看本人与岗位范围，不会越过客户可见范围。 看板本身另需 TEAM_SUMMARY_READ 动作，顾问默认没有该动作。
 */
@Service
class CustomerTeamSummaryService
    implements CustomerTeamSummary.Queries, CustomerTeamSummary.Exports {
  /** 招生业务按学校本地日期统计，时区固定为 Asia/Shanghai。 */
  static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");

  private static final int MAX_SPAN_DAYS = 366;

  private static final String TOTAL_LABEL = "合计";

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(LOCAL_ZONE);

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final CustomerService customers;

  CustomerTeamSummaryService(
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
  public CustomerTeamSummary teamSummary(UUID schoolId, String from, String to) {
    return compute(schoolId, from, to, false);
  }

  @Override
  public CustomerTeamSummary.Export exportCsv(UUID schoolId, String from, String to) {
    var result = compute(schoolId, from, to, true);
    var csv = new StringBuilder("\uFEFF");
    csv.append("顾问,登记数,有效咨询数,转学员数,转化率,跟进次数,最后跟进时间\n");
    for (var row : result.rows()) csv.append(csvRow(row));
    csv.append(csvRow(result.total()));
    return new CustomerTeamSummary.Export(
        "团队工作跟踪-" + result.from() + "-" + result.to() + ".csv", csv.toString());
  }

  /** 数值列不加引号，名称列统一走 CSV 转义，避免姓名里的逗号与公式前缀破坏表格。 */
  private static String csvRow(CustomerTeamSummary.TeamSummaryRow row) {
    return CsvExport.cell(row.ownerName())
        + ","
        + row.registered()
        + ","
        + row.effectiveConsult()
        + ","
        + row.converted()
        + ","
        + row.conversionRate().toPlainString()
        + ","
        + row.followupCount()
        + ","
        + (row.lastFollowupAt() == null ? "" : CsvExport.cell(row.lastFollowupAt()))
        + "\n";
  }

  private CustomerTeamSummary compute(UUID schoolId, String from, String to, boolean auditExport) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return computeInTrace(schoolId, from, to, auditExport);
    }
  }

  private CustomerTeamSummary computeInTrace(
      UUID schoolId, String from, String to, boolean auditExport) {
    if (schoolId == null) throw new IllegalArgumentException("学校无效");
    var today = LocalDate.now(LOCAL_ZONE);
    var begin = date(from, today.withDayOfMonth(1), "统计开始日期");
    var end = date(to, today, "统计结束日期");
    if (begin.isAfter(end)) throw new IllegalArgumentException("统计开始日期不能晚于结束日期");
    if (ChronoUnit.DAYS.between(begin, end) + 1 > MAX_SPAN_DAYS)
      throw new IllegalArgumentException("统计区间不能超过 366 天");
    var feature = actors.requireAction("TEAM_SUMMARY_READ");
    var scope = actors.requireResourceScope("CUSTOMER");
    var service = actors.requireAction("CUSTOMER_READ");
    if (!feature.schools().contains(schoolId)) throw new AccessDeniedException("无该学校团队工作看板查看权限");
    if (!scope.readableSchoolIds().contains(schoolId) || !service.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校客户查看权限");
    var beginAt = begin.atStartOfDay(LOCAL_ZONE).toOffsetDateTime();
    var endAt = end.plusDays(1).atStartOfDay(LOCAL_ZONE).toOffsetDateTime();
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verifiedFeature = actors.requireActionInTransaction("TEAM_SUMMARY_READ");
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var verifiedService = actors.requireActionInTransaction("CUSTOMER_READ");
          if (!verifiedFeature.schools().contains(schoolId)
              || !verified.readableSchoolIds().contains(schoolId)
              || !verifiedService.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校团队工作看板查看权限");
          var rows = grouped(verified, schoolId, beginAt, endAt);
          if (auditExport) auditExport(verified, schoolId, begin, end);
          return new CustomerTeamSummary(begin.toString(), end.toString(), rows, total(rows));
        });
  }

  /** 导出与查询同事务写入审计，保证「有导出文件就一定有审计」；动作形状要求客户与申请均为空。 */
  private void auditExport(ResourceScope scope, UUID schoolId, LocalDate begin, LocalDate end) {
    sql.execute(
        "insert into audit.customer_event(tenant_id,actor_id,actor_type,school_id,customer_id,request_id,action,detail,trace_id) "
            + "values (?,?,'USER',?,null,null,'TEAM_SUMMARY_EXPORTED',?,?)",
        scope.tenantId(),
        scope.accountId(),
        schoolId,
        "区间=" + begin + "~" + end,
        RequestTrace.id());
  }

  private List<CustomerTeamSummary.TeamSummaryRow> grouped(
      ResourceScope scope, UUID schoolId, OffsetDateTime begin, OffsetDateTime end) {
    var query = new StringBuilder("select ");
    var bindings = new ArrayList<Object>();
    query
        .append("c.owner_id as owner_key,")
        .append("coalesce(owner_employee.name,'未分配') as owner_label,")
        .append(
            "count(*) filter (where c.created_at>=?::timestamptz and c.created_at<?::timestamptz)")
        .append(" as registered,")
        .append(
            "count(*) filter (where c.effective_consult_at>=?::timestamptz"
                + " and c.effective_consult_at<?::timestamptz) as effective_consult,")
        .append(
            "count(distinct link.customer_id) filter (where link.created_at>=?::timestamptz"
                + " and link.created_at<?::timestamptz) as converted,")
        .append("coalesce(sum(activity.followup_count),0) as followup_count,")
        .append("max(activity.last_followup_at) as last_followup_at ");
    bindings.add(begin);
    bindings.add(end);
    bindings.add(begin);
    bindings.add(end);
    bindings.add(begin);
    bindings.add(end);
    query
        .append("from admissions.customer c left join admissions.customer_student_link link")
        .append(" on link.tenant_id=c.tenant_id and link.customer_id=c.id")
        .append(
            " left join organization.employee owner_employee on owner_employee.tenant_id=c.tenant_id")
        .append(
            " and owner_employee.school_id=c.school_id and owner_employee.account_id=c.owner_id")
        .append(
            " left join lateral (select count(*) as followup_count,max(f.created_at) as last_followup_at"
                + " from admissions.customer_followup f where f.tenant_id=c.tenant_id"
                + " and f.customer_id=c.id and f.created_at>=?::timestamptz"
                + " and f.created_at<?::timestamptz) activity on true");
    bindings.add(begin);
    bindings.add(end);
    query.append(" where c.tenant_id=? and c.school_id=? and c.merged_into_id is null");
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
    var records = sql.fetch(query.toString(), bindings.toArray());
    var rows = new ArrayList<CustomerTeamSummary.TeamSummaryRow>(records.size());
    for (Record record : records) {
      long registered = value(record, "registered");
      long effectiveConsult = value(record, "effective_consult");
      long converted = value(record, "converted");
      long followupCount = value(record, "followup_count");
      if (registered == 0 && effectiveConsult == 0 && converted == 0 && followupCount == 0)
        continue;
      var lastFollowup = record.get("last_followup_at", OffsetDateTime.class);
      rows.add(
          new CustomerTeamSummary.TeamSummaryRow(
              record.get("owner_key", UUID.class),
              record.get("owner_label", String.class),
              registered,
              effectiveConsult,
              converted,
              conversionRate(converted, registered),
              followupCount,
              lastFollowup == null ? null : TIME.format(lastFollowup)));
    }
    return rows;
  }

  private static long value(Record row, String field) {
    var value = row.get(field, Long.class);
    return value == null ? 0 : value;
  }

  /** 合计行为各顾问求和；一个客户只属于一个负责人，可直接相加。最后跟进时间取各行的最大值。 */
  private static CustomerTeamSummary.TeamSummaryRow total(
      List<CustomerTeamSummary.TeamSummaryRow> rows) {
    long registered = 0;
    long effectiveConsult = 0;
    long converted = 0;
    long followupCount = 0;
    String lastFollowupAt = null;
    for (var row : rows) {
      registered += row.registered();
      effectiveConsult += row.effectiveConsult();
      converted += row.converted();
      followupCount += row.followupCount();
      if (row.lastFollowupAt() != null
          && (lastFollowupAt == null || row.lastFollowupAt().compareTo(lastFollowupAt) > 0))
        lastFollowupAt = row.lastFollowupAt();
    }
    return new CustomerTeamSummary.TeamSummaryRow(
        null,
        TOTAL_LABEL,
        registered,
        effectiveConsult,
        converted,
        conversionRate(converted, registered),
        followupCount,
        lastFollowupAt);
  }

  /** 转化率 = 转学员数 / 登记数，保留四位小数；没有登记时返回 0.0000。 */
  private static BigDecimal conversionRate(long converted, long registered) {
    if (registered == 0) return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
    return BigDecimal.valueOf(converted)
        .divide(BigDecimal.valueOf(registered), 4, RoundingMode.HALF_UP);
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
