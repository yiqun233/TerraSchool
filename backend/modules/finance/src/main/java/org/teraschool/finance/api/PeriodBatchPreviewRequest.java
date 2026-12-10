package org.teraschool.finance.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** 批量锁月预览的学校范围和月份集合。 */
public record PeriodBatchPreviewRequest(List<UUID> schoolIds, List<String> periods) {
  public PeriodBatchPreviewRequest {
    schoolIds = schoolIds == null ? null : Collections.unmodifiableList(new ArrayList<>(schoolIds));
    periods = periods == null ? null : Collections.unmodifiableList(new ArrayList<>(periods));
  }
}
