package org.teraschool.enrollment.api;

import java.util.UUID;

/**
 * 优惠试算结果：与核销使用同一套校验与计算规则；{@code approvalRequired} 表示按学校规则需先审批， {@code approvedApprovalId}
 * 是已通过且未使用的审批单（可直接用于本次核销）。
 */
public record PromotionQuote(
    UUID promotionId,
    String couponCode,
    UUID campaignId,
    String campaignName,
    String baseAmount,
    String discountAmount,
    String netAmount,
    String ruleSnapshot,
    boolean approvalRequired,
    UUID approvedApprovalId) {}
