package org.teraschool.finance.api;

import java.util.List;

/** 收款汇总：实收为已确认收款，退款为已支付现金退款，净额 = 实收 − 退款。 */
public record CollectionSummary(
    List<CollectionSummaryRow> rows, String receiptTotal, String refundTotal, String netTotal) {}
