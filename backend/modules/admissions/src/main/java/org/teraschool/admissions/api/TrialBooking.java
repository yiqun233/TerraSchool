package org.teraschool.admissions.api;

import java.util.UUID;

/**
 * 试听预约视图。
 *
 * <p>scheduledAt 是带偏移的 ISO 时间串（Asia/Shanghai 归一后输出）；advisorName 由组织模块解析，查不到时为 null。
 */
public record TrialBooking(
    UUID id,
    UUID schoolId,
    UUID customerId,
    String customerName,
    long customerVersion,
    UUID trialCourseId,
    String courseName,
    String scheduledAt,
    UUID advisorId,
    String advisorName,
    String status,
    String resultNote,
    UUID enrollmentId,
    long version) {}
