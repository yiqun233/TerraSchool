package org.teraschool.approval.api;

import java.util.UUID;

/** 审批中心工作台、全量查询、时间线与审计查询。 */
public interface ApprovalWorkbenchQueries {
  ApprovalWorkbenchPage workbench(ApprovalWorkbenchFilter filter);

  java.util.List<String> coverageWarnings(UUID schoolId);

  ApprovalTimeline timeline(UUID requestId);

  ApprovalUnread unread();

  PromotionApprovalRuleView promotionRule(UUID schoolId);

  ApprovalEventPage events(ApprovalEventFilter filter);

  String exportRequests(ApprovalWorkbenchFilter filter);

  String exportEvents(ApprovalEventFilter filter);
}
