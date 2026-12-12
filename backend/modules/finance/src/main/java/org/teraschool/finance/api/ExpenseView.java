package org.teraschool.finance.api;

import java.util.UUID;

/** 支出明细视图：金额两位小数字符串，categoryLabel 是类别中文名，作废单保留 voidReason。 */
public record ExpenseView(
    UUID id,
    UUID schoolId,
    String schoolName,
    UUID campusId,
    String campusName,
    String category,
    String categoryLabel,
    String amount,
    String occurredOn,
    String supplier,
    String memo,
    String voucherNo,
    String status,
    String voidReason,
    String voidedBy,
    String voidedAt,
    String createdAt,
    long version) {
}
