package org.teraschool.finance.api;

import java.util.UUID;

/**
 * 差额台账行：金额与课时为十进制字符串，日期为展示字符串。
 *
 * <p>{@code period} 是应回记的原财务月；{@code status} 为 PENDING/APPROVED/WRITTEN_OFF。
 */
public record DifferenceView(
    UUID id,
    UUID schoolId,
    String sourceType,
    UUID sourceId,
    UUID enrollmentId,
    UUID classId,
    String period,
    String amountDelta,
    String hoursDelta,
    String status,
    String reason,
    String reviewReason,
    String reviewedAt,
    String createdAt,
    long version) {}
