package org.teraschool.funds.internal;

import java.math.BigDecimal;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.enrollment.api.EnrollmentPaymentEvidence;

@Component
class PaymentEvidence implements EnrollmentPaymentEvidence {
  private final DSLContext sql;

  PaymentEvidence(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public BigDecimal allocated(UUID enrollmentId) {
    return sql.fetchOne(
            "select coalesce(sum(a.amount),0) from funds.allocation a"
                + " join funds.receipt r on r.tenant_id=a.tenant_id and r.id=a.receipt_id"
                + " where a.enrollment_id=? and a.status='ACTIVE' and r.status='CONFIRMED'",
            enrollmentId)
        .get(0, BigDecimal.class);
  }

  @Override
  public BigDecimal unallocatedDeposit(UUID enrollmentId) {
    return sql.fetchOne(
            "select coalesce(sum(least(d.available,greatest(0,"
                + " coalesce((select sum(e.amount) from funds.account_entry e"
                + " where e.student_id=d.student_id),0)"
                + " - coalesce((select sum(z.amount) from funds.reservation z"
                + " where z.student_id=d.student_id and z.status='ACTIVE'),0)))),0)"
                + " from (select r.student_id,sum(greatest(0,r.amount"
                + " - coalesce((select sum(a.amount) from funds.allocation a"
                + " where a.tenant_id=r.tenant_id and a.receipt_id=r.id and a.status='ACTIVE'),0)"
                + " - coalesce((select sum(f.amount) from funds.cash_refund f"
                + " where f.tenant_id=r.tenant_id and f.source_receipt_id=r.id"
                + " and f.status in ('PREPARED','PAID')),0))) as available"
                + " from funds.receipt r where r.intended_enrollment_id=? and r.purpose='DEPOSIT'"
                + " and r.status='CONFIRMED' group by r.student_id) d",
            enrollmentId)
        .get(0, BigDecimal.class);
  }
}
