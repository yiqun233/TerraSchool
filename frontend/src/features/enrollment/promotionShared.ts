import type { components } from "../../shared/generated/api";

/** 优惠活动与优惠券的对外视图类型（由后端 openapi 生成）。 */
export type PromotionView = components["schemas"]["PromotionView"];
export type CouponView = components["schemas"]["CouponView"];
export type CouponLookup = components["schemas"]["CouponLookup"];
export type RedemptionView = components["schemas"]["RedemptionView"];
export type PromotionCapabilities =
  components["schemas"]["PromotionCapabilities"];
export type PromotionSchoolOption = components["schemas"]["SchoolOption"];

export const KIND_LABEL: Record<string, string> = {
  PERCENTAGE: "百分比折扣",
  FIXED: "固定立减",
};

export const APPLIES_LABEL: Record<string, string> = {
  TUITION: "学费",
  SERVICE_FEE: "服务费",
  ALL: "全部收费项",
};

export const PROMOTION_STATUS_LABEL: Record<string, string> = {
  DRAFT: "草稿",
  ACTIVE: "启用",
  DISABLED: "停用",
};

export const PROMOTION_STATUS_TONE: Record<string, "ok" | "warn" | "neutral"> =
  {
    DRAFT: "warn",
    ACTIVE: "ok",
    DISABLED: "neutral",
  };

export const COUPON_STATUS_LABEL: Record<string, string> = {
  ISSUED: "已发放",
  REDEEMED: "已核销",
  VOID: "已作废",
  EXPIRED: "已过期",
};

export const COUPON_STATUS_TONE: Record<string, "ok" | "warn" | "neutral"> = {
  ISSUED: "ok",
  REDEEMED: "neutral",
  VOID: "warn",
  EXPIRED: "warn",
};

/** 金额统一按两位小数展示；后端已返回两位小数文本。 */
export function money(value: string | null | undefined) {
  if (value === undefined || value === null || value === "") return "—";
  return Number(value).toFixed(2);
}

/** 活动规则的一句话说明，券与活动共用。 */
export function ruleText(rule: {
  kind?: string | null;
  percentOff?: string | null;
  amountOff?: string | null;
}) {
  if (rule.kind === "PERCENTAGE") return `${money(rule.percentOff)}%`;
  return `立减 ${money(rule.amountOff)}`;
}
