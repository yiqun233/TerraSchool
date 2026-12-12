package org.teraschool.finance.api;

import java.util.List;
import java.util.UUID;

/** 学校收入：汇总卡片 + 分组小计 + 下钻明细；未进班的收入落在「未分班」，无校区落在「未分校区」。 */
public record SchoolRevenueReport(
    UUID schoolId,
    String from,
    String to,
    String groupBy,
    long count,
    String total,
    List<RevenueCategory> categories,
    List<SchoolRevenueGroup> groups,
    List<RevenueDetailRow> details) {}
