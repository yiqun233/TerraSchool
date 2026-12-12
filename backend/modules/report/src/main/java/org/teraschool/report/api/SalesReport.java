package org.teraschool.report.api;

import java.util.List;
import java.util.UUID;

/**
 * K05-01 销售额与业务构成：实收 = 已确认收款，退款 = 已付款现金退款，净额 = 实收 − 退款。
 *
 * <p>产品归属取报名价格快照的商品名；未分配到报名的收款单列「未归属产品」，与既有资金报表口径一致。
 */
public record SalesReport(
    UUID schoolId,
    String schoolName,
    String from,
    String to,
    String groupBy,
    long receiptCount,
    String collected,
    String tuitionCollected,
    String serviceFeeCollected,
    long refundCount,
    String refunded,
    String net,
    String tuitionNet,
    String serviceFeeNet,
    List<SalesGroup> rows,
    String note) {}
