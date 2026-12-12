package org.teraschool.report.api;

/**
 * 月度报告的一个指标：本月值、上月值、差额与环比。
 *
 * <p>数值统一以字符串返回，金额固定两位小数、比率固定两位小数且不带百分号；{@code changeRate} 在上月为 0 或无上月口径时为 {@code
 * null}，由前端显示为「—」，避免用 0 或无穷大掩盖无基数的事实。
 */
public record MonthlyMetric(
    String key,
    String label,
    String value,
    String previous,
    String change,
    String changeRate,
    String unit) {}
