package org.teraschool.teaching.internal;

import java.time.LocalDateTime;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.TeacherShareReferenceCheck;

/** 组织模块只依赖此计数契约；课次与课程资格判断留在教务模块。 */
@Component
public class TeachingTeacherShareReferenceCheck implements TeacherShareReferenceCheck {
  private final DSLContext sql;
  private final TeachingClock clock;

  public TeachingTeacherShareReferenceCheck(DSLContext sql, TeachingClock clock) {
    this.sql = sql;
    this.clock = clock;
  }

  @Override
  public long futureAssignedLessons(UUID teacherId, UUID targetSchoolId) {
    LocalDateTime now = clock.now();
    return sql.fetchOne(
            "select count(*) from teaching.lesson l join teaching.class c on c.tenant_id=l.tenant_id"
                + " and c.id=l.class_id where c.school_id=? and l.teacher_id=?"
                + " and l.status in ('DRAFT','PUBLISHED')"
                + " and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))",
            targetSchoolId,
            teacherId,
            now.toLocalDate(),
            now.toLocalDate(),
            now.toLocalTime())
        .get(0, Long.class);
  }

  @Override
  public long futureUnqualifiedLessons(
      UUID teacherId, UUID targetSchoolId, UUID removedCurriculumId) {
    LocalDateTime now = clock.now();
    return sql.fetchOne(
            "select count(*) from teaching.lesson l join teaching.class c on c.tenant_id=l.tenant_id"
                + " and c.id=l.class_id where c.school_id=? and l.teacher_id=? and l.curriculum_id=?"
                + " and l.status in ('DRAFT','PUBLISHED')"
                + " and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))",
            targetSchoolId,
            teacherId,
            removedCurriculumId,
            now.toLocalDate(),
            now.toLocalDate(),
            now.toLocalTime())
        .get(0, Long.class);
  }
}
