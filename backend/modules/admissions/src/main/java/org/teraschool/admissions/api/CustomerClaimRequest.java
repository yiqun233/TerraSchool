package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

/** 主管待处理的公海认领申请；手机号始终脱敏。 */
public record CustomerClaimRequest(
    UUID id,
    UUID customerId,
    String customerName,
    String maskedPhone,
    UUID claimantAccountId,
    String claimantLogin,
    String createdAt,
    long version) {
  public record CustomerClaimRequestPage(
      List<CustomerClaimRequest> items, int page, int size, boolean hasMore) {}
}
