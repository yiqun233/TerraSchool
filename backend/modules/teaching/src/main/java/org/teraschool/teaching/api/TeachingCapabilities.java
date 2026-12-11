package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

public record TeachingCapabilities(
    boolean canRead,
    boolean canReadMySchedule,
    boolean canMaintain,
    boolean canRecordAttendance,
    boolean canCloseLesson,
    boolean canReview,
    boolean canLifecycle,
    boolean canCopy,
    List<TeachingSchoolOption> schools) {
  public TeachingCapabilities {
    schools = List.copyOf(schools);
  }

  public record TeachingSchoolOption(
      UUID id,
      String name,
      boolean maintainable,
      boolean canRecordAttendance,
      boolean canCloseLesson) {}
}
