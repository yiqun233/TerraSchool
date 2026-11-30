package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/** 已结算考勤的更正和取消扣课的冲回由教务申请、财务复核。 */
public interface LessonCorrections {
  record CorrectionMember(
      UUID enrollmentId, String studentName, String status, Integer attendedMinutes) {}

  record PreviewLessonCorrection(
      Long expectedVersion, UUID enrollmentId, String status, Integer attendedMinutes) {}

  record LessonCorrectionPreview(
      long lessonVersion,
      String previewToken,
      String period,
      boolean periodLocked,
      long ruleRevision,
      String pricingSource,
      String beforeStatus,
      Integer beforeMinutes,
      String afterStatus,
      Integer afterMinutes,
      String beforeHours,
      String afterHours,
      String beforeAmount,
      String afterAmount,
      boolean beforeMakeup,
      boolean afterMakeup,
      String hoursDelta,
      String amountDelta) {}

  record RequestLessonCorrection(
      UUID requestId, PreviewLessonCorrection change, String previewToken, String reason) {}

  enum ReviewAction {
    APPROVE,
    REJECT
  }

  record ReviewLessonCorrection(ReviewAction action, String reason) {}

  record LessonCorrectionEntry(
      UUID id,
      UUID enrollmentId,
      String studentName,
      String status,
      String requestReason,
      String reviewReason,
      UUID requestedBy,
      UUID reviewedBy,
      String submittedAt,
      String reviewedAt,
      boolean canReview,
      LessonCorrectionPreview impact) {}

  record LessonCorrectionContext(
      boolean canRequest,
      boolean cancelled,
      long lessonVersion,
      List<CorrectionMember> members,
      List<LessonCorrectionEntry> history) {}

  record PendingLessonCorrection(
      UUID id,
      UUID lessonId,
      String className,
      String lessonDate,
      String startsAt,
      String studentName,
      String reason,
      String hoursDelta,
      String amountDelta,
      String period,
      boolean periodLocked) {}

  LessonCorrectionContext context(UUID lessonId);

  List<PendingLessonCorrection> pending(UUID schoolId);

  LessonCorrectionPreview preview(UUID lessonId, PreviewLessonCorrection command);

  LessonCorrectionEntry request(UUID lessonId, RequestLessonCorrection command);

  LessonCorrectionEntry review(UUID lessonId, UUID requestId, ReviewLessonCorrection command);
}
