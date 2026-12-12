package org.teraschool.finance.api;

import java.util.UUID;

/** 收入明细行：一行一笔来源金额，保留报名、学员、来源单据与财务月，便于逐笔对账。 */
public record RevenueDetailRow(
    String category,
    String categoryLabel,
    UUID enrollmentId,
    UUID studentId,
    String studentName,
    String sourceType,
    String sourceTypeLabel,
    UUID sourceId,
    String sourceLabel,
    String financePeriod,
    String occurredOn,
    UUID campusId,
    String campusName,
    UUID classId,
    String className,
    String amount) {}
