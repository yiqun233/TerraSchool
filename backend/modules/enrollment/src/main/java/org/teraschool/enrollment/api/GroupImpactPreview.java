package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/** 成员变动后的分摊影响预览：只计算不落账，供财务判断是否需要重算； 成员的 currentAmount 为现有分摊，nextAmount 为按当前成员重算后的金额。 */
public record GroupImpactPreview(
    UUID paymentId,
    UUID classId,
    String method,
    String methodLabel,
    String paymentAmount,
    String previewToken,
    List<MemberImpact> members) {
  public GroupImpactPreview {
    members = List.copyOf(members);
  }

  public record MemberImpact(
      UUID enrollmentId,
      UUID studentId,
      String studentName,
      String weight,
      String lockedAmount,
      String currentAmount,
      String nextAmount,
      String change,
      boolean newcomer,
      boolean left) {}
}
