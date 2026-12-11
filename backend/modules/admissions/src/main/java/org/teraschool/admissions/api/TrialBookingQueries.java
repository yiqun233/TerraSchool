package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface TrialBookingQueries {
  /** 本校预约列表；from/to 是 YYYY-MM-DD（含端点，按 Asia/Shanghai 自然日），status 为空表示全部。 */
  List<TrialBooking> list(UUID schoolId, String from, String to, String status);

  TrialBooking detail(UUID id);
}
