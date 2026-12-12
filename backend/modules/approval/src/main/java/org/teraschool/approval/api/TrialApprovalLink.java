package org.teraschool.approval.api;

import java.util.UUID;

/**
 * 审批模块对试听申请的单向回调。
 *
 * <p>实现在 admissions 模块，只依赖本接口；审批模块不反向依赖试听内部实现，避免构造循环与 Maven 循环。
 */
public interface TrialApprovalLink {
  /** 读取试听申请的学校与状态；不存在时抛 AccessDeniedException。 */
  Target require(UUID tenantId, UUID trialRequestId);

  /** 终审通过/驳回后回写试听申请状态；status 只接受 APPROVED/REJECTED。 */
  void decided(
      UUID tenantId,
      UUID trialRequestId,
      UUID approvalId,
      String status,
      UUID actorId,
      UUID schoolId);

  /** 审批撤回/失效后关闭待审的试听申请；auditAction 为 TRIAL_REQUEST_CANCELED 或 TRIAL_REQUEST_EXPIRED。 */
  void closed(
      UUID tenantId,
      UUID trialRequestId,
      UUID approvalId,
      UUID actorId,
      UUID schoolId,
      String auditAction);

  record Target(UUID id, UUID schoolId, String status) {}
}
