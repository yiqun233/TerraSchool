package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

/** 审批策略：金额低于阈值免审批，阈值 0 表示全部需要审批。 */
public record ApprovalPolicyView(
    UUID id,
    UUID schoolId,
    String action,
    String freeBelow,
    boolean active,
    long version,
    List<ApprovalPolicyStage> stages,
    String refundHoursLimit,
    String refundDailyAmount,
    String refundDailyHours,
    UUID pendingChangeId,
    DiscountTerms discountTerms) {
  public ApprovalPolicyView {
    stages = stages == null ? List.of() : List.copyOf(stages);
  }
}
