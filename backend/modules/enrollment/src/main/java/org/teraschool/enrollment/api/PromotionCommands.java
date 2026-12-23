package org.teraschool.enrollment.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 优惠活动与优惠券的写入口；每个变更都带 {@code requestId}，按指纹幂等。 */
public interface PromotionCommands {
  /** 新建活动；{@code kind=PERCENTAGE} 只取 {@code percentOff}，{@code kind=FIXED} 只取 {@code amountOff}。 */
  record PromotionCreate(
      UUID requestId,
      UUID schoolId,
      String name,
      String kind,
      String percentOff,
      String amountOff,
      String appliesTo,
      String minReceivable,
      LocalDate validFrom,
      LocalDate validTo,
      Integer totalLimit) {}

  /** 编辑活动：只改传入项；{@code status} 用来在草稿/启用/停用之间切换。 */
  record PromotionUpdate(
      UUID requestId,
      String name,
      String kind,
      String percentOff,
      String amountOff,
      String appliesTo,
      String minReceivable,
      LocalDate validFrom,
      LocalDate validTo,
      Integer totalLimit,
      String status,
      Integer expectedVersion,
      UUID predecessor,
      Integer issueLimit) {
    public PromotionUpdate(
        UUID requestId,
        String name,
        String kind,
        String percentOff,
        String amountOff,
        String appliesTo,
        String minReceivable,
        LocalDate validFrom,
        LocalDate validTo,
        Integer totalLimit,
        String status,
        Integer expectedVersion) {
      this(
          requestId,
          name,
          kind,
          percentOff,
          amountOff,
          appliesTo,
          minReceivable,
          validFrom,
          validTo,
          totalLimit,
          status,
          expectedVersion,
          null,
          null);
    }
  }

  /** 批量生成券：1–500 张，可整批指定客户。 */
  record CouponIssue(UUID requestId, Integer quantity, UUID customerId) {}

  record IssuedCodes(List<String> codes) {
    public IssuedCodes {
      codes = List.copyOf(codes);
    }
  }

  /**
   * 选用活动或券核销到报名。
   *
   * <p>传 {@code couponCode} 时按券核销（{@code promotionId} 可省略，给了就必须与券所属活动一致）；否则按活动核销。
   */
  record ApplyPromotion(
      UUID requestId,
      UUID promotionId,
      String couponCode,
      String reason,
      Long expectedVersion,
      UUID approvalId) {
    /** 兼容不经过审批的核销：不传审批单。 */
    public ApplyPromotion(
        UUID requestId, UUID promotionId, String couponCode, String reason, Long expectedVersion) {
      this(requestId, promotionId, couponCode, reason, expectedVersion, null);
    }
  }

  /** 核销结果：优惠额、核销后的应收与规则快照，均为可直接展示的文本。 */
  record RedeemResult(
      String couponCode,
      String discountAmount,
      String netAmount,
      String ruleSnapshot,
      long version) {}

  PromotionQueries.PromotionView create(PromotionCreate command);

  PromotionQueries.PromotionView update(UUID id, PromotionUpdate command);

  IssuedCodes issueCoupons(UUID promotionId, CouponIssue command);

  RedeemResult redeem(UUID enrollmentId, ApplyPromotion command);
}
