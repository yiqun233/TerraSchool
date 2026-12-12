package org.teraschool.approval.api;

import java.time.LocalDate;
import java.util.Locale;
import java.util.UUID;

/**
 * 审批工作台统一筛选。
 *
 * <p>{@code box}：MINE 我的申请 / PENDING 待我审批 / DECIDED 我已审批 / ALL 全量审批单（需 APPROVAL_AUDIT）。
 * 其余条件同时作用于四个工作台：审批类型、状态、申请人登录名、申请时间区间。
 */
public record ApprovalWorkbenchFilter(
    UUID schoolId,
    String box,
    String action,
    String status,
    String applicant,
    LocalDate from,
    LocalDate to,
    int offset,
    int limit) {

  public ApprovalWorkbenchFilter {
    box = box == null || box.isBlank() ? "MINE" : box.strip().toUpperCase(Locale.ROOT);
    if (limit <= 0) limit = 50;
    if (limit > 200) limit = 200;
    if (offset < 0) offset = 0;
  }

  public ApprovalWorkbenchFilter(UUID schoolId, String box) {
    this(schoolId, box, null, null, null, null, null, 0, 50);
  }
}
