package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/** 团体培训付款单：付款方一次性交付的班费，按人数或课时分摊到成员报名。 */
public record GroupPaymentView(
    UUID id,
    UUID schoolId,
    UUID classId,
    String payerName,
    String amount,
    String method,
    String methodLabel,
    String occurredOn,
    UUID receiptId,
    String status,
    String statusLabel,
    String allocatedAmount,
    String unallocatedAmount,
    int memberCount,
    String createdAt,
    String contractingParty,
    String costBearer,
    long revision,
    List<GroupAllocationView> allocations) {
  public GroupPaymentView {
    allocations = List.copyOf(allocations);
  }
}
