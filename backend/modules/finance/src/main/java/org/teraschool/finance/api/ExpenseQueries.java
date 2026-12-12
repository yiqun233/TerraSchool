package org.teraschool.finance.api;

import java.util.UUID;

/**
 * 成本与支出查询（H13-01）：明细分页、汇总维度统计与导出。
 *
 * <p>汇总只统计 RECORDED 状态；作废单保留原单但不再计入统计。日期区间按 occurred_on（发生日）闭区间。
 */
public interface ExpenseQueries {

  /** 支出明细：page 从 0 开始，size 上限 100；status 为空时返回全部状态。 */
  ExpenseReport expenses(
      UUID schoolId,
      String from,
      String to,
      String status,
      String category,
      UUID campusId,
      int page,
      int size);

  /** 汇总：groupBy 取 CATEGORY / MONTH / CAMPUS。 */
  ExpenseSummary summary(UUID schoolId, String from, String to, String groupBy);

  /** 导出 CSV：只导出 RECORDED 明细，超过 5000 行时报 EXPORT_LIMIT_EXCEEDED。 */
  String exportCsv(
      UUID schoolId,
      String from,
      String to,
      String status,
      String category,
      UUID campusId);
}
