import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { StatusTag } from "../../shared/ui/Page";
import { csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

interface ServiceFeeRow {
  id: string;
  itemName?: string | null;
  amount: string;
  consumedOn: string;
  status: string;
  memo?: string | null;
  reviewReason?: string | null;
}

interface ExtraRow {
  id: string;
  category: string;
  amount: string;
  occurredOn: string;
  status: string;
  memo?: string | null;
  reviewReason?: string | null;
}

interface GoodsItemRow {
  id: string;
  goodsCode: string;
  name: string;
  kind: string;
  unitPrice: string;
  quantity: number;
  amount: string;
  refundable: boolean;
  refundNote?: string | null;
  paidAmount: string;
  refundedAmount: string;
  consumedAmount: string;
  status: string;
  memo?: string | null;
  version: number;
}

interface GoodsCatalogRow {
  id: string;
  code: string;
  name: string;
  kind: string;
  unitPrice: string;
  active: boolean;
}

interface GoodsConsumptionRow {
  id: string;
  goodsItemId: string;
  amount: string;
  consumedOn: string;
  status: string;
  memo?: string | null;
  reviewReason?: string | null;
  version: number;
}

interface PriceCorrectionRow {
  id: string;
  courseId?: string | null;
  courseName?: string | null;
  previousAmount: string;
  correctedAmount: string;
  previousDiscount: string;
  correctedDiscount: string;
  differenceAmount: string;
  differencePeriod: string;
  reason: string;
  correctedAt: string;
}

const STATUS_LABEL: Record<string, string> = {
  PENDING: "待审核",
  APPROVED: "已通过",
  REJECTED: "已驳回",
  ACTIVE: "使用中",
  CLOSED: "已结束",
};

const CATEGORY_LABEL: Record<string, string> = {
  MATERIAL: "教材材料",
  ACTIVITY: "活动费用",
  OTHER: "其他",
};

const GOODS_KIND_LABEL: Record<string, string> = {
  MATERIAL: "实物商品",
  SERVICE: "服务商品",
};

interface ProblemBody {
  detail?: string;
  code?: string;
  title?: string;
}

/** 新端点尚未进入生成契约，这里直接带 CSRF 头发请求；401 交给上层统一处理登录态。 */
async function send<T>(
  method: "GET" | "POST",
  path: string,
  body: unknown,
  onUnauthorized?: () => void,
): Promise<T> {
  const headers: Record<string, string> = { Accept: "application/json" };
  const options: RequestInit = { method, credentials: "include", headers };
  if (method === "POST") {
    const token = await csrf();
    headers[token.headerName!] = token.token!;
    headers["Content-Type"] = "application/json";
    options.body = JSON.stringify(body ?? {});
  }
  const response = await fetch(path, options);
  if (response.status === 401) {
    onUnauthorized?.();
    throw new Error("登录已失效，请重新登录");
  }
  const text = await response.text();
  const payload: unknown = text ? JSON.parse(text) : null;
  if (!response.ok) {
    const problem = (payload ?? {}) as ProblemBody;
    const messages: Record<string, string> = {
      ENROLLMENT_NOT_ACTIVE: "报名尚未生效或状态已变化，请刷新报名详情。",
      GOODS_INACTIVE: "商品已下架，请刷新目录并重新选择。",
      APPROVAL_REQUIRED: "该纠错需要先申请审批，获批后再提交。",
      APPROVAL_MISMATCH:
        "请核对审批编号、课程、金额和纠错原因，变更后须重新申请。",
      DISCOUNT_PRICE_FLOOR: "纠错后低于产品或课程成交底线，请核对金额。",
      DISCOUNT_STACKING_NOT_ALLOWED: "当前优惠规则不允许叠加减款。",
    };
    throw new Error(
      messages[problem.code ?? ""] ||
        problem.detail ||
        problem.title ||
        "操作失败",
    );
  }
  return payload as T;
}

/** 报名详情的只读结算区块 + 商品明细与改价纠错入口。 */
async function loadRows<T>(
  path: string,
  onUnauthorized?: () => void,
): Promise<T[]> {
  if (typeof fetch !== "function") return [];
  const response = await fetch(path, { credentials: "include" });
  if (response.status === 401) {
    onUnauthorized?.();
    return [];
  }
  if (!response.ok) return [];
  const data: unknown = await response.json();
  return Array.isArray(data) ? (data as T[]) : [];
}

type RowAction =
  | { kind: "ADD" }
  | { kind: "PAY"; item: GoodsItemRow }
  | { kind: "REFUND"; item: GoodsItemRow }
  | { kind: "CONSUME"; item: GoodsItemRow }
  | { kind: "CORRECT" };

export function SettlementDetailPanels({
  enrollmentId,
  onUnauthorized,
  schoolId,
  courses = [],
  version,
  canMaintainGoods = false,
  enrollmentActive = false,
  canRefundGoods = false,
  canReviewGoods = false,
  canCorrectPrice = false,
  onChanged,
}: {
  enrollmentId: string;
  onUnauthorized?: () => void;
  /** 商品目录按学校读取；缺省时不显示添加商品入口。 */
  schoolId?: string;
  courses?: {
    curriculumId?: string;
    curriculumName?: string;
    amount?: string;
    hours?: string;
    cancelledHours?: string;
    cancelledAmount?: string;
  }[];
  /** 报名当前版本号，改价纠错以此防并发覆盖。 */
  version?: number;
  canMaintainGoods?: boolean;
  enrollmentActive?: boolean;
  canRefundGoods?: boolean;
  canReviewGoods?: boolean;
  canCorrectPrice?: boolean;
  onChanged?: () => void;
}) {
  const [action, setAction] = useState<RowAction | null>(null);
  const [error, setError] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [form] = Form.useForm();

  const serviceFees = useQuery({
    queryKey: ["enrollment-service-fee-consumptions", enrollmentId],
    queryFn: () =>
      loadRows<ServiceFeeRow>(
        "/api/enrollment/enrollments/" +
          enrollmentId +
          "/service-fee-consumptions",
        onUnauthorized,
      ),
    retry: false,
  });
  const extras = useQuery({
    queryKey: ["enrollment-extra-consumptions", enrollmentId],
    queryFn: () =>
      loadRows<ExtraRow>(
        "/api/enrollment/enrollments/" + enrollmentId + "/extra-consumptions",
        onUnauthorized,
      ),
    retry: false,
  });
  const catalog = useQuery({
    queryKey: ["enrollment-goods-catalog", schoolId],
    queryFn: () =>
      loadRows<GoodsCatalogRow>(
        "/api/product/goods?schoolId=" + (schoolId ?? ""),
        onUnauthorized,
      ),
    enabled: !!schoolId && canMaintainGoods && enrollmentActive,
    retry: false,
  });
  const goods = useQuery({
    queryKey: ["enrollment-goods-items", enrollmentId],
    queryFn: () =>
      loadRows<GoodsItemRow>(
        "/api/enrollment/enrollments/" + enrollmentId + "/goods-items",
        onUnauthorized,
      ),
    retry: false,
  });
  const goodsConsumptions = useQuery({
    queryKey: ["enrollment-goods-consumptions", enrollmentId],
    queryFn: () =>
      loadRows<GoodsConsumptionRow>(
        "/api/enrollment/enrollments/" + enrollmentId + "/goods-consumptions",
        onUnauthorized,
      ),
    retry: false,
  });
  const corrections = useQuery({
    queryKey: ["enrollment-price-corrections", enrollmentId],
    queryFn: () =>
      loadRows<PriceCorrectionRow>(
        "/api/enrollment/enrollments/" + enrollmentId + "/price-corrections",
        onUnauthorized,
      ),
    retry: false,
  });

  const feeRows = serviceFees.data ?? [];
  const extraRows = extras.data ?? [];
  const catalogRows = (catalog.data ?? []).filter(
    (row) => row.active !== false,
  );
  const goodsRows = goods.data ?? [];
  const consumptionRows = goodsConsumptions.data ?? [];
  const correctionRows = corrections.data ?? [];

  function refresh() {
    void goods.refetch();
    void goodsConsumptions.refetch();
    void corrections.refetch();
    void serviceFees.refetch();
    void extras.refetch();
    onChanged?.();
  }

  function open(next: RowAction) {
    setError("");
    form.resetFields();
    setAction(next);
  }

  async function addGoods(values: {
    goodsId: string;
    quantity: number;
    memo?: string;
  }) {
    setSubmitting(true);
    setError("");
    try {
      await send(
        "POST",
        "/api/enrollment/enrollments/" + enrollmentId + "/goods-items",
        {
          requestId: newRequestId(),
          goodsId: values.goodsId,
          quantity: values.quantity,
          memo: values.memo,
        },
        onUnauthorized,
      );
      setAction(null);
      refresh();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "添加商品失败");
    } finally {
      setSubmitting(false);
    }
  }

  async function submitGoods(values: {
    amount?: number | null;
    paidOn?: string;
    refundedOn?: string;
    consumedOn?: string;
    memo?: string;
  }) {
    if (!action || action.kind === "CORRECT") return;
    setSubmitting(true);
    setError("");
    try {
      if (action.kind === "PAY") {
        await send(
          "POST",
          "/api/enrollment/enrollments/" + enrollmentId + "/goods-payments",
          {
            requestId: newRequestId(),
            goodsItemId: action.item.id,
            amount: String(values.amount ?? ""),
            paidOn: values.paidOn,
            memo: values.memo,
          },
          onUnauthorized,
        );
      } else if (action.kind === "REFUND") {
        await send(
          "POST",
          "/api/enrollment/enrollments/" + enrollmentId + "/goods-refunds",
          {
            requestId: newRequestId(),
            goodsItemId: action.item.id,
            amount: String(values.amount ?? ""),
            reason: values.memo || "商品退款",
            refundedOn: values.refundedOn,
          },
          onUnauthorized,
        );
      } else if (action.kind === "CONSUME") {
        await send(
          "POST",
          "/api/enrollment/enrollments/" + enrollmentId + "/goods-consumptions",
          {
            requestId: newRequestId(),
            goodsItemId: action.item.id,
            amount: String(values.amount ?? ""),
            consumedOn: values.consumedOn,
            memo: values.memo,
          },
          onUnauthorized,
        );
      }
      setAction(null);
      refresh();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "操作失败");
    } finally {
      setSubmitting(false);
    }
  }

  async function requestCorrection() {
    const values = await form.validateFields().catch(() => null);
    if (!values) return;
    setSubmitting(true);
    setError("");
    try {
      const before = courses.find(
        (course) => course.curriculumId === values.courseId,
      )?.amount;
      if (before == null) throw new Error("缺少课程原价，请刷新重试");
      const result = await send<{ id: string }>(
        "POST",
        "/api/approval/requests",
        {
          requestId: newRequestId(),
          enrollmentId,
          action: "ENROLLMENT_REDUCTION",
          amount: (
            Number(values.correctedDiscount ?? 0) +
            Math.max(0, Number(before) - Number(values.correctedAmount))
          ).toFixed(2),
          reason: values.reason,
          correction: {
            curriculumId: values.courseId,
            correctedAmount: String(values.correctedAmount),
            correctedDiscount: String(values.correctedDiscount ?? 0),
          },
        },
        onUnauthorized,
      );
      form.setFieldValue("approvalId", result.id);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "纠错申请失败");
    } finally {
      setSubmitting(false);
    }
  }

  async function submitCorrection(values: {
    approvalId?: string;
    courseId: string;
    correctedAmount: number;
    correctedDiscount?: number | null;
    reason: string;
  }) {
    setSubmitting(true);
    setError("");
    try {
      await send(
        "POST",
        "/api/enrollment/enrollments/" + enrollmentId + "/price-corrections",
        {
          requestId: newRequestId(),
          expectedVersion: version ?? 0,
          approvalId: values.approvalId?.trim() || undefined,
          courseId: values.courseId,
          correctedAmount: String(values.correctedAmount),
          correctedDiscount:
            values.correctedDiscount === undefined ||
            values.correctedDiscount === null
              ? "0"
              : String(values.correctedDiscount),
          reason: values.reason,
        },
        onUnauthorized,
      );
      setAction(null);
      refresh();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "改价失败");
    } finally {
      setSubmitting(false);
    }
  }

  async function review(
    row: GoodsConsumptionRow,
    decision: "APPROVE" | "REJECT",
  ) {
    setError("");
    try {
      await send(
        "POST",
        "/api/enrollment/goods-consumptions/" + row.id + "/review",
        {
          decision,
          reason: decision === "APPROVE" ? "确认消费" : "驳回消费",
          version: row.version,
        },
        onUnauthorized,
      );
      refresh();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "审核失败");
    }
  }

  return (
    <>
      {error && !action ? (
        <Alert
          type="error"
          showIcon
          message={error}
          style={{ marginTop: 12 }}
        />
      ) : null}
      {goodsRows.length || (canMaintainGoods && !!schoolId) ? (
        <Table<GoodsItemRow>
          rowKey="id"
          size="small"
          style={{ marginTop: 12 }}
          dataSource={goodsRows}
          pagination={false}
          title={() => (
            <Space>
              <span>报名商品明细</span>
              {canMaintainGoods && schoolId && !enrollmentActive ? (
                <span>报名生效后才可添加商品。</span>
              ) : null}
              {canMaintainGoods && schoolId && enrollmentActive ? (
                <Button
                  size="small"
                  type="link"
                  onClick={() => open({ kind: "ADD" })}
                >
                  添加商品
                </Button>
              ) : null}
            </Space>
          )}
          columns={[
            { title: "编码", dataIndex: "goodsCode" },
            { title: "名称", dataIndex: "name" },
            {
              title: "类型",
              dataIndex: "kind",
              render: (value: string) => GOODS_KIND_LABEL[value] ?? value,
            },
            {
              title: "单价",
              dataIndex: "unitPrice",
              align: "right",
              className: "ts-numeric",
            },
            { title: "数量", dataIndex: "quantity", align: "right" },
            {
              title: "金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
            {
              title: "已收款",
              dataIndex: "paidAmount",
              align: "right",
              className: "ts-numeric",
            },
            {
              title: "已退款",
              dataIndex: "refundedAmount",
              align: "right",
              className: "ts-numeric",
            },
            {
              title: "已消费",
              dataIndex: "consumedAmount",
              align: "right",
              className: "ts-numeric",
            },
            {
              title: "可退",
              dataIndex: "refundable",
              render: (value: boolean) =>
                value ? <Tag color="green">可退</Tag> : <Tag>不可退</Tag>,
            },
            {
              title: "状态",
              dataIndex: "status",
              render: (value: string) => STATUS_LABEL[value] ?? value,
            },
            {
              title: "操作",
              render: (_: unknown, item: GoodsItemRow) => (
                <Space size="small">
                  {canMaintainGoods ? (
                    <Button
                      size="small"
                      onClick={() => open({ kind: "PAY", item })}
                    >
                      收款
                    </Button>
                  ) : null}
                  {canMaintainGoods ? (
                    <Button
                      size="small"
                      onClick={() => open({ kind: "CONSUME", item })}
                    >
                      消费登记
                    </Button>
                  ) : null}
                  {canRefundGoods && item.refundable ? (
                    <Button
                      size="small"
                      danger
                      onClick={() => open({ kind: "REFUND", item })}
                    >
                      退款
                    </Button>
                  ) : null}
                </Space>
              ),
            },
          ]}
          locale={{ emptyText: "该报名还没有商品明细" }}
        />
      ) : null}
      {consumptionRows.length ? (
        <Table<GoodsConsumptionRow>
          rowKey="id"
          size="small"
          style={{ marginTop: 12 }}
          dataSource={consumptionRows}
          pagination={false}
          title={() => "商品消费记录"}
          columns={[
            {
              title: "金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
            { title: "消费日期", dataIndex: "consumedOn" },
            {
              title: "状态",
              dataIndex: "status",
              render: (value: string) => (
                <StatusTag
                  tone={
                    value === "APPROVED"
                      ? "ok"
                      : value === "REJECTED"
                        ? "danger"
                        : "warn"
                  }
                >
                  {STATUS_LABEL[value] ?? value}
                </StatusTag>
              ),
            },
            {
              title: "说明",
              dataIndex: "memo",
              render: (value: string | null | undefined) => value || "—",
            },
            {
              title: "审核原因",
              dataIndex: "reviewReason",
              render: (value: string | null | undefined) => value || "—",
            },
            {
              title: "操作",
              render: (_: unknown, row: GoodsConsumptionRow) =>
                canReviewGoods && row.status === "PENDING" ? (
                  <Space size="small">
                    <Button
                      size="small"
                      onClick={() => void review(row, "APPROVE")}
                    >
                      通过
                    </Button>
                    <Button
                      size="small"
                      danger
                      onClick={() => void review(row, "REJECT")}
                    >
                      驳回
                    </Button>
                  </Space>
                ) : null,
            },
          ]}
          locale={{ emptyText: "还没有商品消费记录" }}
        />
      ) : null}
      {canCorrectPrice || correctionRows.length ? (
        <>
          <Table<PriceCorrectionRow>
            rowKey="id"
            size="small"
            style={{ marginTop: 12 }}
            dataSource={correctionRows}
            pagination={false}
            title={() => (
              <Space>
                <span>原售价纠错记录</span>
                {canCorrectPrice ? (
                  <Button
                    size="small"
                    type="link"
                    onClick={() => open({ kind: "CORRECT" })}
                  >
                    更正原售价
                  </Button>
                ) : null}
              </Space>
            )}
            columns={[
              {
                title: "课程",
                dataIndex: "courseName",
                render: (value: string | null | undefined) => value || "—",
              },
              {
                title: "原价（前→后）",
                render: (_: unknown, row: PriceCorrectionRow) =>
                  `${row.previousAmount} → ${row.correctedAmount}`,
              },
              {
                title: "优惠（前→后）",
                render: (_: unknown, row: PriceCorrectionRow) =>
                  `${row.previousDiscount} → ${row.correctedDiscount}`,
              },
              {
                title: "差额",
                dataIndex: "differenceAmount",
                align: "right",
                className: "ts-numeric",
              },
              { title: "差额期间", dataIndex: "differencePeriod" },
              { title: "原因", dataIndex: "reason" },
              {
                title: "时间",
                dataIndex: "correctedAt",
                render: (value: string) => new Date(value).toLocaleString(),
              },
            ]}
            locale={{ emptyText: "该报名还没有原售价纠错记录" }}
          />
        </>
      ) : null}
      {feeRows.length ? (
        <Table<ServiceFeeRow>
          rowKey="id"
          size="small"
          style={{ marginTop: 12 }}
          dataSource={feeRows}
          pagination={false}
          title={() => "服务费消费记录"}
          columns={[
            {
              title: "项目",
              dataIndex: "itemName",
              render: (value: string | null | undefined) => value || "服务费",
            },
            {
              title: "金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
            { title: "消费日期", dataIndex: "consumedOn" },
            {
              title: "状态",
              dataIndex: "status",
              render: (value: string) => (
                <StatusTag
                  tone={
                    value === "APPROVED"
                      ? "ok"
                      : value === "REJECTED"
                        ? "danger"
                        : "warn"
                  }
                >
                  {STATUS_LABEL[value] ?? value}
                </StatusTag>
              ),
            },
            {
              title: "说明",
              dataIndex: "memo",
              render: (value: string | null | undefined) => value || "—",
            },
            {
              title: "审核原因",
              dataIndex: "reviewReason",
              render: (value: string | null | undefined) => value || "—",
            },
          ]}
          locale={{ emptyText: "还没有服务费消费记录" }}
        />
      ) : null}
      {extraRows.length ? (
        <Table<ExtraRow>
          rowKey="id"
          size="small"
          style={{ marginTop: 12 }}
          dataSource={extraRows}
          pagination={false}
          title={() => "额外消费记录"}
          columns={[
            {
              title: "类别",
              dataIndex: "category",
              render: (value: string) => CATEGORY_LABEL[value] ?? value,
            },
            {
              title: "金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
            { title: "发生日期", dataIndex: "occurredOn" },
            {
              title: "状态",
              dataIndex: "status",
              render: (value: string) => (
                <StatusTag
                  tone={
                    value === "APPROVED"
                      ? "ok"
                      : value === "REJECTED"
                        ? "danger"
                        : "warn"
                  }
                >
                  {STATUS_LABEL[value] ?? value}
                </StatusTag>
              ),
            },
            {
              title: "说明",
              dataIndex: "memo",
              render: (value: string | null | undefined) => value || "—",
            },
            {
              title: "审核原因",
              dataIndex: "reviewReason",
              render: (value: string | null | undefined) => value || "—",
            },
          ]}
          locale={{ emptyText: "还没有额外消费记录" }}
        />
      ) : null}
      {feeRows.length === 0 &&
      extraRows.length === 0 &&
      goodsRows.length === 0 &&
      consumptionRows.length === 0 &&
      correctionRows.length === 0 &&
      !canCorrectPrice ? (
        <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>
          该报名暂无服务费消费、额外消费或商品明细。
        </Typography.Paragraph>
      ) : null}
      <Modal
        open={action !== null}
        title={
          action?.kind === "ADD"
            ? "添加商品"
            : action?.kind === "PAY"
              ? "商品收款"
              : action?.kind === "REFUND"
                ? "商品退款"
                : action?.kind === "CONSUME"
                  ? "商品消费登记"
                  : "更正原售价"
        }
        onCancel={() => setAction(null)}
        onOk={() => form.submit()}
        confirmLoading={submitting}
        okText="提交"
        cancelText="取消"
        destroyOnHidden
      >
        {error ? (
          <Alert
            type="error"
            showIcon
            message={error}
            style={{ marginBottom: 12 }}
          />
        ) : null}
        {action?.kind === "CORRECT" ? (
          <Form
            form={form}
            layout="vertical"
            onFinish={(values) => void submitCorrection(values)}
          >
            <Form.Item
              name="courseId"
              label="课程"
              rules={[{ required: true, message: "请选择课程" }]}
            >
              <Select
                options={courses.map((course) => ({
                  value: course.curriculumId,
                  label: `${course.curriculumName}（原价 ${course.amount}）`,
                }))}
              />
            </Form.Item>
            <Form.Item
              name="correctedAmount"
              label="更正后原价"
              rules={[{ required: true, message: "请填更正后原价" }]}
            >
              <InputNumber min={0} precision={2} style={{ width: "100%" }} />
            </Form.Item>
            <Form.Item name="correctedDiscount" label="更正后优惠（留空按 0）">
              <InputNumber min={0} precision={2} style={{ width: "100%" }} />
            </Form.Item>
            <Form.Item
              name="reason"
              label="纠错原因"
              rules={[{ required: true, message: "请填纠错原因" }]}
            >
              <Input.TextArea rows={2} maxLength={100} />
            </Form.Item>
            <Form.Item
              name="approvalId"
              label="纠错审批编号"
              extra="降价、改变整单优惠或已有优惠时改价，须先申请并保存编号。获批后按原内容提交。"
            >
              <Input allowClear />
            </Form.Item>
            <Button
              loading={submitting}
              onClick={() => void requestCorrection()}
            >
              申请纠错审批
            </Button>
          </Form>
        ) : action?.kind === "ADD" ? (
          <Form
            form={form}
            layout="vertical"
            onFinish={(values) => void addGoods(values)}
          >
            <Form.Item
              name="goodsId"
              label="商品"
              rules={[{ required: true, message: "请选择商品" }]}
            >
              <Select
                options={catalogRows.map((row) => ({
                  value: row.id,
                  label: `${row.code} ${row.name}（${row.unitPrice} 元）`,
                }))}
                placeholder="从本校商品目录选择"
                notFoundContent="本校商品目录为空或没有读取权限"
              />
            </Form.Item>
            <Form.Item
              name="quantity"
              label="数量"
              initialValue={1}
              rules={[{ required: true, message: "请填数量" }]}
            >
              <InputNumber
                min={1}
                max={999}
                precision={0}
                style={{ width: "100%" }}
              />
            </Form.Item>
            <Form.Item name="memo" label="说明">
              <Input.TextArea rows={2} maxLength={200} />
            </Form.Item>
          </Form>
        ) : (
          <Form
            form={form}
            layout="vertical"
            onFinish={(values) => void submitGoods(values)}
          >
            <Form.Item
              name="amount"
              label="金额"
              rules={[{ required: true, message: "请填金额" }]}
            >
              <InputNumber min={0.01} precision={2} style={{ width: "100%" }} />
            </Form.Item>
            {action?.kind === "PAY" ? (
              <Form.Item name="paidOn" label="收款日期（留空按今天）">
                <Input placeholder="YYYY-MM-DD" />
              </Form.Item>
            ) : null}
            {action?.kind === "REFUND" ? (
              <Form.Item name="refundedOn" label="退款日期（留空按今天）">
                <Input placeholder="YYYY-MM-DD" />
              </Form.Item>
            ) : null}
            {action?.kind === "CONSUME" ? (
              <Form.Item name="consumedOn" label="消费日期（留空按今天）">
                <Input placeholder="YYYY-MM-DD" />
              </Form.Item>
            ) : null}
            <Form.Item
              name="memo"
              label={action?.kind === "REFUND" ? "退款原因" : "说明"}
            >
              <Input.TextArea rows={2} maxLength={200} />
            </Form.Item>
          </Form>
        )}
        {action && "item" in action ? (
          <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
            {`当前商品：${action.item.name}，金额 ${action.item.amount}，已收 ${action.item.paidAmount}，已退 ${action.item.refundedAmount}，已消费 ${action.item.consumedAmount}`}
          </Typography.Paragraph>
        ) : null}
      </Modal>
    </>
  );
}
