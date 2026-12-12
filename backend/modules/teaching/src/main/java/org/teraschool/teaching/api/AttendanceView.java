package org.teraschool.teaching.api;

import java.util.UUID;

/** 已登记考勤及其当时的原因名称快照、来源与登记操作人。 */
public record AttendanceView(
    UUID enrollmentId,
    String status,
    Integer attendedMinutes,
    String reasonCode,
    String reasonLabel,
    /** ADMIN / MANUAL / DEVICE。 */
    String source,
    /** 登记操作人账号；历史数据或系统写入为空。 */
    UUID recordedBy,
    /** 登记操作人登录名，便于界面直接展示“谁代的签”。 */
    String recordedByLogin) {}
