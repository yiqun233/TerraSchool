package org.teraschool.funds.internal;

import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.finance.api.PeriodWorkItem;
import org.teraschool.finance.api.PeriodWorkItemsProvider;
import org.teraschool.identity.api.CodedValueScope;
import org.teraschool.identity.api.CurrentActor;

/** 收款域提供锁月前仍有未分配余额的收款数量。 */
@Service
class FundsPeriodWorkItems implements PeriodWorkItemsProvider {
  private final DSLContext sql;
  private final CurrentActor actors;

  FundsPeriodWorkItems(DSLContext sql, CurrentActor actors) {
    this.sql = sql;
    this.actors = actors;
  }

  @Override
  public String requiredAction() {
    return "FUNDS_READ";
  }

  @Override
  public List<PeriodWorkItem> pending(UUID schoolId, YearMonth period) {
    var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
    var query =
        "select count(*) from ("
            + " select r.id,r.amount-coalesce(sum(a.amount) filter (where a.status='ACTIVE'),0) remaining"
            + " from funds.unreversed_receipt r left join funds.allocation a"
            + " on a.tenant_id=r.tenant_id and a.receipt_id=r.id"
            + " where r.school_id=? and r.occurred_on>=? and r.occurred_on<?"
            + " and r.status='CONFIRMED'"
            + codedValueFilter("r.purpose", amountTypes)
            + " group by r.id,r.amount"
            + ") balances where remaining>0";
    var bindings = new java.util.ArrayList<Object>();
    bindings.add(schoolId);
    bindings.add(period.atDay(1));
    bindings.add(period.plusMonths(1).atDay(1));
    if (!amountTypes.unrestricted())
      bindings.addAll(new java.util.TreeSet<>(amountTypes.itemCodes()));
    var count = sql.fetchOne(query, bindings.toArray()).get(0, Long.class);
    return List.of(new PeriodWorkItem("UNALLOCATED_RECEIPTS", "仍有未分配余额的收款", count));
  }

  private static String codedValueFilter(String column, CodedValueScope scope) {
    if (scope.unrestricted()) return "";
    if (scope.itemCodes().isEmpty()) return " and false";
    return " and "
        + column
        + " in ("
        + String.join(",", java.util.Collections.nCopies(scope.itemCodes().size(), "?"))
        + ")";
  }
}
