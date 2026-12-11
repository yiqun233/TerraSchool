package org.teraschool.funds.api;

import java.util.UUID;

/** 收款冲正记录；period 是原收款所属月份，金额为十进制字符串。 */
public record ReceiptReversal(
    UUID id,
    UUID schoolId,
    UUID studentId,
    UUID receiptId,
    String amount,
    String reason,
    String period,
    String reversedAt) {}
