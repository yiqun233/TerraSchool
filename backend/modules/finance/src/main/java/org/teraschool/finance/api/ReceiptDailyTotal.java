package org.teraschool.finance.api;

/** 一日内按收款方式、金额类型与单据状态分组的收款原额汇总。 */
public record ReceiptDailyTotal(
    String day,
    String method,
    String purpose,
    String status,
    long receiptCount,
    String grossAmount) {}
