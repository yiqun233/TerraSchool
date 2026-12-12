package org.teraschool.finance.api;

import java.util.List;
import java.util.UUID;

/** 班级收入：按学费/服务费/团培分摊/更正差额四类汇总，并给出逐笔明细。 */
public record ClassRevenueReport(
    UUID schoolId,
    UUID classId,
    String className,
    String from,
    String to,
    long count,
    String total,
    List<RevenueCategory> categories,
    List<RevenueDetailRow> details) {}
