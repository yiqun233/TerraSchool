package org.teraschool.teaching.api;

import java.util.UUID;

/** 预进班记录视图；同一报名同一时刻只有一条 PENDING。 */
public record PreassignmentView(
    UUID id,
    UUID enrollmentId,
    String studentName,
    UUID classId,
    String className,
    String note,
    String status,
    long version,
    String createdAt,
    String confirmedAt,
    String canceledAt) {}
