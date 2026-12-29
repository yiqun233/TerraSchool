import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Descriptions,
  Input,
  Modal,
  Select,
  Space,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  APPLIES_LABEL,
  COUPON_STATUS_LABEL,
  KIND_LABEL,
  money,
  ruleText,
  type CouponLookup,
  type PromotionView,
} from "./promotionShared";

/** 核销失败时后端给的冲突码，翻成可执行的中文提示。 */
const CONFLICT_REASON: Record<string, string> = {
  APPROVAL_POLICY_NOT_CONFIGURED:
    "该校尚未配置优惠审批规则，请联系管理员配置后再核销。",
  COUPON_NOT_FOUND: "没有找到这个券码。",
  COUPON_ALREADY_REDEEMED: "这张券已经核销过了，不能重复使用。",
  COUPON_VOID: "这张券已作废。",
  COUPON_EXPIRED: "这张券已过期。",
  COUPON_CUSTOMER_MISMATCH: "这张券指定给其他客户，与该报名的学员不匹配。",
  COUPON_CAMPAIGN_MISMATCH: "券码与所选活动不一致。",
  PROMOTION_NOT_ACTIVE: "活动未启用或已停用。",
  PROMOTION_NOT_STARTED: "活动还没有开始。",
  PROMOTION_EXPIRED: "活动已结束。",
  PROMOTION_EXHAUSTED: "活动总量已用完。",
  PROMOTION_ALREADY_APPLIED: "该报名已经用过这个活动。",
  PROMOTION_BELOW_MIN_RECEIVABLE: "当前应收低于活动的最低应收门槛。",
  PROMOTION_NO_RECEIVABLE: "当前应收为 0，没有可优惠金额。",
  PROMOTION_EXCEED_BASE: "优惠金额超过适用收费项的可优惠金额。",
  PROMOTION_EXCEED_RECEIVABLE: "优惠总额会超过应收，请先调整人工减免。",
  PROMOTION_NOT_FOUND: "活动不存在，或不属于该报名的学校。",
  PROMOTION_SCHOOL_MISMATCH: "活动与报名不在同一学校。",
  ENROLLMENT_NOT_ACTIVE: "报名未生效，不能核销优惠。",
  DISCOUNT_PRICE_FLOOR: "活动优惠后低于产品或课程成交底线。",
  DISCOUNT_STACKING_NOT_ALLOWED: "当前优惠组合未获授权或顺序不符。",
  DISCOUNT_AFTER_REFUND: "报名已发生退课，不能再使用优惠。",
  VERSION_CONFLICT: "报名已被他人修改，请关闭后重新打开。",
  PROMOTION_APPROVAL_REQUIRED:
    "该优惠需要先提交审批，审批通过后才能核销；券与活动当前保持未使用。",
  APPROVAL_ALREADY_PENDING:
    "该报名已有同类型的待审批申请，请到审批工作台查看。",
};

/**
 * 在报名上选用活动或券：先校验规则，再按「活动/券 → 人工减免」的顺序核销。
 * 请求号在打开时固定，5xx 后用同一内容重试不会重复核销。
 */
export function PromotionApplyModal({
  enrollmentId,
  expectedVersion,
  schoolId,
  onCancel,
  onDone,
  onError,
}: {
  enrollmentId: string;
  expectedVersion: number;
  schoolId: string;
  onCancel: () => void;
  onDone: (result: {
    couponCode?: string | null;
    discountAmount?: string | null;
    netAmount?: string | null;
  }) => void;
  onError: (message: string) => void;
}) {
  const [source, setSource] = useState<"PROMOTION" | "COUPON">("PROMOTION");
  const [promotionId, setPromotionId] = useState<string>();
  const [code, setCode] = useState("");
  const [reason, setReason] = useState("");
  const [lookup, setLookup] = useState<CouponLookup | null>(null);
  const [looking, setLooking] = useState(false);
  const [busy, setBusy] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState("");
  const [approvalNotice, setApprovalNotice] = useState("");
  const request = useState(() => ({
    requestId: newRequestId(),
    approvalRequestId: undefined as string | undefined,
    promotionId: undefined as string | undefined,
    couponCode: undefined as string | undefined,
    reason: "",
    expectedVersion,
  }))[0];

  const promotions = useQuery({
    queryKey: ["promotion-options", schoolId],
    enabled: !!schoolId && source === "PROMOTION",
    queryFn: async ({ signal }): Promise<PromotionView[]> => {
      const { data, response } = await api.GET("/api/enrollment/promotions", {
        params: { query: { schoolId, status: "ACTIVE" } },
        signal,
      });
      if (!response.ok || !data) return [];
      return data.items ?? [];
    },
  });

  async function findCoupon() {
    const trimmed = code.trim().toUpperCase();
    if (!trimmed) {
      setError("请先填写券码。");
      return;
    }
    setLooking(true);
    setError("");
    setLookup(null);
    try {
      const { data, response } = await api.GET("/api/enrollment/coupons", {
        params: { query: { code: trimmed } },
      });
      if (!response.ok) {
        setError(
          response.status === 403
            ? "当前账号没有券码查询权限。"
            : "无法查询券码，请稍后重试。",
        );
        return;
      }
      if (!data) {
        setError("没有找到这个券码。");
        return;
      }
      setLookup(data);
    } catch {
      setError("网络中断，请重试。");
    } finally {
      setLooking(false);
    }
  }

  async function save() {
    if (busy) return;
    const trimmedReason = reason.trim();
    if (!trimmedReason) {
      setError("请填写使用原因，核销记录会带上操作人、前值与后值。");
      return;
    }
    if (trimmedReason.length > 200) {
      setError("使用原因不能超过 200 字。");
      return;
    }
    const couponCode =
      source === "COUPON" ? code.trim().toUpperCase() : undefined;
    if (source === "COUPON" && !couponCode) {
      setError("请填写券码。");
      return;
    }
    if (source === "PROMOTION" && !promotionId) {
      setError("请选择要使用的优惠活动。");
      return;
    }
    if (source === "PROMOTION") {
      const target = promotions.data?.find((item) => item.id === promotionId);
      if (target && target.status !== "ACTIVE") {
        setError("活动未启用，不能核销。");
        return;
      }
    }
    request.promotionId = source === "PROMOTION" ? promotionId : undefined;
    request.couponCode = couponCode;
    request.reason = trimmedReason;
    request.expectedVersion = expectedVersion;
    setBusy(true);
    setError("");
    setApprovalNotice("");
    try {
      // 先按核销规则预校验：需要审批时只提交审批单，不写优惠、不动券。
      const quoteQuery = new URLSearchParams();
      if (request.promotionId)
        quoteQuery.set("promotionId", request.promotionId);
      if (request.couponCode) quoteQuery.set("couponCode", request.couponCode);
      const quoteResponse = await fetch(
        `/api/enrollment/enrollments/${enrollmentId}/promotions/quote?${quoteQuery.toString()}`,
        { credentials: "same-origin" },
      );
      if (quoteResponse.status === 401) {
        onError("登录已失效，请重新登录。");
        return;
      }
      if (!quoteResponse.ok) {
        const failure = (await quoteResponse.json().catch(() => null)) as {
          code?: string;
        } | null;
        setError(
          failure?.code
            ? (CONFLICT_REASON[failure.code] ?? `无法核销（${failure.code}）。`)
            : "优惠预校验失败，请稍后重试。",
        );
        return;
      }
      const quote = (await quoteResponse.json()) as {
        approvalRequired: boolean;
        approvedApprovalId?: string | null;
        discountAmount?: string | null;
      };
      if (quote.approvalRequired && !quote.approvedApprovalId) {
        request.approvalRequestId ??= newRequestId();
        const approvalToken = await csrf();
        const submitted = await fetch("/api/approval/requests", {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            ...(approvalToken.headerName && approvalToken.token
              ? { [approvalToken.headerName]: approvalToken.token }
              : {}),
          },
          body: JSON.stringify({
            requestId: request.approvalRequestId,
            enrollmentId,
            action: "PROMOTION_REDEMPTION",
            amount: quote.discountAmount ?? "",
            reason: request.reason,
            promotionId: request.promotionId ?? null,
            couponCode: request.couponCode ?? null,
          }),
        });
        if (submitted.status === 401) {
          onError("登录已失效，请重新登录。");
          return;
        }
        if (!submitted.ok) {
          const failure = (await submitted.json().catch(() => null)) as {
            code?: string;
          } | null;
          setError(
            failure?.code
              ? (CONFLICT_REASON[failure.code] ??
                  `审批申请未能提交（${failure.code}）。`)
              : "审批申请未能提交，请稍后重试。",
          );
          return;
        }
        const created = (await submitted.json()) as { id?: string };
        setApprovalNotice(
          `该优惠需先审批，已提交审批单 ${created.id ?? ""}。审批通过后回到本报名重新核销，券与活动当前保持未使用。`,
        );
        return;
      }
      const approvalId = quote.approvedApprovalId ?? undefined;
      const token = await csrf();
      const {
        data,
        error: failure,
        response,
      } = await api.POST("/api/enrollment/enrollments/{id}/promotions", {
        params: { path: { id: enrollmentId } },
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId: request.requestId,
          promotionId: request.promotionId,
          couponCode: request.couponCode,
          reason: request.reason,
          expectedVersion: request.expectedVersion,
          approvalId,
        },
      });
      if (response.status === 401) {
        onError("登录已失效，请重新登录。");
        return;
      }
      if (!response.ok || !data) {
        const conflict = (failure as { code?: string } | undefined)?.code;
        const message = conflict
          ? (CONFLICT_REASON[conflict] ?? `核销被拒绝（${conflict}）。`)
          : response.status === 403
            ? "当前账号没有核销优惠的权限。"
            : response.status === 409
              ? "当前状态不允许核销，请检查券状态、活动有效期、财务期间与报名版本。"
              : response.status === 400
                ? "使用原因或请求内容不合法。"
                : "核销失败，请稍后重试。";
        if (response.status >= 500) {
          setUncertain(true);
        } else {
          request.requestId = newRequestId();
          setUncertain(false);
        }
        setError(message);
        return;
      }
      onDone({
        couponCode: data.couponCode,
        discountAmount: data.discountAmount,
        netAmount: data.netAmount,
      });
    } catch {
      setUncertain(true);
      setError("无法获取安全令牌或网络中断，请使用相同内容重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="使用活动或券"
      open
      width={620}
      onCancel={busy || uncertain ? undefined : onCancel}
      closable={!busy && !uncertain}
      mask={{ closable: !busy && !uncertain }}
      keyboard={!busy && !uncertain}
      footer={null}
    >
      <Space direction="vertical" style={{ width: "100%" }} size="middle">
        {error ? <Alert type="error" title={error} showIcon /> : null}
        <Space wrap>
          <div>
            <Typography.Text type="secondary">优惠来源</Typography.Text>
            <Select
              aria-label="优惠来源"
              style={{ width: 200, display: "block", marginTop: 4 }}
              value={source}
              disabled={busy || uncertain}
              options={[
                { value: "PROMOTION", label: "活动" },
                { value: "COUPON", label: "券码" },
              ]}
              onChange={(value) => {
                setSource(value);
                setLookup(null);
              }}
            />
          </div>
          {source === "PROMOTION" ? (
            <div>
              <Typography.Text type="secondary">
                优惠活动（仅启用中）
              </Typography.Text>
              <Select
                aria-label="优惠活动"
                style={{ width: 340, display: "block", marginTop: 4 }}
                loading={promotions.isLoading}
                disabled={busy || uncertain}
                value={promotionId}
                placeholder="选择活动"
                options={(promotions.data ?? []).map((item) => ({
                  value: item.id!,
                  label: `${item.name ?? "未命名活动"} · ${ruleText(item)} · ${
                    APPLIES_LABEL[item.appliesTo ?? ""] ?? item.appliesTo ?? ""
                  }`,
                }))}
                onChange={setPromotionId}
              />
            </div>
          ) : (
            <div>
              <Typography.Text type="secondary">券码</Typography.Text>
              <Space.Compact style={{ marginTop: 4 }}>
                <Input
                  aria-label="券码"
                  style={{ width: 260 }}
                  maxLength={32}
                  value={code}
                  disabled={busy || uncertain}
                  placeholder="输入券码后先查券"
                  onChange={(event) => setCode(event.target.value)}
                />
                <Button
                  loading={looking}
                  disabled={busy || uncertain}
                  onClick={() => void findCoupon()}
                >
                  查券
                </Button>
              </Space.Compact>
            </div>
          )}
        </Space>
        {source === "COUPON" && lookup ? (
          <Descriptions column={2} size="small" bordered>
            <Descriptions.Item label="活动">
              {lookup.campaignName ?? "—"}
            </Descriptions.Item>
            <Descriptions.Item label="优惠规则">
              {KIND_LABEL[lookup.kind ?? ""] ?? lookup.kind} ·{" "}
              {ruleText(lookup)}
            </Descriptions.Item>
            <Descriptions.Item label="适用收费项">
              {APPLIES_LABEL[lookup.appliesTo ?? ""] ?? lookup.appliesTo ?? "—"}
            </Descriptions.Item>
            <Descriptions.Item label="最低应收">
              {money(lookup.minReceivable)}
            </Descriptions.Item>
            <Descriptions.Item label="有效期">
              {`${lookup.validFrom ?? "—"} 至 ${lookup.validTo ?? "—"}`}
            </Descriptions.Item>
            <Descriptions.Item label="券状态">
              {COUPON_STATUS_LABEL[lookup.status ?? ""] ?? lookup.status}
            </Descriptions.Item>
            <Descriptions.Item label="指定客户" span={2}>
              {lookup.customerName ?? "不限客户"}
            </Descriptions.Item>
          </Descriptions>
        ) : null}
        <div>
          <Typography.Text type="secondary">
            使用原因（必填，会写入核销记录与审计）
          </Typography.Text>
          <Input.TextArea
            aria-label="使用原因"
            style={{ marginTop: 4 }}
            rows={2}
            maxLength={200}
            value={reason}
            disabled={busy || uncertain}
            onChange={(event) => setReason(event.target.value)}
          />
        </div>
        <Typography.Text type="secondary">
          核销顺序固定为「活动/券 →
          人工减免」：优惠金额按当前应收余额计算，写入一条减免与负向应收；
          退款不返券。
          {uncertain ? "上次结果未确认，请使用相同内容重试。" : ""}
        </Typography.Text>
        {approvalNotice ? (
          <Alert type="info" title={approvalNotice} showIcon />
        ) : null}
        <Space>
          <Button
            type="primary"
            loading={busy}
            disabled={busy}
            onClick={() => void save()}
          >
            确认核销
          </Button>
          <Button onClick={onCancel} disabled={busy || uncertain}>
            取消
          </Button>
        </Space>
      </Space>
    </Modal>
  );
}
