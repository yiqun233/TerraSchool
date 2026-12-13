package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 报名停课登记：按报名维度登记停课窗口，审批通过后生效并顺延有效期。
 *
 * <p>停课生效期间该报名的出勤登记与课消被冻结（teaching 侧通过 {@link EnrollmentAccess#suspensionOn} 校验）；
 * 提前复课时按实际停课天数收缩顺延，并把顺延前后的有效期一并留痕。
 */
public interface SuspensionRequests {
  SuspensionView request(UUID enrollmentId, RequestSuspension command);

  SuspensionView apply(UUID suspensionId, ApplySuspension command);

  SuspensionView resume(UUID suspensionId, ResumeSuspension command);

  /** 撤销尚未生效的停课登记：审批被驳回或登记有误时释放该报名的在途停课。 */
  SuspensionView cancel(UUID suspensionId, CancelSuspension command);

  List<SuspensionView> suspensions(UUID enrollmentId);

  record RequestSuspension(
      UUID requestId,
      String suspendFrom,
      String plannedResumeOn,
      String reasonKind,
      String reason) {}

  record ApplySuspension(UUID requestId, UUID approvalId) {}

  record ResumeSuspension(UUID requestId, String resumedOn) {}

  record CancelSuspension(UUID requestId, String reason) {}

  record SuspensionView(
      UUID id,
      UUID enrollmentId,
      String suspendFrom,
      String plannedResumeOn,
      String resumedOn,
      String reasonKind,
      String reason,
      String status,
      UUID approvalId,
      String validUntilBefore,
      String validUntilAfter,
      int extensionDays,
      UUID requestedBy,
      UUID appliedBy,
      String appliedAt,
      UUID resumedBy,
      String resumedAt,
      String createdAt) {}
}
