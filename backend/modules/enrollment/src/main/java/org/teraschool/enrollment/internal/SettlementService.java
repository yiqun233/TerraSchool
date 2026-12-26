package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.SettlementAdjustmentView;
import org.teraschool.enrollment.api.SettlementPreview;
import org.teraschool.enrollment.api.SettlementQueries;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 结算试算与结算调整留痕。
 *
 * <p>试算只复算不落账：模式 4 以报名为范围折平均价，模式 5 以课程行为范围折单价，
 * 两套口径与退课时金额（EnrollmentService.cancelHoursWithTrace）和资金侧剩余应收
 * （FundsService.refundableMoney）保持同一来源，避免出现第二套结算算法。
 *
 * <p>模式 4/5 每次退课成功后写一条调整记录：调整前后实际费用、折算单价与尾差， 财务月取调整发生月，写前过期间闸门；同一笔退款的记录由唯一约束保证只写一次。
 */
@Service
class SettlementService implements SettlementQueries {
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
  private static final String REFUND_ONLY_MODE = "结算试算只支持模式 4 或 5";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final PeriodGate periods;

  SettlementService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      PeriodGate periods) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.periods = periods;
  }

  @Override
  public SettlementPreview settlementPreview(UUID enrollmentId, String modeText) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var mode = mode(modeText);
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var facts = facts(enrollmentId);
          requireReadable(verified, facts.schoolId);
          return preview(facts, mode);
        });
  }

  @Override
  public List<SettlementAdjustmentView> settlementAdjustments(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var facts = facts(enrollmentId);
          requireReadable(actors.requireResourceScopeInTransaction("ENROLLMENT"), facts.schoolId);
          return sql.fetch(
                  "select id,enrollment_id,mode,source_cancellation_id,cancelled_hours,refund_amount,"
                      + "unit_price_before,unit_price_after,amount_before,amount_after,difference,"
                      + "finance_period,created_by,created_at from enrollment.settlement_adjustment"
                      + " where enrollment_id=? order by created_at,id",
                  enrollmentId)
              .map(
                  row ->
                      new SettlementAdjustmentView(
                          row.get("id", UUID.class),
                          row.get("enrollment_id", UUID.class),
                          row.get("mode", Integer.class),
                          modeLabel(row.get("mode", Integer.class)),
                          row.get("source_cancellation_id", UUID.class),
                          hours(row.get("cancelled_hours", BigDecimal.class)),
                          money(row.get("refund_amount", BigDecimal.class)),
                          unit(row.get("unit_price_before", BigDecimal.class)),
                          unit(row.get("unit_price_after", BigDecimal.class)),
                          money(row.get("amount_before", BigDecimal.class)),
                          money(row.get("amount_after", BigDecimal.class)),
                          money(row.get("difference", BigDecimal.class)),
                          row.get("finance_period", String.class),
                          row.get("created_by", UUID.class),
                          row.get("created_at", OffsetDateTime.class) == null
                              ? null
                              : row.get("created_at", OffsetDateTime.class)
                                  .toInstant()
                                  .toString()));
        });
  }

  /**
   * 退课时写结算调整：调用方已完成课时退量与费用减项，本方法只读当前事实重算调整前后费用。
   *
   * <p>锁月时抛出 PeriodConflict，退课整体回滚；同一笔退款的重复调用由唯一约束挡住。
   */
  void recordAdjustment(
      UUID actorId,
      UUID schoolId,
      UUID enrollmentId,
      int mode,
      UUID cancellationId,
      BigDecimal cancelledHours,
      BigDecimal refundAmount) {
    if (mode != 4 && mode != 5) return;
    periods.requireOpen(schoolId, LocalDate.now());
    var facts = facts(enrollmentId);
    var feeBase = mode == 4 ? facts.price.subtract(facts.discount) : facts.courseTotal;
    var net = facts.price.subtract(facts.discount);
    var refundedBefore = facts.refundedAmount.subtract(refundAmount);
    var cancelledBefore = facts.cancelledHours.subtract(cancelledHours);
    var netHoursBefore = facts.purchasedHours.subtract(cancelledBefore);
    var netHoursAfter = facts.purchasedHours.subtract(facts.cancelledHours);
    var amountBefore = feeBase.subtract(refundedBefore);
    var amountAfter = feeBase.subtract(facts.refundedAmount);
    var unitBefore = divide(amountBefore, netHoursBefore);
    var unitAfter = divide(amountAfter, netHoursAfter);
    var remaining = netHoursAfter.subtract(facts.consumedHours).max(ZERO);
    // 尾差按单价同口径比较（模式 5 的课程单价不含报名级优惠），因此不会把优惠算成尾差。
    var sameBasisRemaining = feeBase.subtract(facts.consumedAmount).subtract(facts.refundedAmount);
    var difference =
        unitAfter
            .multiply(remaining)
            .setScale(2, RoundingMode.HALF_UP)
            .subtract(sameBasisRemaining);
    sql.execute(
        "insert into enrollment.settlement_adjustment(id,tenant_id,school_id,enrollment_id,mode,"
            + "source_cancellation_id,cancelled_hours,refund_amount,unit_price_before,unit_price_after,"
            + "amount_before,amount_after,difference,finance_period,created_by)"
            + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        facts.tenantId,
        schoolId,
        enrollmentId,
        mode,
        cancellationId,
        cancelledHours,
        refundAmount,
        unitBefore,
        unitAfter,
        amountBefore,
        amountAfter,
        difference,
        YearMonth.now().toString(),
        actorId);
    sql.execute(
        "insert into audit.enrollment_event(tenant_id,actor_id,action,resource_id,school_id,"
            + "changed_fields,trace_id) values (?,?,?,?,?,?,?)",
        facts.tenantId,
        actorId,
        "SETTLEMENT_ADJUSTED",
        enrollmentId,
        schoolId,
        "mode=" + mode + ";" + money(refundAmount) + "/" + hours(cancelledHours),
        RequestTrace.id());
  }

  // ---------------------------------------------------------------- 试算

  private SettlementPreview preview(Facts facts, int mode) {
    var feeBase = mode == 4 ? facts.price.subtract(facts.discount) : facts.courseTotal;
    var net = facts.price.subtract(facts.discount);
    var netHours = facts.purchasedHours.subtract(facts.cancelledHours);
    var remaining = netHours.subtract(facts.consumedHours).max(ZERO);
    var actualFee = feeBase.subtract(facts.refundedAmount);
    var unit = divide(actualFee, netHours);
    var receivable = net.subtract(facts.consumedAmount).subtract(facts.refundedAmount);
    // 尾差按单价同口径比较（模式 5 的课程单价不含报名级优惠），因此不会把优惠算成尾差。
    var sameBasisRemaining = feeBase.subtract(facts.consumedAmount).subtract(facts.refundedAmount);
    var difference =
        unit.multiply(remaining).setScale(2, RoundingMode.HALF_UP).subtract(sameBasisRemaining);
    var locked = !periods.lockedMonths(facts.schoolId, List.of(YearMonth.now())).isEmpty();
    var courses =
        facts.courses.stream()
            .map(
                line ->
                    new SettlementPreview.CourseBasis(
                        line.curriculumId,
                        line.curriculumName,
                        hours(line.hours),
                        money(line.amount),
                        hours(line.cancelledHours),
                        money(line.cancelledAmount),
                        hours(line.hours.subtract(line.cancelledHours)),
                        money(line.amount.subtract(line.cancelledAmount)),
                        unit(
                            divide(
                                line.amount.subtract(line.cancelledAmount),
                                line.hours.subtract(line.cancelledHours)))))
            .toList();
    var refunds = refundBasis(facts, mode, feeBase);
    return new SettlementPreview(
        facts.enrollmentId,
        facts.schoolId,
        facts.studentId,
        mode,
        modeLabel(mode),
        money(facts.price),
        money(facts.discount),
        money(net),
        hours(facts.purchasedHours),
        hours(facts.cancelledHours),
        hours(facts.consumedHours),
        hours(remaining),
        money(facts.consumedAmount),
        money(facts.refundedAmount),
        unit(unit),
        money(actualFee),
        money(receivable),
        money(difference),
        money(facts.serviceFee),
        money(facts.serviceFeeRefunded),
        locked,
        YearMonth.now().toString(),
        courses,
        refunds);
  }

  /** 逐笔退款回放当时的净金额、净课时与单价，作为调整依据。 */
  private List<SettlementPreview.RefundBasis> refundBasis(
      Facts facts, int mode, BigDecimal feeBase) {
    var result = new ArrayList<SettlementPreview.RefundBasis>();
    var runningRefunded = BigDecimal.ZERO;
    var runningCancelled = BigDecimal.ZERO;
    for (var cancellation : facts.refunds) {
      var beforeHours = facts.purchasedHours.subtract(runningCancelled);
      var amountBefore = feeBase.subtract(runningRefunded);
      var beforeUnit = divide(amountBefore, beforeHours);
      var afterHours = beforeHours.subtract(cancellation.hours);
      var afterAmount = amountBefore.subtract(cancellation.amount);
      runningRefunded = runningRefunded.add(cancellation.amount);
      runningCancelled = runningCancelled.add(cancellation.hours);
      result.add(
          new SettlementPreview.RefundBasis(
              cancellation.id,
              cancellation.appliedAt == null
                  ? null
                  : cancellation.appliedAt.toLocalDate().toString(),
              hours(cancellation.hours),
              money(cancellation.amount),
              cancellation.reason,
              mode == 4
                  ? "模式 4：按（原价−优惠−已退金额）÷（总课时−已退课时）折算"
                  : "模式 5：按课程级（课程行金额−该行已退金额）÷（课程课时−该行已退课时）折算",
              unit(beforeUnit),
              money(amountBefore),
              money(afterAmount)));
    }
    return List.copyOf(result);
  }

  // ---------------------------------------------------------------- 事实

  private Facts facts(UUID enrollmentId) {
    var row =
        sql.fetchOne(
            "select e.id,e.tenant_id,e.school_id,e.student_id,e.price,e.hours,e.service_fee,"
                + "e.settlement_mode,"
                + " coalesce((select sum(d.amount-coalesce(d.service_share,0)) from enrollment.discount d"
                + "   where d.enrollment_id=e.id and d.tenant_id=e.tenant_id),0)"
                + " + coalesce((select sum(pc.corrected_discount-pc.previous_discount)"
                + " from enrollment.price_correction pc where pc.enrollment_id=e.id and pc.tenant_id=e.tenant_id),0) as discount,"
                + " coalesce((select sum(c.hours) from enrollment.hours_cancellation c"
                + "   where c.enrollment_id=e.id and c.tenant_id=e.tenant_id),0) as cancelled_hours,"
                + " coalesce((select sum(c.amount) from enrollment.hours_cancellation c"
                + "   where c.enrollment_id=e.id and c.tenant_id=e.tenant_id),0) as refunded_amount,"
                + " coalesce((select sum(r.amount) from enrollment.service_fee_refund r"
                + "   where r.enrollment_id=e.id and r.tenant_id=e.tenant_id"
                + "   and not exists (select 1 from enrollment.service_fee_refund_reversal v"
                + "     where v.refund_id=r.id)),0) as service_fee_refunded,"
                + " coalesce((select sum(x.hours) from teaching.consumption x"
                + "   where x.enrollment_id=e.id and x.tenant_id=e.tenant_id),0) as consumed_hours,"
                + " coalesce((select sum(x.amount) from teaching.consumption x"
                + "   where x.enrollment_id=e.id and x.tenant_id=e.tenant_id),0) as consumed_amount"
                + " from enrollment.enrollment e where e.id=?",
            enrollmentId);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    var courses =
        sql.fetch(
                "select ec.curriculum_id,p.name as curriculum_name,ec.hours,ec.amount,"
                    + "ec.cancelled_hours,ec.cancelled_amount from enrollment.enrollment_course ec"
                    + " left join product.curriculum p on p.id=ec.curriculum_id and p.tenant_id=ec.tenant_id"
                    + " where ec.enrollment_id=? order by ec.created_at,ec.id",
                enrollmentId)
            .map(
                course ->
                    new CourseLine(
                        course.get("curriculum_id", UUID.class),
                        course.get("curriculum_name", String.class),
                        dec(course.get("hours", BigDecimal.class)),
                        dec(course.get("amount", BigDecimal.class)),
                        dec(course.get("cancelled_hours", BigDecimal.class)),
                        dec(course.get("cancelled_amount", BigDecimal.class))));
    var refunds =
        sql.fetch(
                "select id,hours,amount,reason,applied_at from enrollment.hours_cancellation"
                    + " where enrollment_id=? order by applied_at,id",
                enrollmentId)
            .map(
                cancellation ->
                    new RefundLine(
                        cancellation.get("id", UUID.class),
                        dec(cancellation.get("hours", BigDecimal.class)),
                        dec(cancellation.get("amount", BigDecimal.class)),
                        cancellation.get("reason", String.class),
                        cancellation.get("applied_at", OffsetDateTime.class)));
    var courseTotal =
        courses.stream().map(CourseLine::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    return new Facts(
        row.get("id", UUID.class),
        row.get("tenant_id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("student_id", UUID.class),
        row.get("settlement_mode", Integer.class),
        dec(row.get("price", BigDecimal.class)),
        dec(row.get("hours", BigDecimal.class)),
        dec(row.get("service_fee", BigDecimal.class)),
        dec(row.get("discount", BigDecimal.class)),
        dec(row.get("cancelled_hours", BigDecimal.class)),
        dec(row.get("refunded_amount", BigDecimal.class)),
        dec(row.get("service_fee_refunded", BigDecimal.class)),
        dec(row.get("consumed_hours", BigDecimal.class)),
        dec(row.get("consumed_amount", BigDecimal.class)),
        courseTotal,
        courses,
        refunds);
  }

  private static void requireReadable(
      org.teraschool.identity.api.ResourceScope scope, UUID schoolId) {
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的报名读取权限");
  }

  // ---------------------------------------------------------------- 工具

  private static int mode(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(REFUND_ONLY_MODE);
    int mode;
    try {
      mode = Integer.parseInt(value.strip());
    } catch (NumberFormatException error) {
      throw new IllegalArgumentException(REFUND_ONLY_MODE);
    }
    if (mode != 4 && mode != 5) throw new IllegalArgumentException(REFUND_ONLY_MODE);
    return mode;
  }

  private static String modeLabel(int mode) {
    return mode == 4 ? "模式 4：按报名折平均价" : "模式 5：按课程行折单价";
  }

  /** 折算单价一律保留 6 位，与退课时金额算法一致。 */
  private static BigDecimal divide(BigDecimal amount, BigDecimal hours) {
    if (hours.signum() <= 0) return BigDecimal.ZERO.setScale(6);
    return amount.divide(hours, 6, RoundingMode.HALF_UP);
  }

  private static String unit(BigDecimal value) {
    return value.setScale(6, RoundingMode.HALF_UP).toPlainString();
  }

  private static BigDecimal dec(BigDecimal value) {
    return value == null ? ZERO : value;
  }

  private static String money(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static String hours(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private record CourseLine(
      UUID curriculumId,
      String curriculumName,
      BigDecimal hours,
      BigDecimal amount,
      BigDecimal cancelledHours,
      BigDecimal cancelledAmount) {}

  private record RefundLine(
      UUID id, BigDecimal hours, BigDecimal amount, String reason, OffsetDateTime appliedAt) {}

  private record Facts(
      UUID enrollmentId,
      UUID tenantId,
      UUID schoolId,
      UUID studentId,
      Integer settlementMode,
      BigDecimal price,
      BigDecimal purchasedHours,
      BigDecimal serviceFee,
      BigDecimal discount,
      BigDecimal cancelledHours,
      BigDecimal refundedAmount,
      BigDecimal serviceFeeRefunded,
      BigDecimal consumedHours,
      BigDecimal consumedAmount,
      BigDecimal courseTotal,
      List<CourseLine> courses,
      List<RefundLine> refunds) {}
}
