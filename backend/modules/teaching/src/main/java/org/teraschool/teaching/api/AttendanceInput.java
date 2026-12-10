package org.teraschool.teaching.api;

import java.util.UUID;

public record AttendanceInput(
    UUID enrollmentId, String status, Integer attendedMinutes, String reasonCode) {
  public AttendanceInput(UUID enrollmentId, String status, Integer attendedMinutes) {
    this(enrollmentId, status, attendedMinutes, null);
  }

  public AttendanceInput(UUID enrollmentId, String status) {
    this(enrollmentId, status, null, null);
  }
}
