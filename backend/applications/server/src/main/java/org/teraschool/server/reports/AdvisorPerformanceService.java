package org.teraschool.server.reports;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 顾问业绩对账（K19-01）：把报名、确认收款、已确认退款按顾问或校区归集，再按学校提成规则算提成。
 *
 * <p>收款归属沿用资金报表口径：优先取 {@code funds.receipt.intended_enrollment_id}，否则取仍在生效的 {@code
 * funds.allocation}；退款只统计状态为 PAID 的现金退款，因此「净实收 = 确认收款 − 已确认退款」。 顾问优先取 {@code
 * enrollment.enrollment.consultant_id}，为空时回落到学员所属客户的负责人 （{@code
 * admissions.customer.owner_id}，无负责人时用创建人），与 K19 既有业绩页口径一致。
 *
 * <p>拥有报道表权限的人看整校；只有招生读取权限的顾问自动降级为只看本人，避免越权看到同事业绩。
 */
@Service
class AdvisorPerformanceService {
  private static final String READ = "REPORT_READ";
  private static final String EXPORT = "REPORT_EXPORT";
  private static final String SELF = "ENROLLMENT_READ";
  private static final String RULE = "COMMISSION_RULE_MAINTAIN";
  private static final String GAIN = "ADVISOR_PERFORMANCE_QUERIED";
  private static final String LOSS = "ADVISOR_PERFORMANCE_EXPORTED";
  private static final int MAX_DAYS = 367;
  private static final BigDecimal ZERO = new BigDecimal("0.00");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final JdbcTemplate app;

  AdvisorPerformanceService(
      CurrentActor actors,
      TenantTransactions tx,
      @Qualifier("appDataSource") DataSource appSource) {
    this.actors = actors;
    this.tx = tx;
    this.app = new JdbcTemplate(appSource);
  }

  // region 业绩查询
  AdvisorPerformance.AdvisorReport report(UUID schoolId, String from, String to, String groupBy) {
    return query(schoolId, from, to, groupBy, false);
  }

  AdvisorPerformance.AdvisorReport export(UUID schoolId, String from, String to, String groupBy) {
    return query(schoolId, from, to, groupBy, true);
  }

  /**
   * 对账页的学校下拉。
   *
   * <p>拥有报道表权限的人取报表资源范围；只有招生读取权限的顾问退化到招生范围， 这样「自动只看本人」的顾问也能选到学校，而不是被下拉框挡在门外。
   */
  List<AdvisorPerformance.SchoolBrief> schools() {
    var action = READ;
    try {
      actors.requireAction(READ);
    } catch (AccessDeniedException denied) {
      action = SELF;
    }
    var finalAction = action;
    var actor = actors.requireAction(finalAction);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            var inside = actors.requireActionInTransaction(finalAction);
            var out = new ArrayList<AdvisorPerformance.SchoolBrief>();
            for (var row :
                app.queryForList(
                    "select id,name from organization.unit where kind='SCHOOL' order by name")) {
              var id = (UUID) row.get("id");
              if (!inside.schools().contains(id)) continue;
              out.add(new AdvisorPerformance.SchoolBrief(id, String.valueOf(row.get("name"))));
            }
            return List.copyOf(out);
          });
    }
  }

  private AdvisorPerformance.AdvisorReport query(
      UUID schoolId, String from, String to, String groupBy, boolean exporting) {
    var group = normalizeGroup(groupBy);
    var range = range(from, to);
    var action = exporting ? EXPORT : READ;
    Actor actor;
    if (exporting) {
      actor = actors.requireAction(EXPORT);
    } else {
      try {
        actor = actors.requireAction(READ);
      } catch (AccessDeniedException denied) {
        // 顾问没有报道表权限时只看本人，仍然需要招生读取权限。
        action = SELF;
        actor = actors.requireAction(SELF);
      }
    }
    var finalAction = action;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            var inside = actors.requireActionInTransaction(finalAction);
            requireSchool(inside, schoolId);
            var result = load(inside, schoolId, range, group, SELF.equals(finalAction));
            auditQuery(inside, schoolId, exporting ? LOSS : GAIN, result.rows().size(), range);
            return result;
          });
    }
  }

  private AdvisorPerformance.AdvisorReport load(
      Actor actor, UUID schoolId, Range range, String group, boolean selfOnly) {
    var selfEmployee = selfOnly ? selfEmployee(actor) : null;
    var rule = rule(actor.tenantId(), schoolId, range.to());
    var rate = rule == null ? null : (BigDecimal) rule.get("rate");
    var basis = rule == null ? "COLLECTED" : String.valueOf(rule.get("basis"));
    var rows = new ArrayList<AdvisorPerformance.AdvisorRow>();
    var totalEnroll = ZERO;
    var totalCollected = ZERO;
    var totalRefunded = ZERO;
    var totalNet = ZERO;
    var totalCommission = ZERO;
    for (var raw : rows(actor.tenantId(), schoolId, range, group, selfEmployee)) {
      var enroll = money(raw.get("enroll_amount"));
      var collected = money(raw.get("collected"));
      var refunded = money(raw.get("refunded"));
      var net = collected.subtract(refunded);
      var commission = commission(rate, basis, enroll, net);
      totalEnroll = totalEnroll.add(enroll);
      totalCollected = totalCollected.add(collected);
      totalRefunded = totalRefunded.add(refunded);
      totalNet = totalNet.add(net);
      totalCommission = totalCommission.add(commission);
      rows.add(
          new AdvisorPerformance.AdvisorRow(
              text(raw.get("consultant_id")),
              text(raw.get("consultant_name")),
              text(raw.get("campus_id")),
              text(raw.get("campus_name")),
              ((Number) raw.get("enrollments")).intValue(),
              money(enroll),
              money(collected),
              money(refunded),
              money(net),
              rate == null ? "" : rate.setScale(4, RoundingMode.HALF_UP).toPlainString(),
              money(commission),
              rate == null));
    }
    return new AdvisorPerformance.AdvisorReport(
        schoolId,
        schoolName(schoolId),
        range.from().toString(),
        range.to().toString(),
        group,
        basis,
        rows,
        money(totalEnroll),
        money(totalCollected),
        money(totalRefunded),
        money(totalNet),
        money(totalCommission),
        rate == null);
  }

  /** 提成按规则基数计算，基数不允许为负（退款多于收款时提成归零，不产生负提成）。 */
  private static BigDecimal commission(
      BigDecimal rate, String basis, BigDecimal enroll, BigDecimal net) {
    if (rate == null) return ZERO;
    var base = "ENROLLED".equals(basis) ? enroll : net.max(BigDecimal.ZERO);
    return base.multiply(rate).setScale(2, RoundingMode.HALF_UP);
  }

  private List<Map<String, Object>> rows(
      UUID tenantId, UUID schoolId, Range range, String group, UUID selfEmployee) {
    var sql = new StringBuilder("select ");
    if ("CONSULTANT".equals(group))
      sql.append(
          "y.consultant_id as consultant_id, max(emp.name) as consultant_name,"
              + " cast(null as uuid) as campus_id, cast(null as text) as campus_name");
    else
      sql.append(
          "cast(null as uuid) as consultant_id, cast(null as text) as consultant_name,"
              + " y.campus_id as campus_id, max(cu.name) as campus_name");
    sql.append(
            ", count(*) as enrollments, sum(y.amount) as enroll_amount,"
                + " sum(y.collected) as collected, sum(y.refunded) as refunded")
        .append(" from (")
        .append(innerSql())
        .append(") y")
        .append(
            " left join organization.employee emp on emp.tenant_id=? and emp.id=y.consultant_id")
        .append(" left join organization.unit cu on cu.tenant_id=? and cu.id=y.campus_id");
    if (selfEmployee != null) sql.append(" where y.consultant_id=?");
    sql.append(
        "CONSULTANT".equals(group)
            ? " group by y.consultant_id order by consultant_name nulls last, y.consultant_id"
            : " group by y.campus_id order by campus_name nulls last, y.campus_id");
    var args = new ArrayList<Object>();
    args.add(range.from().toString());
    args.add(range.to().toString());
    args.add(range.from().toString());
    args.add(range.to().toString());
    args.add(tenantId);
    args.add(schoolId);
    args.add(range.from().toString());
    args.add(range.to().toString());
    args.add(tenantId);
    args.add(tenantId);
    if (selfEmployee != null) args.add(selfEmployee);
    return app.queryForList(sql.toString(), args.toArray());
  }

  /** 每条报名一行事实：报名金额、区间内确认收款、区间内已确认退款。 */
  private static String innerSql() {
    return "select e.id,"
        + " coalesce(e.consultant_id, (select emp2.id"
        + "   from admissions.customer_student_link l"
        + "   join admissions.customer c on c.tenant_id=l.tenant_id and c.id=l.customer_id"
        + "   join organization.employee emp2 on emp2.tenant_id=c.tenant_id"
        + "     and emp2.account_id=coalesce(c.owner_id,c.creator_id)"
        + "   where l.tenant_id=e.tenant_id and l.student_id=e.student_id limit 1)) as consultant_id,"
        + " e.campus_id, e.price+e.service_fee as amount,"
        + " coalesce((select sum(r.amount) from funds.receipt r"
        + "   where r.tenant_id=e.tenant_id and r.school_id=e.school_id"
        + "     and r.status='CONFIRMED' and r.occurred_on between ?::date and ?::date"
        + "     and coalesce(r.intended_enrollment_id,"
        + "       (select a.enrollment_id from funds.allocation a"
        + "         where a.receipt_id=r.id and a.tenant_id=r.tenant_id and a.status='ACTIVE'"
        + "         limit 1))=e.id),0) as collected,"
        + " coalesce((select sum(cf.amount) from funds.cash_refund cf"
        + "   where cf.tenant_id=e.tenant_id and cf.enrollment_id=e.id"
        + "     and cf.status='PAID' and cf.paid_at::date between ?::date and ?::date),0) as refunded"
        + " from enrollment.enrollment e"
        + " where e.tenant_id=? and e.school_id=? and e.created_at::date between ?::date and ?::date";
  }

  private UUID selfEmployee(Actor actor) {
    var rows =
        app.queryForList(
            "select e.id from organization.employee e"
                + " where e.tenant_id=? and e.account_id=? and e.active limit 1",
            actor.tenantId(),
            actor.accountId());
    if (rows.isEmpty()) throw new AccessDeniedException("账号未绑定员工，无法查看本人业绩");
    return (UUID) rows.get(0).get("id");
  }

  private Map<String, Object> rule(UUID tenantId, UUID schoolId, LocalDate asOf) {
    var rows =
        app.queryForList(
            "select rate,basis from enrollment.commission_rule"
                + " where tenant_id=? and school_id=? and effective_from<=?"
                + " order by effective_from desc limit 1",
            tenantId,
            schoolId,
            asOf);
    return rows.isEmpty() ? null : rows.get(0);
  }

  // endregion

  // region 提成规则维护
  List<AdvisorPerformance.CommissionRuleView> commissionRules(UUID schoolId) {
    var actor = actors.requireAction(RULE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var inside = actors.requireActionInTransaction(RULE);
          requireSchool(inside, schoolId);
          return views(inside.tenantId(), schoolId);
        });
  }

  AdvisorPerformance.CommissionRuleView create(SaveRequest request) {
    var input = validate(request, true);
    var actor = actors.requireAction(RULE);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            var inside = actors.requireActionInTransaction(RULE);
            requireSchool(inside, input.schoolId());
            var fingerprint =
                fingerprint(
                    "commission-rule",
                    input.schoolId(),
                    input.rate(),
                    input.basis(),
                    input.effectiveFrom());
            var existing =
                app.queryForList(
                    "select id,fingerprint from enrollment.commission_rule"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    inside.tenantId(),
                    inside.accountId(),
                    input.requestId());
            if (!existing.isEmpty()) {
              if (!fingerprint.equals(String.valueOf(existing.get(0).get("fingerprint"))))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return view(inside.tenantId(), (UUID) existing.get(0).get("id"));
            }
            try {
              app.update(
                  "insert into enrollment.commission_rule"
                      + " (tenant_id,school_id,rate,basis,effective_from,created_by,request_id,fingerprint)"
                      + " values (?,?,?,?,?,?,?,?)",
                  inside.tenantId(),
                  input.schoolId(),
                  input.rate(),
                  input.basis(),
                  input.effectiveFrom(),
                  inside.accountId(),
                  input.requestId(),
                  fingerprint);
            } catch (DataIntegrityViolationException duplicate) {
              throw new TeachingConflict("COMMISSION_RULE_EXISTS");
            }
            var id =
                app.queryForObject(
                    "select id from enrollment.commission_rule where tenant_id=? and created_by=? and request_id=?",
                    UUID.class,
                    inside.tenantId(),
                    inside.accountId(),
                    input.requestId());
            auditRule(inside, input.schoolId(), "COMMISSION_RULE_CREATED", id, input);
            return view(inside.tenantId(), id);
          });
    }
  }

  AdvisorPerformance.CommissionRuleView update(UUID id, SaveRequest request) {
    var input = validate(request, false);
    if (id == null) throw new IllegalArgumentException("提成规则 id 必填");
    var actor = actors.requireAction(RULE);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            var inside = actors.requireActionInTransaction(RULE);
            var current = currentRule(inside.tenantId(), id);
            if (current == null) throw new TeachingConflict("COMMISSION_RULE_NOT_FOUND");
            var schoolId =
                input.schoolId() != null ? input.schoolId() : (UUID) current.get("school_id");
            requireSchool(inside, schoolId);
            var expected =
                input.expectedVersion() != null
                    ? input.expectedVersion()
                    : ((Number) current.get("version")).longValue();
            var changed =
                app.update(
                    "update enrollment.commission_rule set school_id=?,rate=?,basis=?,effective_from=?,"
                        + " updated_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where tenant_id=? and id=? and version=?",
                    schoolId,
                    input.rate(),
                    input.basis(),
                    input.effectiveFrom(),
                    inside.tenantId(),
                    id,
                    expected);
            if (changed == 0) throw new TeachingConflict("VERSION_CONFLICT");
            auditRule(inside, schoolId, "COMMISSION_RULE_UPDATED", id, input);
            return view(inside.tenantId(), id);
          });
    }
  }

  private Map<String, Object> currentRule(UUID tenantId, UUID id) {
    var rows =
        app.queryForList(
            "select id,school_id,version from enrollment.commission_rule where tenant_id=? and id=?",
            tenantId,
            id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private List<AdvisorPerformance.CommissionRuleView> views(UUID tenantId, UUID schoolId) {
    var list = new ArrayList<AdvisorPerformance.CommissionRuleView>();
    for (var row :
        app.queryForList(
            "select r.id,r.school_id,u.name as school_name,r.rate,r.basis,r.effective_from,"
                + " r.created_by,a.login as created_by_login,r.created_at,r.version"
                + " from enrollment.commission_rule r"
                + " join organization.unit u on u.tenant_id=r.tenant_id and u.id=r.school_id"
                + " left join identity.account a on a.tenant_id=r.tenant_id and a.id=r.created_by"
                + " where r.tenant_id=? and r.school_id=? order by r.created_at desc",
            tenantId,
            schoolId)) list.add(view(row));
    return list;
  }

  private AdvisorPerformance.CommissionRuleView view(UUID tenantId, UUID id) {
    var rows =
        app.queryForList(
            "select r.id,r.school_id,u.name as school_name,r.rate,r.basis,r.effective_from,"
                + " r.created_by,a.login as created_by_login,r.created_at,r.version"
                + " from enrollment.commission_rule r"
                + " join organization.unit u on u.tenant_id=r.tenant_id and u.id=r.school_id"
                + " left join identity.account a on a.tenant_id=r.tenant_id and a.id=r.created_by"
                + " where r.tenant_id=? and r.id=?",
            tenantId,
            id);
    if (rows.isEmpty()) throw new TeachingConflict("COMMISSION_RULE_NOT_FOUND");
    return view(rows.get(0));
  }

  private static AdvisorPerformance.CommissionRuleView view(Map<String, Object> row) {
    return new AdvisorPerformance.CommissionRuleView(
        (UUID) row.get("id"),
        (UUID) row.get("school_id"),
        text(row.get("school_name")),
        ((BigDecimal) row.get("rate")).setScale(4, RoundingMode.HALF_UP).toPlainString(),
        String.valueOf(row.get("basis")),
        String.valueOf(row.get("effective_from")),
        (UUID) row.get("created_by"),
        text(row.get("created_by_login")),
        String.valueOf(row.get("created_at")),
        ((Number) row.get("version")).longValue());
  }

  private void auditRule(Actor actor, UUID schoolId, String action, UUID id, ValidRule input) {
    app.update(
        "insert into audit.enrollment_event"
            + " (tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        id,
        schoolId,
        truncate(
            "rate="
                + input.rate().toPlainString()
                + ";basis="
                + input.basis()
                + ";effectiveFrom="
                + input.effectiveFrom()),
        traceId());
  }

  // endregion

  // region 基础设施
  private record Range(LocalDate from, LocalDate to) {}

  private record ValidRule(
      UUID schoolId,
      BigDecimal rate,
      String basis,
      LocalDate effectiveFrom,
      UUID requestId,
      Long expectedVersion) {}

  /** HTTP 层传入的原始值；schoolId 可空（修改时沿用当前规则的学校）。 */
  record SaveRequest(
      UUID schoolId,
      String rate,
      String basis,
      String effectiveFrom,
      UUID requestId,
      Long expectedVersion) {}

  private ValidRule validate(SaveRequest request, boolean creating) {
    if (request == null) throw new IllegalArgumentException("请求内容必填");
    if (creating && request.schoolId() == null) throw new IllegalArgumentException("学校必填");
    if (creating && request.requestId() == null) throw new IllegalArgumentException("requestId 必填");
    var rate =
        request.rate() == null || request.rate().isBlank() ? null : parseRate(request.rate());
    if (rate == null) throw new IllegalArgumentException("提成比例必填");
    var basis = normalizeBasis(request.basis());
    var effectiveFrom = date(request.effectiveFrom());
    return new ValidRule(
        request.schoolId(),
        rate,
        basis,
        effectiveFrom,
        request.requestId(),
        request.expectedVersion());
  }

  private static BigDecimal parseRate(String text) {
    try {
      var value = new BigDecimal(text.trim()).setScale(4, RoundingMode.HALF_UP);
      if (value.signum() < 0 || value.compareTo(BigDecimal.ONE) > 0)
        throw new IllegalArgumentException("提成比例必须在 0 到 1 之间");
      return value;
    } catch (NumberFormatException error) {
      throw new IllegalArgumentException("提成比例必须是 0 到 1 的小数");
    }
  }

  private static String normalizeBasis(String basis) {
    if (basis == null || basis.isBlank()) throw new IllegalArgumentException("提成基数必填");
    var value = basis.trim().toUpperCase(Locale.ROOT);
    if (!value.equals("ENROLLED") && !value.equals("COLLECTED"))
      throw new IllegalArgumentException("提成基数只能是 ENROLLED 或 COLLECTED");
    return value;
  }

  private static String normalizeGroup(String groupBy) {
    if (groupBy == null || groupBy.isBlank()) return "CONSULTANT";
    var value = groupBy.trim().toUpperCase(Locale.ROOT);
    if (!value.equals("CONSULTANT") && !value.equals("CAMPUS"))
      throw new IllegalArgumentException("分组维度只能是 CONSULTANT 或 CAMPUS");
    return value;
  }

  private static Range range(String from, String to) {
    if (from == null || from.isBlank() || to == null || to.isBlank())
      throw new IllegalArgumentException("开始日期与结束日期必填");
    LocalDate start;
    LocalDate end;
    try {
      start = LocalDate.parse(from.trim());
      end = LocalDate.parse(to.trim());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException("日期格式必须为 YYYY-MM-DD");
    }
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_DAYS)
      throw new IllegalArgumentException("日期范围不能超过" + MAX_DAYS + "天");
    return new Range(start, end);
  }

  private static LocalDate date(String text) {
    if (text == null || text.isBlank()) throw new IllegalArgumentException("生效日期必填");
    try {
      return LocalDate.parse(text.trim());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException("生效日期格式必须为 YYYY-MM-DD");
    }
  }

  private static void requireSchool(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的顾问业绩权限");
  }

  private String schoolName(UUID schoolId) {
    var names =
        app.queryForList(
            "select name from organization.unit where id=? and kind='SCHOOL'",
            String.class,
            schoolId);
    return names.isEmpty() || names.get(0) == null ? "" : names.get(0);
  }

  private static BigDecimal money(Object value) {
    if (value == null) return ZERO;
    if (value instanceof BigDecimal decimal) return decimal.setScale(2, RoundingMode.HALF_UP);
    return new BigDecimal(value.toString()).setScale(2, RoundingMode.HALF_UP);
  }

  private static String money(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static String text(Object value) {
    if (value == null) return null;
    return value.toString();
  }

  private static String truncate(String value) {
    return value.length() <= 400 ? value : value.substring(0, 400);
  }

  private void auditQuery(Actor actor, UUID schoolId, String action, long rows, Range range) {
    app.update(
        "insert into audit.query_event"
            + " (tenant_id,actor_id,school_id,action,domain,row_count,range_from,range_to,trace_id)"
            + " values (?,?,?,?,?,?,?::date::timestamptz,?::date::timestamptz,?)",
        actor.tenantId(),
        actor.accountId(),
        schoolId,
        action,
        "ADVISOR_PERFORMANCE",
        rows,
        range.from().toString(),
        range.to().toString(),
        traceId());
  }

  private static UUID traceId() {
    var id = RequestTrace.id();
    return id == null ? UUID.randomUUID() : id;
  }

  private static String fingerprint(Object... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : parts)
        digest.update((part == null ? "" : part.toString()).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 不可用", error);
    }
  }
  // endregion
}
