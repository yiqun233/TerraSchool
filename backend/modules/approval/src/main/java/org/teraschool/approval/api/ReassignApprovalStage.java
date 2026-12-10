package org.teraschool.approval.api;

/** 授权管理员把仍待处理的当前节点转交给一个有权角色或账号。 */
public record ReassignApprovalStage(
    Long expectedVersion, ApprovalPolicyStage target, String reason) {}
