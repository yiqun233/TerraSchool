package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/** 在同校同课程的已发布班课中，为原课学员预约一次借班补课。 */
public interface GuestMakeup {
  record GuestMakeupLesson(
      UUID lessonId, String className, String lessonDate, String startsAt, String endsAt) {}

  record GuestMakeupOptions(
      List<ClassMemberView> eligibleMembers, List<GuestMakeupLesson> lessons) {}

  record ScheduleGuestMakeup(
      UUID requestId, UUID targetLessonId, UUID enrollmentId, String reason) {}

  record GuestMakeupReservation(UUID sourceLessonId, UUID targetLessonId, UUID enrollmentId) {}

  GuestMakeupOptions options(UUID sourceLessonId);

  GuestMakeupReservation schedule(UUID sourceLessonId, ScheduleGuestMakeup command);
}
