package org.teraschool.finance.api;

import java.util.List;
import java.util.UUID;

/** 支出汇总：按类别、月份或校区归集，lines 的 key 是原始维度值，label 是展示名。 */
public record ExpenseSummary(
    UUID schoolId,
    String from,
    String to,
    String groupBy,
    List<ExpenseSummaryLine> lines,
    String total,
    long count) {

  public ExpenseSummary {
    lines = lines == null ? List.of() : List.copyOf(lines);
  }

  /** 单行汇总：key 维度值（类别码/YYYY-MM/校区 ID 或空串），label 中文名，amount 两位小数字符串。 */
  public record ExpenseSummaryLine(String key, String label, String amount, long count) {
  }
}
