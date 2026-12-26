package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

/** 审批类型与节点配置的能力范围：查看、维护、预览分别授权，学校清单取三者并集。 */
public record ApprovalConfigCapabilities(
    boolean canRead, boolean canManage, boolean canPreview, List<School> schools) {
  public ApprovalConfigCapabilities {
    schools = List.copyOf(schools);
  }

  public record School(
      UUID id,
      String name,
      boolean canManage,
      boolean canPreview,
      boolean canReview,
      boolean canPublish) {}
}
