package org.teraschool.enrollment.api;

import java.math.BigDecimal;
import java.util.UUID;

/** 仅由资金模块在原审批事务内占用、确认或释放团培来源。 */
public interface GroupRefundAccess {
  record Source(UUID receiptId, String payer, String method, UUID classId) {}

  Source hold(UUID paymentId, UUID enrollmentId, UUID refundId, BigDecimal amount);

  void checkGroupHold(UUID refundId);

  void resolveGroupHold(UUID refundId, String status);

  boolean groupReceipt(UUID receiptId);
}
