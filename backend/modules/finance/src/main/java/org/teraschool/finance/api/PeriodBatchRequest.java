package org.teraschool.finance.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 一次提交多个学校月份；每项独立返回结果。 */
public record PeriodBatchRequest(String reason, List<PeriodTarget> items) {
  public PeriodBatchRequest {
    items = items == null ? null : Collections.unmodifiableList(new ArrayList<>(items));
  }
}
