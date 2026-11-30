package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

public record BatchAttendancePreview(
    List<LessonPreview> lessons, List<BatchLessonOutcome.Skipped> skipped) {
  public record LessonPreview(
      UUID lessonId,
      String lessonDate,
      String startsAt,
      String token,
      int members,
      boolean usesDraft,
      LessonExceptionOperations.LessonAttendancePreview impact) {}
}
