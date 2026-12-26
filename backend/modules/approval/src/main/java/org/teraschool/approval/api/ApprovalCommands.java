package org.teraschool.approval.api;

import java.util.UUID;

public interface ApprovalCommands {
  java.util.List<PolicyRevision> revisions(UUID schoolId);

  void publishRevision(UUID id);

  void reviewPolicy(UUID id, PolicyRevision.Decision decision);

  ApprovalPolicyView upsertPolicy(UpsertPolicy command);

  /** 维护审批类型目录（显示名、说明、业务域、启停）。 */
  ApprovalTypeView upsertType(UpsertApprovalType command);

  ApprovalRequestView request(CreateApprovalRequest command);

  ApprovalRequestView decide(UUID id, DecideApproval command);

  ApprovalRequestView withdraw(UUID id, long expectedVersion);

  /**
   * 试听申请撤回：以 TRIAL_MAINTAIN 权限关闭待审批的试听审批单。
   *
   * <p>与通用撤回不同，不要求 APPROVAL 资源权限；审批单必须关联试听申请且仍在待审批。
   */
  ApprovalRequestView withdrawTrial(UUID id);

  ApprovalRequestView expire(UUID id, long expectedVersion, String reason);

  ApprovalRequestView reassignStage(UUID id, ReassignApprovalStage command);
}
