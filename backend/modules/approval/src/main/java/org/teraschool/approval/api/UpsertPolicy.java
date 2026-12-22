package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

/** 维护某学校某动作的审批策略；{@code expectedVersion} 为空表示新建。 */
public record UpsertPolicy(
    UUID schoolId,
    String action,
    String freeBelow,
    Boolean active,
    Long expectedVersion,
    List<ApprovalPolicyStage> stages,
    String refundHoursLimit,
    String refundDailyAmount,
    String refundDailyHours,
    DiscountTerms discountTerms) {
  public UpsertPolicy(
      UUID schoolId,
      String action,
      String freeBelow,
      Boolean active,
      Long expectedVersion,
      List<ApprovalPolicyStage> stages,
      String h,
      String a,
      String d) {
    this(schoolId, action, freeBelow, active, expectedVersion, stages, h, a, d, null);
  }

  public UpsertPolicy(
      UUID schoolId,
      String action,
      String freeBelow,
      Boolean active,
      Long expectedVersion,
      List<ApprovalPolicyStage> stages) {
    this(schoolId, action, freeBelow, active, expectedVersion, stages, null, null, null);
  }

  public UpsertPolicy(
      UUID schoolId, String action, String freeBelow, Boolean active, Long expectedVersion) {
    this(schoolId, action, freeBelow, active, expectedVersion, null);
  }

  public UpsertPolicy {
    stages = stages == null ? null : List.copyOf(stages);
  }
}
