package org.teraschool.admissions.api;

import java.util.UUID;

/** 试听课程：隶属单个校区，容量与时长在维护时固定，跨校不可见。 */
public record TrialCourse(
    UUID id,
    UUID schoolId,
    String name,
    String subject,
    int durationMinutes,
    int capacity,
    String status,
    long version) {}
