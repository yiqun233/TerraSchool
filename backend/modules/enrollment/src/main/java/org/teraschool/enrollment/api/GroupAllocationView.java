package org.teraschool.enrollment.api;

import java.util.UUID;

/** 团体付款摊到某个成员报名上的金额快照。 */
public record GroupAllocationView(
    UUID id,
    UUID paymentId,
    UUID enrollmentId,
    UUID studentId,
    String studentName,
    String amount,
    String method,
    String methodLabel,
    String allocatedAt) {}
