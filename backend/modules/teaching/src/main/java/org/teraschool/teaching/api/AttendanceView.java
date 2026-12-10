package org.teraschool.teaching.api;

import java.util.UUID;

/** 已登记考勤及其当时的原因名称快照。 */
public record AttendanceView(
    UUID enrollmentId,
    String status,
    Integer attendedMinutes,
    String reasonCode,
    String reasonLabel) {}
