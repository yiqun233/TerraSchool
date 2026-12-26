package org.teraschool.enrollment.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * 他域读取报名事实的最小契约（资金分配、教务消费与退款需要）。
 *
 * <p>不做功能授权；调用方必须在自己的用例里完成权限与范围检查，租户隔离由 RLS 承担。价格、课时与结算模式 是报名成立时冻结的快照；{@code cancelledHours}
 * 是已退课时累计；{@code courses} 是课程明细，供结算模式 2–5 计价与封顶。
 */
public interface EnrollmentAccess {
  UUID productId(UUID enrollmentId);

  record CourseRef(
      UUID curriculumId,
      BigDecimal hours,
      BigDecimal amount,
      BigDecimal cancelledHours,
      BigDecimal cancelledAmount) {}

  record EnrollmentRef(
      UUID id,
      UUID schoolId,
      UUID studentId,
      UUID campusId,
      LocalDate validUntil,
      String status,
      BigDecimal netAmount,
      BigDecimal price,
      BigDecimal serviceFee,
      BigDecimal serviceFeeRefunded,
      BigDecimal discount,
      BigDecimal hours,
      int settlementMode,
      BigDecimal cancelledHours,
      List<CourseRef> courses,
      boolean oneOnOne) {
    public EnrollmentRef {
      courses = courses == null ? List.of() : List.copyOf(courses);
    }
  }

  /**
   * 报名在给定日期是否处于停课冻结期；返回空表示当日可出勤与课消。
   *
   * <p>冻结区间是左闭右开：停课开始日起冻结，复课当日（实际复课优先于计划复课）恢复。
   */
  SuspensionWindow suspensionOn(UUID enrollmentId, LocalDate date);

  record SuspensionWindow(UUID suspensionId, LocalDate suspendFrom, LocalDate resumeOn) {}

  EnrollmentRef require(UUID enrollmentId);

  /**
   * 把声明为 0（自动）的结算模式解析成 1/2 并持久化。
   *
   * <p>解析只发生一次：首个金额事实（进班/消费/退费）确定班型后写入，之后消费与退费共用同一口径。
   */
  void resolveSettlementMode(UUID enrollmentId, int resolvedMode);

  record Discounts(
      BigDecimal manual, BigDecimal standard, BigDecimal special, BigDecimal tuitionPromotion) {}

  BigDecimal remainingServiceFee(UUID id);

  void transferCredit(
      UUID source,
      UUID target,
      UUID curriculum,
      UUID actor,
      UUID plan,
      BigDecimal hours,
      BigDecimal amount,
      BigDecimal offset);

  BigDecimal cancelledAmount(UUID enrollmentId);

  Discounts discounts(UUID id);

  List<UUID> feeItemIds(UUID id);

  record FeePolicy(
      UUID version,
      String policy,
      BigDecimal amount,
      BigDecimal refunded,
      BigDecimal consumed,
      boolean fulfilled,
      BigDecimal reduced) {}

  FeePolicy feePolicy(UUID enrollment, UUID item);

  UUID couponCampaign(UUID school, String code);

  Integer promotionVersion(UUID school, UUID promotion);
}
