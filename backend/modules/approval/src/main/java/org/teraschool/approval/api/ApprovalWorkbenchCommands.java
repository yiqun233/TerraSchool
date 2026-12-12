package org.teraschool.approval.api;

import java.util.UUID;

/** 工作台写操作：标记已读与维护优惠审批规则。 */
public interface ApprovalWorkbenchCommands {
  void markRead(UUID requestId);

  PromotionApprovalRuleView upsertPromotionRule(UpsertPromotionApprovalRule command);
}
