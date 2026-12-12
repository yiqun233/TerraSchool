package org.teraschool.enrollment.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentReviewGuard;

/** 报名域对“撤销审核”的阻断：已有报名就说明档案曾被受理，不能退回未审核。 */
@Service
class EnrollmentStudentReviewGuard implements StudentReviewGuard {
  private final DSLContext sql;

  EnrollmentStudentReviewGuard(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public String blockReason(UUID studentId) {
    if (studentId == null) return null;
    return sql.fetchExists(
            sql.selectOne().from("enrollment.enrollment").where("student_id=?", studentId))
        ? "ENROLLMENT_HISTORY"
        : null;
  }
}
