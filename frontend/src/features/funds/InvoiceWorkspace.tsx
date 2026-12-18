import { FinanceDateRange } from "../finance/FinanceDateRange";
import { financeAmount } from "../finance/financeDisplay";
import { QueryContent } from "../../shared/ui/Page";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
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
import { useSession } from "../../app/session";
import { Page, PageHeader, PageState, Toolbar } from "../../shared/ui/Page";
import type { components } from "../../shared/generated/api";

type Invoice = components["schemas"]["Invoice"];
type InvoiceReceiptOption = components["schemas"]["InvoiceReceiptOption"];

const STATUS_LABEL: Record<string, string> = {
  NOT_ISSUED: "未开票",
  ISSUED: "已开票",
  VOIDED: "已作废",
  RED_FLUSHED: "已红冲",
};

const STATUS_COLOR: Record<string, string> = {
  NOT_ISSUED: "default",
  ISSUED: "blue",
  VOIDED: "red",
  RED_FLUSHED: "orange",
};

const TITLE_TYPES = [
  { value: "PERSON", label: "个人" },
  { value: "COMPANY", label: "单位" },
];

const PROBLEMS: Record<string, string> = {
  IDEMPOTENCY_MISMATCH: "同一请求身份对应的内容不一致，请刷新后重新填写。",
  VERSION_CONFLICT: "发票已被他人更新，请刷新后重试。",
  INVOICE_NUMBER_TAKEN: "该发票号码已被使用。",
  INVOICE_NOT_FOUND: "发票不存在或不在当前学校范围。",
  INVOICE_NOT_EDITABLE: "只有未开票或已开票的发票可以修改。",
  INVOICE_NOT_VOIDABLE: "当前状态的发票不能作废。",
  INVOICE_NOT_RED_FLUSHABLE: "只有已开票的发票可以红冲。",
  INVOICE_AMOUNT_MISMATCH: "关联收款金额合计必须等于发票金额。",
  INVOICE_RECEIPTS_REQUIRED: "请至少关联一笔收款。",
  RECEIPT_NOT_FOUND: "所选收款不存在。",
  RECEIPT_NOT_CONFIRMED: "只有已确认的收款可以关联发票。",
  RECEIPT_SCHOOL_MISMATCH: "所选收款不属于当前学校。",
  RECEIPT_INVOICE_EXCEEDS: "单笔收款关联金额不能超过该笔收款金额。",
  RECEIPT_ALREADY_INVOICED: "所选收款已被其它有效发票关联。",
};

function today() {
  const now = new Date();
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, "0")}-${String(now.getDate()).padStart(2, "0")}`;
}

async function problemText(response: Response, fallback: string) {
  const problem = (await response.json().catch(() => null)) as {
    code?: string;
    detail?: string;
  } | null;
  return (
    (problem?.code && PROBLEMS[problem.code]) || problem?.detail || fallback
  );
}

interface LinkDraft {
  receiptId: string;
  amount: string;
}

/** 发票登记：抬头、号码、金额与收款关联都在服务端复核，页面只负责收集与展示。 */
export function InvoiceWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const { permissions } = useSession();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(() => {
    const now = new Date();
    return {
      from: `${now.getFullYear()}-01-01`,
      to: `${now.getFullYear()}-12-31`,
    };
  });
  const [status, setStatus] = useState<string>();
  const [number, setNumber] = useState("");
  const [editing, setEditing] = useState<Invoice | null>(null);
  const [creating, setCreating] = useState(false);
  const [voiding, setVoiding] = useState<Invoice | null>(null);
  const [redFlushing, setRedFlushing] = useState<Invoice | null>(null);
  const canMaintain =
    !!permissions?.grantedActions?.includes("INVOICE_MAINTAIN");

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

  const reversed = !!range.from && !!range.to && range.from > range.to;
  const invoices = useQuery({
    queryKey: ["funds-invoices", current, range.from, range.to, status, number],
    enabled: !!current && !reversed,
    queryFn: async ({ signal }): Promise<Invoice[]> => {
      const { data, response } = await api.GET("/api/funds/invoices", {
        params: {
          query: {
            schoolId: current!,
            from: range.from || undefined,
            to: range.to || undefined,
            status: status || undefined,
            number: number.trim() || undefined,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) throw new Error("当前账号没有发票查看权限");
      if (!response.ok || !data) throw new Error("无法读取发票列表");
      return data;
    },
  });

  const refresh = () => {
    void client.invalidateQueries({ queryKey: ["funds-invoices"] });
    void client.invalidateQueries({ queryKey: ["funds-invoice-receipts"] });
  };

  if (capabilities.error)
    return (
      <PageState
        title="发票登记"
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
      <PageState title="发票登记" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="发票登记"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，发票登记才会可用。"
      />
    );

  return (
    <Page>
      <PageHeader
        title="发票登记"
        description="登记抬头、税号与发票号码，并把发票金额分摊到已确认的收款上；作废与红冲必须填写原因并写审计。"
        actions={
          <Space>
            <Button
              onClick={() => void invoices.refetch()}
              disabled={reversed}
              loading={invoices.isFetching}
            >
              刷新
            </Button>
            {canMaintain ? (
              <Button type="primary" onClick={() => setCreating(true)}>
                新建发票
              </Button>
            ) : null}
          </Space>
        }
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
        <Select
          aria-label="发票状态"
          allowClear
          placeholder="全部状态"
          style={{ width: 140 }}
          value={status}
          options={Object.entries(STATUS_LABEL).map(([value, label]) => ({
            value,
            label,
          }))}
          onChange={(value) => setStatus(value)}
        />
        <Input
          aria-label="发票号码"
          placeholder="按发票号码搜索"
          style={{ width: 200 }}
          value={number}
          onChange={(event) => setNumber(event.target.value)}
        />
        {!canMaintain ? (
          <Typography.Text type="secondary">
            当前账号只有查看权限
          </Typography.Text>
        ) : null}
      </Toolbar>
      <QueryContent
        embedded
        errorTitle="发票加载失败"
        error={invoices.error}
        loading={invoices.isLoading}
        onRetry={() => void invoices.refetch()}
        invalid={reversed ? "结束日期不能早于开始日期" : undefined}
      >
        {" "}
        <Table<Invoice>
          rowKey="id"
          size="small"
          loading={invoices.isFetching}
          dataSource={invoices.data ?? []}
          pagination={{ pageSize: 20, showSizeChanger: false }}
          scroll={{ x: 1000 }}
          columns={[
            {
              title: "发票号码",
              dataIndex: "invoiceNumber",
              render: (value: string) => value || "未开票",
            },
            { title: "抬头", dataIndex: "title" },
            {
              title: "类型",
              dataIndex: "titleType",
              render: (value: string) =>
                value === "COMPANY" ? "单位" : "个人",
            },
            {
              title: "金额",
              dataIndex: "amount",
              render: financeAmount,
              align: "right",
              className: "ts-numeric",
            },
            {
              title: "开票日期",
              dataIndex: "issuedOn",
              render: (value: string) => value || "—",
            },
            { title: "学校", dataIndex: "schoolName" },
            {
              title: "关联收款",
              dataIndex: "receipts",
              render: (links: Invoice["receipts"]) =>
                `${links?.length ?? 0} 笔`,
            },
            {
              title: "状态",
              dataIndex: "status",
              render: (value: string) => (
                <Tag color={STATUS_COLOR[value]}>
                  {STATUS_LABEL[value] ?? value}
                </Tag>
              ),
            },
            { title: "创建人", dataIndex: "createdBy" },
            {
              title: "操作",
              key: "actions",
              render: (_, row) => (
                <Space size="small">
                  {canMaintain &&
                  (row.status === "NOT_ISSUED" || row.status === "ISSUED") ? (
                    <Button size="small" onClick={() => setEditing(row)}>
                      编辑
                    </Button>
                  ) : null}
                  {canMaintain &&
                  (row.status === "NOT_ISSUED" || row.status === "ISSUED") ? (
                    <Button size="small" danger onClick={() => setVoiding(row)}>
                      作废
                    </Button>
                  ) : null}
                  {canMaintain && row.status === "ISSUED" ? (
                    <Button size="small" onClick={() => setRedFlushing(row)}>
                      红冲
                    </Button>
                  ) : null}
                </Space>
              ),
            },
          ]}
        />
      </QueryContent>{" "}
      {creating ? (
        <InvoiceDialog
          schoolId={current!}
          row={null}
          onClose={() => setCreating(false)}
          onSaved={() => {
            setCreating(false);
            refresh();
          }}
        />
      ) : null}
      {editing ? (
        <InvoiceDialog
          schoolId={current!}
          row={editing}
          onClose={() => setEditing(null)}
          onSaved={() => {
            setEditing(null);
            refresh();
          }}
        />
      ) : null}
      {voiding ? (
        <VoidDialog
          invoice={voiding}
          onClose={() => setVoiding(null)}
          onSaved={() => {
            setVoiding(null);
            refresh();
          }}
        />
      ) : null}
      {redFlushing ? (
        <RedFlushDialog
          invoice={redFlushing}
          onClose={() => setRedFlushing(null)}
          onSaved={() => {
            setRedFlushing(null);
            refresh();
          }}
        />
      ) : null}
    </Page>
  );
}

function InvoiceDialog({
  schoolId,
  row,
  onClose,
  onSaved,
}: {
  schoolId: string;
  row: Invoice | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm();
  const [requestId] = useState(() => newRequestId());
  const [links, setLinks] = useState<LinkDraft[]>(() =>
    (row?.receipts ?? []).map((link) => ({
      receiptId: link.receiptId!,
      amount: link.amount ?? "",
    })),
  );
  const [pick, setPick] = useState<string>();
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);

  const options = useQuery({
    queryKey: ["funds-invoice-receipts", schoolId],
    queryFn: async ({ signal }): Promise<InvoiceReceiptOption[]> => {
      const { data, response } = await api.GET(
        "/api/funds/invoices/receipt-options",
        {
          params: { query: { schoolId } },
          signal,
        },
      );
      if (!response.ok || !data) throw new Error("无法读取可关联收款");
      return data;
    },
  });

  const linkedIds = new Set(links.map((link) => link.receiptId));
  const available = (options.data ?? []).filter(
    (option) => !linkedIds.has(option.receiptId!),
  );

  function addLink() {
    const option = options.data?.find((item) => item.receiptId === pick);
    if (!option?.receiptId) return;
    setLinks((value) => [
      ...value,
      { receiptId: option.receiptId!, amount: option.amount ?? "" },
    ]);
    setPick(undefined);
  }

  async function submit(values: Record<string, string>) {
    setError("");
    if (links.length === 0) {
      setError("请至少关联一笔收款。");
      return;
    }
    const declared = Number(values.amount);
    const linked = links.reduce(
      (total, link) => total + Number(link.amount || 0),
      0,
    );
    if (Math.abs(declared - linked) > 0.001) {
      setError("关联收款金额合计必须等于发票金额。");
      return;
    }
    const fields = {
      schoolId,
      titleType: values.titleType,
      title: values.title,
      taxNumber: values.taxNumber || undefined,
      bankName: values.bankName || undefined,
      bankAccount: values.bankAccount || undefined,
      addressPhone: values.addressPhone || undefined,
      invoiceNumber: values.invoiceNumber || undefined,
      issuedOn: values.issuedOn || undefined,
      amount: values.amount,
      receipts: links,
    };
    setSaving(true);
    try {
      const token = await csrf();
      const headers = {
        [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "",
      };
      const result = row
        ? await api.PUT("/api/funds/invoices/{id}", {
            params: { path: { id: row.id! } },
            headers,
            body: {
              requestId,
              invoiceId: row.id!,
              expectedVersion: row.version ?? 0,
              ...fields,
            },
          })
        : await api.POST("/api/funds/invoices", {
            headers,
            body: { requestId, ...fields },
          });
      if (!result.response.ok) {
        setError(await problemText(result.response, "保存发票失败"));
        return;
      }
      onSaved();
    } catch {
      setError("网络中断或登录已失效，请刷新核对结果后再试。");
    } finally {
      setSaving(false);
    }
  }

  return (
    <Modal
      open
      title={row ? "编辑发票" : "新建发票"}
      width={720}
      onCancel={onClose}
      onOk={() => form.submit()}
      keyboard={!saving}
      closable={!saving}
      mask={{ closable: !saving }}
      cancelButtonProps={{ disabled: saving }}
      confirmLoading={saving}
      okText="保存"
      cancelText="取消"
    >
      <Form
        form={form}
        layout="vertical"
        onFinish={submit}
        initialValues={{
          titleType: row?.titleType ?? "PERSON",
          title: row?.title ?? "",
          taxNumber: row?.taxNumber ?? "",
          bankName: row?.bankName ?? "",
          bankAccount: row?.bankAccount ?? "",
          addressPhone: row?.addressPhone ?? "",
          invoiceNumber: row?.invoiceNumber ?? "",
          issuedOn: row?.issuedOn ?? today(),
          amount: row?.amount ?? "",
        }}
      >
        <Space.Compact block>
          <Form.Item
            name="titleType"
            label="抬头类型"
            rules={[{ required: true }]}
            style={{ width: 180 }}
          >
            <Select options={TITLE_TYPES} />
          </Form.Item>
          <Form.Item
            name="title"
            label="抬头"
            rules={[{ required: true, message: "请填写发票抬头" }]}
            style={{ flex: 1 }}
          >
            <Input />
          </Form.Item>
        </Space.Compact>
        <Form.Item
          name="taxNumber"
          label="税号（单位抬头必填）"
          dependencies={["titleType"]}
        >
          <Input />
        </Form.Item>
        <Space.Compact block>
          <Form.Item name="bankName" label="开户行" style={{ flex: 1 }}>
            <Input />
          </Form.Item>
          <Form.Item name="bankAccount" label="账号" style={{ flex: 1 }}>
            <Input />
          </Form.Item>
        </Space.Compact>
        <Form.Item name="addressPhone" label="地址电话（可选）">
          <Input />
        </Form.Item>
        <Space.Compact block>
          <Form.Item name="invoiceNumber" label="发票号码" style={{ flex: 1 }}>
            <Input placeholder="留空表示未开票" />
          </Form.Item>
          <Form.Item name="issuedOn" label="开票日期" style={{ width: 180 }}>
            <Input type="date" />
          </Form.Item>
          <Form.Item
            name="amount"
            label="发票金额"
            rules={[{ required: true, message: "请填写发票金额" }]}
            style={{ width: 180 }}
          >
            <Input inputMode="decimal" />
          </Form.Item>
        </Space.Compact>
        <Typography.Text type="secondary">
          发票号码与开票日期必须同时填写或同时留空；留空保存为未开票。
        </Typography.Text>
        <Form.Item
          label="关联收款（合计须等于发票金额）"
          style={{ marginTop: 12 }}
        >
          <Space.Compact block>
            <Select
              aria-label="选择收款"
              style={{ flex: 1 }}
              showSearch
              optionFilterProp="label"
              placeholder={
                options.isFetching ? "正在读取收款" : "选择已确认且未开票的收款"
              }
              value={pick}
              options={available.map((option) => ({
                value: option.receiptId!,
                label: `${option.studentName ?? "学员"} · ${option.occurredOn ?? ""} · ${option.amount ?? ""}`,
              }))}
              onChange={(value) => setPick(value)}
            />
            <Button onClick={addLink} disabled={!pick || !options.isSuccess}>
              添加
            </Button>
          </Space.Compact>
          {options.error ? (
            <Alert
              action={
                <Button onClick={() => void options.refetch()}>重试</Button>
              }
              type="error"
              showIcon
              title={options.error.message}
            />
          ) : null}
          <Table<LinkDraft>
            scroll={{ x: 560 }}
            style={{ marginTop: 12 }}
            rowKey="receiptId"
            size="small"
            pagination={false}
            dataSource={links}
            columns={[
              {
                title: "收款",
                dataIndex: "receiptId",
                render: (receiptId: string) => {
                  const option = options.data?.find(
                    (item) => item.receiptId === receiptId,
                  );
                  const link = row?.receipts?.find(
                    (item) => item.receiptId === receiptId,
                  );
                  return (
                    <span>
                      {option?.studentName ?? link?.studentName ?? "已关联收款"}
                      {option?.occurredOn || link?.occurredOn
                        ? ` · ${option?.occurredOn ?? link?.occurredOn}`
                        : ""}
                    </span>
                  );
                },
              },
              {
                title: "关联金额",
                dataIndex: "amount",
                width: 160,
                render: (amount: string, link) => (
                  <Input
                    aria-label="关联金额"
                    value={amount}
                    onChange={(event) =>
                      setLinks((value) =>
                        value.map((item) =>
                          item.receiptId === link.receiptId
                            ? { ...item, amount: event.target.value }
                            : item,
                        ),
                      )
                    }
                  />
                ),
              },
              {
                title: "操作",
                key: "remove",
                width: 80,
                render: (_, link) => (
                  <Button
                    size="small"
                    onClick={() =>
                      setLinks((value) =>
                        value.filter(
                          (item) => item.receiptId !== link.receiptId,
                        ),
                      )
                    }
                  >
                    移除
                  </Button>
                ),
              },
            ]}
          />
        </Form.Item>
        {error ? <Alert type="error" showIcon title={error} /> : null}
      </Form>
    </Modal>
  );
}

function VoidDialog({
  invoice,
  onClose,
  onSaved,
}: {
  invoice: Invoice;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm();
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);
  const requestId = useState(() => newRequestId())[0];

  async function submit(values: { reason: string }) {
    setError("");
    setSaving(true);
    try {
      const token = await csrf();
      const result = await api.POST("/api/funds/invoices/{id}/void", {
        params: { path: { id: invoice.id! } },
        headers: { [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "" },
        body: {
          requestId,
          invoiceId: invoice.id!,
          expectedVersion: invoice.version!,
          reason: values.reason,
        },
      });
      if (!result.response.ok) {
        setError(await problemText(result.response, "作废发票失败"));
        return;
      }
      onSaved();
    } catch {
      setError("网络中断或登录已失效，请刷新核对结果后再试。");
    } finally {
      setSaving(false);
    }
  }

  return (
    <Modal
      open
      title={`作废发票 ${invoice.invoiceNumber ?? "（未开票）"}`}
      onCancel={onClose}
      onOk={() => form.submit()}
      keyboard={!saving}
      closable={!saving}
      mask={{ closable: !saving }}
      cancelButtonProps={{ disabled: saving }}
      confirmLoading={saving}
      okText="确认作废"
      cancelText="取消"
    >
      <Form form={form} layout="vertical" onFinish={submit}>
        <Form.Item
          name="reason"
          label="作废原因"
          rules={[{ required: true, message: "作废必须填写原因" }]}
        >
          <Input.TextArea rows={3} maxLength={500} showCount />
        </Form.Item>
        {error ? <Alert type="error" showIcon title={error} /> : null}
      </Form>
    </Modal>
  );
}

function RedFlushDialog({
  invoice,
  onClose,
  onSaved,
}: {
  invoice: Invoice;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm();
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);
  const requestId = useState(() => newRequestId())[0];

  async function submit(values: {
    reason: string;
    invoiceNumber: string;
    issuedOn: string;
  }) {
    setError("");
    setSaving(true);
    try {
      const token = await csrf();
      const result = await api.POST("/api/funds/invoices/{id}/red-flush", {
        params: { path: { id: invoice.id! } },
        headers: { [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "" },
        body: {
          requestId,
          invoiceId: invoice.id!,
          expectedVersion: invoice.version!,
          reason: values.reason,
          invoiceNumber: values.invoiceNumber,
          issuedOn: values.issuedOn,
        },
      });
      if (!result.response.ok) {
        setError(await problemText(result.response, "红冲发票失败"));
        return;
      }
      onSaved();
    } catch {
      setError("网络中断或登录已失效，请刷新核对结果后再试。");
    } finally {
      setSaving(false);
    }
  }

  return (
    <Modal
      open
      title={`红冲发票 ${invoice.invoiceNumber ?? ""}`}
      onCancel={onClose}
      onOk={() => form.submit()}
      keyboard={!saving}
      closable={!saving}
      mask={{ closable: !saving }}
      cancelButtonProps={{ disabled: saving }}
      confirmLoading={saving}
      okText="确认红冲"
      cancelText="取消"
    >
      <Form
        form={form}
        layout="vertical"
        onFinish={submit}
        initialValues={{ issuedOn: today() }}
      >
        <Typography.Paragraph type="secondary">
          红冲会生成一张负数红字发票并关联原票，原票转为已红冲；之后只能通过新票更正。
        </Typography.Paragraph>
        <Form.Item
          name="invoiceNumber"
          label="红字发票号码"
          rules={[{ required: true, message: "请填写红字发票号码" }]}
        >
          <Input maxLength={64} />
        </Form.Item>
        <Form.Item
          name="issuedOn"
          label="红冲日期"
          rules={[{ required: true, message: "请选择红冲日期" }]}
        >
          <Input type="date" />
        </Form.Item>
        <Form.Item
          name="reason"
          label="红冲原因"
          rules={[{ required: true, message: "红冲必须填写原因" }]}
        >
          <Input.TextArea rows={3} maxLength={500} showCount />
        </Form.Item>
        {error ? <Alert type="error" showIcon title={error} /> : null}
      </Form>
    </Modal>
  );
}
