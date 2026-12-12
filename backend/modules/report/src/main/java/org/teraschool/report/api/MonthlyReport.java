package org.teraschool.report.api;

import java.util.List;
import java.util.UUID;

/**
 * 学校月度运营报告。
 *
 * <p>{@code provisional=true} 表示该月尚未定稿，内容是按当前事实实时计算的；定稿后读取的是 report.monthly_report 中保存的快照，{@code
 * status=FINALIZED} 且 {@code provisional=false}。
 */
public record MonthlyReport(
    UUID schoolId,
    String schoolName,
    String period,
    String status,
    boolean provisional,
    String generatedAt,
    String finalizedAt,
    String finalizedBy,
    String finalizedByName,
    List<MonthlyBlock> blocks,
    String note) {}
