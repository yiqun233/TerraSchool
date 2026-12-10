package org.teraschool.funds.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.platform.api.BusinessAttachmentOwnerAccess;

/** 资金域的业务附件归属查询；只返回学校身份，不承担退款或收款授权。 */
@Component
class FundsBusinessAttachmentOwnerAccess implements BusinessAttachmentOwnerAccess {
  private final DSLContext sql;

  FundsBusinessAttachmentOwnerAccess(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public boolean supports(Kind kind) {
    return kind == Kind.RECEIPT || kind == Kind.CASH_REFUND;
  }

  @Override
  public Owner resolve(Kind kind, UUID ownerId) {
    return resolve(kind, ownerId, false);
  }

  @Override
  public Owner resolve(Kind kind, UUID ownerId, boolean write) {
    if (ownerId == null || !supports(kind)) return null;
    var row =
        sql.fetchOne(
            "select school_id"
                + (kind == Kind.RECEIPT ? ",status" : "")
                + " from "
                + (kind == Kind.RECEIPT ? "funds.receipt" : "funds.cash_refund")
                + " where id=?",
            ownerId);
    if (row == null) return null;
    // 作废是收据的终态：既有附件仍可查看留档，但不能再新增、替换或移除凭证。
    if (write && kind == Kind.RECEIPT && "VOIDED".equals(row.get("status", String.class)))
      return null;
    return new Owner(row.get("school_id", UUID.class));
  }
}
