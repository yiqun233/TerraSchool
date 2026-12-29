package org.teraschool.funds.api;

import java.util.UUID;

/** 收款记录（含作废历史）；金额为十进制字符串，{@code allocatedAmount} 是仍被分配占用的部分。 */
public record Receipt(
    UUID id,
    UUID schoolId,
    UUID studentId,
    String studentName,
    String amount,
    String allocatedAmount,
    String availableAmount,
    String method,
    String occurredOn,
    String status,
    long version,
    String purpose,
    UUID intendedEnrollmentId,
    String voidReason,
    String methodLabel,
    String purposeLabel,
    UUID bankAccountId,
    String bankAccountLabel,
    String bankReference,
    String valueDate,
    String clearedOn) {
  public Receipt {
    // 作废保留原收款金额供追溯，不能再用于分配。
    if ("VOIDED".equals(status)) availableAmount = "0.00";
  }
}
