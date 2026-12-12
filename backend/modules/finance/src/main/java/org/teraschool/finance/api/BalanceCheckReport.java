package org.teraschool.finance.api;

import java.util.List;

/** 对账报表：summary 是全校区间汇总（不受分页影响），rows 是差异明细分页，两个分组块按结算方式与校区小计。 */
public record BalanceCheckReport(
    BalanceCheckSummary summary,
    List<BalanceCheckRow> rows,
    int page,
    int size,
    long total,
    List<BalanceCheckGroup> settlementModeGroups,
    List<BalanceCheckGroup> campusGroups) {
  public BalanceCheckReport {
    rows = List.copyOf(rows);
    settlementModeGroups = List.copyOf(settlementModeGroups);
    campusGroups = List.copyOf(campusGroups);
  }
}
