package org.teraschool.finance.api;

import java.util.List;
import java.util.UUID;

/** 财务锁月页跨业务域的只读待办预览。 */
public interface PeriodLockPreviewQueries {
  PeriodLockPreview preview(UUID schoolId, String period);

  List<PeriodLockPreview> preview(PeriodBatchPreviewRequest request);
}
