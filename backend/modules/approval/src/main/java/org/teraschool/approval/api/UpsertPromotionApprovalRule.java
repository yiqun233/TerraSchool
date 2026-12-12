package org.teraschool.approval.api;

import java.util.UUID;

/** 维护优惠核销审批规则；字段为空时保留原值。 */
public record UpsertPromotionApprovalRule(
    UUID schoolId,
    String minDiscountAmount,
    Boolean requireCoupon,
    Boolean requireCampaign,
    Boolean active,
    Long expectedVersion) {}
