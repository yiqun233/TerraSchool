package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 优惠活动与优惠券的只读视图。
 *
 * <p>金额一律返回两位小数文本，日期返回 ISO 文本，未设置的可选项为 {@code null}；券的过期状态按活动有效期实时判定。
 */
public interface PromotionQueries {
  /** 活动视图；{@code usedCount} 取核销记录数，{@code couponCount} 取已生成券数。 */
  record PromotionView(
      UUID id,
      UUID schoolId,
      String name,
      String kind,
      String percentOff,
      String amountOff,
      String appliesTo,
      String minReceivable,
      String validFrom,
      String validTo,
      int totalLimit,
      int usedCount,
      long couponCount,
      long redeemedCouponCount,
      String status,
      int version,
      String createdAt,
      UUID predecessor,
      Integer issueLimit,
      boolean reviewed) {}

  record PromotionPage(List<PromotionView> items) {
    public PromotionPage {
      items = List.copyOf(items);
    }
  }

  /** 券视图；状态含实时判定的 {@code EXPIRED}。 */
  record CouponView(
      UUID id,
      String code,
      String status,
      UUID customerId,
      String customerName,
      String issuedAt,
      String redeemedAt,
      UUID redeemedEnrollmentId) {}

  record CouponPage(List<CouponView> items) {
    public CouponPage {
      items = List.copyOf(items);
    }
  }

  /** 按码查券：带出所属活动的优惠规则，供报名页面确认后再核销。 */
  record CouponLookup(
      UUID campaignId,
      String campaignName,
      String code,
      String status,
      String kind,
      String percentOff,
      String amountOff,
      String appliesTo,
      String minReceivable,
      String validFrom,
      String validTo,
      UUID customerId,
      String customerName) {}

  /** 已核销到该报名的优惠：活动、券、计算基数、优惠额与规则快照。 */
  record RedemptionView(
      UUID id,
      UUID campaignId,
      String campaignName,
      UUID couponId,
      String couponCode,
      String baseAmount,
      String discountAmount,
      String ruleSnapshot,
      String reason,
      String createdAt) {}

  record RedemptionPage(List<RedemptionView> items) {
    public RedemptionPage {
      items = List.copyOf(items);
    }
  }

  /** 可读学校；名称取机构域，读取范围内查不到的学校不出现。 */
  record SchoolOption(UUID id, String name) {}

  record PromotionCapabilities(List<SchoolOption> schools) {
    public PromotionCapabilities {
      schools = List.copyOf(schools);
    }
  }

  /** 本机构可维护学校内的活动列表；{@code status} 为空表示全部。 */
  List<PromotionView> list(UUID schoolId, String status);

  /** 当前账号可读的学校范围，供优惠活动页面切换学校；没有范围时返回空列表。 */
  PromotionCapabilities capabilities();

  /** 某个活动下的券；{@code status} 支持 ISSUED/REDEEMED/VOID/EXPIRED。 */
  List<CouponView> coupons(UUID promotionId, String status);

  /** 按券码查券（全局唯一）；不存在返回 {@code null}。 */
  CouponLookup coupon(String code);

  /** 某个报名已核销的优惠，按时间正序。 */
  List<RedemptionView> redemptions(UUID enrollmentId);

  /** 核销前试算：返回优惠额、应收与是否需要审批；不写入任何数据。 */
  PromotionQuote quote(UUID enrollmentId, QuotePromotion command);
}
