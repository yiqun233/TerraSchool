package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

/** 审批单轨迹：提交时间、各节点处理与耗时、转交记录、审批审计事件。 */
public record ApprovalTimeline(
    ApprovalWorkbenchRow request, List<Stage> stages, List<Event> events) {

  public ApprovalTimeline {
    stages = List.copyOf(stages);
    events = List.copyOf(events);
  }

  /** 单个审批节点；耗时按上一节点结束（首节点为提交时间）到本节点决定时间计算。 */
  public record Stage(
      int stageNumber,
      String status,
      UUID targetRoleId,
      String targetRoleName,
      UUID targetAccountId,
      String targetAccountName,
      UUID decidedBy,
      String decidedByName,
      String decisionNote,
      String decidedAt,
      Long durationSeconds,
      List<Handoff> handoffs) {
    public Stage {
      handoffs = List.copyOf(handoffs);
    }
  }

  /** 委派/转交记录。 */
  public record Handoff(
      String previousRoleName,
      String previousAccountName,
      String nextRoleName,
      String nextAccountName,
      String actorName,
      String reason,
      String happenedAt) {}

  /** 审批审计事件：提交、通过、驳回、撤回、失效、转交、核销等。 */
  public record Event(
      UUID id, String action, String actorName, String amount, String changedFields, String at) {}
}
