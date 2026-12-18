import { useFinanceRequest } from "../finance/useFinanceRequest";
import { FinanceDateRange } from "../finance/FinanceDateRange";
import { useSettlementEnrollments } from "./useSettlementEnrollments";
import { SettlementEnrollmentSelect } from "./SettlementEnrollmentSelect";
import { financeAmount } from "./financeDisplay";
import { QueryContent } from "../../shared/ui/Page";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Table,
  Tabs,
  Typography,
} from "antd";
import type { TableColumnsType } from "antd";
import { api, csrf, downloadCsv } from "../../shared/http";

import { useSession } from "../../app/session";
import {
  Page,
  PageHeader,
  PageState,
  StatStrip,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";
import type { StatusTone } from "../../shared/ui/Page";

/** 服务费消费登记：金额、消费日期与说明。 */
interface ServiceFeeEntry {
  id: string;
  enrollmentId: string;
  itemId?: string | null;
  itemName?: string | null;
  amount: string;
  consumedOn: string;
  status: string;
  memo?: string | null;
  reviewReason?: string | null;
  reviewedBy?: string | null;
  reviewedAt?: string | null;
  createdBy: string;
  createdAt: string;
  version: number;
}

/** 额外消费单据：类别为最小集 MATERIAL/ACTIVITY/OTHER。 */
interface ExtraEntry {
  id: string;
  enrollmentId: string;
  classId?: string | null;
  lessonId?: string | null;
  category: string;
  amount: string;
  occurredOn: string;
  status: string;
  memo?: string | null;
  reviewReason?: string | null;
  reviewedBy?: string | null;
  reviewedAt?: string | null;
  createdBy: string;
  createdAt: string;
  version: number;
}

/** 差额台账：只承载课次更正与服务费两类来源（DEC-036）。 */
interface DifferenceEntry {
  id: string;
  schoolId: string;
  sourceType: string;
  sourceId: string;
  enrollmentId?: string | null;
  classId?: string | null;
  period: string;
  amountDelta: string;
  hoursDelta: string;
  status: string;
  reason: string;
  reviewReason?: string | null;
  reviewedAt?: string | null;
  createdAt: string;
  version: number;
}

const STATUS_LABEL: Record<string, string> = {
  PENDING: "待审核",
  APPROVED: "已通过",
  REJECTED: "已驳回",
  WRITTEN_OFF: "已核销",
};

const CATEGORY_LABEL: Record<string, string> = {
  MATERIAL: "教材材料",
  ACTIVITY: "活动费用",
  OTHER: "其他",
};

const SOURCE_LABEL: Record<string, string> = {
  LESSON_CORRECTION: "课次更正",
  SERVICE_FEE: "服务费",
};

/** 错误码到可执行提示的映射：只解释用户下一步能做什么，不复述服务端实现。 */
const PROBLEM_TEXT: Record<string, string> = {
  SERVICE_FEE_CONSUMPTION_EXCEEDS_REMAINING:
    "该项目可消费余额不足，请核对金额与已审核消费。",
  SERVICE_FEE_CONSUMPTION_ALREADY_REVIEWED:
    "这笔消费已经审核过，请刷新后查看。",
  SERVICE_FEE_ITEM_REQUIRED: "该报名有多个服务费项目，请指定项目。",
  SERVICE_FEE_ITEM_NOT_FOUND: "服务费项目不存在或不属于该报名。",
  EXTRA_CONSUMPTION_ALREADY_REVIEWED: "这笔额外消费已经审核过，请刷新后查看。",
  DIFFERENCE_ALREADY_REVIEWED: "这笔差额已经处理过，请刷新后查看。",
  PERIOD_LOCKED: "该业务月份已锁定，请先在财务期间解锁再提交。",
  VERSION_CONFLICT: "数据已被其他人更新，请刷新后重试。",
  IDEMPOTENCY_MISMATCH: "同一请求标识对应的内容不一致，请刷新后重新登记。",
  ENROLLMENT_NOT_ACTIVE: "只有生效中的报名可以登记结算单据。",
};

function statusTone(status: string): StatusTone {
  switch (status) {
    case "APPROVED":
      return "ok";
    case "PENDING":
      return "warn";
    case "REJECTED":
      return "danger";
    case "WRITTEN_OFF":
      return "neutral";
    default:
      return "info";
  }
}

function monthRange() {
  const now = new Date();
  const year = now.getFullYear();
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const end = new Date(year, now.getMonth() + 1, 0).getDate();
  return {
    from: year + "-" + month + "-01",
    to: year + "-" + month + "-" + String(end).padStart(2, "0"),
  };
}

function today() {
  const now = new Date();
  return (
    now.getFullYear() +
    "-" +
    String(now.getMonth() + 1).padStart(2, "0") +
    "-" +
    String(now.getDate()).padStart(2, "0")
  );
}

async function problemOf(response: Response, fallback: string) {
  const problem = (await response.json().catch(() => null)) as {
    code?: string;
    detail?: string;
  } | null;
  return (
    (problem?.code ? PROBLEM_TEXT[problem.code] : undefined) ||
    problem?.detail ||
    fallback
  );
}

async function readJson<T>(
  path: string,
  onUnauthorized: () => void,
): Promise<T> {
  const response = await fetch(path, { credentials: "include" });
  if (response.status === 401) {
    onUnauthorized();
    throw new Error("登录已失效，请重新登录");
  }
  if (response.status === 403)
    throw new Error("当前账号没有结算工作台所需的审核权限");
  if (!response.ok)
    throw new Error(await problemOf(response, "无法读取结算数据"));
  return (await response.json()) as T;
}

/** 一次结算命令的提交结果；失败时 message 已转成中文可执行提示。 */
type SendResult = { ok: true } | { ok: false; message: string };

async function sendJson(
  path: string,
  body: unknown,
  onUnauthorized: () => void,
  fallback: string,
): Promise<SendResult> {
  let token;
  try {
    token = await csrf();
  } catch {
    return { ok: false, message: "无法获取安全令牌，请刷新页面后重试。" };
  }
  let response: Response;
  try {
    response = await fetch(path, {
      method: "POST",
      credentials: "include",
      headers: {
        "Content-Type": "application/json",
        [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "",
      },
      body: JSON.stringify(body),
    });
  } catch {
    return {
      ok: false,
      message: "网络中断，提交结果未确认。请先核对记录，避免重复登记。",
    };
  }
  if (response.status === 401) {
    onUnauthorized();
    return { ok: false, message: "登录已失效，请重新登录" };
  }
  if (!response.ok)
    return { ok: false, message: await problemOf(response, fallback) };
  return { ok: true };
}

/** 审核弹窗：决定只允许后端支持的动作，原因必填并随审计留痕。 */
function ReviewModal({
  title,
  path,
  entry,
  decisions,
  onClose,
  onDone,
  onUnauthorized,
}: {
  title: string;
  path: string;
  entry: { id: string; version: number };
  decisions: { value: string; label: string }[];
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [decision, setDecision] = useState(decisions[0].value);
  const [reason, setReason] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  async function save() {
    if (!reason.trim()) {
      setError("请填写审核原因。");
      return;
    }
    setError("");
    setBusy(true);
    try {
      const result = await sendJson(
        path + "/" + entry.id + "/review",
        { decision, reason: reason.trim(), version: entry.version },
        onUnauthorized,
        "审核失败，请核对权限与单据状态。",
      );
      if (!result.ok) {
        setError(result.message);
        return;
      }
      onDone();
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={title}
      open
      onCancel={onClose}
      keyboard={!busy}
      closable={!busy}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? (
        <Alert
          type="error"
          showIcon
          title={error}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form layout="vertical">
        <Form.Item label="审核结论" required>
          <Select
            value={decision}
            onChange={(value) => setDecision(value)}
            options={decisions}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item label="审核原因" required>
          <Input.TextArea
            rows={3}
            maxLength={200}
            value={reason}
            onChange={(event) => setReason(event.target.value)}
            disabled={busy}
            placeholder="说明核对依据；驳回时写清缺什么凭证"
          />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          提交审核
        </Button>
      </Form>
    </Modal>
  );
}

/** 服务费消费登记：独立审核的另一半由审核弹窗完成。 */
function ServiceFeeRegisterModal({
  schoolId,
  onClose,
  onDone,
  onUnauthorized,
}: {
  schoolId: string;
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const request = useFinanceRequest();
  const [form] = Form.useForm();

  const canRead =
    !!useSession().permissions?.grantedActions?.includes("ENROLLMENT_READ");
  const source = useSettlementEnrollments(
    canRead ? schoolId : undefined,
    onUnauthorized,
  );
  const enrollmentId = Form.useWatch("enrollmentId", form);
  const fees = useQuery({
    queryKey: ["enrollment-service-fees", enrollmentId],
    enabled: canRead && !!enrollmentId,
    queryFn: async ({ signal }) => {
      const { response, data } = await api.GET(
        "/api/enrollment/enrollments/{id}/service-fee-items",
        { params: { path: { id: enrollmentId } }, signal },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("无法读取服务费项目");
      return data;
    },
  });
  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setError("");
    setBusy(true);
    try {
      const result = await sendJson(
        "/api/funds/enrollments/" +
          values.enrollmentId.trim() +
          "/service-fee-consumptions",
        {
          itemId: values.itemId ? values.itemId.trim() : undefined,
          amount: String(Number(values.amount).toFixed(2)),
          consumedOn: values.consumedOn,
          memo: values.memo || undefined,
          requestId: request.idFor(schoolId, values),
        },
        onUnauthorized,
        "登记服务费消费失败，请核对报名与项目余额。",
      );
      if (!result.ok) {
        setError(result.message);
        return;
      }
      onDone();
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="登记服务费消费"
      open
      onCancel={onClose}
      keyboard={!busy}
      closable={!busy}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? (
        <Alert
          type="error"
          showIcon
          title={error}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        onValuesChange={(change) => {
          if ("enrollmentId" in change) form.setFieldValue("itemId", undefined);
        }}
        initialValues={{ consumedOn: today() }}
      >
        <Form.Item
          label={canRead ? "报名" : "报名 ID"}
          name="enrollmentId"
          rules={[
            {
              required: true,
              whitespace: true,
              message: "请选择报名或填写报名 ID",
            },
          ]}
        >
          {canRead ? (
            <SettlementEnrollmentSelect source={source} disabled={busy} />
          ) : (
            <Input
              maxLength={64}
              disabled={busy}
              placeholder="从报名详情复制报名 ID"
            />
          )}
        </Form.Item>
        {fees.error && (
          <Alert
            type="warning"
            title="服务费项目加载失败"
            action={<Button onClick={() => void fees.refetch()}>重试</Button>}
          />
        )}
        <Form.Item
          label={canRead ? "服务费项目" : "服务费项目 ID（单项目报名可留空）"}
          name="itemId"
          rules={[
            {
              required: canRead && (fees.data?.length ?? 0) > 1,
              message: "请选择服务费项目",
            },
          ]}
        >
          {canRead ? (
            <Select
              allowClear
              disabled={!enrollmentId || busy || !fees.isSuccess}
              loading={fees.isFetching}
              placeholder="单项目报名可留空"
              options={(fees.data ?? []).map((item) => ({
                value: item.id,
                label: [item.name, financeAmount(item.amount) + " 元"].join(
                  " · ",
                ),
              }))}
            />
          ) : (
            <Input disabled={busy} placeholder="多项目报名必须指定" />
          )}
        </Form.Item>
        <Form.Item
          label="消费金额（元）"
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
        <Form.Item
          label="消费日期"
          name="consumedOn"
          rules={[{ required: true, message: "请选择消费日期" }]}
        >
          <Input type="date" disabled={busy} />
        </Form.Item>
        <Form.Item label="说明" name="memo">
          <Input.TextArea rows={2} maxLength={200} disabled={busy} />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          提交登记
        </Button>
      </Form>
    </Modal>
  );
}

/** 额外消费登记：类别取最小集，审批通过后才计入应收。 */
function ExtraRegisterModal({
  schoolId,
  onClose,
  onDone,
  onUnauthorized,
}: {
  schoolId: string;
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const request = useFinanceRequest();
  const [form] = Form.useForm();

  const canRead =
    !!useSession().permissions?.grantedActions?.includes("ENROLLMENT_READ");
  const source = useSettlementEnrollments(
    canRead ? schoolId : undefined,
    onUnauthorized,
  );
  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setError("");
    setBusy(true);
    try {
      const result = await sendJson(
        "/api/funds/enrollments/" +
          values.enrollmentId.trim() +
          "/extra-consumptions",
        {
          category: values.category,
          amount: String(Number(values.amount).toFixed(2)),
          occurredOn: values.occurredOn,
          memo: values.memo || undefined,
          requestId: request.idFor(schoolId, values),
        },
        onUnauthorized,
        "登记额外消费失败，请核对报名状态。",
      );
      if (!result.ok) {
        setError(result.message);
        return;
      }
      onDone();
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="登记额外消费"
      open
      onCancel={onClose}
      keyboard={!busy}
      closable={!busy}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? (
        <Alert
          type="error"
          showIcon
          title={error}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{ occurredOn: today(), category: "MATERIAL" }}
      >
        <Form.Item
          label={canRead ? "报名" : "报名 ID"}
          name="enrollmentId"
          rules={[
            {
              required: true,
              whitespace: true,
              message: "请选择报名或填写报名 ID",
            },
          ]}
        >
          {canRead ? (
            <SettlementEnrollmentSelect source={source} disabled={busy} />
          ) : (
            <Input
              maxLength={64}
              disabled={busy}
              placeholder="从报名详情复制报名 ID"
            />
          )}
        </Form.Item>
        <Form.Item label="类别" name="category" rules={[{ required: true }]}>
          <Select
            disabled={busy}
            options={Object.entries(CATEGORY_LABEL).map(([value, label]) => ({
              value,
              label,
            }))}
          />
        </Form.Item>
        <Form.Item
          label="金额（元）"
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
        <Form.Item
          label="发生日期"
          name="occurredOn"
          rules={[{ required: true, message: "请选择发生日期" }]}
        >
          <Input type="date" disabled={busy} />
        </Form.Item>
        <Form.Item label="说明" name="memo">
          <Input.TextArea rows={2} maxLength={200} disabled={busy} />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          提交登记
        </Button>
      </Form>
    </Modal>
  );
}

function ServiceFeeTab({
  schoolId,
  range,
  canReview,
  onUnauthorized,
}: {
  schoolId: string;
  range: { from: string; to: string };
  canReview: boolean;
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const { message } = AntApp.useApp();
  const [status, setStatus] = useState("");
  const [registering, setRegistering] = useState(false);
  const [reviewing, setReviewing] = useState<ServiceFeeEntry | null>(null);
  const [error, setError] = useState("");

  const rows = useQuery({
    queryKey: [
      "service-fee-consumptions",
      schoolId,
      status,
      range.from,
      range.to,
    ],
    queryFn: async () => {
      const query = new URLSearchParams({
        schoolId,
        from: range.from,
        to: range.to,
      });
      if (status) query.set("status", status);
      return readJson<ServiceFeeEntry[]>(
        "/api/funds/service-fee-consumptions?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  async function refresh() {
    setError("");
    await rows.refetch();
  }

  const columns: TableColumnsType<ServiceFeeEntry> = [
    {
      title: "报名",
      dataIndex: "enrollmentId",
      width: 220,
      render: (value: string) => (
        <Typography.Text code>{value}</Typography.Text>
      ),
    },
    {
      title: "服务费项目",
      dataIndex: "itemName",
      render: (value: string | null | undefined) => value || "服务费",
    },
    {
      title: "金额",
      dataIndex: "amount",
      align: "right",
      className: "ts-numeric",
      width: 110,
    },
    { title: "消费日期", dataIndex: "consumedOn", width: 120 },
    {
      title: "状态",
      dataIndex: "status",
      width: 100,
      render: (value: string) => (
        <StatusTag tone={statusTone(value)}>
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
      key: "actions",
      width: 100,
      render: (_: unknown, row: ServiceFeeEntry) =>
        canReview && row.status === "PENDING" ? (
          <Button size="small" onClick={() => setReviewing(row)}>
            审核
          </Button>
        ) : null,
    },
  ];

  return (
    <>
      <Toolbar>
        <Select
          aria-label="消费状态"
          style={{ width: 160 }}
          value={status}
          onChange={(value) => setStatus(value)}
          options={[
            { value: "", label: "全部状态" },
            { value: "PENDING", label: "待审核" },
            { value: "APPROVED", label: "已通过" },
            { value: "REJECTED", label: "已驳回" },
          ]}
        />
        <Button onClick={() => void refresh()} loading={rows.isFetching}>
          刷新
        </Button>
        {canReview ? (
          <Button type="primary" onClick={() => setRegistering(true)}>
            登记消费
          </Button>
        ) : null}
      </Toolbar>
      {error ? <Alert type="error" showIcon title={error} /> : null}
      <QueryContent
        embedded
        errorTitle="服务费加载失败"
        error={rows.error}
        loading={rows.isLoading}
        onRetry={() => void rows.refetch()}
      >
        <Table<ServiceFeeEntry>
          rowKey="id"
          size="small"
          loading={rows.isFetching}
          dataSource={rows.data ?? []}
          columns={columns}
          locale={{ emptyText: "没有符合条件的服务费消费" }}
          pagination={{ pageSize: 50, showSizeChanger: false }}
          scroll={{ x: 1080 }}
        />
      </QueryContent>{" "}
      {registering ? (
        <ServiceFeeRegisterModal
          schoolId={schoolId}
          onClose={() => setRegistering(false)}
          onUnauthorized={onUnauthorized}
          onDone={() => {
            setRegistering(false);
            message.success("已登记，等待独立审核");
            void client.invalidateQueries({
              queryKey: ["service-fee-consumptions"],
            });
          }}
        />
      ) : null}
      {reviewing ? (
        <ReviewModal
          title="审核服务费消费"
          path="/api/funds/service-fee-consumptions"
          entry={reviewing}
          decisions={[
            { value: "APPROVE", label: "通过（扣减服务费余额）" },
            { value: "REJECT", label: "驳回（不扣减）" },
          ]}
          onClose={() => setReviewing(null)}
          onUnauthorized={onUnauthorized}
          onDone={() => {
            setReviewing(null);
            message.success("审核已提交");
            void client.invalidateQueries({
              queryKey: ["service-fee-consumptions"],
            });
          }}
        />
      ) : null}
    </>
  );
}

function ExtraTab({
  schoolId,
  range,
  canMaintain,
  onUnauthorized,
}: {
  schoolId: string;
  range: { from: string; to: string };
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const { message } = AntApp.useApp();
  const [status, setStatus] = useState("");
  const [registering, setRegistering] = useState(false);
  const [reviewing, setReviewing] = useState<ExtraEntry | null>(null);

  const rows = useQuery({
    queryKey: ["extra-consumptions", schoolId, status, range.from, range.to],
    queryFn: async () => {
      const query = new URLSearchParams({
        schoolId,
        from: range.from,
        to: range.to,
      });
      if (status) query.set("status", status);
      return readJson<ExtraEntry[]>(
        "/api/funds/extra-consumptions?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const columns: TableColumnsType<ExtraEntry> = [
    {
      title: "报名",
      dataIndex: "enrollmentId",
      width: 220,
      render: (value: string) => (
        <Typography.Text code>{value}</Typography.Text>
      ),
    },
    {
      title: "类别",
      dataIndex: "category",
      width: 120,
      render: (value: string) => CATEGORY_LABEL[value] ?? value,
    },
    {
      title: "金额",
      dataIndex: "amount",
      align: "right",
      className: "ts-numeric",
      width: 110,
    },
    { title: "发生日期", dataIndex: "occurredOn", width: 120 },
    {
      title: "状态",
      dataIndex: "status",
      width: 100,
      render: (value: string) => (
        <StatusTag tone={statusTone(value)}>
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
      key: "actions",
      width: 100,
      render: (_: unknown, row: ExtraEntry) =>
        canMaintain && row.status === "PENDING" ? (
          <Button size="small" onClick={() => setReviewing(row)}>
            审核
          </Button>
        ) : null,
    },
  ];

  return (
    <>
      <Toolbar>
        <Select
          aria-label="单据状态"
          style={{ width: 160 }}
          value={status}
          onChange={(value) => setStatus(value)}
          options={[
            { value: "", label: "全部状态" },
            { value: "PENDING", label: "待审核" },
            { value: "APPROVED", label: "已通过" },
            { value: "REJECTED", label: "已驳回" },
          ]}
        />
        <Button onClick={() => void rows.refetch()} loading={rows.isFetching}>
          刷新
        </Button>
        {canMaintain ? (
          <Button type="primary" onClick={() => setRegistering(true)}>
            登记消费
          </Button>
        ) : null}
      </Toolbar>
      <QueryContent
        embedded
        errorTitle="额外消费加载失败"
        error={rows.error}
        loading={rows.isLoading}
        onRetry={() => void rows.refetch()}
      >
        <Table<ExtraEntry>
          rowKey="id"
          size="small"
          loading={rows.isFetching}
          dataSource={rows.data ?? []}
          columns={columns}
          locale={{ emptyText: "没有符合条件的额外消费" }}
          pagination={{ pageSize: 50, showSizeChanger: false }}
          scroll={{ x: 1080 }}
        />
      </QueryContent>{" "}
      {registering ? (
        <ExtraRegisterModal
          schoolId={schoolId}
          onClose={() => setRegistering(false)}
          onUnauthorized={onUnauthorized}
          onDone={() => {
            setRegistering(false);
            message.success("已登记，审批通过后才计入应收");
            void client.invalidateQueries({ queryKey: ["extra-consumptions"] });
          }}
        />
      ) : null}
      {reviewing ? (
        <ReviewModal
          title="审核额外消费"
          path="/api/funds/extra-consumptions"
          entry={reviewing}
          decisions={[
            { value: "APPROVE", label: "通过（计入报名应收）" },
            { value: "REJECT", label: "驳回或冲销（不计应收）" },
          ]}
          onClose={() => setReviewing(null)}
          onUnauthorized={onUnauthorized}
          onDone={() => {
            setReviewing(null);
            message.success("审核已提交");
            void client.invalidateQueries({ queryKey: ["extra-consumptions"] });
          }}
        />
      ) : null}
    </>
  );
}

function DifferenceTab({
  schoolId,
  range,
  canReview,
  onUnauthorized,
}: {
  schoolId: string;
  range: { from: string; to: string };
  canReview: boolean;
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const { message } = AntApp.useApp();
  const [status, setStatus] = useState("");
  const [sourceType, setSourceType] = useState("");
  const [reviewing, setReviewing] = useState<DifferenceEntry | null>(null);

  const rows = useQuery({
    queryKey: [
      "differences",
      schoolId,
      status,
      sourceType,
      range.from,
      range.to,
    ],
    queryFn: async () => {
      const query = new URLSearchParams({
        schoolId,
        from: range.from,
        to: range.to,
      });
      if (status) query.set("status", status);
      if (sourceType) query.set("sourceType", sourceType);
      return readJson<DifferenceEntry[]>(
        "/api/finance/differences?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const list = rows.data ?? [];
  const pending = list.filter((row) => row.status === "PENDING").length;
  const approvedAmount = list
    .filter((row) => row.status === "APPROVED")
    .reduce((sum, row) => sum + Number(row.amountDelta), 0);
  const writtenOff = list.filter((row) => row.status === "WRITTEN_OFF").length;

  const columns: TableColumnsType<DifferenceEntry> = [
    { title: "财务月", dataIndex: "period", width: 100 },
    {
      title: "来源",
      dataIndex: "sourceType",
      width: 110,
      render: (value: string) => SOURCE_LABEL[value] ?? value,
    },
    {
      title: "报名",
      dataIndex: "enrollmentId",
      width: 220,
      render: (value: string | null | undefined) =>
        value ? <Typography.Text code>{value}</Typography.Text> : "—",
    },
    {
      title: "金额差额",
      dataIndex: "amountDelta",
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
    {
      title: "课时差额",
      dataIndex: "hoursDelta",
      align: "right",
      className: "ts-numeric",
      width: 110,
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 100,
      render: (value: string) => (
        <StatusTag tone={statusTone(value)}>
          {STATUS_LABEL[value] ?? value}
        </StatusTag>
      ),
    },
    { title: "原因", dataIndex: "reason", ellipsis: true },
    {
      title: "审核原因",
      dataIndex: "reviewReason",
      render: (value: string | null | undefined) => value || "—",
    },
    {
      title: "操作",
      key: "actions",
      width: 100,
      render: (_: unknown, row: DifferenceEntry) =>
        canReview && row.status !== "WRITTEN_OFF" ? (
          <Button size="small" onClick={() => setReviewing(row)}>
            {row.status === "APPROVED" ? "核销" : "审核"}
          </Button>
        ) : null,
    },
  ];

  function exportCsv() {
    const query = new URLSearchParams({
      schoolId,
      from: range.from,
      to: range.to,
    });
    if (status) query.set("status", status);
    if (sourceType) query.set("sourceType", sourceType);
    void downloadCsv(
      "/api/finance/differences/export.csv?" + query.toString(),
      "差额台账-" + range.from + "-" + range.to + ".csv",
    );
  }

  return (
    <>
      <Toolbar>
        <Select
          aria-label="台账状态"
          style={{ width: 160 }}
          value={status}
          onChange={(value) => setStatus(value)}
          options={[
            { value: "", label: "全部状态" },
            { value: "PENDING", label: "待审核" },
            { value: "APPROVED", label: "已通过" },
            { value: "WRITTEN_OFF", label: "已核销" },
          ]}
        />
        <Select
          aria-label="来源类型"
          style={{ width: 160 }}
          value={sourceType}
          onChange={(value) => setSourceType(value)}
          options={[
            { value: "", label: "全部来源" },
            { value: "LESSON_CORRECTION", label: "课次更正" },
            { value: "SERVICE_FEE", label: "服务费" },
          ]}
        />
        <Button onClick={() => void rows.refetch()} loading={rows.isFetching}>
          刷新
        </Button>
        {canReview ? (
          <Button disabled={!rows.isSuccess} onClick={exportCsv}>
            导出 CSV
          </Button>
        ) : null}
      </Toolbar>
      <QueryContent
        embedded
        errorTitle="差额台账加载失败"
        error={rows.error}
        loading={rows.isLoading}
        onRetry={() => void rows.refetch()}
      >
        <StatStrip
          items={[
            { label: "待审核", value: pending + " 笔" },
            {
              label: "已批准金额差额",
              value: approvedAmount.toFixed(2) + " 元",
            },
            { label: "已核销", value: writtenOff + " 笔" },
          ]}
        />
        <Table<DifferenceEntry>
          rowKey="id"
          size="small"
          loading={rows.isFetching}
          dataSource={list}
          columns={columns}
          locale={{ emptyText: "所选范围内没有差额记录" }}
          pagination={{ pageSize: 50, showSizeChanger: false }}
          scroll={{ x: 1200 }}
        />
      </QueryContent>{" "}
      {reviewing ? (
        <ReviewModal
          title={reviewing.status === "APPROVED" ? "核销差额" : "审核差额"}
          path="/api/finance/differences"
          entry={reviewing}
          decisions={
            reviewing.status === "APPROVED"
              ? [{ value: "WRITE_OFF", label: "核销（保留原因，不再追加）" }]
              : [
                  { value: "APPROVE", label: "批准（按原财务月追加差额）" },
                  { value: "WRITE_OFF", label: "核销（不追加）" },
                ]
          }
          onClose={() => setReviewing(null)}
          onUnauthorized={onUnauthorized}
          onDone={() => {
            setReviewing(null);
            message.success("差额台账已更新");
            void client.invalidateQueries({ queryKey: ["differences"] });
          }}
        />
      ) : null}
    </>
  );
}

/**
 * 结算工作台：把服务费消费、额外消费与差额台账放在同一入口。
 *
 * <p>三个页签共用学校与日期范围；登记与审核是分开的两个人，页面只按权限动作控制按钮，
 * 是否允许仍由服务端按“登记人 ≠ 审核人”等规则判定。
 */
export function SettlementWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);

  const capabilities = useQuery({
    queryKey: ["funds-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取资金权限");
      return data;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;
  const granted = (action: string) =>
    !!permissions?.grantedActions?.includes(action);
  const canServiceFee = granted("SERVICE_FEE_REVIEW");
  const canExtra = granted("EXTRA_CONSUMPTION_MAINTAIN");
  const canDifference = granted("DIFFERENCE_REVIEW");

  if (capabilities.error)
    return (
      <PageState
        title="结算工作台"
        description="正在确认当前账号的资金权限。"
        stateTitle="无法读取资金权限"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState title="结算工作台" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="结算工作台"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，结算工作台才会可用。"
      />
    );
  if (!canServiceFee && !canExtra && !canDifference)
    return (
      <PageState
        title="结算工作台"
        stateTitle="当前账号没有结算审核权限"
        stateHint="需要服务费审核、额外消费维护或差额审核中的至少一项；请让机构管理员在权限管理中开通。"
      />
    );

  return (
    <Page>
      <PageHeader
        title="结算工作台"
        description="服务费消费与服务费退费共用项目余额，登记后必须由另一人独立审核；额外消费只有审批通过才计入报名应收；课次更正与服务费尾差进入差额台账，批准后按原财务月追加，锁月需先解锁。"
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 200 }}
            value={current}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => setSchoolId(value)}
          />
        )}
        <FinanceDateRange
          range={range}
          onChange={(next) => {
            setRange(next);
          }}
        />
        <Typography.Text type="secondary">
          日期按业务发生日筛选；审核与锁月以发生日所在财务月为准。
        </Typography.Text>
      </Toolbar>
      {!range.from || !range.to || range.from > range.to ? (
        <Alert type="warning" title="请选择有效的起止日期" />
      ) : (
        <Tabs
          items={[
            {
              key: "service-fee",
              label: "服务费审核",
              children: (
                <ServiceFeeTab
                  schoolId={current!}
                  range={range}
                  canReview={canServiceFee}
                  onUnauthorized={onUnauthorized}
                />
              ),
            },
            {
              key: "extra",
              label: "额外消费",
              children: (
                <ExtraTab
                  schoolId={current!}
                  range={range}
                  canMaintain={canExtra}
                  onUnauthorized={onUnauthorized}
                />
              ),
            },
            {
              key: "differences",
              label: "差额台账",
              children: (
                <DifferenceTab
                  schoolId={current!}
                  range={range}
                  canReview={canDifference}
                  onUnauthorized={onUnauthorized}
                />
              ),
            },
          ]}
        />
      )}
    </Page>
  );
}
