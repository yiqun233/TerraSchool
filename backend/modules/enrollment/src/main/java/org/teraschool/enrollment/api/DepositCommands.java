package org.teraschool.enrollment.api;

import java.util.UUID;

public interface DepositCommands {
  /** 登记定金：requestId 幂等，学校由客户归属推导。 */
  DepositView create(DepositCreate command);

  /** 抵扣转报名：HOLD → APPLIED，并记录关联报名。 */
  DepositView apply(UUID id, DepositApply command);

  /** 退回定金：HOLD → REFUNDED，原因进审计。 */
  DepositView refund(UUID id, DepositRefund command);

  record DepositCreate(
      UUID requestId,
      UUID customerId,
      String amount,
      String method,
      String receiptNo,
      String paidAt,
      String expiresAt,
      String note) {}

  record DepositApply(Integer expectedVersion, UUID enrollmentId) {}

  record DepositRefund(Integer expectedVersion, String reason) {}
}
