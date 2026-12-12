package org.teraschool.report.api;

import java.util.List;

/** 月度报告的一个内容块（招生、报名与收款、退费、成本支出、课消、教师课时）。 */
public record MonthlyBlock(String key, String label, List<MonthlyMetric> metrics, String note) {}
