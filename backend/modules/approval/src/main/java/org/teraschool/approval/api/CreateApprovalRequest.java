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
    LocalDate requestedFrom,
    java.util.List<RefundSource> refundSources,
    String payee,
    String requestedHours,
    UUID refundSubjectId,
    String additionalConsume,
    RefundDestination destination,
    FeeEvidence feeEvidence,
    Correction correction) {
  public record Correction(UUID curriculumId, String correctedAmount, String correctedDiscount) {}

  public CreateApprovalRequest(
      UUID requestId,
      UUID enrollmentId,
      String action,
      String amount,
      String reason,
      LocalDate requestedUntil,
      UUID promotionId,
      String couponCode,
      UUID trialRequestId,
      LocalDate requestedFrom,
      java.util.List<RefundSource> refundSources,
      String payee,
      String requestedHours,
      UUID refundSubjectId,
      String additionalConsume,
      RefundDestination destination,
      FeeEvidence feeEvidence) {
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
        requestedFrom,
        refundSources,
        payee,
        requestedHours,
        refundSubjectId,
        additionalConsume,
        destination,
        feeEvidence,
        null);
  }

  public record FeeEvidence(String reference, String recoverable) {}

  public CreateApprovalRequest(
      UUID requestId,
      UUID enrollmentId,
      String action,
      String amount,
      String reason,
      LocalDate requestedUntil,
      UUID promotionId,
      String couponCode,
      UUID trialRequestId,
      LocalDate requestedFrom,
      java.util.List<RefundSource> refundSources,
      String payee,
      String requestedHours,
      UUID refundSubjectId,
      String additionalConsume,
      RefundDestination destination) {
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
        requestedFrom,
        refundSources,
        payee,
        requestedHours,
        refundSubjectId,
        additionalConsume,
        destination,
        null);
  }

  public record RefundDestination(
      String recipient, String channel, String bankTail, String reason, String authorizationRef) {}

  public CreateApprovalRequest(
      UUID requestId,
      UUID enrollmentId,
      String action,
      String amount,
      String reason,
      LocalDate requestedUntil,
      UUID promotionId,
      String couponCode,
      UUID trialRequestId,
      LocalDate requestedFrom,
      java.util.List<RefundSource> refundSources,
      String payee,
      String requestedHours,
      UUID refundSubjectId,
      String additionalConsume) {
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
        requestedFrom,
        refundSources,
        payee,
        requestedHours,
        refundSubjectId,
        additionalConsume,
        null);
  }

  public CreateApprovalRequest(
      UUID requestId,
      UUID enrollmentId,
      String action,
      String amount,
      String reason,
      LocalDate until,
      UUID promotionId,
      String couponCode,
      UUID trial,
      LocalDate from,
      java.util.List<RefundSource> sources,
      String payee,
      String hours) {
    this(
        requestId,
        enrollmentId,
        action,
        amount,
        reason,
        until,
        promotionId,
        couponCode,
        trial,
        from,
        sources,
        payee,
        hours,
        null,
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
      String couponCode,
      UUID trialRequestId,
      LocalDate requestedFrom,
      java.util.List<RefundSource> refundSources,
      String payee) {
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
        requestedFrom,
        refundSources,
        payee,
        null);
  }

  public record RefundSource(UUID receiptId, String amount, UUID groupPaymentId) {
    public RefundSource(UUID receiptId, String amount) {
      this(receiptId, amount, null);
    }
  }

  public CreateApprovalRequest(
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
        requestedFrom,
        null,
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
