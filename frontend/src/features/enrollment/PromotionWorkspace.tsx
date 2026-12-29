import { toLocalInput } from "../../shared/businessTime";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import {
  Page,
  PageHeader,
  Panel,
  StateBlock,
  StatusTag,
} from "../../shared/ui/Page";
import { newRequestId } from "../../shared/ids";
import {
  APPLIES_LABEL,
  COUPON_STATUS_LABEL,
  COUPON_STATUS_TONE,
  PROMOTION_STATUS_LABEL,
  PROMOTION_STATUS_TONE,
  money,
  ruleText,
  type CouponView,
  type PromotionSchoolOption,
  type PromotionView,
} from "./promotionShared";

const STATUS_FILTERS = [
  { value: "ALL", label: "全部状态" },
  { value: "DRAFT", label: "草稿" },
  { value: "ACTIVE", label: "启用" },
  { value: "DISABLED", label: "停用" },
];

/**
 * 优惠活动与优惠券：活动只定义规则与上限，券按活动批量生成后一次性核销到报名。
 * 页面改动一律带 expectedVersion；生成券与保存活动都用固定请求号，重试不会重复写入。
 */
export function PromotionWorkspace({
  onUnauthorized,
  grantedActions,
}: {
  onUnauthorized: () => void;
  grantedActions?: string[];
}) {
  const client = useQueryClient();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [statusFilter, setStatusFilter] = useState("ALL");
  const [createOpen, setCreateOpen] = useState(false);
  const [editTarget, setEditTarget] = useState<PromotionView | null>(null);
  const [couponTarget, setCouponTarget] = useState<PromotionView | null>(null);
  const [notice, setNotice] = useState("");
  const canMaintain = grantedActions
    ? grantedActions.includes("PROMOTION_MAINTAIN")
    : true;
  const schools = useQuery({
    queryKey: ["promotion-schools"],
    queryFn: async ({ signal }): Promise<PromotionSchoolOption[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/promotions/capabilities",
        { signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取学校范围，请联系管理员。");
      return data.schools ?? [];
    },
  });
  const current = schoolId ?? schools.data?.[0]?.id;
  const list = useQuery({
    queryKey: ["promotions", current, statusFilter],
    enabled: !!current,
    queryFn: async ({ signal }): Promise<PromotionView[]> => {
      const { data, response } = await api.GET("/api/enrollment/promotions", {
        params: {
          query: {
            schoolId: current!,
            status: statusFilter === "ALL" ? undefined : statusFilter,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (response.status === 403)
        throw new Error("当前账号没有该学校的优惠活动查看权限。");
      if (!response.ok || !data)
        throw new Error("无法读取优惠活动，请稍后重试。");
      return data.items ?? [];
    },
  });

  const columns = [
    { title: "活动", dataIndex: "name" },
    {
      title: "复核",
      render: (_: unknown, r: PromotionView) =>
        r.reviewed ? "已复核" : "待复核",
    },
    {
      title: "优惠规则",
      key: "rule",
      render: (_: unknown, row: PromotionView) => ruleText(row),
    },
    {
      title: "适用收费项",
      dataIndex: "appliesTo",
      render: (value: string | null | undefined) =>
        APPLIES_LABEL[value ?? ""] ?? value ?? "—",
    },
    {
      title: "最低应收",
      dataIndex: "minReceivable",
      align: "right" as const,
      render: (value: string | null | undefined) => money(value),
    },
    {
      title: "有效期",
      key: "validity",
      render: (_: unknown, row: PromotionView) =>
        `${row.validFrom ?? "—"} 至 ${row.validTo ?? "—"}`,
    },
    {
      title: "已用 / 上限",
      key: "usage",
      align: "right" as const,
      render: (_: unknown, row: PromotionView) =>
        `${row.usedCount ?? 0} / ${row.totalLimit ?? 0}`,
    },
    {
      title: "券（发放 / 已核销）",
      key: "coupons",
      align: "right" as const,
      render: (_: unknown, row: PromotionView) =>
        `${row.couponCount ?? 0} / ${row.redeemedCouponCount ?? 0}`,
    },
    {
      title: "状态",
      dataIndex: "status",
      render: (value: string) => (
        <StatusTag tone={PROMOTION_STATUS_TONE[value] ?? "neutral"}>
          {PROMOTION_STATUS_LABEL[value] ?? value}
        </StatusTag>
      ),
    },
    {
      title: "操作",
      key: "actions",
      render: (_: unknown, row: PromotionView) => (
        <Space size="small">
          <Button type="link" size="small" onClick={() => setCouponTarget(row)}>
            券管理
          </Button>
          {canMaintain ? (
            <Button type="link" size="small" onClick={() => setEditTarget(row)}>
              编辑
            </Button>
          ) : null}
        </Space>
      ),
    },
  ];

  if (schools.isLoading) {
    return (
      <Page>
        <PageHeader
          title="优惠活动与优惠券"
          description="活动规则、券批次与核销记录"
        />
        <Panel>
          <StateBlock title="正在读取学校范围…" />
        </Panel>
      </Page>
    );
  }
  if (schools.error) {
    return (
      <Page>
        <PageHeader
          title="优惠活动与优惠券"
          description="活动规则、券批次与核销记录"
        />
        <Panel>
          <StateBlock
            title="无法读取学校范围"
            hint="请确认账号已被授权到学校，或联系管理员处理。页面只显示有优惠活动读取权限的学校。"
          />
        </Panel>
      </Page>
    );
  }

  return (
    <Page>
      <PageHeader
        title="优惠活动与优惠券"
        description="活动定义折扣与上限，券按活动批量生成，一次性核销到报名；优惠后应收仍以收款与分配为准。"
        actions={
          canMaintain && current ? (
            <Button type="primary" onClick={() => setCreateOpen(true)}>
              新建优惠活动
            </Button>
          ) : null
        }
      />
      <Panel ariaLabel="筛选条件">
        <Space wrap>
          {!globalSchool && (
            <Select
              aria-label="学校"
              style={{ minWidth: 220 }}
              value={current}
              placeholder="选择学校"
              options={(schools.data ?? []).map((school) => ({
                value: school.id!,
                label: school.name ?? "未命名学校",
              }))}
              onChange={(value) => {
                setSchoolId(value);
                setCouponTarget(null);
              }}
            />
          )}
          <Select
            aria-label="活动状态"
            style={{ minWidth: 160 }}
            value={statusFilter}
            options={STATUS_FILTERS}
            onChange={setStatusFilter}
          />
        </Space>
      </Panel>
      {notice ? <Alert type="success" title={notice} showIcon /> : null}
      <Panel ariaLabel="活动列表">
        {!current ? (
          <StateBlock
            title="当前账号没有可用的学校范围"
            hint="优惠活动按学校配置；请联系机构管理员把学校与 PROMOTION_READ 一起授权。"
          />
        ) : list.isError ? (
          <StateBlock
            title="无法读取优惠活动"
            hint={(list.error as Error).message}
          />
        ) : (
          <Table<PromotionView>
            scroll={{ x: 1040 }}
            rowKey={(row) => row.id!}
            loading={list.isLoading}
            dataSource={list.data ?? []}
            columns={columns}
            pagination={false}
            locale={{ emptyText: "该学校还没有优惠活动。" }}
          />
        )}
      </Panel>
      {couponTarget ? (
        <CouponPanel
          promotion={couponTarget}
          canMaintain={canMaintain}
          onClose={() => setCouponTarget(null)}
          onIssued={(count) => {
            setNotice(`已为活动「${couponTarget.name}」生成 ${count} 张券。`);
            void client.invalidateQueries({ queryKey: ["promotions"] });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {createOpen && current ? (
        <PromotionForm
          schoolId={current}
          onClose={() => setCreateOpen(false)}
          onSaved={(promotion) => {
            setCreateOpen(false);
            setNotice(
              `已创建优惠活动「${promotion.name}」，默认草稿，核对后再启用。`,
            );
            void client.invalidateQueries({ queryKey: ["promotions"] });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {editTarget ? (
        <PromotionForm
          promotion={editTarget}
          candidates={list.data ?? []}
          canReview={!!grantedActions?.includes("APPROVAL_CONFIG_REVIEW")}
          onClose={() => setEditTarget(null)}
          onSaved={(promotion) => {
            setEditTarget(null);
            setNotice(`已更新优惠活动「${promotion.name}」。`);
            void client.invalidateQueries({ queryKey: ["promotions"] });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}

/** 券批次：列表看状态，生成时数量 1–500，请求号固定保证重试幂等。 */
function CouponPanel({
  promotion,
  canMaintain,
  onClose,
  onIssued,
  onUnauthorized,
}: {
  promotion: PromotionView;
  canMaintain: boolean;
  onClose: () => void;
  onIssued: (count: number) => void;
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const [quantity, setQuantity] = useState<number | null>(10);
  const [statusFilter, setStatusFilter] = useState("ALL");
  const [issueRequestId, setIssueRequestId] = useState(() => newRequestId());
  const [issuing, setIssuing] = useState(false);
  const [issuedCodes, setIssuedCodes] = useState<string[]>([]);
  const [error, setError] = useState("");
  const coupons = useQuery({
    queryKey: ["promotion-coupons", promotion.id, statusFilter],
    queryFn: async ({ signal }): Promise<CouponView[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/promotions/{id}/coupons",
        {
          params: {
            path: { id: promotion.id! },
            query: {
              status: statusFilter === "ALL" ? undefined : statusFilter,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (response.status === 403)
        throw new Error("当前账号没有该活动的券查看权限。");
      if (!response.ok || !data)
        throw new Error("无法读取券列表，请稍后重试。");
      return data.items ?? [];
    },
  });

  async function issue() {
    if (issuing) return;
    if (quantity === null || quantity < 1 || quantity > 500) {
      setError("生成数量需在 1 到 500 之间。");
      return;
    }
    setIssuing(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/enrollment/promotions/{id}/coupons",
        {
          params: { path: { id: promotion.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId: issueRequestId, quantity },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setError(
          response.status === 403
            ? "当前账号没有该活动的优惠活动维护权限。"
            : response.status === 409
              ? "券码生成冲突，请重试；本次不为部分成功补发。"
              : "生成失败，请核对数量后重试。",
        );
        return;
      }
      const codes = data.codes ?? [];
      setIssuedCodes(codes);
      setIssueRequestId(newRequestId());
      onIssued(codes.length);
      void client.invalidateQueries({ queryKey: ["promotion-coupons"] });
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setIssuing(false);
    }
  }

  return (
    <Panel
      ariaLabel="券批次"
      head={<Typography.Text strong>{promotion.name} · 券批次</Typography.Text>}
      headEnd={
        <Button size="small" onClick={onClose}>
          收起
        </Button>
      }
    >
      <Space direction="vertical" style={{ width: "100%" }} size="middle">
        {error ? <Alert type="error" title={error} showIcon /> : null}
        {canMaintain ? (
          <Space wrap>
            <InputNumber
              aria-label="生成数量"
              min={1}
              max={500}
              precision={0}
              value={quantity}
              onChange={(value) => setQuantity(value)}
            />
            <Button
              type="primary"
              loading={issuing}
              onClick={() => void issue()}
            >
              批量生成券
            </Button>
            <Typography.Text type="secondary">
              券码全局唯一，生成即“已发放”；核销后不可再次使用，退款不返券。
            </Typography.Text>
          </Space>
        ) : null}
        {issuedCodes.length > 0 ? (
          <Alert
            type="success"
            showIcon
            title={`本次生成 ${issuedCodes.length} 张券`}
            description={issuedCodes.join("、")}
          />
        ) : null}
        <Space wrap>
          <Select
            aria-label="券状态"
            style={{ minWidth: 160 }}
            value={statusFilter}
            onChange={setStatusFilter}
            options={[
              { value: "ALL", label: "全部状态" },
              { value: "ISSUED", label: "已发放" },
              { value: "REDEEMED", label: "已核销" },
              { value: "VOID", label: "已作废" },
              { value: "EXPIRED", label: "已过期" },
            ]}
          />
        </Space>
        {coupons.isError ? (
          <StateBlock
            title="无法读取券列表"
            hint={(coupons.error as Error).message}
          />
        ) : (
          <Table<CouponView>
            scroll={{ x: 850 }}
            rowKey={(row) => row.id!}
            size="small"
            loading={coupons.isLoading}
            dataSource={coupons.data ?? []}
            pagination={false}
            locale={{ emptyText: "该活动还没有券。" }}
            columns={[
              { title: "券码", dataIndex: "code" },
              {
                title: "状态",
                dataIndex: "status",
                render: (value: string) => (
                  <StatusTag tone={COUPON_STATUS_TONE[value] ?? "neutral"}>
                    {COUPON_STATUS_LABEL[value] ?? value}
                  </StatusTag>
                ),
              },
              {
                title: "指定客户",
                dataIndex: "customerName",
                render: (value: string | null | undefined) =>
                  value ?? "不限客户",
              },
              {
                title: "发放时间",
                dataIndex: "issuedAt",
                render: (v: string) => toLocalInput(v).replace("T", " ") || "—",
              },
              {
                title: "核销时间",
                dataIndex: "redeemedAt",
                render: (value: string | null | undefined) =>
                  toLocalInput(value).replace("T", " ") || "—",
              },
            ]}
          />
        )}
      </Space>
    </Panel>
  );
}

/** 新建与编辑共用一套表单：编辑额外提交状态与打开时的版本号。 */
function PromotionForm({
  canReview = false,
  candidates = [],
  schoolId,
  promotion,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  schoolId?: string;
  promotion?: PromotionView;
  canReview?: boolean;
  candidates?: PromotionView[];
  onClose: () => void;
  onSaved: (promotion: PromotionView) => void;
  onUnauthorized: () => void;
}) {
  const editing = !!promotion;
  const [requestId] = useState(() => newRequestId());
  const [name, setName] = useState(promotion?.name ?? "");
  const [kind, setKind] = useState(promotion?.kind ?? "PERCENTAGE");
  const [percent, setPercent] = useState<number | null>(
    promotion?.percentOff ? Number(promotion.percentOff) : 10,
  );
  const [amount, setAmount] = useState<number | null>(
    promotion?.amountOff ? Number(promotion.amountOff) : 100,
  );
  const [appliesTo, setAppliesTo] = useState(promotion?.appliesTo ?? "ALL");
  const [minReceivable, setMinReceivable] = useState<number | null>(
    promotion?.minReceivable ? Number(promotion.minReceivable) : 0,
  );
  const [validFrom, setValidFrom] = useState(promotion?.validFrom ?? "");
  const [validTo, setValidTo] = useState(promotion?.validTo ?? "");
  const [totalLimit, setTotalLimit] = useState<number | null>(
    promotion?.totalLimit ?? 100,
  );
  const [predecessor, setPredecessor] = useState<string | undefined>(
    promotion?.predecessor,
  );
  const [issueLimit, setIssueLimit] = useState<number | null>(
    promotion?.issueLimit ?? null,
  );
  const [status, setStatus] = useState(promotion?.status ?? "DRAFT");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save() {
    const trimmed = name.trim();
    if (!trimmed) {
      setError("请填写活动名称。");
      return;
    }
    if (
      kind === "PERCENTAGE" &&
      (percent === null || percent <= 0 || percent > 100)
    ) {
      setError("百分比折扣需在 0 到 100 之间。");
      return;
    }
    if (kind === "FIXED" && (amount === null || amount <= 0)) {
      setError("固定立减金额需大于 0。");
      return;
    }
    if (!validFrom || !validTo) {
      setError("请填写活动开始与结束日期。");
      return;
    }
    if (validTo < validFrom) {
      setError("结束日期不能早于开始日期。");
      return;
    }
    if (totalLimit === null || totalLimit < 1 || totalLimit > 100000) {
      setError("总量上限需在 1 到 100000 之间。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const rule = {
        name: trimmed,
        kind,
        percentOff: kind === "PERCENTAGE" ? String(percent) : undefined,
        amountOff: kind === "FIXED" ? String(amount) : undefined,
        appliesTo,
        minReceivable: String(minReceivable ?? 0),
        validFrom,
        validTo,
        totalLimit,
      };
      if (editing) {
        const { data, response } = await api.PUT(
          "/api/enrollment/promotions/{id}",
          {
            params: { path: { id: promotion.id! } },
            headers: { [token.headerName!]: token.token! },
            body: {
              requestId,
              ...rule,
              predecessor,
              issueLimit:
                issueLimit ??
                (predecessor !== promotion.predecessor
                  ? totalLimit
                  : undefined),
              status,
              expectedVersion: promotion.version ?? 0,
            },
          },
        );
        if (response.status === 401) {
          onUnauthorized();
          return;
        }
        if (!response.ok || !data) {
          setError(
            response.status === 409
              ? "请先保存草稿，再由另一名有复核权限的人员启用。请核对版本、前置活动、未核销券和发券上限。"
              : saveFailure(response.status),
          );
          return;
        }
        onSaved(data);
        return;
      }
      const { data, response } = await api.POST("/api/enrollment/promotions", {
        headers: { [token.headerName!]: token.token! },
        body: { requestId, schoolId: schoolId!, ...rule },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setError(saveFailure(response.status));
        return;
      }
      onSaved(data);
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={editing ? `编辑优惠活动 · ${promotion.name}` : "新建优惠活动"}
      onCancel={onClose}
      width={620}
      footer={[
        <Button key="cancel" onClick={onClose} disabled={busy}>
          取消
        </Button>,
        <Button
          key="save"
          type="primary"
          loading={busy}
          onClick={() => void save()}
        >
          {editing ? "保存" : "创建"}
        </Button>,
      ]}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Space direction="vertical" style={{ width: "100%" }} size="middle">
        <div>
          <Typography.Text type="secondary">
            活动名称（同校唯一）
          </Typography.Text>
          <Input
            aria-label="活动名称"
            style={{ marginTop: 4 }}
            maxLength={120}
            value={name}
            placeholder="例如：暑期续费优惠"
            onChange={(event) => setName(event.target.value)}
          />
        </div>
        <Space wrap>
          <div>
            <Typography.Text type="secondary">优惠方式</Typography.Text>
            <Select
              aria-label="优惠方式"
              style={{ width: 180, marginTop: 4 }}
              value={kind}
              options={[
                { value: "PERCENTAGE", label: "百分比折扣" },
                { value: "FIXED", label: "固定立减" },
              ]}
              onChange={setKind}
            />
          </div>
          {kind === "PERCENTAGE" ? (
            <div>
              <Typography.Text type="secondary">折扣比例（%）</Typography.Text>
              <InputNumber
                aria-label="折扣比例"
                style={{ width: 180, marginTop: 4 }}
                min={0.01}
                max={100}
                precision={2}
                value={percent}
                onChange={(value) => setPercent(value)}
              />
            </div>
          ) : (
            <div>
              <Typography.Text type="secondary">立减金额（元）</Typography.Text>
              <InputNumber
                aria-label="立减金额"
                style={{ width: 180, marginTop: 4 }}
                min={0.01}
                precision={2}
                value={amount}
                onChange={(value) => setAmount(value)}
              />
            </div>
          )}
          <div>
            <Typography.Text type="secondary">适用收费项</Typography.Text>
            <Select
              aria-label="适用收费项"
              style={{ width: 180, marginTop: 4 }}
              value={appliesTo}
              options={[
                { value: "ALL", label: "全部收费项" },
                { value: "TUITION", label: "学费" },
                { value: "SERVICE_FEE", label: "服务费" },
              ]}
              onChange={setAppliesTo}
            />
          </div>
        </Space>
        <Space wrap>
          <div>
            <Typography.Text type="secondary">
              最低应收门槛（元）
            </Typography.Text>
            <InputNumber
              aria-label="最低应收门槛"
              style={{ width: 180, marginTop: 4 }}
              min={0}
              precision={2}
              value={minReceivable}
              onChange={(value) => setMinReceivable(value)}
            />
          </div>
          <div>
            <Typography.Text type="secondary">
              总量上限（张/次）
            </Typography.Text>
            <InputNumber
              aria-label="总量上限"
              style={{ width: 180, marginTop: 4 }}
              min={1}
              max={100000}
              precision={0}
              value={totalLimit}
              onChange={(value) => setTotalLimit(value)}
            />
          </div>
          {editing && (
            <>
              <div>
                <Typography.Text type="secondary">
                  允许接续的已审活动
                </Typography.Text>
                <Select
                  aria-label="允许接续的已审活动"
                  style={{ width: 220, display: "block" }}
                  allowClear
                  placeholder="默认不可叠加"
                  value={predecessor}
                  onChange={setPredecessor}
                  options={candidates
                    .filter(
                      (p) =>
                        p.id !== promotion?.id &&
                        p.status === "ACTIVE" &&
                        p.reviewed &&
                        !p.predecessor,
                    )
                    .map((p) => ({ value: p.id, label: p.name }))}
                />
              </div>
              <div>
                <Typography.Text type="secondary">累计发券上限</Typography.Text>
                <InputNumber
                  aria-label="累计发券上限"
                  min={0}
                  max={totalLimit ?? 100000}
                  precision={0}
                  value={issueLimit}
                  placeholder="同总量"
                  onChange={setIssueLimit}
                />
              </div>
            </>
          )}
          {editing ? (
            <div>
              <Typography.Text type="secondary">状态</Typography.Text>
              <Select
                aria-label="活动状态"
                style={{ width: 180, marginTop: 4 }}
                value={status}
                options={[
                  { value: "DRAFT", label: "草稿" },
                  {
                    value: "ACTIVE",
                    label: "复核并启用",
                    disabled: !canReview,
                  },
                  { value: "DISABLED", label: "停用" },
                ]}
                onChange={setStatus}
              />
            </div>
          ) : null}
        </Space>
        <Space wrap>
          <div>
            <Typography.Text type="secondary">开始日期</Typography.Text>
            <Input
              aria-label="开始日期"
              type="date"
              style={{ marginTop: 4 }}
              value={validFrom}
              onChange={(event) => setValidFrom(event.target.value)}
            />
          </div>
          <div>
            <Typography.Text type="secondary">结束日期</Typography.Text>
            <Input
              aria-label="结束日期"
              type="date"
              style={{ marginTop: 4 }}
              value={validTo}
              onChange={(event) => setValidTo(event.target.value)}
            />
          </div>
        </Space>
        <Typography.Text type="secondary">
          新建或修改请先保存草稿，再由另一名有配置复核权限的人员核对并启用。发券上限默认同活动总量，填
          0 禁发。只允许先用指定前置活动再用本活动或其券。
        </Typography.Text>
      </Space>
    </Modal>
  );
}

function saveFailure(status: number) {
  if (status === 403) return "当前账号没有该学校的优惠活动维护权限。";
  if (status === 409)
    return "活动名称在本校重复、版本已被他人修改，或请求内容与上次不一致；请刷新后重试。";
  if (status === 400) return "优惠规则或有效期不合法，请核对后重试。";
  return "保存失败，请稍后重试。";
}
