import { QueryContent, AccessDenied } from "../../shared/ui/Page";
import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Checkbox,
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
import { newRequestId } from "../../shared/ids";
import { BusinessAttachmentButton } from "../shared/BusinessAttachmentPanel";

type CashRefundView = components["schemas"]["CashRefundView"];
type StudentBalance = components["schemas"]["StudentBalance"];

const STATUS_LABEL: Record<string, string> = {
  PENDING: "待审批 · 已冻结",
  FAILED: "支付失败 · 已冻结",
  EXECUTING: "已登记执行 · 待确认",
  UNKNOWN: "待对账 · 已冻结",
  LEGACY: "旧单待财务核查",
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
          (action !== "REFUND_HOURS" || !!item.requestedHours) &&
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
  canOverride = false,
  canApplyRefund = true,
  reversalAllowed,
  canReconcileRefund = false,
  canPayRefund = true,
  canExecuteRefund = false,
  canCancelRefund = false,
  canReconcile = true,
  enrollmentActive = false,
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
  canOverride?: boolean;
  canApplyRefund?: boolean;
  reversalAllowed?: (code: string) => boolean;
  canReconcileRefund?: boolean;
  canPayRefund?: boolean;
  canExecuteRefund?: boolean;
  canCancelRefund?: boolean;
  canReconcile?: boolean;
  enrollmentActive?: boolean;
  canMaintainGoods?: boolean;
  canRefundGoods?: boolean;
  canReviewGoods?: boolean;
  canCorrectPrice?: boolean;
  onUnauthorized: () => void;
  onChanged: () => void;
}) {
  const [error, setError] = useState("");
  const client = useQueryClient();
  function refreshReturns() {
    void client.invalidateQueries({
      queryKey: ["hours-reversals", enrollmentId],
    });
    void client.invalidateQueries({
      queryKey: ["refund-approvals", schoolId, enrollmentId],
    });
    if (canReadFunds) void serviceFeeRefunds.refetch();
  }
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

  return (
    <>
      {canReadFunds && reversalAllowed && (
        <HoursCorrections
          key={enrollmentId}
          id={enrollmentId}
          allowed={reversalAllowed}
          onChanged={() => {
            void balance.refetch();
            void fees.refetch();
            void serviceFeeRefunds.refetch();
            if (canReconcile) void reconciliation.refetch();
            onChanged();
          }}
          onUnauthorized={onUnauthorized}
        />
      )}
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
        {courses.length > 0 && (
          <>
            {" "}
            <Descriptions.Item label="可退上限（课时费）">
              {refundableCap === null ? "—" : refundableCap.toFixed(2)}
            </Descriptions.Item>
            <Descriptions.Item label="已消费金额">
              {canReconcile
                ? (reconciliation.data?.consumedAmount ?? "—")
                : "无教务查看权限"}
            </Descriptions.Item>
            <Descriptions.Item label="剩余课时">
              {canReconcile
                ? (reconciliation.data?.remainingHours ?? "—")
                : "—"}
            </Descriptions.Item>
          </>
        )}
      </Descriptions>
      <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>
        退课、退回账户和确认付款分别按业务发生月份记账。冲正另须核对原单月份和操作日是否开放。
      </Typography.Paragraph>
      {error ? (
        <Alert title={error} type="error" showIcon style={{ marginTop: 8 }} />
      ) : null}
      <Space wrap style={{ marginTop: 12 }}>
        {canApplyRefund && (
          <>
            {" "}
            {courses.length > 0 && (
              <Button onClick={() => setCancelling(true)}>
                退课时并退回账户
              </Button>
            )}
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
            refreshReturns();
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
                { title: "原渠道", dataIndex: "channel" },
                {
                  title: "收款人",
                  dataIndex: "payee",
                  render: (_, r) => (
                    <>
                      {r.payee}{" "}
                      {r.groupPaymentId && (
                        <Tag title={r.groupPaymentId}>
                          团培原单 {r.groupPaymentId.slice(-8)}
                        </Tag>
                      )}
                      {r.originalPayer && (
                        <Tag color="orange">
                          变更申请 · 原付款人 {r.originalPayer}
                          {r.bankTail && " · 尾号 " + r.bankTail}
                        </Tag>
                      )}
                    </>
                  ),
                },
                { title: "凭据", dataIndex: "reference" },
                {
                  title: "实际付款（上海）",
                  dataIndex: "paidAt",
                  render: (
                    value: string | undefined,
                    record: CashRefundView,
                  ) =>
                    value && !record.confirmedAt
                      ? "历史时间待核实"
                      : value
                        ? new Date(value).toLocaleString("zh-CN", {
                            timeZone: "Asia/Shanghai",
                          })
                        : "—",
                },
                {
                  title: "确认入账（上海）",
                  dataIndex: "confirmedAt",
                  render: (value?: string) =>
                    value
                      ? new Date(value).toLocaleString("zh-CN", {
                          timeZone: "Asia/Shanghai",
                        })
                      : "—",
                },
                {
                  title: "操作",
                  key: "actions",
                  render: (_: unknown, refund: CashRefundView) => (
                    <Space wrap>
                      {refund.status === "UNKNOWN" &&
                      canReconcileRefund &&
                      canPayRefund ? (
                        <Button size="small" onClick={() => setPaying(refund)}>
                          核实结果
                        </Button>
                      ) : refund.status === "EXECUTING" && canPayRefund ? (
                        <Button size="small" onClick={() => setPaying(refund)}>
                          登记支付结果
                        </Button>
                      ) : refund.status === "PREPARED" ||
                        refund.status === "FAILED" ? (
                        <>
                          {canExecuteRefund && (
                            <Button
                              size="small"
                              onClick={() => setPaying(refund)}
                            >
                              登记付款执行
                            </Button>
                          )}
                          {canCancelRefund && (
                            <Button
                              size="small"
                              danger
                              onClick={() => void cancelRefund(refund)}
                            >
                              确认未付并取消
                            </Button>
                          )}
                        </>
                      ) : refund.status === "PAID" && refund.id ? (
                        <>
                          <Button
                            size="small"
                            onClick={() => setDocumentId(refund.id)}
                          >
                            退款凭证
                          </Button>
                          {Number(refund.recoveredAmount) > 0 &&
                            Number(refund.recoveredAmount) <
                              Number(refund.amount) && (
                              <Tag color="orange">
                                已追回 {refund.recoveredAmount} 元
                              </Tag>
                            )}
                          {refund.recoveryReceiptId ||
                          Number(refund.recoveredAmount) ===
                            Number(refund.amount) ? (
                            <Tag color="green">已追回</Tag>
                          ) : (
                            canReconcileRefund && (
                              <RecoveryButton
                                refund={refund}
                                receipts={receipts}
                                onChanged={() => {
                                  void refunds.refetch();
                                  onChanged();
                                }}
                                onUnauthorized={onUnauthorized}
                              />
                            )
                          )}
                        </>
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
        enrollmentActive={enrollmentActive}
        canMaintainGoods={canMaintainGoods}
        canRefundGoods={canRefundGoods}
        canReviewGoods={canReviewGoods}
        canCorrectPrice={canCorrectPrice}
        onUnauthorized={onUnauthorized}
        onChanged={onChanged}
      />
      {cancelling ? (
        <CancelHoursModal
          canOverride={canOverride}
          canReadApproval={reversalAllowed?.("APPROVAL_READ") ?? true}
          enrollmentId={enrollmentId}
          schoolId={schoolId}
          courses={courses}
          onCancel={() => setCancelling(false)}
          onDone={() => {
            setCancelling(false);
            refreshReturns();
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
  canReadApproval = true,
  canOverride = false,
  enrollmentId,
  schoolId,
  courses = [],
  onCancel,
  onDone,
  onError,
}: {
  canOverride?: boolean;
  canReadApproval?: boolean;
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
  const approvals = useRefundApprovals(
    canReadApproval ? schoolId : undefined,
    enrollmentId,
    "REFUND_HOURS",
  );

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    if (values.amount != null && (!approvalId || !values.reason?.trim())) {
      onError("特殊退费需填写原因并选择他人已批准的审批单。");
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      const { response, error } = await api.POST(
        "/api/funds/enrollments/{id}/cancel-hours",
        {
          params: { path: { id: enrollmentId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            hours: String(values.hours),
            reason: values.reason || undefined,
            curriculumId:
              values.curriculumId ||
              (courses.length === 1 ? courses[0].curriculumId : undefined),
            amount:
              !canOverride || values.amount == null
                ? undefined
                : String(values.amount),
            approvalId: approvalId ?? undefined,
          },
        },
      );
      if (response.status === 409) {
        const code = (error as { code?: string } | undefined)?.code;
        onError(
          code === "PERIOD_LOCKED"
            ? "退课当月已锁定。"
            : code === "REFUND_SOURCE_UNCLEAR"
              ? "历史消费或退课无法归属课程，请交财务复核。"
              : code?.startsWith("APPROVAL_")
                ? "请核对审批单的原课程、课时、金额及状态。历史审批单缺少课时时须核实后重新申请。"
                : "请核对可退课时、退费上限及重复请求。",
        );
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
          <Form.Item
            label="退哪门课程"
            name="curriculumId"
            rules={[{ required: true, message: "请选择课程" }]}
          >
            <Select
              allowClear
              options={courses.map((course) => ({
                value: course.curriculumId,
                label: course.curriculumName,
              }))}
              disabled={busy}
              placeholder="请选择本次退课的课程"
            />
          </Form.Item>
        ) : null}
        <Typography.Paragraph type="secondary">
          默认按课程优惠后成交价与原购课时计算，最后一次扣除已消费和已退金额后结清。
        </Typography.Paragraph>
        {canOverride && (
          <Form.Item
            label="自定义退费额（元，可空）"
            name="amount"
            extra="改高或改低均需说明原因并由他人审批。"
          >
            <InputNumber
              min={0.01}
              precision={2}
              style={{ width: "100%" }}
              disabled={busy}
            />
          </Form.Item>
        )}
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
          {!canReadApproval ? (
            <Input
              placeholder="填写已批准的审批单编号，免批可留空"
              value={approvalId}
              onChange={(e) =>
                setApprovalId(e.target.value.trim() || undefined)
              }
              disabled={busy}
            />
          ) : (
            <Select
              allowClear
              value={approvalId}
              onChange={(value) => setApprovalId(value)}
              loading={approvals.isFetching}
              options={(approvals.isSuccess ? approvals.data : []).map(
                (item) => ({
                  value: item.id,
                  label: [
                    item.amount + " 元",
                    item.requestedHours ? item.requestedHours + " 课时" : null,
                    courses.find((c) => c.curriculumId === item.refundSubjectId)
                      ?.curriculumName,
                    item.reason,
                  ]
                    .filter(Boolean)
                    .join(" / "),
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
          )}
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={
            busy ||
            (canReadApproval &&
              !!approvalId &&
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
  available,
  receipts = [],
  onCancel,
  onDone,
}: {
  enrollmentId: string;
  schoolId?: string;
  available: string;
  receipts?: components["schemas"]["Receipt"][];
  onCancel: () => void;
  onDone: () => void;
}) {
  const [error, onError] = useState("");
  const [busy, setBusy] = useState(false);
  const request = useRef<{ key: string; id: string } | null>(null);
  const [form] = Form.useForm();
  const changed = Form.useWatch("changed", form);
  const channel = Form.useWatch(["destination", "channel"], form);
  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    onError("");
    setBusy(true);
    try {
      const token = await csrf();
      const destination = values.changed ? values.destination : undefined;
      const amount = String(values.amount);
      const refundSources = values.sources.map(
        (x: { receiptId: string; amount: number }) => ({
          receiptId: x.receiptId,
          amount: String(x.amount),
        }),
      );
      const key = JSON.stringify([
        amount,
        refundSources,
        values.payee,
        destination,
        values.reason,
      ]);
      if (request.current?.key !== key)
        request.current = { key, id: newRequestId() };
      const { response, error } = await api.POST("/api/approval/requests", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId: request.current.id,
          enrollmentId,
          amount,
          action: "CASH_REFUND",
          reason: values.reason,
          payee: values.payee,
          destination,
          refundSources,
        },
      });
      if (!response.ok) {
        const code = (error as { code?: string } | undefined)?.code;
        onError(
          code === "APPROVAL_BELOW_CONTROL_FLOOR"
            ? "审批层级低于上级要求，请联系本校流程管理员调整审批节点。"
            : code === "APPROVAL_STAGE_NO_APPROVER"
              ? "缺少可独立办理的审批人，请联系本校流程管理员核对各级人选。"
              : response.status === 403
                ? "无本校退款申请权限。"
                : code === "REFUND_SOURCE_TOTAL_MISMATCH"
                  ? "来源合计必须与申请金额一致。"
                  : "退款申请未成功，请核对原单、可退余额和审批配置。",
        );
        return;
      }
      onDone();
    } catch {
      onError("提交结果不明，请先刷新退款记录核实。");
    } finally {
      setBusy(false);
    }
  }
  return (
    <Modal
      open
      title="申请对外退款"
      footer={null}
      onCancel={onCancel}
      closable={!busy}
      mask={{ closable: false }}
    >
      <Alert
        type="info"
        title={
          "当前可用 " +
          available +
          " 元。提交即冻结，审批通过后按原渠道分笔办理。"
        }
        description="优先退原付款人或原单位。变更须追加独立财务复核，原单有未付退款时须先核实并终止。"
      />
      <Form form={form} layout="vertical" initialValues={{ sources: [{}] }}>
        <Form.Item
          name="payee"
          label="已核实的原付款人或单位"
          rules={[{ required: true, whitespace: true }]}
        >
          <Input maxLength={100} />
        </Form.Item>
        <Form.Item name="changed" valuePropName="checked">
          <Checkbox>申请变更收款人或渠道</Checkbox>
        </Form.Item>
        {changed && (
          <>
            <Form.Item
              name={["destination", "recipient"]}
              preserve={false}
              label="实际收款人或单位"
              rules={[{ required: true, whitespace: true }]}
            >
              <Input maxLength={50} />
            </Form.Item>
            <Form.Item
              name={["destination", "channel"]}
              preserve={false}
              label="实际退款渠道"
              rules={[{ required: true }]}
            >
              <Select
                options={[
                  { value: "BANK", label: "银行转账" },
                  { value: "CASH", label: "现金" },
                ]}
              />
            </Form.Item>
            {channel === "BANK" && (
              <Form.Item
                name={["destination", "bankTail"]}
                preserve={false}
                label="收款账号末四位"
                rules={[
                  {
                    required: true,
                    pattern: /^[0-9]{4}$/,
                    message: "仅填写末四位数字",
                  },
                ]}
              >
                <Input maxLength={4} />
              </Form.Item>
            )}
            <Form.Item
              name={["destination", "reason"]}
              preserve={false}
              label="变更原因"
              rules={[{ required: true, whitespace: true }]}
            >
              <Input maxLength={50} />
            </Form.Item>
            <Form.Item
              name={["destination", "authorizationRef"]}
              preserve={false}
              label="身份核实及授权凭据编号"
              rules={[{ required: true, whitespace: true }]}
              extra="请勿填写完整账号或证件号码。"
            >
              <Input maxLength={40} />
            </Form.Item>
          </>
        )}
        <Form.Item
          name="reason"
          label="退款原因及核验依据"
          rules={[{ required: true, whitespace: true }]}
        >
          <Input maxLength={200} />
        </Form.Item>
        <Form.Item
          name="amount"
          label="申请总金额"
          rules={[{ required: true }]}
        >
          <InputNumber min={0.01} precision={2} />
        </Form.Item>
        <Form.List name="sources">
          {(fields, { add, remove }) => (
            <>
              {fields.map((field) => (
                <div key={field.key}>
                  <Form.Item
                    name={[field.name, "receiptId"]}
                    label="原收款"
                    rules={[{ required: true }]}
                  >
                    <Select
                      options={receipts
                        .filter(
                          (r) =>
                            r.status === "CONFIRMED" &&
                            r.purpose !== "DEPOSIT" &&
                            Number(r.availableAmount) > 0,
                        )
                        .map((r) => ({
                          value: r.id,
                          label:
                            r.occurredOn +
                            " " +
                            r.method +
                            " 可退 " +
                            r.availableAmount +
                            " 元 · " +
                            r.id?.slice(-6),
                        }))}
                    />
                  </Form.Item>
                  <Space>
                    <Form.Item
                      name={[field.name, "amount"]}
                      label="本来源金额"
                      rules={[{ required: true }]}
                    >
                      <InputNumber min={0.01} precision={2} />
                    </Form.Item>
                    {fields.length > 1 && (
                      <Button onClick={() => remove(field.name)}>移除</Button>
                    )}
                  </Space>
                </div>
              ))}
              <Button onClick={() => add()}>添加来源</Button>
            </>
          )}
        </Form.List>
        {error && <Alert role="alert" title={error} type="error" showIcon />}
        <Button type="primary" loading={busy} onClick={() => void save()}>
          提交审批并冻结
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
  const executing = refund.status === "PREPARED" || refund.status === "FAILED";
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
      const { response, error } = await api.POST(
        "/api/funds/refunds/{id}/confirm",
        {
          params: { path: { id: refund.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: refund.version,
            reference: values.reference,
            paidAt:
              !executing &&
              ["PAID", "VERIFIED_PAID"].includes(values.result) &&
              values.paidAt
                ? values.paidAt.replace(/\.000$/, "") +
                  (values.paidAt.length === 16 ? ":00" : "") +
                  "+08:00"
                : undefined,
            result: executing
              ? "EXECUTE"
              : values.result === "PAID"
                ? undefined
                : values.result,
          },
        },
      );
      if (response.status === 409) {
        const code = (error as { code?: string } | undefined)?.code;
        onError(
          code === "REFUND_PAYMENT_TIME_INVALID"
            ? "实付时间不得早于本次执行登记或晚于当前时间，请核对回单。"
            : code === "REFUND_ROLE_CONFLICT"
              ? "本单岗位冲突，请更换独立经办人或确认人。"
              : code === "PERIOD_LOCKED"
                ? "付款所属月份已锁定。"
                : "状态已变化，请刷新核对，切勿重复付款。",
        );
        return;
      }
      if (!response.ok) {
        onError("确认支付失败，请核对凭据与权限。");
        return;
      }
      onDone();
    } catch {
      onError("提交结果不明，请先刷新并核对流水，不要重复付款。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`${executing ? "登记付款执行" : "登记退款结果"} ${refund.amount} 元`}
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
        title={executing ? "核对后先登记，再办理付款" : "按真实支付结果登记"}
        description={
          executing
            ? "登记不会发起转账或扣账。成功后保持冻结，禁止取消或再次执行，请由有确认权限的人员核对结果。"
            : "只有支付成功才扣减账户。支付失败或结果不明继续冻结，结果不明时禁止重付。"
        }
      />
      <Form form={form} layout="vertical" style={{ marginTop: 12 }}>
        <Typography.Paragraph>
          {refund.channel} · {refund.payee}{" "}
          {refund.bankTail && " · 尾号 " + refund.bankTail}
          {refund.originalPayer &&
            " · 特批变更，原付款人 " + refund.originalPayer}
        </Typography.Paragraph>
        {!executing && refund.reference && (
          <p>上一笔登记凭据 · {refund.reference}</p>
        )}
        {!executing && (
          <Form.Item
            label="核实结果"
            name="result"
            rules={[{ required: true }]}
            initialValue={refund.status === "UNKNOWN" ? undefined : "PAID"}
          >
            <Select
              options={
                refund.status === "UNKNOWN"
                  ? [
                      { value: "VERIFIED_PAID", label: "对账已支付" },
                      { value: "VERIFIED_UNPAID", label: "对账确认未付" },
                    ]
                  : [
                      { value: "PAID", label: "已实际支付" },
                      { value: "FAILED", label: "支付失败，保留冻结" },
                      { value: "UNKNOWN", label: "结果不明，冻结待查" },
                    ]
              }
            />
          </Form.Item>
        )}
        {!executing && (
          <Form.Item noStyle shouldUpdate>
            {({ getFieldValue }) =>
              ["PAID", "VERIFIED_PAID"].includes(getFieldValue("result")) ? (
                <Form.Item
                  name="paidAt"
                  label="实际付款时间（上海）"
                  preserve={false}
                  rules={[
                    { required: true, message: "请按支付回单填写实际付款时间" },
                  ]}
                  extra="按实付月份入账。跨月核实时请填写原回单时间。"
                >
                  <Input type="datetime-local" step={1} disabled={busy} />
                </Form.Item>
              ) : null
            }
          </Form.Item>
        )}
        <Form.Item
          label={executing ? "执行单号" : "支付凭据"}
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
          {executing ? "确认登记执行" : "保存支付结果"}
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

type Correction = components["schemas"]["HoursReversal"];
const correctionSteps = [
  "申请冲正",
  "业务核实",
  "财务审批",
  "执行冲正",
  "已冲正",
];
function HoursCorrections({
  id,
  allowed,
  onChanged,
  onUnauthorized,
}: {
  id: string;
  allowed: (code: string) => boolean;
  onChanged: () => void;
  onUnauthorized: () => void;
}) {
  const [row, setRow] = useState<Correction>();
  const [closure, setClosure] = useState("");
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const list = useQuery({
    queryKey: ["hours-reversals", id],
    queryFn: async ({ signal }) => {
      const { response, data } = await api.GET(
        "/api/funds/enrollments/{id}/hours-reversals",
        { params: { path: { id } }, signal },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("冲正记录读取失败");
      return data;
    },
  });
  async function advance(item: Correction) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response, error } = await api.POST(
        "/api/funds/enrollments/{id}/hours-reversals/{original}",
        {
          params: { path: { id, original: item.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            action:
              closure ||
              ["SUBMIT", "VERIFY", "APPROVE", "EXECUTE"][item.stage!],
            attempt: item.attempt ?? 1,
            note,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        const reasons: Record<string, string> = {
          REVERSAL_STAGE_CHANGED: "办理进度已变化，请关闭窗口后重新查看。",
          REVERSAL_INDEPENDENCE_REQUIRED: "请由未参与前序操作的独立人员办理。",
          REVERSAL_PAYMENT_BLOCKED:
            "请先终止未付退款并解冻，已支付的款项须专项处理。",
          REVERSAL_DEPENDENCIES_CHANGED:
            "退课后发生消课、转班或资金变动，请先核实关联业务。",
          REFUND_SOURCE_INSUFFICIENT: "原收款或可用余额不足。",
        };
        setError(
          reasons[(error as { code?: string } | undefined)?.code ?? ""] ??
            "办理失败，请核实会计期间、权限和原收款。",
        );
        return;
      }
      setRow(undefined);
      onChanged();
    } catch (e) {
      if (e instanceof SessionExpired) onUnauthorized();
      else setError("未确认办理结果，请刷新记录后核实。");
    } finally {
      setBusy(false);
      void list.refetch();
    }
  }
  if (list.error)
    return (
      <Alert
        type="warning"
        title={list.error.message}
        action={<Button onClick={() => void list.refetch()}>重试</Button>}
      />
    );
  if (!list.data?.length) return null;
  return (
    <>
      <Typography.Title level={5}>退课与项目退费冲正</Typography.Title>
      <Table<Correction>
        rowKey="id"
        size="small"
        pagination={{ pageSize: 4 }}
        dataSource={list.data}
        columns={[
          {
            title: "原单类型",
            render: (_, r) => (r.kind === "SERVICE" ? "项目退费" : "退课"),
          },
          { title: "退费日期", dataIndex: "date" },
          { title: "课时", dataIndex: "hours" },
          { title: "退费金额（元）", dataIndex: "amount" },
          { title: "回到账户（元）", dataIndex: "released" },
          {
            title: "下一步",
            render: (_, r) => {
              const stage = r.stage!;
              const available =
                stage < 4 &&
                allowed(
                  [
                    "REFUND_APPLY",
                    "HOURS_REVERSAL_VERIFY",
                    "HOURS_REVERSAL_APPROVE",
                    "HOURS_REVERSAL_EXECUTE",
                  ][stage],
                );
              const open = (action = "") => {
                setRow(r);
                setNote("");
                setError("");
                setClosure(action);
              };
              return (
                <Space wrap>
                  {available ? (
                    <Button onClick={() => open()}>
                      {correctionSteps[stage]}
                    </Button>
                  ) : (
                    correctionSteps[stage]
                  )}
                  {(stage === 1 || stage === 2) && (
                    <>
                      {available && (
                        <Button
                          danger
                          onClick={() =>
                            open(
                              stage === 1 ? "REJECT_VERIFY" : "REJECT_APPROVE",
                            )
                          }
                        >
                          驳回
                        </Button>
                      )}
                      {allowed("REFUND_APPLY") && (
                        <Button onClick={() => open("WITHDRAW")}>
                          撤回本人申请
                        </Button>
                      )}
                    </>
                  )}
                  {stage === 0 && r.lastOutcome && (
                    <Typography.Text type="secondary">
                      {r.lastOutcome === "REJECT" ? "上次驳回" : "上次撤回"} ·{" "}
                      {r.lastReason}
                    </Typography.Text>
                  )}
                </Space>
              );
            },
          },
        ]}
      />
      <Modal
        open={!!row}
        title={
          closure
            ? closure === "WITHDRAW"
              ? "撤回本人申请"
              : "驳回冲正申请"
            : correctionSteps[row?.stage ?? 0]
        }
        confirmLoading={busy}
        okButtonProps={{ disabled: !note.trim() }}
        okText="确认办理"
        onOk={() => row && void advance(row)}
        onCancel={() => setRow(undefined)}
      >
        <p>
          {row?.kind === "SERVICE" ? "项目退费" : "退课"}原单 {row?.id}
        </p>
        <p>
          整笔恢复{" "}
          {row?.kind === "SERVICE"
            ? "项目应收（已发生的额外消费保留）"
            : row?.hours + " 课时和应收"}{" "}
          {row?.amount} 元，按原收款恢复分配 {row?.released} 元。
        </p>
        {row?.proof && <p>申请凭据 · {row.proof}</p>}
        <Input.TextArea
          maxLength={200}
          placeholder={
            closure
              ? "填写终止原因"
              : row?.stage === 0
                ? "填写冲正原因和凭证编号"
                : "填写核实依据或办理意见"
          }
          value={note}
          onChange={(e) => setNote(e.target.value)}
        />
        {error && <Alert type="error" title={error} />}
      </Modal>
    </>
  );
}

function RecoveryButton({
  refund,
  receipts,
  onChanged,
  onUnauthorized,
}: {
  refund: components["schemas"]["CashRefundView"];
  receipts: components["schemas"]["Receipt"][];
  onChanged: () => void;
  onUnauthorized: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [receipt, setReceipt] = useState<string>();
  const [proof, setProof] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const remainingCents =
    Math.round(Number(refund.amount) * 100) -
    Math.round(Number(refund.recoveredAmount ?? 0) * 100);
  async function confirm() {
    if (!receipt || !proof.trim() || !refund.id) return;
    setBusy(true);
    try {
      const t = await csrf();
      const { response } = await api.POST("/api/funds/refunds/{id}/recovery", {
        params: { path: { id: refund.id } },
        headers: { [t.headerName!]: t.token! },
        body: { receiptId: receipt, proof },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          "核实未通过，请核对原付款人、独立对账权限、收款时间及金额，检查有无重复关联。",
        );
        return;
      }
      setOpen(false);
      onChanged();
    } catch (e) {
      if (e instanceof SessionExpired) onUnauthorized();
      else setError("请刷新核对追回记录。");
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <Button
        size="small"
        onClick={() => {
          setReceipt(undefined);
          setProof("");
          setError("");
          setOpen(true);
        }}
      >
        核实追回
      </Button>
      <Modal
        title="关联实际追回的收款"
        open={open}
        confirmLoading={busy}
        onCancel={() => setOpen(false)}
        onOk={() => void confirm()}
        okText="确认关联"
        okButtonProps={{ disabled: !receipt || !proof.trim() }}
      >
        <p>
          已付款 {refund.amount} 元，已追回 {refund.recoveredAmount ?? "0.00"}{" "}
          元，待追回 {(remainingCents / 100).toFixed(2)}
          元。请先登记实际收回的款项，再由独立对账人核对原付款人和凭证。关联不会重复入账。
        </p>
        <Select
          style={{ width: "100%" }}
          aria-label="追回收款单"
          placeholder="选择不超过待追回金额的未分配收款"
          value={receipt}
          onChange={setReceipt}
          options={receipts
            .filter(
              (r) =>
                r.id !== refund.sourceReceiptId &&
                r.studentId === refund.studentId &&
                r.status === "CONFIRMED" &&
                r.purpose !== "DEPOSIT" &&
                (!r.intendedEnrollmentId ||
                  r.intendedEnrollmentId === refund.enrollmentId) &&
                !refund.recoveryReceiptIds?.includes(r.id ?? "") &&
                Number(r.amount) > 0 &&
                Math.round(Number(r.amount) * 100) <= remainingCents &&
                Number(r.availableAmount) === Number(r.amount),
            )
            .map((r) => ({
              label: [
                r.occurredOn,
                r.methodLabel ?? r.method,
                r.amount,
                r.id,
              ].join(" · "),
              value: r.id!,
            }))}
        />
        <Input.TextArea
          value={proof}
          onChange={(e) => setProof(e.target.value)}
          placeholder="填写实际追回凭证及核实依据"
          maxLength={200}
        />
        {error && <Alert type="error" title={error} />}
      </Modal>
    </>
  );
}
