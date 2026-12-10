package org.teraschool.enrollment.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.platform.api.BusinessAttachmentOwnerAccess;

/** 报名域的业务附件归属查询；只返回学校身份，不承担报名授权。 */
@Component
class EnrollmentBusinessAttachmentOwnerAccess implements BusinessAttachmentOwnerAccess {
  private final DSLContext sql;

  EnrollmentBusinessAttachmentOwnerAccess(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public boolean supports(Kind kind) {
    return kind == Kind.CONTRACT || kind == Kind.SERVICE_FEE_REFUND;
  }

  @Override
  public Owner resolve(Kind kind, UUID ownerId) {
    if (ownerId == null || !supports(kind)) return null;
    var row =
        kind == Kind.CONTRACT
            ? sql.fetchOne("select school_id from enrollment.contract where id=?", ownerId)
            : sql.fetchOne(
                "select e.school_id from enrollment.service_fee_refund r"
                    + " join enrollment.enrollment e on e.tenant_id=r.tenant_id and e.id=r.enrollment_id"
                    + " where r.id=?",
                ownerId);
    return row == null ? null : new Owner(row.get("school_id", UUID.class));
  }
}
