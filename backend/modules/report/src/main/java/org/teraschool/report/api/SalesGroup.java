package org.teraschool.report.api;

/** 销售额分组小计：实收、退款与净额，并按学费/服务费拆分；{@code key} 为分组标识，{@code label} 为展示名。 */
public record SalesGroup(
    String key,
    String label,
    long receiptCount,
    String collected,
    String tuitionCollected,
    String serviceFeeCollected,
    long refundCount,
    String refunded,
    String net,
    String tuitionNet,
    String serviceFeeNet) {}
