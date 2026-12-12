package org.teraschool.approval.api;

import java.time.LocalDate;
import java.util.UUID;

/** 审批审计查询条件；{@code requestId} 可选，用于单张审批单的事件。 */
public record ApprovalEventFilter(
    UUID schoolId,
    UUID requestId,
    String action,
    LocalDate from,
    LocalDate to,
    int offset,
    int limit) {
  public ApprovalEventFilter {
    if (limit <= 0) limit = 50;
    if (limit > 200) limit = 200;
    if (offset < 0) offset = 0;
  }
}
