package org.teraschool.teaching.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.UnapproveGuard;

/** 反审核前确认没有进班、课次消费或考勤事实；退班与退课由教务用例先完成。 */
@Component
public class TeachingUnapproveGuard implements UnapproveGuard {
  private final DSLContext sql;

  public TeachingUnapproveGuard(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public void requireUnapprovable(UUID enrollmentId, UUID schoolId) {
    if (sql.fetchOne(
            "select 1 from teaching.enrollment_class where enrollment_id=? and active=true limit 1",
            enrollmentId)
        != null) throw new EnrollmentConflict("ENROLLMENT_IN_CLASS");
    if (sql.fetchOne(
            "select 1 from teaching.consumption where enrollment_id=? limit 1", enrollmentId)
        != null) throw new EnrollmentConflict("ENROLLMENT_HAS_CONSUMPTION");
    if (sql.fetchOne(
            "select 1 from teaching.attendance where enrollment_id=? limit 1", enrollmentId)
        != null) throw new EnrollmentConflict("ENROLLMENT_HAS_CONSUMPTION");
  }
}
