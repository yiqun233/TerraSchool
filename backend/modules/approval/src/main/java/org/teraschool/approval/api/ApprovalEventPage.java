package org.teraschool.approval.api;

import java.util.List;

/** 审批审计事件分页结果。 */
public record ApprovalEventPage(List<ApprovalEventRow> items, long total, int offset, int limit) {
  public ApprovalEventPage {
    items = List.copyOf(items);
  }
}
