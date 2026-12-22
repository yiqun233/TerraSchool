package org.teraschool.approval.api;

import java.math.BigDecimal;
import java.util.UUID;

public interface RefundLifecycle {
  void reserve(UUID approvalId, CreateApprovalRequest command, BigDecimal amount);

  void resolve(UUID approvalId, boolean approved);
}
