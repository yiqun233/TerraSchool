package org.teraschool.finance.api;

/** 收入类别小计：代码固定为 TUITION/SERVICE_FEE/GROUP_TRAINING/CORRECTION，标签为中文口径名。 */
public record RevenueCategory(String code, String label, long count, String amount) {}
