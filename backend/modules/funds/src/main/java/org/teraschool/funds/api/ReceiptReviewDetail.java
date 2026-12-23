package org.teraschool.funds.api;

import java.util.UUID;

/** 审核台明细行：一笔收款及其报名、校区与审核状态。 */
public record ReceiptReviewDetail(
    UUID receiptId,
    String studentNo,
    String studentName,
    String enrollmentNo,
    String productName,
    UUID schoolId,
    String schoolName,
    UUID campusId,
    String campusName,
    String amount,
    String method,
    String occurredOn,
    String status,
    boolean reviewed,
    String reviewedOn,
    String reviewedBy,
    String reviewedAt,
    boolean ownReview,
    boolean selfCollected,
    boolean operatorMissing,
    UUID delegationId,
    String delegationReason,
    String delegationApplicant,
    boolean ownDelegation) {}
