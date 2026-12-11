package org.teraschool.enrollment.api;

import java.util.UUID;

/** 定金单视图：金额与日期都以字符串出参，日期按校历业务日（Asia/Shanghai）截取。 */
public record DepositView(
    UUID id,
    UUID schoolId,
    UUID customerId,
    String customerName,
    String amount,
    String method,
    String receiptNo,
    String paidAt,
    String expiresAt,
    String status,
    UUID enrollmentId,
    String enrollmentNo,
    String note,
    int version,
    /** 仅 HOLD 且已过到期日才算逾期。 */
    boolean overdue,
    String createdAt,
    String updatedAt) {}
