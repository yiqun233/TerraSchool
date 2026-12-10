package org.teraschool.approval.api;

import java.util.UUID;

/** 一个顺序审批节点；roleId 与 accountId 至多填写一个，均为空时沿用学校通用审批权限。 */
public record ApprovalPolicyStage(UUID roleId, UUID accountId) {}
