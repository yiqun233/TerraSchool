package org.teraschool.funds.api;

import java.util.UUID;

/** 审核台汇总行：按收款日期、收款方式、校区聚合已确认收款。 */
public record ReceiptReviewSummary(
    String day,
    String method,
    UUID schoolId,
    String schoolName,
    UUID campusId,
    String campusName,
    long receiptCount,
    String amount) {}
