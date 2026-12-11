package org.teraschool.teaching.api;

import java.util.List;

/** 未进班监控分页；summary 覆盖筛选后的全量，不只是当前页。 */
public record UnassignedEnrollmentPage(
    UnassignedSummary summary,
    List<UnassignedEnrollmentRow> items,
    int page,
    int size,
    long total) {
  public UnassignedEnrollmentPage {
    items = List.copyOf(items);
  }
}
