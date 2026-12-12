package org.teraschool.approval.api;

import java.util.List;

/** 审批工作台分页结果。 */
public record ApprovalWorkbenchPage(
    List<ApprovalWorkbenchRow> items, long total, int offset, int limit) {
  public ApprovalWorkbenchPage {
    items = List.copyOf(items);
  }
}
