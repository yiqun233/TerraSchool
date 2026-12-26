package org.teraschool.enrollment.api;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * 优惠核销与通用审批引擎（approval 模块）的衔接。
 *
 * <p>由审批模块实现，优惠模块以 {@code @Lazy} 注入，避免 approval → enrollment 的反向依赖成环。 规则按学校配置：优惠额达到阈值，或命中「指定类型」（券核销
 * / 活动核销）时，核销前必须先生成审批单。
 */
public interface PromotionApproval extends DiscountPricing {
  /** 本次核销是否需要审批。 */
  boolean required(
      UUID schoolId,
      UUID enrollmentId,
      UUID promotionId,
      String couponCode,
      BigDecimal discountAmount);

  /** 核销前校验并消耗审批单：必须是 PROMOTION_REDEMPTION 类型、已通过、且与报名/学校/金额/活动/券一致。 驳回或未审批通过的单据不会消耗，券保持未核销。 */
  void consume(
      UUID schoolId,
      UUID enrollmentId,
      BigDecimal discountAmount,
      UUID promotionId,
      String couponCode,
      UUID approvalId);

  /** 查找与本次核销完全匹配、已通过且未使用的审批单，供核销弹窗复用。 */
  UUID approvedApprovalId(
      UUID schoolId,
      UUID enrollmentId,
      BigDecimal discountAmount,
      UUID promotionId,
      String couponCode);
}
