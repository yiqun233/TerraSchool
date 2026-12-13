package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

/** 审批路径预览：该类型的一单会走哪些节点，以及每个节点命中或跳过的原因。 */
public record ApprovalPathPreview(
    UUID schoolId,
    String action,
    String amount,
    UUID departmentId,
    String departmentName,
    String freeBelow,
    boolean exempt,
    List<PreviewStage> stages) {
  public record PreviewStage(
      int stageNumber,
      UUID roleId,
      UUID accountId,
      String approverName,
      String conditionOperator,
      String conditionAmount,
      List<UUID> departmentIds,
      boolean matched,
      String reason) {}

  public ApprovalPathPreview {
    stages = stages == null ? List.of() : List.copyOf(stages);
  }
}
