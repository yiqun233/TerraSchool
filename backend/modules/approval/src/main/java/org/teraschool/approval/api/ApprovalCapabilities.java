package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

/** 审批能力：读取、策略维护、审批决定与审计查询分别授权。 */
public record ApprovalCapabilities(
    boolean canRead,
    boolean canManage,
    boolean canDecide,
    boolean canAudit,
    java.util.UUID currentAccountId,
    List<ApprovalSchoolOption> schools) {
  public ApprovalCapabilities {
    schools = List.copyOf(schools);
  }

  public record ApprovalSchoolOption(
      UUID id,
      String name,
      boolean canManage,
      boolean canDecide,
      boolean canConfigure,
      boolean canAudit,
      boolean canExport,
      boolean canOpenEnrollment) {}
}
