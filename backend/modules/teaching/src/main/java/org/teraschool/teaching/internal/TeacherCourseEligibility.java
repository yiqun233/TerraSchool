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

  /** 学校启用校验后，以本校或共享到本校、有效且明确维护了本校课程的教师为准。 */
  Set<UUID> requiredTeachers(UUID school, UUID course) {
    var setting =
        sql.fetchOne("select teacher_course_check from organization.unit where id=?", school);
    if (setting == null || !Boolean.TRUE.equals(setting.get(0, Boolean.class))) return null;
    return sql.fetch(
            "select tc.teacher_id from organization.teacher_curriculum tc"
                + " join organization.teacher t on t.id=tc.teacher_id"
                + " where t.school_id=? and t.active and tc.curriculum_id=?"
                + " union select stc.teacher_id from organization.teacher_school_curriculum stc"
                + " join organization.teacher_school_share s on s.tenant_id=stc.tenant_id"
                + " and s.teacher_id=stc.teacher_id and s.target_school_id=stc.target_school_id"
                + " join organization.teacher t on t.id=stc.teacher_id"
                + " where stc.target_school_id=? and t.active and stc.curriculum_id=?",
            school,
            course,
            school,
            course)
        .intoSet(row -> row.get("teacher_id", UUID.class));
  }

  void require(UUID school, UUID course, UUID teacher, boolean assigned) {
    if (!assigned) return;
    if (teacher != null) {
      // 与组织侧教师资质 FOR UPDATE 使用同一教师行锁：先校验的排课保持 KEY SHARE 到事务提交；
      // 资质修改先提交时，排课再读当前关系并拒绝。不能只依赖写入课次时的外键锁，否则会在校验后才阻塞。
      sql.fetchOne("select id from organization.teacher where id=? for key share", teacher);
    }
    if (assigned
        && teacher != null
        && !sql.fetchExists(
            sql.selectOne()
                .from("organization.teacher t")
                .where(
                    "t.id=? and t.active and (t.school_id=? or exists (select 1"
                        + " from organization.teacher_school_share s where s.teacher_id=t.id"
                        + " and s.target_school_id=?))",
                    teacher,
                    school,
                    school))) throw new TeachingConflict("RESOURCE_NOT_IN_SCHOOL");
    var eligible = requiredTeachers(school, course);
    if (eligible != null && (teacher == null || !eligible.contains(teacher)))
      throw new TeachingConflict("TEACHER_NOT_QUALIFIED_FOR_COURSE");
  }
}
