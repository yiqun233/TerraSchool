package org.teraschool.finance.api;

import java.util.List;

/** 学校收入分组小计：groupBy 为 MONTH、CAMPUS 或 CLASS，key 为月份、校区标识或班级路径。 */
public record SchoolRevenueGroup(
    String key,
    String label,
    long count,
    String total,
    List<RevenueCategory> categories) {}