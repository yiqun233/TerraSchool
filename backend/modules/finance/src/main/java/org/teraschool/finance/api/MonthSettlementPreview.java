package org.teraschool.finance.api;

import java.util.UUID;

/**
 * 预结算结果：某学校某个自然月的应收、实收、退费、余额与课时三项。
 *
 * <p>应收 = 原始应收（含服务费）+ 调整；余额 = 实收 − 退费；剩余课时 = 购买 − 消费 − 退课时。 笔数与金额一并返回，便于财务核对票据数量与汇总口径。settlement
 * 为该月已固化快照，未固化时为 null。
 */
public record MonthSettlementPreview(
    UUID schoolId,
    String period,
    String generatedAt,
    String receivable,
    String receivableOriginal,
    String receivableAdjustment,
    String collected,
    String refunded,
    String balance,
    String lessonsPurchased,
    String lessonsConsumed,
    String lessonsRemaining,
    long chargeCount,
    long enrollmentCount,
    long receiptCount,
    long pendingReceiptCount,
    long refundCount,
    long consumptionCount,
    MonthSettlementView settlement) {}
