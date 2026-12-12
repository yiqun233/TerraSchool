package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

/** 公转私与共享申请的统一视图；手机号始终脱敏。 */
public record CustomerAccessRequest(
    UUID id,
    String kind,
    UUID schoolId,
    UUID customerId,
    String customerName,
    String maskedPhone,
    UUID applicantId,
    String applicantName,
    UUID targetOwnerId,
    String targetOwnerName,
    List<ShareTarget> shareTargets,
    String reason,
    String status,
    String decisionReason,
    String decidedByName,
    String createdAt,
    String decidedAt,
    String requestedUntil,
    long version) {
  public CustomerAccessRequest {
    shareTargets = shareTargets == null ? List.of() : List.copyOf(shareTargets);
  }

  public record ShareTarget(UUID employeeId, String name) {}

  public record CustomerAccessRequestPage(
      List<CustomerAccessRequest> items, int page, int size, boolean hasMore) {}

  /** 审批通过后生效的共享关系。 */
  public record ShareGrant(
      UUID id,
      UUID customerId,
      String customerName,
      UUID employeeId,
      String employeeName,
      String grantedByName,
      String createdAt,
      long version) {}
}
