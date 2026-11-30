package org.teraschool.teaching.internal;

import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.teaching.api.TeachingConflict;

@Component
class TeacherCourseEligibility {
  private final DSLContext sql;

  TeacherCourseEligibility(DSLContext sql) {
    this.sql = sql;
  }

  /** 学校启用校验后，以同校、有效且明确维护了该课程的教师为准。 */
  Set<UUID> requiredTeachers(UUID school, UUID course) {
    var setting =
        sql.fetchOne("select teacher_course_check from organization.unit where id=?", school);
    if (setting == null || !Boolean.TRUE.equals(setting.get(0, Boolean.class))) return null;
    return sql.fetch(
            "select tc.teacher_id from organization.teacher_curriculum tc"
                + " join organization.teacher t on t.id=tc.teacher_id"
                + " where t.school_id=? and t.active and tc.curriculum_id=?",
            school,
            course)
        .intoSet(row -> row.get("teacher_id", UUID.class));
  }

  void require(UUID school, UUID course, UUID teacher, boolean assigned) {
    if (!assigned) return;
    var eligible = requiredTeachers(school, course);
    if (eligible != null && (teacher == null || !eligible.contains(teacher)))
      throw new TeachingConflict("TEACHER_NOT_QUALIFIED_FOR_COURSE");
  }
}
