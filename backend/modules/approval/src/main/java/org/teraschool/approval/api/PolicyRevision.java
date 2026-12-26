package org.teraschool.approval.api;

import java.util.UUID;

public record PolicyRevision(
    UUID id,
    UUID schoolId,
    String action,
    long baseVersion,
    UpsertPolicy proposed,
    ApprovalPolicyView previous,
    UUID author,
    String status,
    UUID reviewer,
    String note,
    String submittedAt,
    String reviewedAt,
    UpsertPromotionApprovalRule proposedPromotion,
    PromotionApprovalRuleView previousPromotion,
    UUID publisher,
    String publishedAt,
    UUID returnedBy,
    String returnNote) {
  public record Decision(Boolean approve, String note) {}
}
