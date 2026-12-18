import { QueryContent, AccessDenied } from "../../shared/ui/Page";
import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Descriptions,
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
import { api, csrf, SessionExpired } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { FormalReceiptDialog } from "./FormalReceiptDialog";
import { ServiceFeeRefundDialog } from "./ServiceFeeRefundDialog";
import { SettlementDetailPanels } from "./SettlementDetailPanels";
import { businessError } from "../shared/commercial";
import { newRequestId } from "../../shared/ids";
import { BusinessAttachmentButton } from "../shared/BusinessAttachmentPanel";

type CashRefundView = components["schemas"]["CashRefundView"];
type StudentBalance = components["schemas"]["StudentBalance"];

const STATUS_LABEL: Record<string, string> = {
  PREPARED: "待支付",
  PAID: "已支付",
  CANCELLED: "已取消",
};

/**
 * 退款面板：退课时并退到账户（第一步）→ 准备现金退款并冻结 → 确认实际已付（第二步）。
 *
 * 页面只提交课时、金额与版本；冻结与核销由服务端完成，支付凭据必须人工填写。
 */
function useRefundApprovals(
  schoolId: string | undefined,
  enrollmentId: string,
  action: "REFUND_HOURS" | "CASH_REFUND",
) {
  return useQuery({
    queryKey: ["refund-approvals", schoolId, enrollmentId, action],
    enabled: !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/requests", {
        params: { query: { schoolId: schoolId!, status: "APPROVED" } },
        signal,
      });
      if (!response.ok || !data)
        throw new Error(
          response.status === 403 ? "无权查看审批单" : "审批单加载失败",
        );
      return data.filter(
        (item) =>
          item.enrollmentId === enrollmentId &&
          item.action === action &&
          !item.usedAt,
      );
    },
  });
}
export function RefundPanel({
  enrollmentId,
  studentId,
  schoolId,
  courses,
  receipts = [],
  netAmount,
  version,
  canReadFunds = true,
  canApplyRefund = true,
  canPayRefund = true,
  canReconcile = true,
  canMaintainGoods = false,
  canRefundGoods = false,
  canReviewGoods = false,
  canCorrectPrice = false,
  onUnauthorized,
  onChanged,
}: {
  enrollmentId: string;
  studentId: string;
  schoolId: string;
  courses: components["schemas"]["CourseView"][];
  receipts?: components["schemas"]["Receipt"][];
  /** 当前净应收（含未退服务费）；用于展示课时费的可退上限。 */
  netAmount?: string;
  /** 报名当前版本号；原售价纠错按它做并发校验。 */
  version?: number;
  canReadFunds?: boolean;
  canApplyRefund?: boolean;
  canPayRefund?: boolean;
  canReconcile?: boolean;
  canMaintainGoods?: boolean;
  canRefundGoods?: boolean;
  canReviewGoods?: boolean;
  canCorrectPrice?: boolean;
  onUnauthorized: () => void;
  onChanged: () => void;
}) {
  const [error, setError] = useState("");
  const [cancelling, setCancelling] = useState(false);
  const [preparing, setPreparing] = useState(false);
  const [paying, setPaying] = useState<CashRefundView | null>(null);
  const [documentId, setDocumentId] = useState<string>();
  const [feeRefund, setFeeRefund] = useState(false);

  const balance = useQuery({
    enabled: canReadFunds,
    queryKey: ["balance", studentId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/balance", {
        params: { query: { studentId } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取账户余额");
      return data;
    },
  });
  const reconciliation = useQuery({
    enabled: canReconcile,
    queryKey: ["enrollment-reconciliation", enrollmentId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/enrollments/{id}/reconciliation",
        { params: { path: { id: enrollmentId } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) return null;
      return data;
    },
  });
  const refunds = useQuery({
    enabled: canReadFunds,
    queryKey: ["cash-refunds", enrollmentId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/refunds", {
        params: { query: { enrollmentId } },
        signal,
      });
      if (response.status === 403) throw new AccessDenied("无权查看现金退款单");
      if (!response.ok || !data) throw new Error("无法读取现金退款单");
      return data;
    },
  });

  const fees = useQuery({
    queryKey: ["enrollment-service-fees", enrollmentId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/enrollment/enrollments/{id}/service-fee-items",
        {
          params: { path: { id: enrollmentId } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取服务费项目");
      return data;
    },
  });
  const serviceFeeRefunds = useQuery({
    enabled: canReadFunds,
    queryKey: ["service-fee-refunds", enrollmentId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/funds/enrollments/{id}/service-fee-refunds",
        { params: { path: { id: enrollmentId } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new AccessDenied("无权查看服务费退费记录");
      if (!response.ok || !data) throw new Error("无法读取服务费退费记录");
      return data;
    },
  });

  async function cancelRefund(refund: CashRefundView) {
    if (cancelling) return;
    setError("");
    setCancelling(true);
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/funds/refunds/{id}/cancel", {
        params: { path: { id: refund.id! } },
        headers: { [token.headerName!]: token.token! },
        body: { expectedVersion: refund.version },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        setError("退款单状态已变化，请刷新后再操作。");
      } else if (!response.ok) {
        setError("取消失败，请核对现金退款权限。");
      }
      await refunds.refetch();
      await balance.refetch();
      if (canReconcile) await reconciliation.refetch();
      onChanged();
    } catch (failure) {
      // 会话在 csrf 阶段失效时不会再进入上面的 401 分支，必须在这里分流回登录页。
      if (failure instanceof SessionExpired) {
        onUnauthorized();
        return;
      }
      setError("网络中断，取消结果尚未确认，请刷新后核对。");
    } finally {
      setCancelling(false);
    }
  }

  // 可退上限按「净应收 − 未退服务费 − 已消费课时费」估算，与后端课时退款封顶口径一致。
  const serviceFeeRefundable = (fees.data ?? []).reduce(
    (sum, item) => sum + Number(item.refundable ?? 0),
    0,
  );
  const consumedAmount = Number(reconciliation.data?.consumedAmount ?? 0);
  const refundableCap =
    netAmount === undefined ||
    fees.data === undefined ||
    !canReconcile ||
    !reconciliation.data
      ? null
      : Math.max(0, Number(netAmount) - serviceFeeRefundable - consumedAmount);
  const latestReceiptMonth = receipts.reduce(
    (latest, item) =>
      item.occurredOn && (!latest || item.occurredOn > latest)
        ? item.occurredOn.slice(0, 7)
        : latest,
    "",
  );

  return (
    <>
      <Descriptions
        column={{ xs: 1, sm: 2, md: 3 }}
        size="small"
        bordered
        style={{ marginTop: 16 }}
      >
        {canReadFunds && (
          <>
            {" "}
            <Descriptions.Item label="账户总额">
              {balance.isSuccess ? balance.data.total : "—"}
            </Descriptions.Item>
            <Descriptions.Item label="冻结">
              {balance.isSuccess ? balance.data.reserved : "—"}
            </Descriptions.Item>
            <Descriptions.Item label="可用">
              {balance.isSuccess ? balance.data.available : "—"}
            </Descriptions.Item>
          </>
        )}
        <Descriptions.Item label="可退上限（课时费）">
          {refundableCap === null ? "—" : refundableCap.toFixed(2)}
        </Descriptions.Item>
        <Descriptions.Item label="已消费金额">
          {canReconcile
            ? (reconciliation.data?.consumedAmount ?? "—")
            : "无教务查看权限"}
        </Descriptions.Item>
        <Descriptions.Item label="剩余课时">
          {canReconcile ? (reconciliation.data?.remainingHours ?? "—") : "—"}
        </Descriptions.Item>
      </Descriptions>
      <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>
        退款与冲正按原收款月份回记
        {latestReceiptMonth ? `（当前收款月份 ${latestReceiptMonth}）` : ""}
        ；该月已锁定需先在财务锁月解锁，系统不会改记到当月。
      </Typography.Paragraph>
      {error ? (
        <Alert title={error} type="error" showIcon style={{ marginTop: 8 }} />
      ) : null}
      <Space wrap style={{ marginTop: 12 }}>
        {canApplyRefund && (
          <>
            {" "}
            <Button onClick={() => setCancelling(true)}>
              退课时并退回账户
            </Button>
            {fees.data?.length ? (
              <Button
                disabled={
                  !fees.data.some((item) => Number(item.refundable) > 0)
                }
                onClick={() => setFeeRefund(true)}
              >
                按项目退服务费
              </Button>
            ) : null}
            <Button
              disabled={
                !canReadFunds ||
                !balance.isSuccess ||
                Number(balance.data.available) <= 0
              }
              onClick={() => setPreparing(true)}
            >
              准备现金退款
            </Button>
          </>
        )}{" "}
        {canReadFunds && (
          <>
            <Button
              onClick={() => void refunds.refetch()}
              loading={refunds.isFetching}
            >
              刷新退款单
            </Button>
            <Typography.Text type="secondary">
              现金退出需在支付后单独确认
            </Typography.Text>
          </>
        )}
      </Space>
      {feeRefund && fees.data ? (
        <ServiceFeeRefundDialog
          enrollmentId={enrollmentId}
          items={fees.data}
          onCancel={() => setFeeRefund(false)}
          onUnauthorized={onUnauthorized}
          onSaved={() => {
            setFeeRefund(false);
            void fees.refetch();
            if (canReadFunds) void balance.refetch();
            if (canReconcile) void reconciliation.refetch();
            onChanged();
          }}
        />
      ) : null}
      {canReadFunds && (
        <>
          <QueryContent
            embedded
            loading={refunds.isPending}
            error={refunds.error}
            onRetry={() => void refunds.refetch()}
          >
            <Table
              rowKey="id"
              size="small"
              style={{ marginTop: 12 }}
              dataSource={refunds.data ?? []}
              pagination={false}
              columns={[
                { title: "金额", dataIndex: "amount" },
                {
                  title: "状态",
                  dataIndex: "status",
                  render: (status: string) => (
                    <Tag
                      color={
                        status === "PAID"
                          ? "green"
                          : status === "PREPARED"
                            ? "blue"
                            : undefined
                      }
                    >
                      {STATUS_LABEL[status] ?? status}
                    </Tag>
                  ),
                },
                { title: "凭据", dataIndex: "reference" },
                {
                  title: "操作",
                  key: "actions",
                  render: (_: unknown, refund: CashRefundView) => (
                    <Space wrap>
                      {refund.status === "PREPARED" && canPayRefund ? (
                        <>
                          <Button
                            size="small"
                            onClick={() => setPaying(refund)}
                          >
                            确认已付
                          </Button>
                          <Button
                            size="small"
                            danger
                            onClick={() => void cancelRefund(refund)}
                          >
                            取消
                          </Button>
                        </>
                      ) : refund.status === "PAID" && refund.id ? (
                        <Button
                          size="small"
                          onClick={() => setDocumentId(refund.id)}
                        >
                          退款凭证
                        </Button>
                      ) : null}
                      {refund.id ? (
                        <BusinessAttachmentButton
                          kind="CASH_REFUND"
                          ownerId={refund.id}
                          onUnauthorized={onUnauthorized}
                        />
                      ) : null}
                    </Space>
                  ),
                },
              ]}
              locale={{ emptyText: "还没有现金退款单" }}
            />
          </QueryContent>
          <QueryContent
            embedded
            loading={serviceFeeRefunds.isPending}
            error={serviceFeeRefunds.error}
            onRetry={() => void serviceFeeRefunds.refetch()}
          >
            {" "}
            {serviceFeeRefunds.data?.length ? (
              <Table
                rowKey="id"
                size="small"
                style={{ marginTop: 12 }}
                dataSource={serviceFeeRefunds.data}
                pagination={false}
                title={() => "服务费退费记录"}
                columns={[
                  { title: "金额", dataIndex: "amount" },
                  {
                    title: "原因",
                    dataIndex: "reason",
                    render: (value?: string) => value || "—",
                  },
                  {
                    title: "状态",
                    dataIndex: "reversed",
                    render: (reversed: boolean) =>
                      reversed ? (
                        <Tag>已冲正</Tag>
                      ) : (
                        <Tag color="green">有效</Tag>
                      ),
                  },
                  {
                    title: "时间",
                    dataIndex: "occurredAt",
                    render: (value: string) => new Date(value).toLocaleString(),
                  },
                  {
                    title: "附件",
                    render: (
                      _: unknown,
                      refund: components["schemas"]["ServiceFeeRefundView"],
                    ) =>
                      refund.id ? (
                        <BusinessAttachmentButton
                          kind="SERVICE_FEE_REFUND"
                          ownerId={refund.id}
                          onUnauthorized={onUnauthorized}
                        />
                      ) : null,
                  },
                ]}
              />
            ) : null}
          </QueryContent>
        </>
      )}{" "}
      <SettlementDetailPanels
        enrollmentId={enrollmentId}
        schoolId={schoolId}
        courses={courses}
        version={version}
        canMaintainGoods={canMaintainGoods}
        canRefundGoods={canRefundGoods}
        canReviewGoods={canReviewGoods}
        canCorrectPrice={canCorrectPrice}
        onUnauthorized={onUnauthorized}
        onChanged={onChanged}
      />
      {cancelling ? (
        <CancelHoursModal
          enrollmentId={enrollmentId}
          schoolId={schoolId}
          courses={courses}
          onCancel={() => setCancelling(false)}
          onDone={() => {
            setCancelling(false);
            if (canReadFunds) void balance.refetch();
            if (canReadFunds) void refunds.refetch();
            if (canReconcile) void reconciliation.refetch();
            onChanged();
          }}
          onError={setError}
        />
      ) : null}
      {preparing ? (
        <PrepareRefundModal
          enrollmentId={enrollmentId}
          schoolId={schoolId}
          receipts={receipts}
          available={balance.data?.available ?? "0.00"}
          onCancel={() => setPreparing(false)}
          onDone={() => {
            setPreparing(false);
            if (canReadFunds) void balance.refetch();
            if (canReadFunds) void refunds.refetch();
            onChanged();
          }}
          onError={setError}
        />
      ) : null}
      {documentId ? (
        <FormalReceiptDialog
          id={documentId}
          refund
          onClose={() => setDocumentId(undefined)}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {paying ? (
        <ConfirmPaidModal
          refund={paying}
          onCancel={() => setPaying(null)}
          onDone={() => {
            setPaying(null);
            if (canReadFunds) void balance.refetch();
            if (canReadFunds) void refunds.refetch();
            onChanged();
          }}
          onError={setError}
        />
      ) : null}
    </>
  );
}

export function CancelHoursModal({
  enrollmentId,
  schoolId,
  courses = [],
  onCancel,
  onDone,
  onError,
}: {
  enrollmentId: string;
  schoolId?: string;
  courses?: components["schemas"]["CourseView"][];
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [approvalId, setApprovalId] = useState<string>();
  const [form] = Form.useForm();
  const approvals = useRefundApprovals(schoolId, enrollmentId, "REFUND_HOURS");

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/funds/enrollments/{id}/cancel-hours",
        {
          params: { path: { id: enrollmentId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            hours: String(values.hours),
            reason: values.reason || undefined,
            curriculumId: values.curriculumId || undefined,
            amount: values.amount == null ? undefined : String(values.amount),
            approvalId: approvalId ?? undefined,
          },
        },
      );
      if (response.status === 409) {
        onError("可退课时不足或请求重复，请核对后再提交。");
        return;
      }
      if (!response.ok) {
        onError("退课时失败，请核对退课时权限。");
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="退课时并退回账户"
      open
      onCancel={onCancel}
      mask={{ closable: false }}
      keyboard={!busy}
      closable={!busy}
      footer={null}
    >
      <Form form={form} layout="vertical">
        <Form.Item
          label="本次退课时"
          name="hours"
          rules={[{ required: true, message: "请输入课时" }]}
        >
          <InputNumber
            min={0.01}
            precision={2}
            style={{ width: "100%" }}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item label="原因" name="reason">
          <Input maxLength={200} disabled={busy} />
        </Form.Item>
        {courses.length > 1 ? (
          <Form.Item label="退哪门课程（模式 2/3/5 必填）" name="curriculumId">
            <Select
              allowClear
              options={courses.map((course) => ({
                value: course.curriculumId,
                label: `${course.curriculumName}（剩 ${course.hours} 课时 / ${course.amount} 元）`,
              }))}
              disabled={busy}
              placeholder="按总额退课时可留空"
            />
          </Form.Item>
        ) : null}
        <Form.Item
          label="自定义退费额（元，可空）"
          name="amount"
          extra="模式 4/5 用它重算退课后单价"
        >
          <InputNumber
            min={0.01}
            precision={2}
            style={{ width: "100%" }}
            disabled={busy}
          />
        </Form.Item>
        {approvals.error && (
          <Alert
            type="warning"
            title={approvals.error.message}
            action={
              <Button onClick={() => void approvals.refetch()}>重试</Button>
            }
          />
        )}
        <Form.Item label="已批准的审批单（策略要求时必填）">
          <Select
            allowClear
            value={approvalId}
            onChange={(value) => setApprovalId(value)}
            loading={approvals.isFetching}
            options={(approvals.isSuccess ? approvals.data : []).map(
              (item) => ({
                value: item.id,
                label: `${item.amount} 元 / ${item.reason ?? "无原因"}`,
              }),
            )}
            placeholder="无需审批时可留空"
            disabled={busy}
            notFoundContent={
              approvals.error
                ? "审批单读取失败"
                : approvals.isFetching
                  ? "正在读取审批单…"
                  : "没有可用的已批准审批单"
            }
          />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={
            busy ||
            (!!approvalId &&
              (!approvals.isSuccess ||
                !approvals.data.some((item) => item.id === approvalId)))
          }
        >
          确认退课时
        </Button>
      </Form>
    </Modal>
  );
}

export function PrepareRefundModal({
  enrollmentId,
  schoolId,
  available,
  receipts = [],
  onCancel,
  onDone,
  onError,
}: {
  enrollmentId: string;
  schoolId?: string;
  available: string;
  receipts?: components["schemas"]["Receipt"][];
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [approvalId, setApprovalId] = useState<string>();
  const [sourceReceiptId, setSourceReceiptId] = useState<string>();
  const request = useRef<{ key: string; id: string } | null>(null);
  const [form] = Form.useForm();
  const approvals = useRefundApprovals(schoolId, enrollmentId, "CASH_REFUND");

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      const amount = String(values.amount);
      const key = JSON.stringify([amount, approvalId, sourceReceiptId]);
      if (request.current?.key !== key)
        request.current = { key, id: newRequestId() };
      const { response, error: problem } = await api.POST(
        "/api/funds/refunds",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: request.current.id,
            enrollmentId,
            amount,
            approvalId,
            sourceReceiptId,
          },
        },
      );
      if (response.status === 409) {
        const details = (problem ??
          (await response.json().catch(() => null))) as {
          code?: string;
        } | null;
        onError(
          details?.code === "APPROVAL_REQUIRED"
            ? "该金额超过免批额度：请先申请并取得审批，再引用审批单准备退款。"
            : businessError(details, "可用余额不足或请求重复，请核对后重试。"),
        );
        return;
      }
      if (!response.ok) {
        onError("准备退款失败，请核对现金退款权限。");
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="准备现金退款"
      open
      onCancel={onCancel}
      mask={{ closable: false }}
      keyboard={!busy}
      closable={!busy}
      footer={null}
    >
      <Typography.Text type="secondary">
        当前可用余额：{available}
      </Typography.Text>
      <Form form={form} layout="vertical">
        <Form.Item
          label="退款金额（元）"
          name="amount"
          rules={[{ required: true, message: "请输入金额" }]}
        >
          <InputNumber
            min={0.01}
            precision={2}
            style={{ width: "100%" }}
            disabled={busy}
          />
        </Form.Item>
        {receipts.length ? (
          <Form.Item label="原收款">
            <Select
              allowClear
              value={sourceReceiptId}
              onChange={setSourceReceiptId}
              options={receipts
                .filter(
                  (item) =>
                    item.status === "CONFIRMED" &&
                    Number(item.availableAmount) > 0,
                )
                .map((item) => ({
                  value: item.id,
                  label: `${item.occurredOn} · 实收 ${item.amount} 元 · 可退 ${item.availableAmount} 元`,
                }))}
              placeholder="有多笔关联收据时请选择来源"
              disabled={busy}
            />
          </Form.Item>
        ) : null}
        {approvals.error && (
          <Alert
            type="warning"
            title={approvals.error.message}
            action={
              <Button onClick={() => void approvals.refetch()}>重试</Button>
            }
          />
        )}
        <Form.Item label="已批准的审批单（策略要求时必填）">
          <Select
            allowClear
            value={approvalId}
            onChange={(value) => setApprovalId(value)}
            loading={approvals.isFetching}
            options={(approvals.isSuccess ? approvals.data : []).map(
              (item) => ({
                value: item.id,
                label: `${item.amount} 元 / ${item.reason ?? "无原因"}`,
              }),
            )}
            placeholder="无需审批时可留空"
            disabled={busy}
            notFoundContent={
              approvals.error
                ? "审批单读取失败"
                : approvals.isFetching
                  ? "正在读取审批单…"
                  : "没有可用的已批准审批单"
            }
          />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={
            busy ||
            (!!approvalId &&
              (!approvals.isSuccess ||
                !approvals.data.some((item) => item.id === approvalId)))
          }
        >
          冻结并生成退款单
        </Button>
      </Form>
    </Modal>
  );
}

export function ConfirmPaidModal({
  refund,
  onCancel,
  onDone,
  onError,
}: {
  refund: CashRefundView;
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm();

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/funds/refunds/{id}/confirm", {
        params: { path: { id: refund.id! } },
        headers: { [token.headerName!]: token.token! },
        body: { expectedVersion: refund.version, reference: values.reference },
      });
      if (response.status === 409) {
        onError("退款单状态已变化，请刷新后再确认。");
        return;
      }
      if (!response.ok) {
        onError("确认支付失败，请核对凭据与权限。");
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`确认已支付 ${refund.amount} 元`}
      open
      onCancel={onCancel}
      mask={{ closable: false }}
      keyboard={!busy}
      closable={!busy}
      footer={null}
    >
      <Alert
        type="warning"
        showIcon
        title="只在现金已实际交付后确认"
        description="确认后账户扣减并记录现金退出；结果不确定时先核实单据，不要重复提交。"
      />
      <Form form={form} layout="vertical" style={{ marginTop: 12 }}>
        <Form.Item
          label="支付凭据"
          name="reference"
          rules={[
            { required: true, whitespace: true, message: "请填写凭据号" },
          ]}
        >
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          确认已付
        </Button>
      </Form>
    </Modal>
  );
}

/** 账户余额展示（测试与其他页面共用）。 */
export function BalanceView({
  balance,
}: {
  balance: StudentBalance | undefined;
}) {
  return (
    <Descriptions column={{ xs: 1, sm: 2, md: 3 }} size="small" bordered>
      <Descriptions.Item label="总额">
        {balance?.total ?? "—"}
      </Descriptions.Item>
      <Descriptions.Item label="冻结">
        {balance?.reserved ?? "—"}
      </Descriptions.Item>
      <Descriptions.Item label="可用">
        {balance?.available ?? "—"}
      </Descriptions.Item>
    </Descriptions>
  );
}
