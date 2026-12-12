package org.teraschool.finance.api;

import java.util.UUID;

/** 收入下钻报表：班级收入与学校收入共用一套口径，金额为按来源分摊后的收入额而不是收款单金额。 */
public interface RevenueReportQueries {
  /** 班级收入：学费/服务费按收款分配到报名并按价费比例拆分，团培按分摊额，更正差额按课次更正净差。 */
  ClassRevenueReport classRevenue(UUID schoolId, UUID classId, String from, String to);

  /** 学校收入汇总并下钻到班级；groupBy 为 MONTH、CAMPUS 或 CLASS。 */
  SchoolRevenueReport schoolRevenue(UUID schoolId, String from, String to, String groupBy);

  /** 班级收入 CSV（UTF-8 BOM + 中文表头 + 合计行），导出写审计。 */
  String exportClassRevenueCsv(UUID schoolId, UUID classId, String from, String to);

  /** 学校收入 CSV（UTF-8 BOM + 中文表头 + 合计行），导出写审计。 */
  String exportSchoolRevenueCsv(UUID schoolId, String from, String to, String groupBy);
}
