package org.teraschool.approval.api;

import java.time.LocalDate;
import java.util.UUID;

/**
 * 申请审批：请求标识、动作、报名、金额与原因；同一报名同一动作只允许一张待审批单。
 *
 * <p>优惠核销审批（{@code PROMOTION_REDEMPTION}）额外携带活动与券码，核销时按此绑定关系校验。 停课审批（{@code ENROLLMENT_SUSPEND}）用
 * {@code requestedFrom} 与 {@code requestedUntil} 组成停课窗口。
 */
public record CreateApprovalRequest(
    UUID requestId,
    UUID enrollmentId,
    String action,
    String amount,
    String reason,
    LocalDate requestedUntil,
    UUID promotionId,
    String couponCode,
    UUID trialRequestId,
    LocalDate requestedFrom) {

  public CreateApprovalRequest(
      UUID requestId,
      UUID enrollmentId,
      String action,
      String amount,
      String reason,
      LocalDate requestedUntil,
      UUID promotionId,
      String couponCode,
      UUID trialRequestId) {
    this(
        requestId,
        enrollmentId,
        action,
        amount,
        reason,
        requestedUntil,
        promotionId,
        couponCode,
        trialRequestId,
        null);
  }

  public CreateApprovalRequest(
      UUID requestId,
      UUID enrollmentId,
      String action,
      String amount,
      String reason,
      LocalDate requestedUntil,
      UUID promotionId,
      String couponCode) {
    this(
        requestId,
        enrollmentId,
        action,
        amount,
        reason,
        requestedUntil,
        promotionId,
        couponCode,
        null,
        null);
  }

  public CreateApprovalRequest(
      UUID requestId,
      UUID enrollmentId,
      String action,
      String amount,
      String reason,
      LocalDate requestedUntil) {
    this(requestId, enrollmentId, action, amount, reason, requestedUntil, null, null);
  }

  public CreateApprovalRequest(
      UUID requestId, UUID enrollmentId, String action, String amount, String reason) {
    this(requestId, enrollmentId, action, amount, reason, null, null, null);
  }
}
