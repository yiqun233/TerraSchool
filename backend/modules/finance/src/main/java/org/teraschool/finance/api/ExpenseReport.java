package org.teraschool.finance.api;

import java.util.List;

/** 支出明细分页结果：rows 按发生日倒序，total 是过滤条件下的总笔数。 */
public record ExpenseReport(List<ExpenseView> rows, int page, int size, long total) {
  public ExpenseReport {
    rows = rows == null ? List.of() : List.copyOf(rows);
  }
}
