package org.teraschool.finance.api;

import java.util.List;

/** 批量期间操作结果，允许不同学校月份分别成功或失败。 */
public record PeriodBatchResult(int succeeded, int failed, List<PeriodBatchItem> items) {
  public PeriodBatchResult {
    items = List.copyOf(items);
  }
}
