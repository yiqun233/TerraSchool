package org.teraschool.enrollment.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** 优惠调整的审批闸门，由审批模块在同一租户事务内实现。 */
public interface DiscountApproval extends DiscountPricing {
  void consumeCorrection(
      UUID school,
      UUID id,
      UUID approval,
      UUID curriculum,
      BigDecimal before,
      BigDecimal after,
      BigDecimal discount,
      String reason);

  void consumeReduction(
      String action,
      UUID schoolId,
      UUID enrollmentId,
      BigDecimal amount,
      UUID approvalId,
      String reason);

  void consume(UUID schoolId, UUID enrollmentId, BigDecimal amount, UUID approvalId);

  void consume(String action, UUID schoolId, UUID enrollmentId, BigDecimal amount, UUID approvalId);

  boolean consumeDefer(UUID schoolId, UUID enrollmentId, LocalDate validUntil, UUID approvalId);

  /** 退班审批（ENROLLMENT_WITHDRAWAL）：不退费的退班一律需要审批，返回 true 表示该审批此前已被消费。 */
  boolean consumeWithdrawal(UUID schoolId, UUID enrollmentId, UUID approvalId);

  /** 停课审批（ENROLLMENT_SUSPEND）：返回 true 表示该审批此前已被消费。 */
  boolean consumeSuspend(
      UUID schoolId,
      UUID enrollmentId,
      LocalDate suspendFrom,
      LocalDate plannedResumeOn,
      UUID approvalId);
}
