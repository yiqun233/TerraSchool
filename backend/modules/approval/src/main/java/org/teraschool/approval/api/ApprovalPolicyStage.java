package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

/**
 * 一个顺序审批节点；roleId 与 accountId 至多填写一个，均为空时沿用学校通用审批权限。
 *
 * <p>条件字段决定该节点是否参与某一单：{@code conditionOperator} 为 NONE 表示无条件； GTE/LTE 表示申请金额不小于/不大于 {@code
 * conditionAmount}；{@code departmentIds} 非空时 申请人的部门必须落在其中。条件不命中的节点在申请时被跳过。
 */
public record ApprovalPolicyStage(
    UUID roleId,
    UUID accountId,
    String conditionOperator,
    String conditionAmount,
    List<UUID> departmentIds) {
  public ApprovalPolicyStage(UUID roleId, UUID accountId) {
    this(roleId, accountId, "NONE", null, null);
  }

  public ApprovalPolicyStage {
    conditionOperator = conditionOperator == null ? "NONE" : conditionOperator;
    departmentIds = departmentIds == null ? List.of() : List.copyOf(departmentIds);
  }
}
