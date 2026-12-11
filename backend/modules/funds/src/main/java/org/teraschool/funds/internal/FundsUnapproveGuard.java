package org.teraschool.funds.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.UnapproveGuard;

/** 反审核前确认没有仍生效的资金占用；撤分配与取消退款由资金用例先完成。 */
@Component
public class FundsUnapproveGuard implements UnapproveGuard {
  private final DSLContext sql;

  public FundsUnapproveGuard(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public void requireUnapprovable(UUID enrollmentId, UUID schoolId) {
    if (sql.fetchOne(
            "select 1 from funds.allocation where enrollment_id=? and status='ACTIVE' limit 1",
            enrollmentId)
        != null) throw new EnrollmentConflict("ENROLLMENT_HAS_ALLOCATION");
    if (sql.fetchOne(
            "select 1 from funds.reservation r join funds.cash_refund c"
                + " on c.tenant_id=r.tenant_id and c.reservation_id=r.id"
                + " where c.enrollment_id=? and r.status='ACTIVE' limit 1",
            enrollmentId)
        != null) throw new EnrollmentConflict("ENROLLMENT_HAS_RESERVATION");
  }
}
