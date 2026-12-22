package org.teraschool.funds.api;

import java.util.UUID;

/**
 * 确认一笔线下实收。
 *
 * <p>{@code amount} 为十进制字符串；本操作只记录已经发生的收款，不发起银行或支付渠道扣款。 {@code method=BANK} 时必须提供本校启用中的 {@code
 * bankAccountId}，流水号与到账日期可随收款登记。
 */
public record CreateReceipt(
    UUID requestId,
    UUID schoolId,
    UUID studentId,
    String amount,
    String method,
    String occurredOn,
    String purpose,
    UUID intendedEnrollmentId,
    UUID bankAccountId,
    String bankReference,
    String valueDate,
    UUID replacesReceiptId) {
  public CreateReceipt(
      UUID requestId,
      UUID schoolId,
      UUID studentId,
      String amount,
      String method,
      String occurredOn,
      String purpose,
      UUID intendedEnrollmentId,
      UUID bankAccountId,
      String bankReference,
      String valueDate) {
    this(
        requestId,
        schoolId,
        studentId,
        amount,
        method,
        occurredOn,
        purpose,
        intendedEnrollmentId,
        bankAccountId,
        bankReference,
        valueDate,
        null);
  }

  public CreateReceipt(
      UUID requestId,
      UUID schoolId,
      UUID studentId,
      String amount,
      String method,
      String occurredOn,
      String purpose,
      UUID intendedEnrollmentId) {
    this(
        requestId,
        schoolId,
        studentId,
        amount,
        method,
        occurredOn,
        purpose,
        intendedEnrollmentId,
        null,
        null,
        null);
  }

  public CreateReceipt(
      UUID requestId,
      UUID schoolId,
      UUID studentId,
      String amount,
      String method,
      String occurredOn) {
    this(requestId, schoolId, studentId, amount, method, occurredOn, null, null);
  }
}
