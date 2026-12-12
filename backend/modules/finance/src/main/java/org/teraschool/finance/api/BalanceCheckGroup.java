package org.teraschool.finance.api;

/** 差异分组小计：dimension 取 SETTLEMENT_MODE 或 CAMPUS，只统计有差异的报名。 */
public record BalanceCheckGroup(
    String dimension,
    String key,
    String label,
    long rowCount,
    String fundDifferenceAmount,
    String hoursDifference) {}
