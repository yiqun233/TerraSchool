package org.teraschool.teaching.api;

import java.util.UUID;

/**
 * 单条考勤登记。
 *
 * <p>{@code source} 是考勤来源：ADMIN（管理员/教务登记）、MANUAL（他人代签，含教师代登记）、DEVICE（设备签到，本批只预留枚举，写入即拒）。 为空按 ADMIN
 * 处理，便于既有调用方保持语义。
 */
public record AttendanceInput(
    UUID enrollmentId, String status, Integer attendedMinutes, String reasonCode, String source) {
  public AttendanceInput(
      UUID enrollmentId, String status, Integer attendedMinutes, String reasonCode) {
    this(enrollmentId, status, attendedMinutes, reasonCode, null);
  }

  public AttendanceInput(UUID enrollmentId, String status, Integer attendedMinutes) {
    this(enrollmentId, status, attendedMinutes, null, null);
  }

  public AttendanceInput(UUID enrollmentId, String status) {
    this(enrollmentId, status, null, null, null);
  }
}
