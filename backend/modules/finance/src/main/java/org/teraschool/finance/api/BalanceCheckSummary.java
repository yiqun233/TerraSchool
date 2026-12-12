package org.teraschool.finance.api;

import java.util.UUID;

/** 资金与课时对账的学校级汇总；金额与课时都是十进制字符串，避免前端二次舍入。 */
public record BalanceCheckSummary(
    UUID schoolId,
    String from,
    String to,
    String openingAmount,
    String receiptAmount,
    String cashRefundAmount,
    String allocatedAmount,
    String accountBalanceAmount,
    String receivableAmount,
    String consumedAmount,
    String refundedAmount,
    String bookDifferenceAmount,
    String purchasedHours,
    String consumedHours,
    String cancelledHours,
    String remainingHours) {}
