package org.teraschool.approval.api;

import java.util.List;

/** 审批类型的影响预览：在途审批单数量、涉及金额与所在学校。 */
public record ApprovalImpact(
    String action, long pendingRequests, String pendingAmount, List<ImpactSchool> schools) {
  public record ImpactSchool(
      java.util.UUID schoolId, String schoolName, long pendingRequests, String pendingAmount) {}

  public ApprovalImpact {
    schools = schools == null ? List.of() : List.copyOf(schools);
  }
}
