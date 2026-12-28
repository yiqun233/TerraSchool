import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useRef, useState } from "react";
import type { ColumnsType } from "antd/es/table";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  StatusTag,
  TableFooter,
  Toolbar,
} from "../../shared/ui/Page";
import {
  PAYMENT_METHODS,
  useSchoolDictionaryLabels,
} from "../shared/schoolDictionaryLabels";
import type { components } from "../../shared/generated/api";

type DepositView = components["schemas"]["DepositView"];
type Customer = components["schemas"]["Customer"];
type Enrollment = components["schemas"]["EnrollmentView"];

const PAGE_SIZE = 20;
const STATUS_LABEL: Record<string, string> = {
  HOLD: "持有中",
  APPLIED: "已关联报名",
  REFUNDED: "已登记退款",
};
const STATUS_OPTIONS = [
  { value: "HOLD", label: "持有中" },
  { value: "APPLIED", label: "已关联报名" },
  { value: "REFUNDED", label: "已登记退款" },
];

/** 定金专属错误码：共享 problems 未收录的冲突，在页面内本地补充。 */
const DEPOSIT_PROBLEMS: Record<string, string> = {
  IDEMPOTENCY_MISMATCH: "同一请求身份对应的内容不一致，请刷新后重新填写。",
  VERSION_CONFLICT: "定金单已被更新，请刷新后重试。",
  DEPOSIT_NOT_HOLD: "只有持有中的定金单可以关联报名或登记退款。",
  DEPOSIT_ENROLLMENT_MISMATCH: "所选报名须与定金单同校且属于同一客户学员。",
  DEPOSIT_ENROLLMENT_VOIDED: "所选报名已作废，不能关联。",
  DEPOSIT_CUSTOMER_NOT_STUDENT: "客户尚未转为学员，请先完成报名建档。",
};

function depositError(problem: unknown, fallback: string) {
  const code = (problem as { code?: string } | undefined)?.code;
  return (code && DEPOSIT_PROBLEMS[code]) || fallback;
}

function isoDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function today() {
  return isoDate(new Date());
}

/** 定金单工作台：独立登记、到期提醒（只提示不改状态）、关联报名与退款。 */
export function DepositWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [status, setStatus] = useState<string>();
  const [expiringBefore, setExpiringBefore] = useState("");
  const [page, setPage] = useState(0);
  const [dialog, setDialog] = useState<
    { kind: "create" } | { kind: "apply" | "refund"; row: DepositView } | null
  >(null);
  const client = useQueryClient();

  const capabilities = useQuery({
    queryKey: ["enrollment-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/enrollment/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取报名权限");
      return data;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const effectiveSchool = schoolId ?? schools[0]?.id;
  const activeSchool = schools.find((item) => item.id === effectiveSchool);
  const canMaintain =
    Boolean(capabilities.data?.canMaintain) &&
    activeSchool?.maintainable !== false;

  const deposits = useQuery({
    queryKey: ["deposits", effectiveSchool, status, expiringBefore, page],
    enabled: Boolean(effectiveSchool),
    queryFn: async ({
      signal,
    }): Promise<components["schemas"]["DepositPage"]> => {
      const { data, response } = await api.GET("/api/enrollment/deposits", {
        params: {
          query: {
            schoolId: effectiveSchool!,
            status: status || undefined,
            expiringBefore: expiringBefore || undefined,
            page,
            size: PAGE_SIZE,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取定金单");
      return data;
    },
  });

  const paymentMethods = useSchoolDictionaryLabels(
    effectiveSchool ?? "",
    "PAYMENT_METHOD",
    PAYMENT_METHODS,
  );

  function reload() {
    void client.invalidateQueries({ queryKey: ["deposits"] });
  }

  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader title="定金单" description="正在确认报名权限…" />
        <LoadingBlock>正在确认报名权限…</LoadingBlock>
      </Page>
    );
  if (capabilities.error)
    return (
      <Page>
        <PageHeader
          title="定金单"
          description="独立登记定金、到期提醒、关联报名与退款。"
        />
        <Panel>
          <StateBlock
            title="无法读取报名权限"
            hint={capabilities.error.message}
            action={
              <Button onClick={() => void capabilities.refetch()}>重试</Button>
            }
          />
        </Panel>
      </Page>
    );
  if (schools.length === 0)
    return (
      <Page>
        <PageHeader
          title="定金单"
          description="独立登记定金、到期提醒、关联报名与退款。"
        />
        <Panel>
          <StateBlock
            title="当前范围内没有学校"
            hint="请先建校并给账号分配学校范围，定金单才有归属。"
          />
        </Panel>
      </Page>
    );

  const rows = deposits.data?.items ?? [];
  const total = deposits.data?.total ?? 0;
  const holdCount = rows.filter((row) => row.status === "HOLD").length;
  const overdueCount = rows.filter((row) => row.overdue).length;
  const amountTotal = rows.reduce(
    (sum, row) => sum + Number(row.amount ?? 0),
    0,
  );

  const columns: ColumnsType<DepositView> = [
    {
      title: "客户",
      dataIndex: "customerName",
      render: (value: string | undefined, row) =>
        row.overdue ? (
          <Typography.Text type="danger">{value ?? "—"}</Typography.Text>
        ) : (
          (value ?? "—")
        ),
    },
    {
      title: "金额",
      dataIndex: "amount",
      align: "right",
      render: (value: string | undefined) =>
        `${financeAmount(value ?? "0.00")} 元`,
    },
    {
      title: "收款方式",
      dataIndex: "method",
      render: (value: string | undefined) => paymentMethods.label(value),
    },
    {
      title: "收款日期",
      dataIndex: "paidAt",
      render: (value: string | undefined) => value ?? "—",
    },
    {
      title: "到期日",
      dataIndex: "expiresAt",
      render: (value: string | undefined, row) =>
        value ? (
          <Space size={4}>
            <Typography.Text type={row.overdue ? "danger" : undefined}>
              {value}
            </Typography.Text>
            {row.overdue ? <Tag color="red">已逾期</Tag> : null}
          </Space>
        ) : (
          "—"
        ),
    },
    {
      title: "状态",
      dataIndex: "status",
      render: (value: string | undefined) => (
        <StatusTag
          tone={
            value === "APPLIED"
              ? "ok"
              : value === "REFUNDED"
                ? "neutral"
                : "warn"
          }
        >
          {STATUS_LABEL[value ?? ""] ?? value ?? "—"}
        </StatusTag>
      ),
    },
    {
      title: "关联报名",
      dataIndex: "enrollmentNo",
      render: (value: string | undefined, row) =>
        row.enrollmentId ? (value ?? row.enrollmentId) : "—",
    },
    {
      title: "备注",
      dataIndex: "note",
      render: (value: string | undefined) => value ?? "—",
    },
    {
      title: "操作",
      key: "actions",
      render: (_, row) =>
        row.status === "HOLD" ? (
          <Space size={4}>
            <Button
              size="small"
              type="link"
              disabled={!canMaintain}
              onClick={() => setDialog({ kind: "apply", row })}
            >
              关联报名
            </Button>
            <Button
              size="small"
              type="link"
              danger
              disabled={!canMaintain}
              onClick={() => setDialog({ kind: "refund", row })}
            >
              登记退款
            </Button>
          </Space>
        ) : (
          <Typography.Text type="secondary">
            {row.status === "APPLIED" ? "已关联报名" : "已登记退款"}
          </Typography.Text>
        ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="定金单"
        description="此处只登记定金去向，不改变学员余额或报名欠款。请在报名收款中核对原收款及分配记录，避免重复收款。"
        actions={
          <Space>
            <Button onClick={reload} loading={deposits.isFetching}>
              刷新
            </Button>
            <Button
              type="primary"
              disabled={!canMaintain || !effectiveSchool}
              onClick={() => setDialog({ kind: "create" })}
            >
              新建定金单
            </Button>
          </Space>
        }
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 220 }}
            value={effectiveSchool}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              setPage(0);
            }}
          />
        )}
        <Select
          aria-label="定金状态"
          allowClear
          placeholder="全部状态"
          style={{ width: 150 }}
          value={status}
          options={STATUS_OPTIONS}
          onChange={(value) => {
            setStatus(value);
            setPage(0);
          }}
        />
        <Space>
          <Input
            aria-label="到期日筛选"
            type="date"
            style={{ width: 150 }}
            value={expiringBefore}
            onChange={(event) => {
              setExpiringBefore(event.target.value);
              setPage(0);
            }}
          />
          <Typography.Text type="secondary">该日期前到期</Typography.Text>
          <Button
            size="small"
            onClick={() => {
              setExpiringBefore(isoDate(new Date(Date.now() + 7 * 86400000)));
              setPage(0);
            }}
          >
            7 天内到期
          </Button>
          <Button
            size="small"
            disabled={!expiringBefore}
            onClick={() => {
              setExpiringBefore("");
              setPage(0);
            }}
          >
            清除
          </Button>
        </Space>
        <Typography.Text type="secondary">
          逾期只提示，不改变定金状态
        </Typography.Text>
      </Toolbar>
      {!deposits.error && deposits.data && (
        <StatStrip
          items={[
            { label: "本页定金单", value: rows.length },
            { label: "持有中", value: holdCount },
            { label: "已逾期", value: overdueCount },
            {
              label: "本页金额",
              value: `${financeAmount(amountTotal.toFixed(2))} 元`,
            },
          ]}
        />
      )}
      <Panel
        ariaLabel="定金单列表"
        footer={
          deposits.error ? undefined : (
            <TableFooter
              total={total}
              page={page}
              pageSize={PAGE_SIZE}
              onChange={setPage}
              noun="定金单"
            />
          )
        }
      >
        {deposits.error ? (
          <StateBlock
            title="定金单加载失败"
            hint={deposits.error.message}
            action={
              <Button onClick={() => void deposits.refetch()}>重试</Button>
            }
          />
        ) : (
          <Table<DepositView>
            rowKey={(row) => row.id ?? ""}
            loading={deposits.isPending}
            dataSource={rows}
            columns={columns}
            locale={{ emptyText: "该筛选下没有定金单" }}
            pagination={false}
            scroll={{ x: 1080 }}
          />
        )}
      </Panel>
      {dialog?.kind === "create" ? (
        <CreateDepositDialog
          schoolId={effectiveSchool!}
          onCancel={() => setDialog(null)}
          onCreated={() => {
            setDialog(null);
            reload();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {dialog?.kind === "apply" ? (
        <ApplyDepositDialog
          schoolId={effectiveSchool!}
          row={dialog.row}
          onCancel={() => setDialog(null)}
          onApplied={() => {
            setDialog(null);
            reload();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {dialog?.kind === "refund" ? (
        <RefundDepositDialog
          row={dialog.row}
          onCancel={() => setDialog(null)}
          onRefunded={() => {
            setDialog(null);
            reload();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}

function CreateDepositDialog({
  schoolId,
  onCancel,
  onCreated,
  onUnauthorized,
}: {
  schoolId: string;
  onCancel: () => void;
  onCreated: () => void;
  onUnauthorized: () => void;
}) {
  const paymentMethods = useSchoolDictionaryLabels(
    schoolId,
    "PAYMENT_METHOD",
    PAYMENT_METHODS,
  );
  const [customerId, setCustomerId] = useState<string>();
  const [amount, setAmount] = useState("");
  const [method, setMethod] = useState("CASH");
  const [receiptNo, setReceiptNo] = useState("");
  const [paidAt, setPaidAt] = useState(today);
  const [expiresAt, setExpiresAt] = useState("");
  const [note, setNote] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const requestRef = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );
  const customers = useQuery({
    queryKey: ["deposit-customers", schoolId],
    retry: false,
    queryFn: async ({ signal }): Promise<Customer[]> => {
      const { data, response } = await api.GET("/api/admissions/customers", {
        params: { query: { schoolId, page: 0, size: 100 } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取客户列表");
      return data.items ?? [];
    },
  });

  async function save() {
    if (busy) return;
    const cleanAmount = amount.trim();
    if (!customerId) {
      setError("请选择客户。");
      return;
    }
    if (
      !/^\d{1,12}(\.\d{1,2})?$/.test(cleanAmount) ||
      Number(cleanAmount) <= 0
    ) {
      setError("金额须为正数且最多两位小数。");
      return;
    }
    if (!paidAt) {
      setError("请填写收款日期。");
      return;
    }
    if (expiresAt && expiresAt < paidAt) {
      setError("到期日不能早于收款日期。");
      return;
    }
    const body = {
      customerId,
      amount: cleanAmount,
      method,
      receiptNo: receiptNo.trim() || undefined,
      paidAt,
      expiresAt: expiresAt || undefined,
      note: note.trim() || undefined,
    };
    const fingerprint = JSON.stringify(body);
    if (requestRef.current?.fingerprint !== fingerprint)
      requestRef.current = { fingerprint, requestId: newRequestId() };
    const requestId = requestRef.current.requestId;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/enrollment/deposits",
        {
          headers: { [token.headerName!]: token.token! },
          body: { ...body, requestId },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          response.status >= 500
            ? "定金单结果暂时未知；保持客户、金额、方式与日期不变后重试，系统会复用同一请求身份。"
            : depositError(
                problem,
                response.status === 403
                  ? "没有该学校的定金维护权限。"
                  : "定金单保存失败，请核对金额、日期与收款方式。",
              ),
        );
        return;
      }
      requestRef.current = null;
      onCreated();
    } catch {
      setError(
        "定金单结果暂时未知；保持输入不变后重试，系统会复用同一请求身份。",
      );
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="新建定金单"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={
        <Space>
          <Button onClick={onCancel} disabled={busy}>
            取消
          </Button>
          <Button type="primary" loading={busy} onClick={() => void save()}>
            保存定金单
          </Button>
        </Space>
      }
    >
      {error ? <Alert type="error" title={error} showIcon /> : null}
      <Space orientation="vertical" style={{ width: "100%", marginTop: 8 }}>
        {customers.error ? (
          <label>
            客户 ID
            <Input
              aria-label="客户 ID"
              placeholder="客户列表不可用时手工填写客户 UUID"
              value={customerId ?? ""}
              onChange={(event) =>
                setCustomerId(event.target.value.trim() || undefined)
              }
            />
          </label>
        ) : (
          <label>
            客户
            <Select
              aria-label="定金客户"
              style={{ width: "100%" }}
              showSearch
              optionFilterProp="label"
              loading={customers.isPending}
              value={customerId}
              onChange={setCustomerId}
              placeholder="按姓名或手机号选择客户"
              options={(customers.data ?? []).map((item) => ({
                value: item.id ?? "",
                label: `${item.name ?? "未命名客户"} · ${item.maskedPhone ?? "无手机号"}`,
              }))}
            />
          </label>
        )}
        <label>
          金额（元）
          <Input
            aria-label="定金金额"
            inputMode="decimal"
            placeholder="如 500.00"
            value={amount}
            onChange={(event) =>
              setAmount(event.target.value.replace(/[^0-9.]/g, ""))
            }
          />
        </label>
        <label>
          收款方式
          <Select
            aria-label="收款方式"
            style={{ width: "100%" }}
            value={method}
            onChange={setMethod}
            options={paymentMethods.options}
          />
        </label>
        <label>
          收款日期
          <Input
            aria-label="收款日期"
            type="date"
            value={paidAt}
            onChange={(event) => setPaidAt(event.target.value)}
          />
        </label>
        <label>
          到期日（可选）
          <Input
            aria-label="到期日"
            type="date"
            value={expiresAt}
            onChange={(event) => setExpiresAt(event.target.value)}
          />
        </label>
        <label>
          收据号（可选）
          <Input
            aria-label="收据号"
            maxLength={60}
            value={receiptNo}
            onChange={(event) => setReceiptNo(event.target.value)}
          />
        </label>
        <label>
          备注（可选）
          <Input.TextArea
            aria-label="定金备注"
            rows={2}
            maxLength={500}
            value={note}
            onChange={(event) => setNote(event.target.value)}
          />
        </label>
        <Typography.Text type="secondary">
          登记后为持有中，到期只提醒。此操作不会生成实收记录，请核对原收款凭据。
        </Typography.Text>
      </Space>
    </Modal>
  );
}

function ApplyDepositDialog({
  schoolId,
  row,
  onCancel,
  onApplied,
  onUnauthorized,
}: {
  schoolId: string;
  row: DepositView;
  onCancel: () => void;
  onApplied: () => void;
  onUnauthorized: () => void;
}) {
  const [enrollmentId, setEnrollmentId] = useState<string>();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const enrollments = useQuery({
    queryKey: ["deposit-enrollments", schoolId],
    retry: false,
    queryFn: async ({ signal }): Promise<Enrollment[]> => {
      const { data, response } = await api.GET("/api/enrollment/enrollments", {
        params: { query: { schoolId, page: 0, size: 100 } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取报名列表");
      return data.items ?? [];
    },
  });

  async function save() {
    if (busy) return;
    if (!enrollmentId) {
      setError("请选择要要关联的报名。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/enrollment/deposits/{id}/apply",
        {
          params: { path: { id: row.id ?? "" } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: row.version, enrollmentId },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          response.status >= 500
            ? "关联结果暂时未知；请刷新列表确认定金单状态后再操作。"
            : depositError(
                problem,
                response.status === 403
                  ? "没有该学校的报名维护权限。"
                  : "关联失败，请核对报名与定金单是否属于同一客户学员。",
              ),
        );
        return;
      }
      onApplied();
    } catch {
      setError("关联结果暂时未知；请刷新列表确认定金单状态后再操作。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="关联报名"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={
        <Space>
          <Button onClick={onCancel} disabled={busy}>
            取消
          </Button>
          <Button type="primary" loading={busy} onClick={() => void save()}>
            确认关联
          </Button>
        </Space>
      }
    >
      {error ? <Alert type="error" title={error} showIcon /> : null}
      <Space orientation="vertical" style={{ width: "100%", marginTop: 8 }}>
        <Typography.Paragraph>
          客户：{row.customerName ?? "—"}，金额：
          {financeAmount(row.amount ?? "0.00")} 元 ，到期日：
          {row.expiresAt ?? "未设置"}
        </Typography.Paragraph>
        <label>
          要关联的报名
          <Select
            aria-label="关联目标报名"
            style={{ width: "100%" }}
            showSearch
            optionFilterProp="label"
            loading={enrollments.isPending}
            value={enrollmentId}
            onChange={setEnrollmentId}
            placeholder="选择同一客户学员的报名"
            options={(enrollments.data ?? []).map((item) => ({
              value: item.id ?? "",
              label: `${item.enrollmentNo ?? item.id ?? ""} · ${item.studentName ?? "未命名学员"} · ${item.status === "ACTIVE" ? "已生效" : "待审核"}`,
            }))}
          />
        </label>
        <Typography.Text type="secondary">
          仅关联本校该客户转出的学员，报名不可已作废。关联后请在报名详情核对原定金，按规则分配收款。此操作不会抵扣欠款。
        </Typography.Text>
        {enrollments.error ? (
          <Alert type="error" title={enrollments.error.message} showIcon />
        ) : null}
      </Space>
    </Modal>
  );
}

function RefundDepositDialog({
  row,
  onCancel,
  onRefunded,
  onUnauthorized,
}: {
  row: DepositView;
  onCancel: () => void;
  onRefunded: () => void;
  onUnauthorized: () => void;
}) {
  const [reason, setReason] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  async function save() {
    if (busy) return;
    if (!reason.trim()) {
      setError("请填写退款原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/enrollment/deposits/{id}/refund",
        {
          params: { path: { id: row.id ?? "" } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: row.version, reason: reason.trim() },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          response.status >= 500
            ? "退款结果暂时未知；请刷新列表确认定金单状态后再操作。"
            : depositError(
                problem,
                response.status === 403
                  ? "没有该学校的定金维护权限。"
                  : "退款失败，请核对原因与定金单状态。",
              ),
        );
        return;
      }
      onRefunded();
    } catch {
      setError("退款结果暂时未知；请刷新列表确认定金单状态后再操作。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="登记定金退款"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={
        <Space>
          <Button onClick={onCancel} disabled={busy}>
            取消
          </Button>
          <Button
            type="primary"
            danger
            loading={busy}
            onClick={() => void save()}
          >
            确认登记退款
          </Button>
        </Space>
      }
    >
      {error ? <Alert type="error" title={error} showIcon /> : null}
      <Space orientation="vertical" style={{ width: "100%", marginTop: 8 }}>
        <Typography.Paragraph>
          客户：{row.customerName ?? "—"}，金额：
          {financeAmount(row.amount ?? "0.00")} 元 ，收款方式：
          {row.method ?? "—"}
        </Typography.Paragraph>
        <label>
          退款原因
          <Input.TextArea
            aria-label="退款原因"
            rows={3}
            maxLength={200}
            placeholder="如：学员暂不报名，家长申请退回定金"
            value={reason}
            onChange={(event) => setReason(event.target.value)}
          />
        </label>
        <Typography.Text type="secondary">
          请先核对实际退款凭据。这里只登记退款结果并写入审计，不会发起付款或变更余额。
        </Typography.Text>
      </Space>
    </Modal>
  );
}
