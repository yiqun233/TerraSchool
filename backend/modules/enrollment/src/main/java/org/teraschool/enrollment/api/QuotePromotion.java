package org.teraschool.enrollment.api;

import java.util.UUID;

/** 优惠试算：只传活动/券，不落库，用于核销前预览优惠额并判断是否需要审批。 */
public record QuotePromotion(UUID promotionId, String couponCode) {}
