package org.teraschool.approval.api;

import java.util.UUID;

/** 学校级优惠核销审批规则：达到阈值，或命中「指定类型」（券/活动）时先生成审批单。 */
public record PromotionApprovalRuleView(
    UUID schoolId,
    String minDiscountAmount,
    boolean requireCoupon,
    boolean requireCampaign,
    boolean active,
    long version,
    UUID pendingChangeId) {
  public PromotionApprovalRuleView(
      UUID schoolId,
      String minDiscountAmount,
      boolean requireCoupon,
      boolean requireCampaign,
      boolean active,
      long version) {
    this(schoolId, minDiscountAmount, requireCoupon, requireCampaign, active, version, null);
  }
}
