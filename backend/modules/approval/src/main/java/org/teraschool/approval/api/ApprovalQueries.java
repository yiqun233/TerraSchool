package org.teraschool.approval.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public interface ApprovalQueries {
  ApprovalCapabilities capabilities();

  /** 审批类型配置能力：与审批工作台的读取范围分开，只看配置权限也可进入配置页。 */
  ApprovalConfigCapabilities configCapabilities();

  List<ApprovalPolicyView> policies(UUID schoolId);

  List<ApprovalApproverOption> approvers(UUID schoolId, String search);

  List<ApprovalRequestView> requests(UUID schoolId, String status);

  /** 某学校的审批类型目录：缺行时返回内置默认值（configured=false）。 */
  List<ApprovalTypeView> types(UUID schoolId);

  /**
   * 审批路径预览：按金额与申请人部门判断每个配置节点是否命中。
   *
   * <p>{@code amount} 为该单金额（可为空，试听申请无金额）；{@code departmentId} 为申请人部门。
   */
  default ApprovalPathPreview previewPath(
      UUID schoolId, String action, BigDecimal amount, UUID departmentId) {
    return previewPath(schoolId, action, amount, departmentId, java.util.Map.of());
  }

  ApprovalPathPreview previewPath(
      UUID schoolId,
      String action,
      BigDecimal amount,
      UUID departmentId,
      java.util.Map<String, BigDecimal> assumptions);

  /** 审批类型影响：当前在途审批单数量、涉及金额与所在学校。 */
  ApprovalImpact impact(String action);

  /** 审批节点部门范围的候选部门（同校启用中的部门）。 */
  List<ApprovalDepartmentOption> departments(UUID schoolId);

  List<DiscountTerms.DiscountRole> discountRoles(UUID schoolId);
}
