import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Form,
  Input,
  Modal,
  Segmented,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, csrf, downloadCsv } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { useSession } from "../../app/session";
import { Page, PageHeader, PageState, Toolbar } from "../../shared/ui/Page";
import {
  PAYMENT_METHODS,
  useSchoolDictionaryLabels,
} from "../shared/schoolDictionaryLabels";
import type { components } from "../../shared/generated/api";

/**
 * 审核台 GET 用 mode 在同一路径上切换汇总/明细两种响应体，OpenAPI 无法为两者都生成组件，
 * 因此汇总行按服务端约定就地定型；明细行仍使用生成类型。
 */
interface ReceiptReviewSummary {
  day: string;
  method: string;
  schoolId: string;
  schoolName: string;
  campusId?: string;
  campusName?: string;
  receiptCount: number;
  amount: string;
}
type ReceiptReviewDetail = components["schemas"]["ReceiptReviewDetail"];
type ReceiptReviewBatchResult =
  components["schemas"]["ReceiptReviewBatchResult"];

const PROBLEMS: Record<string, string> = {
  RECEIPT_NOT_FOUND: "收款不存在或不在当前学校范围。",
  RECEIPT_NOT_CONFIRMED: "只有已确认的收款可以审核。",
  RECEIPT_NOT_REVIEWED: "该收款尚未审核，不能更正审核日期。",
  IDEMPOTENCY_MISMATCH: "同一请求身份对应的内容不一致，请刷新后重试。",
};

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

async function problemText(response: Response, fallback: string) {
  const problem = (await response.json().catch(() => null)) as {
    code?: string;
    detail?: string;
  } | null;
  return (
    (problem?.code && PROBLEMS[problem.code]) || problem?.detail || fallback
  );
}

/** 实收缴费审核台：汇总/明细切换、批量确认与审核日期更正（后者需独立敏感权限）。 */
export function ReceiptReviewWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const { message } = AntApp.useApp();
  const { permissions } = useSession();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [mode, setMode] = useState<"SUMMARY" | "DETAIL">("SUMMARY");
  const [selected, setSelected] = useState<string[]>([]);
  const [correcting, setCorrecting] = useState<ReceiptReviewDetail | null>(
    null,
  );
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  const canCorrect = !!permissions?.grantedActions?.includes(
    "RECEIPT_REVIEW_DATE_CORRECT",
  );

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
  const methods = useSchoolDictionaryLabels(
    current ?? "",
    "PAYMENT_METHOD",
    PAYMENT_METHODS,
    false,
  );

  const reviews = useQuery({
    queryKey: ["receipt-reviews", current, range.from, range.to, mode],
    enabled: !!current && !!range.from && !!range.to && range.from <= range.to,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/receipt-reviews", {
        params: {
          query: { schoolId: current!, from: range.from, to: range.to, mode },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) throw new Error("当前账号没有收款审核权限");
      if (!response.ok || !data) throw new Error("无法读取收款审核数据");
      return data as unknown as ReceiptReviewSummary[] | ReceiptReviewDetail[];
    },
  });

  const summaries =
    mode === "SUMMARY"
      ? (reviews.data as ReceiptReviewSummary[] | undefined)
      : undefined;
  const details =
    mode === "DETAIL"
      ? (reviews.data as ReceiptReviewDetail[] | undefined)
      : undefined;

  async function confirmBatch() {
    if (selected.length === 0) return;
    setError("");
    const token = await csrf();
    setBusy(true);
    try {
      const result = await api.POST("/api/funds/receipt-reviews/batch", {
        headers: { [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "" },
        body: { requestId: newRequestId(), receiptIds: selected },
      });
      if (!result.response.ok) {
        setError(await problemText(result.response, "批量审核失败"));
        return;
      }
      const data = result.data as ReceiptReviewBatchResult | undefined;
      message.success(
        "已审核 " +
          (data?.reviewedReceiptIds?.length ?? 0) +
          " 笔，另有 " +
          (data?.alreadyReviewedReceiptIds?.length ?? 0) +
          " 笔此前已审核",
      );
      setSelected([]);
      void client.invalidateQueries({ queryKey: ["receipt-reviews"] });
    } finally {
      setBusy(false);
    }
  }

  function exportCsv() {
    const query = new URLSearchParams({
      schoolId: current!,
      from: range.from,
      to: range.to,
      mode,
    });
    const label = mode === "SUMMARY" ? "汇总" : "明细";
    void downloadCsv(
      "/api/funds/receipt-reviews/export?" + query.toString(),
      "收款审核-" + label + "-" + range.from + "-" + range.to + ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="收款审核台"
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
      <PageState title="收款审核台" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="收款审核台"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，审核台才会可用。"
      />
    );
  return (
    <Page>
      <PageHeader
        title="收款审核台"
        description="按日期、方式与校区核对实收并批量确认；审核日期属于财务事实，更正需要独立权限并记录前后值、操作人与原因。"
        actions={
          <Space>
            <Button
              onClick={() => void reviews.refetch()}
              loading={reviews.isFetching}
            >
              刷新
            </Button>
            <Button onClick={exportCsv}>导出 CSV</Button>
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
        <Input
          aria-label="开始日期"
          type="date"
          value={range.from}
          onChange={(event) =>
            setRange((value) => ({ ...value, from: event.target.value }))
          }
        />
        <Input
          aria-label="结束日期"
          type="date"
          value={range.to}
          onChange={(event) =>
            setRange((value) => ({ ...value, to: event.target.value }))
          }
        />
        <Segmented
          value={mode}
          options={[
            { value: "SUMMARY", label: "汇总" },
            { value: "DETAIL", label: "明细" },
          ]}
          onChange={(value) => {
            setMode(value as "SUMMARY" | "DETAIL");
            setSelected([]);
          }}
        />
        {canCorrect ? null : (
          <Typography.Text type="secondary">
            审核日期更正未授权给当前账号
          </Typography.Text>
        )}
      </Toolbar>
      {error ? <Alert type="error" showIcon title={error} /> : null}
      {reviews.error ? (
        <Alert type="error" showIcon title={reviews.error.message} />
      ) : null}
      {mode === "SUMMARY" ? (
        <Table<ReceiptReviewSummary>
          rowKey={(row) =>
            row.day +
            "-" +
            row.method +
            "-" +
            row.schoolId +
            "-" +
            (row.campusId ?? "none")
          }
          size="small"
          loading={reviews.isFetching}
          dataSource={summaries ?? []}
          pagination={{ pageSize: 50, showSizeChanger: false }}
          scroll={{ x: 720 }}
          columns={[
            { title: "收款日期", dataIndex: "day" },
            {
              title: "收款方式",
              dataIndex: "method",
              render: (value: string) => methods.label(value),
            },
            { title: "学校", dataIndex: "schoolName" },
            {
              title: "校区",
              dataIndex: "campusName",
              render: (value: string) => value || "未分配校区",
            },
            {
              title: "笔数",
              dataIndex: "receiptCount",
              align: "right",
              className: "ts-numeric",
            },
            {
              title: "金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
          ]}
        />
      ) : (
        <Table<ReceiptReviewDetail>
          rowKey="receiptId"
          size="small"
          loading={reviews.isFetching}
          dataSource={details ?? []}
          pagination={{ pageSize: 20, showSizeChanger: false }}
          scroll={{ x: 1200 }}
          rowSelection={{
            selectedRowKeys: selected,
            onChange: (keys) => setSelected(keys as string[]),
            getCheckboxProps: (row) => ({
              disabled: !!row.reviewed || row.status !== "CONFIRMED",
            }),
          }}
          footer={() => (
            <Space>
              <Button
                type="primary"
                disabled={selected.length === 0}
                loading={busy}
                onClick={() => void confirmBatch()}
              >
                {"批量审核（" + selected.length + "）"}
              </Button>
              <Button
                disabled={!details || details.length === 0}
                onClick={() =>
                  setSelected(
                    (details ?? [])
                      .filter(
                        (row) => !row.reviewed && row.status === "CONFIRMED",
                      )
                      .map((row) => row.receiptId!)
                      .slice(0, 200),
                  )
                }
              >
                选择待审核
              </Button>
              <Typography.Text type="secondary">
                单次最多 200 笔；已审核的收款不会重复记审计
              </Typography.Text>
            </Space>
          )}
          columns={[
            { title: "学员号", dataIndex: "studentNo" },
            { title: "学员姓名", dataIndex: "studentName" },
            {
              title: "报名号",
              dataIndex: "enrollmentNo",
              render: (value: string) => value || "—",
            },
            {
              title: "商品",
              dataIndex: "productName",
              render: (value: string) => value || "—",
            },
            { title: "学校", dataIndex: "schoolName" },
            {
              title: "校区",
              dataIndex: "campusName",
              render: (value: string) => value || "未分配校区",
            },
            {
              title: "金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
            {
              title: "方式",
              dataIndex: "method",
              render: (value: string) => methods.label(value),
            },
            { title: "到账日", dataIndex: "occurredOn" },
            {
              title: "单据状态",
              dataIndex: "status",
              render: (value: string) =>
                value === "CONFIRMED" ? "已确认" : "已撤销",
            },
            {
              title: "审核",
              dataIndex: "reviewed",
              render: (reviewed: boolean, row) =>
                reviewed ? (
                  <Tag color="green">已审核</Tag>
                ) : row.status === "CONFIRMED" ? (
                  <Tag>待审核</Tag>
                ) : (
                  <Tag color="red">无需审核</Tag>
                ),
            },
            {
              title: "审核日期",
              dataIndex: "reviewedOn",
              render: (value: string) => value || "—",
            },
            {
              title: "审核人",
              dataIndex: "reviewedBy",
              render: (value: string) => value || "—",
            },
            {
              title: "操作",
              key: "actions",
              render: (_, row) =>
                row.reviewed && canCorrect ? (
                  <Button size="small" onClick={() => setCorrecting(row)}>
                    更正审核日期
                  </Button>
                ) : null,
            },
          ]}
        />
      )}
      {correcting ? (
        <CorrectDateDialog
          row={correcting}
          onClose={() => setCorrecting(null)}
          onSaved={() => {
            setCorrecting(null);
            void client.invalidateQueries({ queryKey: ["receipt-reviews"] });
          }}
        />
      ) : null}
    </Page>
  );
}
function CorrectDateDialog({
  row,
  onClose,
  onSaved,
}: {
  row: ReceiptReviewDetail;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm();
  const [requestId] = useState(() => newRequestId());
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);

  async function submit(values: { reviewedOn: string; reason: string }) {
    setError("");
    const token = await csrf();
    setSaving(true);
    try {
      const result = await api.POST("/api/funds/receipts/{id}/review-date", {
        params: { path: { id: row.receiptId! } },
        headers: { [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "" },
        body: {
          requestId,
          reviewedOn: values.reviewedOn,
          reason: values.reason,
        },
      });
      if (!result.response.ok) {
        setError(await problemText(result.response, "更正审核日期失败"));
        return;
      }
      onSaved();
    } finally {
      setSaving(false);
    }
  }

  return (
    <Modal
      open
      title={"更正审核日期 · " + (row.studentName ?? "")}
      onCancel={onClose}
      onOk={() => form.submit()}
      confirmLoading={saving}
      okText="确认更正"
      cancelText="取消"
    >
      <Form
        form={form}
        layout="vertical"
        onFinish={submit}
        initialValues={{ reviewedOn: row.reviewedOn ?? today() }}
      >
        <Form.Item label="当前审核日期">
          <Typography.Text>{row.reviewedOn ?? "—"}</Typography.Text>
        </Form.Item>
        <Form.Item
          name="reviewedOn"
          label="更正后的审核日期"
          rules={[{ required: true, message: "请选择审核日期" }]}
        >
          <Input type="date" />
        </Form.Item>
        <Form.Item
          name="reason"
          label="更正原因"
          rules={[{ required: true, message: "更正审核日期必须填写原因" }]}
        >
          <Input.TextArea rows={3} maxLength={500} showCount />
        </Form.Item>
        <Typography.Text type="secondary">
          审计会记录更正前后的日期、操作人与原因；该操作需要独立的敏感权限。
        </Typography.Text>
        {error ? (
          <Alert
            type="error"
            showIcon
            title={error}
            style={{ marginTop: 12 }}
          />
        ) : null}
      </Form>
    </Modal>
  );
}
