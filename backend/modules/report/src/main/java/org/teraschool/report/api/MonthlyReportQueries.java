package org.teraschool.report.api;

import java.util.UUID;

/**
 * K03-01 月度运营报告：实时预览、定稿快照与 CSV 导出。
 *
 * <p>预览需要 {@code REPORT_READ}，定稿需要 {@code REPORT_MONTHLY_FINALIZE}，导出需要 {@code
 * REPORT_EXPORT}，均按学校生效；定稿后的快照不再随后续业务变化改写。
 */
public interface MonthlyReportQueries {
  /** 指定月份的报告；已有定稿快照时返回快照，否则实时计算并标记 provisional。 */
  MonthlyReport monthly(UUID schoolId, String period);

  /** 定稿并保存快照；{@code requestId} 幂等，同一请求重放返回同一份快照。 */
  MonthlyReport finalizeMonthly(UUID schoolId, String period, UUID requestId);

  /** 导出报告指标为 CSV；已定稿的月份导出快照，否则导出实时口径。 */
  String exportMonthlyCsv(UUID schoolId, String period);
}
