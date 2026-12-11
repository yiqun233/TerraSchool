package org.teraschool.finance.api;

import java.util.UUID;

/** 收款汇总行；按维度分组时只填充对应维度，其余维度为空。 */
public record CollectionSummaryRow(
    String day,
    String method,
    UUID campusId,
    String campusName,
    long receiptCount,
    String receiptAmount,
    long refundCount,
    String refundAmount,
    String netAmount) {}
