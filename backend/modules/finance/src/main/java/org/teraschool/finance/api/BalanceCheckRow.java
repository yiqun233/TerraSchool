package org.teraschool.finance.api;

import java.util.UUID;

/** 按报名一行的对账明细：资金侧（已收/已分配/已消费/已退/余额/差异）与课时侧（已购/已消费/剩余/差异）。 */
public record BalanceCheckRow(
    UUID enrollmentId,
    UUID studentId,
    String studentName,
    String campusName,
    int settlementMode,
    String receivableAmount,
    String receivedAmount,
    String allocatedAmount,
    String consumedAmount,
    String refundedAmount,
    String accountBalanceAmount,
    String fundDifferenceAmount,
    String purchasedHours,
    String consumedHours,
    String remainingHours,
    String hoursDifference) {}
