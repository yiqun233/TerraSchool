package org.teraschool.admissions.api;

import java.time.LocalDate;
import java.util.UUID;

/** 试听申请单：状态镜像审批结果，转预约后 bookingId 非空。 */
public record TrialRequest(
    UUID id,
    UUID schoolId,
    UUID customerId,
    String customerName,
    UUID trialCourseId,
    String courseName,
    LocalDate preferredDate,
    String preferredTimeNote,
    String note,
    String status,
    UUID approvalId,
    UUID bookingId,
    UUID requestedBy,
    String createdAt,
    long version) {}
