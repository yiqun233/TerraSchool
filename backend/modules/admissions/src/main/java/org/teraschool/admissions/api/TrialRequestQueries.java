package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface TrialRequestQueries {
  /** 本校试听申请列表；status 为空表示全部，按提交时间倒序。 */
  List<TrialRequest> list(UUID schoolId, String status);

  TrialRequest detail(UUID id);
}
