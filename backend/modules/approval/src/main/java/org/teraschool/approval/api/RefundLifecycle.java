package org.teraschool.approval.api;

import java.math.BigDecimal;
import java.util.UUID;

public interface RefundLifecycle {
  record Payment(UUID refundId, String status) {}

  java.util.Map<UUID, java.util.List<Payment>> payments(java.util.List<UUID> approvals);

  void reserve(UUID approvalId, CreateApprovalRequest command, BigDecimal amount);

  void resolve(UUID approvalId, boolean approved);
}
