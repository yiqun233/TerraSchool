package org.teraschool.finance.api;

import java.util.List;

/** 单个学校月份的锁定前状态和可见待办汇总。 */
public record PeriodLockPreview(PeriodView period, List<PeriodWorkItem> pendingWork) {
  public PeriodLockPreview {
    pendingWork = List.copyOf(pendingWork);
  }
}
