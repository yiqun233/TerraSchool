package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

public interface ReceiptReviewQueries {
  List<ReceiptReviewSummary> summaries(UUID schoolId, String from, String to);

  List<ReceiptReviewDetail> details(UUID schoolId, String from, String to);

  /** 审核台 CSV 导出（UTF-8 BOM），导出写审计。mode 为 SUMMARY 或 DETAIL。 */
  String exportCsv(UUID schoolId, String from, String to, String mode);
}
