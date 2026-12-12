package org.teraschool.report.api;

import java.util.UUID;

/**
 * K05-01 销售额与业务构成：按学校、校区、月份、产品、课程顾问五个维度汇总收款与退款。
 *
 * <p>查看需要 {@code REPORT_READ}，导出需要 {@code REPORT_EXPORT}，均按学校生效。
 */
public interface SalesReportQueries {
  /** {@code groupBy} 取 SCHOOL、CAMPUS、MONTH、PRODUCT 或 CONSULTANT，默认 SCHOOL。 */
  SalesReport sales(UUID schoolId, String from, String to, String groupBy);

  /** 导出分组汇总为 CSV，超过 5000 行按既有导出上限拒绝。 */
  String exportSalesCsv(UUID schoolId, String from, String to, String groupBy);
}
