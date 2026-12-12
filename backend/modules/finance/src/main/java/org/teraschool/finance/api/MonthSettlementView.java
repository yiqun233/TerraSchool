package org.teraschool.finance.api;

import java.util.UUID;

/**
 * 月结单视图：固化快照的金额、课时三项与状态流转痕迹。
 *
 * <p>snapshot 是固化当时的明细口径 JSON 文本，用于复盘应收/实收的构成；
 * 确认后金额不再变化，重开会清空 confirmedBy/confirmedAt 并记录重开人与原因。
 */
public record MonthSettlementView(
    UUID id,
    UUID schoolId,
    String period,
    String status,
    String receivable,
    String collected,
    String refunded,
    String balance,
    String lessonsPurchased,
    String lessonsConsumed,
    String lessonsRemaining,
    String snapshot,
    String confirmedBy,
    String confirmedAt,
    String reopenedBy,
    String reopenedAt,
    String reopenReason,
    String createdAt,
    long version) {
}
