package org.teraschool.organization.internal;

import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.TeacherQualificationProjection;
import org.teraschool.organization.api.TeacherQualificationProjection.FutureLessons;
import org.teraschool.organization.api.TeacherShareReferenceCheck;

/** 教师停用预览；服务端写入时在教师行锁内重新计算未来课次。 */
@Component
class TeacherLifecycleImpactSupport {
  private final List<TeacherQualificationProjection> projections;
  private final DSLContext sql;
  private final List<TeacherShareReferenceCheck> shareReferences;

  TeacherLifecycleImpactSupport(
      List<TeacherQualificationProjection> projections,
      DSLContext sql,
      List<TeacherShareReferenceCheck> shareReferences) {
    this.projections = projections;
    this.sql = sql;
    this.shareReferences = List.copyOf(shareReferences);
  }

  record Impact(
      UUID schoolId,
      UUID teacherId,
      long version,
      boolean currentActive,
      boolean targetActive,
      FutureLessons lessons) {}

  Impact compute(
      UUID schoolId, UUID teacherId, long version, boolean currentActive, boolean targetActive) {
    FutureLessons lessons = new FutureLessons(List.of(), 0, null);
    if (currentActive && !targetActive) {
      if (projections.isEmpty()) throw new IllegalStateException("缺少教师停用未来课次投影");
      lessons = projections.getFirst().futureAssignedToTeacher(schoolId, teacherId);
      long sharedCount = 0;
      var targets =
          sql.fetch(
              "select target_school_id from organization.teacher_school_share"
                  + " where teacher_id=? and owner_school_id=?",
              teacherId,
              schoolId);
      for (var target : targets) {
        UUID targetSchoolId = target.get("target_school_id", UUID.class);
        sharedCount +=
            shareReferences.stream()
                .mapToLong(check -> check.futureAssignedLessons(teacherId, targetSchoolId))
                .sum();
      }
      if (sharedCount > 0) {
        lessons =
            new FutureLessons(
                lessons.items(),
                lessons.total() + sharedCount,
                String.valueOf(lessons.digest()) + ":shared=" + sharedCount);
      }
    }
    return new Impact(schoolId, teacherId, version, currentActive, targetActive, lessons);
  }
}
