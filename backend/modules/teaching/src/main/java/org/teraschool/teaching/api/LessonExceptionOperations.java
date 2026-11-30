package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/** 已发布课次按绑定版本预览和处理例外。 */
public interface LessonExceptionOperations {
  enum Event {
    LEARNER_TIMELY,
    LEARNER_LATE,
    SCHOOL_CANCEL,
    TEACHER_CANCEL,
    ABSENT,
    LEAVE
  }

  enum CancellationCause {
    LEARNER,
    SCHOOL,
    TEACHER
  }

  record LessonExceptionOutcome(Event event, int chargePercent, boolean makeupAllowed) {}

  record LessonExceptionPolicy(
      String classKind,
      long revision,
      int noticeMinutes,
      boolean canEdit,
      List<LessonExceptionOutcome> outcomes) {}

  record PublishLessonExceptionPolicy(
      Long expectedRevision, Integer noticeMinutes, List<LessonExceptionOutcome> outcomes) {}

  record LessonExceptionEffect(
      UUID enrollmentId,
      String studentName,
      Event event,
      String chargeHours,
      boolean makeupAllowed) {}

  record LessonAttendancePreview(long ruleRevision, List<LessonExceptionEffect> effects) {}

  record LessonCancellationPreview(
      long lessonVersion,
      long ruleRevision,
      Event event,
      String previewToken,
      List<LessonExceptionEffect> effects) {}

  record ConfirmLessonCancellation(
      UUID requestId,
      Long expectedVersion,
      CancellationCause cause,
      String reason,
      String previewToken) {}

  record LessonCancellationResult(
      UUID lessonId,
      long lessonVersion,
      long ruleRevision,
      CancellationCause cause,
      String reason,
      boolean settlementPending,
      List<LessonExceptionEffect> effects) {}

  LessonExceptionPolicy policy(UUID schoolId, String classKind);

  LessonExceptionPolicy publishPolicy(
      UUID schoolId, String classKind, PublishLessonExceptionPolicy command);

  LessonCancellationPreview previewCancellation(UUID lessonId, CancellationCause cause);

  LessonAttendancePreview previewAttendance(UUID lessonId, ConfirmAttendance command);

  LessonCancellationResult cancel(UUID lessonId, ConfirmLessonCancellation command);

  LessonCancellationResult cancellation(UUID lessonId);
}
