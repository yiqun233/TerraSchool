package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 报名延期申请与应用：按当前有效期顺延，同一报名只允许一条在途申请。
 *
 * <p>应用时消费 {@code ENROLLMENT_DEFER} 审批并只改有效期，不改金额；累计应用次数上限 3 次。
 */
public interface DeferralRequests {
  DeferralView request(UUID enrollmentId, RequestDeferral command);

  DeferralView apply(UUID deferralId, ApplyDeferral command);

  List<DeferralView> deferrals(UUID enrollmentId);

  record RequestDeferral(UUID requestId, String requestedUntil, String reason) {}

  record ApplyDeferral(UUID requestId, UUID approvalId) {}

  record DeferralView(
      UUID id,
      UUID enrollmentId,
      String currentValidUntil,
      String requestedValidUntil,
      String reason,
      String status,
      UUID approvalId,
      UUID requestedBy,
      UUID appliedBy,
      String createdAt,
      String appliedAt) {}
}
