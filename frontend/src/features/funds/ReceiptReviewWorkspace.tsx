import { TransferPlans } from "../teaching/TransferPlans";
import { useFinanceRequest } from "../finance/useFinanceRequest";
import { FinanceDateRange } from "../finance/FinanceDateRange";
import { QueryContent } from "../../shared/ui/Page";
import { financeAmount } from "../finance/financeDisplay";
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

const delegateLabels = {
  APPLY: "申请代办",
  CANCEL: "撤销申请",
  APPROVE: "批准反审核",
  REJECT: "驳回申请",
};
type Delegation = {
  row: ReceiptReviewDetail;
  operation: keyof typeof delegateLabels;
};
const causes = { LEFT: "离职", LEAVE: "休假", DISABLED: "账号停用" };
const PROBLEMS: Record<string, string> = {
  RECEIPT_SELF_REVIEW:
    "本批含本人经办的收款，未审核任何一笔。请交其他审核人办理。",
  RECEIPT_OPERATOR_UNKNOWN: "无法唯一确定原收款经办人，请先核对入账审计。",
  RECEIPT_REVIEW_OWNER_ONLY: "仅原审核人可以撤回审核。",
  RECEIPT_REVIEW_CHANGED: "审核状态已变化，请刷新明细。",
  RECEIPT_REVIEW_CROSS_MONTH:
    "审核日期或实际审核时间已跨月，请交财务专项处理。",
  RECEIPT_REVIEW_CLOSED: "收款期或审核期已锁月或正式月结，不能直接反审核。",
  DELEGATION_CHANGED: "代办申请、原审核或申请人权限已变化，请刷新后重新核对。",
  DELEGATION_CONFLICT: "收款经办人、原审核人及代办申请人不能审批本单。",
  REVIEWER_ACTIVE: "原审核账号仍启用，请核实代办原因。",
  RECEIPT_NOT_FOUND: "收款不存在或不在当前学校范围。",
  RECEIPT_NOT_CONFIRMED: "只有已确认的收款可以审核。",
  RECEIPT_NOT_REVIEWED: "未找到可操作的审核记录，请刷新核对。",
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

async function problemText(
  response: Response,
  fallback: string,
  error?: unknown,
) {
  const problem = (error ?? (await response.json().catch(() => null))) as {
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
  const batch = useFinanceRequest();
  const [busy, setBusy] = useState(false);

  const [withdrawing, setWithdrawing] = useState(false);
  const [delegation, setDelegation] = useState<Delegation>();
  const apply = permissions?.grantedActions?.includes("REVIEW_DELEGATE");
  const decide = permissions?.grantedActions?.includes(
    "REVIEW_DELEGATE_DECIDE",
  );
  const canWithdraw = !!permissions?.grantedActions?.includes(
    "RECEIPT_REVIEW_WITHDRAW",
  );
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

  const validRange = !!range.from && !!range.to && range.from <= range.to;
  const reviews = useQuery({
    queryKey: ["receipt-reviews", current, range.from, range.to, mode],
    enabled: !!current && validRange,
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

  const [checking, setChecking] = useState(false);
  const selectable = new Set(
    (details ?? [])
      .filter(
        (row) =>
          row.status === "CONFIRMED" &&
          !row.reviewed &&
          !row.selfCollected &&
          !row.operatorMissing,
      )
      .map((row) => row.receiptId),
  );
  const canSubmit =
    reviews.isSuccess &&
    !reviews.isFetching &&
    validRange &&
    selected.length > 0 &&
    selected.length <= 200 &&
    selected.every((id) => selectable.has(id));
  function resetSelection() {
    setSelected([]);
    setError("");
    setChecking(false);
  }
  async function confirmBatch() {
    if (!canSubmit || busy) return;
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      const result = await api.POST("/api/funds/receipt-reviews/batch", {
        headers: { [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "" },
        body: {
          requestId: batch.idFor(current, selected),
          receiptIds: selected,
        },
      });
      if (!result.response.ok) {
        setError(
          await problemText(result.response, "批量审核失败", result.error),
        );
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
      batch.complete();
      resetSelection();
      void client.invalidateQueries({ queryKey: ["receipt-reviews"] });
      void client.invalidateQueries({ queryKey: ["month-settlement-preview"] });
    } catch {
      setError("审核结果未确认，请关闭弹窗并刷新列表核对后再试。");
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
              disabled={!validRange}
              loading={reviews.isFetching}
            >
              刷新
            </Button>
            <Button
              disabled={!reviews.isSuccess || !validRange}
              onClick={exportCsv}
            >
              导出 CSV
            </Button>
          </Space>
        }
      />
      <Toolbar>
        {current && <TransferPlans key={current} schoolId={current} finance />}
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 200 }}
            value={current}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => {
              resetSelection();
              setSchoolId(value);
            }}
          />
        )}
        <FinanceDateRange
          range={range}
          onChange={(next) => {
            resetSelection();
            setRange(next);
          }}
        />
        <Segmented
          value={mode}
          options={[
            { value: "SUMMARY", label: "汇总" },
            { value: "DETAIL", label: "明细" },
          ]}
          onChange={(value) => {
            setMode(value as "SUMMARY" | "DETAIL");
            resetSelection();
          }}
        />
        {canCorrect ? null : (
          <Typography.Text type="secondary">
            审核日期更正未授权给当前账号
          </Typography.Text>
        )}
      </Toolbar>
      {error ? <Alert type="error" showIcon title={error} /> : null}
      <QueryContent
        embedded
        errorTitle="收款审核数据加载失败"
        error={reviews.error}
        loading={reviews.isLoading}
        onRetry={() => void reviews.refetch()}
        invalid={validRange ? undefined : "请选择有效的起止日期"}
      >
        {" "}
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
                render: financeAmount,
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
                disabled: !selectable.has(row.receiptId!),
              }),
            }}
            footer={() => (
              <Space wrap>
                <Button
                  type="primary"
                  disabled={!canSubmit}
                  loading={busy}
                  onClick={() => {
                    setError("");
                    setChecking(true);
                  }}
                >
                  {"批量审核（" + selected.length + "）"}
                </Button>
                <Button
                  disabled={!details || details.length === 0}
                  onClick={() =>
                    setSelected(
                      (details ?? [])
                        .filter((row) => selectable.has(row.receiptId!))
                        .map((row) => row.receiptId!)
                        .slice(0, 200),
                    )
                  }
                >
                  选择待审核（最多 200 笔）
                </Button>
                <Typography.Text type="secondary">
                  单次最多 200 笔。本人经办、经办人不明或已审核的收款不可选择。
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
                render: financeAmount,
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
                  ) : row.operatorMissing ? (
                    <Tag color="orange">待核经办人</Tag>
                  ) : row.selfCollected ? (
                    <Tag>本人经办，待他人审核</Tag>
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
                  row.reviewed ? (
                    <Space>
                      {canCorrect && (
                        <Button
                          size="small"
                          onClick={() => {
                            setWithdrawing(false);
                            setCorrecting(row);
                          }}
                        >
                          更正审核日期
                        </Button>
                      )}
                      {row.delegationId ? (
                        <>
                          <Tag color="gold">代办待审批</Tag>
                          {apply && row.ownDelegation && (
                            <Button
                              size="small"
                              onClick={() =>
                                setDelegation({ row, operation: "CANCEL" })
                              }
                            >
                              撤销申请
                            </Button>
                          )}
                          {decide && !row.ownDelegation && !row.ownReview && (
                            <>
                              {!row.selfCollected && !row.operatorMissing && (
                                <Button
                                  size="small"
                                  onClick={() =>
                                    setDelegation({ row, operation: "APPROVE" })
                                  }
                                >
                                  批准反审核
                                </Button>
                              )}
                              <Button
                                size="small"
                                onClick={() =>
                                  setDelegation({ row, operation: "REJECT" })
                                }
                              >
                                驳回申请
                              </Button>
                            </>
                          )}
                        </>
                      ) : (
                        apply &&
                        !row.ownReview &&
                        !row.selfCollected &&
                        !row.operatorMissing && (
                          <Button
                            size="small"
                            onClick={() =>
                              setDelegation({ row, operation: "APPLY" })
                            }
                          >
                            申请代办
                          </Button>
                        )
                      )}
                      {canWithdraw && row.ownReview && (
                        <Button
                          size="small"
                          onClick={() => {
                            setWithdrawing(true);
                            setCorrecting(row);
                          }}
                        >
                          反审核
                        </Button>
                      )}
                    </Space>
                  ) : null,
              },
            ]}
          />
        )}
      </QueryContent>{" "}
      <Modal
        open={checking}
        title="确认批量审核收款？"
        keyboard={!busy}
        mask={{ closable: !busy }}
        closable={!busy}
        cancelButtonProps={{ disabled: busy }}
        onCancel={() => setChecking(false)}
        okText="确认审核"
        cancelText="取消"
        okButtonProps={{ disabled: !canSubmit }}
        confirmLoading={busy}
        onOk={() => void confirmBatch()}
      >
        <p>
          {schools.find((s) => s.id === current)?.name} · {range.from} 至{" "}
          {range.to}
        </p>
        <p>
          本次将审核 {selected.length}{" "}
          笔收款并记录审核日期。更正日期需要单独授权。
        </p>
        {!canSubmit && (
          <Alert
            type="warning"
            title="列表正在刷新或所选收款已发生变化，请返回核对。"
          />
        )}
        {error && <Alert type="error" title={error} />}
      </Modal>
      {delegation && delegation.row.schoolId === current && (
        <DelegateDialog
          {...delegation}
          close={() => setDelegation(undefined)}
        />
      )}
      {correcting ? (
        <ReviewChangeDialog
          row={correcting}
          withdrawing={withdrawing}
          onClose={() => setCorrecting(null)}
          onSaved={() => {
            setCorrecting(null);
            void client.invalidateQueries({ queryKey: ["receipt-reviews"] });
            void client.invalidateQueries({
              queryKey: ["month-settlement-preview"],
            });
          }}
        />
      ) : null}
    </Page>
  );
}
function ReviewChangeDialog({
  withdrawing,
  row,
  onClose,
  onSaved,
}: {
  withdrawing: boolean;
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
    setSaving(true);
    try {
      const token = await csrf();
      const result = withdrawing
        ? await api.POST("/api/funds/receipt-reviews/withdraw", {
            headers: {
              [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "",
            },
            body: {
              requestId,
              receiptId: row.receiptId!,
              reviewedAt: row.reviewedAt!,
              reason: values.reason,
            },
          })
        : await api.POST("/api/funds/receipts/{id}/review-date", {
            params: { path: { id: row.receiptId! } },
            headers: {
              [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "",
            },
            body: {
              requestId,
              reviewedOn: values.reviewedOn,
              reason: values.reason,
            },
          });
      if (!result.response.ok) {
        setError(
          await problemText(
            result.response,
            withdrawing ? "反审核失败" : "更正审核日期失败",
            result.error,
          ),
        );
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
      title={
        (withdrawing ? "缴费反审核 · " : "更正审核日期 · ") +
        (row.studentName ?? "")
      }
      onCancel={onClose}
      onOk={() => form.submit()}
      keyboard={!saving}
      closable={!saving}
      mask={{ closable: !saving }}
      cancelButtonProps={{ disabled: saving }}
      confirmLoading={saving}
      okText={withdrawing ? "确认反审核" : "确认更正"}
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
        {withdrawing ? (
          <Alert
            type="warning"
            title={
              "撤回 " +
              row.amount +
              " 元收款的审核，恢复待审核。资金和课时不变，重新审核前不能正式月结。"
            }
          />
        ) : (
          <Form.Item
            name="reviewedOn"
            label="更正后的审核日期"
            rules={[{ required: true, message: "请选择审核日期" }]}
          >
            <Input type="date" />
          </Form.Item>
        )}
        <Form.Item
          name="reason"
          label={withdrawing ? "反审核原因" : "更正原因"}
          rules={[
            { required: true, whitespace: true, message: "请填写操作原因" },
          ]}
        >
          <Input.TextArea
            rows={3}
            maxLength={withdrawing ? 250 : 300}
            showCount
          />
        </Form.Item>
        <Typography.Text type="secondary">
          {withdrawing
            ? "仅限本人当月审核的记录。已锁月、已月结或已冲正时不能撤回。"
            : "审计会记录更正前后的日期、操作人与原因。"}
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

function DelegateDialog({
  row,
  operation,
  close,
}: Delegation & { close: () => void }) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const query = useQueryClient();
  const [requestId] = useState(() => newRequestId());
  const applying = operation === "APPLY";
  const [code, ...reason] = (row.delegationReason ?? "").split(" · ");
  const submit = async (values: { reason: string; cause?: string }) => {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await api.POST("/api/funds/receipt-reviews/delegate", {
        headers: { [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "" },
        body: {
          requestId,
          receiptId: row.receiptId!,
          reviewedAt: row.reviewedAt!,
          operation,
          delegationId: row.delegationId ?? undefined,
          cause: values.cause,
          reason: values.reason.trim(),
        },
      });
      if (!result.response.ok) {
        setError(
          await problemText(
            result.response,
            "请核对代办权限和原审核状态。",
            result.error,
          ),
        );
        return;
      }
      close();
      void query.invalidateQueries({ queryKey: ["receipt-reviews"] });
      void query.invalidateQueries({ queryKey: ["month-settlement-preview"] });
    } catch {
      setError("提交结果未确认，请刷新核对。");
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      open
      title={delegateLabels[operation]}
      onOk={() => form.submit()}
      onCancel={close}
      okText="确认提交"
      cancelText="取消"
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
    >
      <p>
        {row.studentName} · {row.amount} 元 · 原审核人 {row.reviewedBy} ·{" "}
        {row.reviewedOn}
      </p>
      {!applying && (
        <p>
          申请人 {row.delegationApplicant} ·{" "}
          {causes[code as keyof typeof causes]} · {reason.join(" · ")}
        </p>
      )}
      <Alert
        type="warning"
        title={
          operation === "APPROVE"
            ? "请独立核实原审核人无法办理的依据。批准后立即恢复待审核，不改变资金和课时。"
            : "只有独立审批通过后才会撤回审核。"
        }
      />
      <Form form={form} layout="vertical" onFinish={submit}>
        {applying && (
          <Form.Item
            label="原审核人状态"
            name="cause"
            rules={[{ required: true }]}
          >
            <Select
              options={Object.entries(causes).map(([value, label]) => ({
                value,
                label,
              }))}
            />
          </Form.Item>
        )}
        <Form.Item
          label={applying ? "代办原因及凭据编号" : "处理意见及核实依据"}
          name="reason"
          rules={[{ required: true, whitespace: true, message: "请填写依据" }]}
        >
          <Input.TextArea rows={3} maxLength={180} showCount />
        </Form.Item>
        {error && <Alert type="error" title={error} />}
      </Form>
    </Modal>
  );
}
