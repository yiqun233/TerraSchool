import { useFinanceRequest } from "../finance/useFinanceRequest";
import { FinanceDateRange } from "../finance/FinanceDateRange";
import { QueryContent } from "../../shared/ui/Page";
import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Modal,
  Segmented,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import type { TableColumnsType } from "antd";
import { api, csrf, downloadCsv } from "../../shared/http";
import {
  Page,
  PageHeader,
  PageState,
  StatStrip,
  StatusTag,
  TableFooter,
  Toolbar,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";

/** 支出明细行；金额是后端格式化好的两位小数字符串。 */
interface ExpenseView {
  id: string;
  schoolId: string;
  schoolName: string;
  campusId: string | null;
  campusName: string | null;
  category: string;
  categoryLabel: string;
  amount: string;
  occurredOn: string;
  supplier: string | null;
  memo: string | null;
  voucherNo: string | null;
  status: string;
  voidReason: string | null;
  voidedBy: string | null;
  voidedAt: string | null;
  createdAt: string;
  version: number;
}

interface ExpenseReport {
  rows: ExpenseView[];
  page: number;
  size: number;
  total: number;
}

interface ExpenseSummary {
  schoolId: string;
  from: string;
  to: string;
  groupBy: string;
  lines: { key: string; label: string; amount: string; count: number }[];
  total: string;
  count: number;
}

interface CampusOption {
  id: string;
  name: string;
}

const CATEGORIES = [
  { value: "RENT", label: "房租" },
  { value: "UTILITIES", label: "水电" },
  { value: "MATERIAL", label: "物料" },
  { value: "PROMOTION", label: "推广" },
  { value: "OTHER", label: "其他" },
] as const;

const STATUS_OPTIONS = [
  { value: "", label: "全部状态" },
  { value: "RECORDED", label: "已登记" },
  { value: "VOID", label: "已作废" },
] as const;

const GROUP_OPTIONS = [
  { value: "CATEGORY", label: "按类别" },
  { value: "MONTH", label: "按月份" },
  { value: "CAMPUS", label: "按校区" },
] as const;

function monthRange() {
  const now = new Date();
  const year = now.getFullYear();
  const month = now.getMonth();
  const first = year + "-" + String(month + 1).padStart(2, "0") + "-01";
  const today =
    year +
    "-" +
    String(month + 1).padStart(2, "0") +
    "-" +
    String(now.getDate()).padStart(2, "0");
  return { from: first, to: today };
}

/** 把 ProblemDetail 的 code 翻成可执行的中文提示。 */
function problemMessage(
  status: number,
  code: string | undefined,
  action: string,
): string {
  if (status === 403) return "当前账号没有该学校的支出操作权限。";
  if (status === 404) return "该支出记录不存在，可能已被他人处理，请刷新。";
  if (status === 409) {
    if (code === "PERIOD_LOCKED")
      return "发生日期所在月份已锁月，不能补记或作废支出；请先由财务解锁该月。";
    if (code === "VERSION_CONFLICT")
      return "该支出记录已被他人修改，请刷新后重试。";
    if (code === "EXPENSE_ALREADY_VOID")
      return "该支出已经作废，无需重复作废。";
    if (code === "IDEMPOTENCY_MISMATCH")
      return "同一个请求编号被用于不同内容，请重新发起。";
    return "操作被拒绝：" + (code ?? "状态冲突") + "。请刷新后重试。";
  }
  if (status === 400) return "请求不合法：" + (code ?? "参数有误") + "。";
  return action + "失败，请稍后重试。";
}

/**
 * 成本与支出（H13-01）。
 *
 * <p>明细按区间分页，汇总支持按类别/月份/校区三种口径；登记与作废都是敏感动作，
 * 且发生日期所在月已锁月时后端会拒绝，页面把 409 翻成可执行提示。导出走后端 CSV，
 * 超过 5000 行返回 EXPORT_LIMIT_EXCEEDED。
 */
export function ExpensePage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const queryClient = useQueryClient();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [status, setStatus] = useState("");
  const [category, setCategory] = useState("");
  const [campusId, setCampusId] = useState("");
  const [groupBy, setGroupBy] = useState("CATEGORY");
  const [page, setPage] = useState(0);
  const [size] = useState(50);
  const [message, setMessage] = useState<string>();
  const recordRequest = useFinanceRequest();
  const voidRequest = useFinanceRequest();
  const [busy, setBusy] = useState(false);
  const [recording, setRecording] = useState(false);
  const [form, setForm] = useState({
    campusId: "",
    category: "RENT",
    amount: "",
    occurredOn: "",
    supplier: "",
    memo: "",
    voucherNo: "",
  });
  const [voiding, setVoiding] = useState<ExpenseView>();
  const [voidReason, setVoidReason] = useState("");

  const capabilities = useQuery({
    queryKey: ["finance-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/finance/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取学校范围");
      return data;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;
  const canMaintain =
    !!permissions?.grantedActions?.includes("EXPENSE_MAINTAIN");
  const canExport = !!permissions?.grantedActions?.includes("EXPENSE_READ");
  const validRange = !!range.from && !!range.to && range.from <= range.to;

  // 校区列表复用报名的只读接口；财务账号没有报名查看权限时降级为“全部校区”，不影响筛选。
  const campuses = useQuery({
    queryKey: ["expense-campuses", current],
    enabled: !!current,
    queryFn: async ({ signal }): Promise<CampusOption[]> => {
      const { data, response } = await api.GET(
        "/api/enrollment/schools/{schoolId}/campuses",
        { params: { path: { schoolId: current! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) return [];
      return data as CampusOption[];
    },
  });

  const report = useQuery({
    queryKey: [
      "expenses",
      current,
      range.from,
      range.to,
      status,
      category,
      campusId,
      page,
      size,
    ],
    enabled: !!current && validRange,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/finance/expenses", {
        params: {
          query: {
            schoolId: current!,
            from: range.from,
            to: range.to,
            status,
            category,
            campusId: campusId || undefined,
            page,
            size,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new Error("当前账号没有该学校的成本支出查看权限");
      if (!response.ok || !data) throw new Error("无法读取支出明细");
      return data as ExpenseReport;
    },
  });

  const summary = useQuery({
    queryKey: ["expenses-summary", current, range.from, range.to, groupBy],
    enabled: !!current && validRange,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/finance/expenses/summary",
        {
          params: {
            query: {
              schoolId: current!,
              from: range.from,
              to: range.to,
              groupBy,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取支出汇总");
      return data as ExpenseSummary;
    },
  });

  async function refresh() {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: ["expenses"] }),
      queryClient.invalidateQueries({ queryKey: ["expenses-summary"] }),
    ]);
  }

  async function submit(
    action: string,
    send: (headers: Record<string, string>) => Promise<{
      response: Response;
      code?: string;
    }>,
  ): Promise<boolean> {
    setBusy(true);
    setMessage(undefined);
    try {
      const token = await csrf();
      const { response, code } = await send({
        [token.headerName!]: token.token!,
      });
      if (response.status === 401) {
        onUnauthorized();
        return false;
      }
      if (!response.ok) {
        setMessage(problemMessage(response.status, code, action));
        return false;
      }
      setMessage(action + "成功。");
      await refresh();
      return true;
    } catch {
      setMessage("无法获取安全令牌或网络中断，请重试。");
      return false;
    } finally {
      setBusy(false);
    }
  }

  async function record() {
    if (!form.category) {
      setMessage("请选择支出类别。");
      return;
    }
    if (
      !/^\d{1,12}(\.\d{1,2})?$/.test(form.amount.trim()) ||
      Number(form.amount) <= 0
    ) {
      setMessage("金额必须大于 0，最多两位小数。");
      return;
    }
    if (!/^\d{4}-\d{2}-\d{2}$/.test(form.occurredOn)) {
      setMessage("请选择发生日期（YYYY-MM-DD）。");
      return;
    }
    if (form.supplier.trim().length > 100) {
      setMessage("供应商最多 100 个字符。");
      return;
    }
    if (form.memo.trim().length > 200) {
      setMessage("摘要最多 200 个字符。");
      return;
    }
    if (form.voucherNo.trim().length > 60) {
      setMessage("凭证号最多 60 个字符。");
      return;
    }
    const ok = await submit("登记支出", async (headers) => {
      const { response, error } = await api.POST("/api/finance/expenses", {
        headers,
        body: {
          requestId: recordRequest.idFor(current, form),
          schoolId: current!,
          campusId: form.campusId || undefined,
          category: form.category,
          amount: form.amount.trim(),
          occurredOn: form.occurredOn,
          supplier: form.supplier.trim(),
          memo: form.memo.trim(),
          voucherNo: form.voucherNo.trim(),
        },
      });
      return { response, code: (error as { code?: string } | undefined)?.code };
    });
    if (ok) {
      recordRequest.complete();
      setRecording(false);
      setForm({
        campusId: "",
        category: "RENT",
        amount: "",
        occurredOn: "",
        supplier: "",
        memo: "",
        voucherNo: "",
      });
    }
  }

  async function submitVoid() {
    if (!voiding) return;
    const reason = voidReason.trim();
    if (reason.length === 0) {
      setMessage("作废必须填写原因。");
      return;
    }
    if (reason.length > 200) {
      setMessage("作废原因最多 200 个字符。");
      return;
    }
    const row = voiding;
    const ok = await submit("作废支出", async (headers) => {
      const { response, error } = await api.POST(
        "/api/finance/expenses/{id}/void",
        {
          params: { path: { id: row.id } },
          headers,
          body: {
            requestId: voidRequest.idFor(row.id, row.version, reason),
            reason,
            expectedVersion: row.version,
          },
        },
      );
      return { response, code: (error as { code?: string } | undefined)?.code };
    });
    if (ok) {
      voidRequest.complete();
      setVoiding(undefined);
      setVoidReason("");
    }
  }

  function exportCsv() {
    const query = new URLSearchParams({
      schoolId: current!,
      from: range.from,
      to: range.to,
      status,
      category,
    });
    if (campusId) query.set("campusId", campusId);
    void downloadCsv(
      "/api/finance/expenses/export?" + query.toString(),
      "成本支出-" + range.from + "-" + range.to + ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="成本与支出"
        description="正在确认当前账号的学校范围。"
        stateTitle="无法读取学校范围"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState title="成本与支出" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="成本与支出"
        stateTitle="当前范围内没有可记支出的学校"
        stateHint="请先建校并给账号分配学校范围，成本支出才会可用。"
      />
    );

  const rows = report.data?.rows ?? [];
  const total = report.data?.total ?? 0;
  const campusOptions = campuses.data ?? [];
  const columns: TableColumnsType<ExpenseView> = [
    { title: "发生日期", dataIndex: "occurredOn", width: 110 },
    {
      title: "校区",
      dataIndex: "campusName",
      width: 130,
      render: (value: string | null) => value ?? "全校",
    },
    { title: "类别", dataIndex: "categoryLabel", width: 90 },
    {
      title: "金额",
      dataIndex: "amount",
      render: financeAmount,
      align: "right",
      width: 120,
      className: "ts-numeric",
    },
    {
      title: "供应商",
      dataIndex: "supplier",
      render: (value: string | null) => value ?? "—",
    },
    {
      title: "凭证号",
      dataIndex: "voucherNo",
      width: 120,
      render: (value: string | null) => value ?? "—",
    },
    {
      title: "摘要",
      dataIndex: "memo",
      render: (value: string | null) => value ?? "—",
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 110,
      render: (value: string) =>
        value === "VOID" ? (
          <StatusTag tone="danger">已作废</StatusTag>
        ) : (
          <StatusTag tone="ok">已登记</StatusTag>
        ),
    },
    {
      title: "操作",
      key: "actions",
      width: 100,
      render: (_, row) =>
        canMaintain && row.status === "RECORDED" ? (
          <Button
            size="small"
            danger
            disabled={busy}
            onClick={() => {
              setMessage(undefined);
              setVoiding(row);
              setVoidReason("");
            }}
          >
            作废
          </Button>
        ) : row.status === "VOID" && row.voidReason ? (
          <Typography.Text type="secondary" title={row.voidReason}>
            {row.voidReason}
          </Typography.Text>
        ) : null,
    },
  ];

  return (
    <Page>
      <PageHeader
        title="成本与支出"
        description="登记学校的房租、水电、物料、推广与其他支出；明细按发生日期统计，作废保留痕迹但不计入汇总与导出合计。发生日期所在月已锁月时不能补记或作废。"
        actions={
          <Space>
            <Button
              disabled={!validRange}
              onClick={() => {
                void report.refetch();
                void summary.refetch();
              }}
              loading={report.isFetching || summary.isFetching}
            >
              刷新
            </Button>
            {canExport ? (
              <Button
                disabled={!validRange || !report.isSuccess}
                onClick={exportCsv}
              >
                导出 CSV
              </Button>
            ) : null}
            {canMaintain ? (
              <Button
                type="primary"
                onClick={() => {
                  setMessage(undefined);
                  setRecording(true);
                }}
              >
                登记支出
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
            onChange={(value) => {
              setSchoolId(value);
              setCampusId("");
              setPage(0);
            }}
          />
        )}
        <FinanceDateRange
          range={range}
          onChange={(next) => {
            setPage(0);
            setRange(next);
          }}
        />
        <Select
          aria-label="校区筛选"
          style={{ width: 150 }}
          value={campusId}
          options={[
            { value: "", label: "全部校区" },
            ...campusOptions.map((item) => ({
              value: item.id,
              label: item.name,
            })),
          ]}
          onChange={(value) => {
            setCampusId(value);
            setPage(0);
          }}
        />
        <Select
          aria-label="类别筛选"
          style={{ width: 130 }}
          value={category}
          options={[
            { value: "", label: "全部类别" },
            ...CATEGORIES.map((item) => ({
              value: item.value,
              label: item.label,
            })),
          ]}
          onChange={(value) => {
            setCategory(value);
            setPage(0);
          }}
        />
        <Select
          aria-label="状态筛选"
          style={{ width: 130 }}
          value={status}
          options={STATUS_OPTIONS.map((item) => ({
            value: item.value,
            label: item.label,
          }))}
          onChange={(value) => {
            setStatus(value);
            setPage(0);
          }}
        />
        {!validRange ? (
          <Typography.Text type="danger">请选择有效的起止日期</Typography.Text>
        ) : null}
      </Toolbar>
      {campuses.error && (
        <Alert
          type="warning"
          title="校区选项加载失败"
          action={<Button onClick={() => void campuses.refetch()}>重试</Button>}
        />
      )}
      {message ? (
        <Alert
          type={message.endsWith("成功。") ? "success" : "warning"}
          showIcon
          closable
          title={message}
          onClose={() => setMessage(undefined)}
        />
      ) : null}
      {validRange && summary.isSuccess && report.isSuccess && (
        <StatStrip
          items={[
            { label: "区间合计", value: financeAmount(summary.data?.total) },
            { label: "笔数", value: summary.data?.count ?? 0 },
            { label: "明细条数", value: `${total}` },
            {
              label: "最大一项",
              value: (summary.data?.lines ?? []).reduce(
                (best, line) =>
                  Number(line.amount) > Number(best.amount) ? line : best,
                { key: "", label: "—", amount: "0.00", count: 0 },
              ).label,
            },
          ]}
        />
      )}
      <Toolbar>
        <Typography.Text strong>汇总口径</Typography.Text>
        <Segmented
          value={groupBy}
          options={GROUP_OPTIONS.map((item) => ({
            value: item.value,
            label: item.label,
          }))}
          onChange={(value) => setGroupBy(String(value))}
        />
      </Toolbar>
      {validRange && (
        <>
          <QueryContent
            embedded
            errorTitle="支出汇总加载失败"
            error={summary.error}
            loading={summary.isLoading}
            onRetry={() => void summary.refetch()}
          >
            {" "}
            <Table<{
              key: string;
              label: string;
              amount: string;
              count: number;
            }>
              scroll={{ x: 480 }}
              rowKey="key"
              size="small"
              loading={summary.isFetching}
              dataSource={summary.data?.lines ?? []}
              pagination={false}
              columns={[
                { title: "分组", dataIndex: "label" },
                {
                  title: "笔数",
                  dataIndex: "count",
                  align: "right",
                  width: 100,
                },
                {
                  title: "金额合计",
                  dataIndex: "amount",
                  render: financeAmount,
                  align: "right",
                  width: 160,
                  className: "ts-numeric",
                },
              ]}
              footer={() => (
                <Typography.Text type="secondary">
                  {"合计 " +
                    financeAmount(summary.data?.total) +
                    " · " +
                    (summary.data?.count ?? 0) +
                    " 笔（已作废不计入）"}
                </Typography.Text>
              )}
            />
          </QueryContent>
          <QueryContent
            embedded
            errorTitle="支出明细加载失败"
            error={report.error}
            loading={report.isLoading}
            onRetry={() => void report.refetch()}
          >
            {" "}
            <Table<ExpenseView>
              rowKey="id"
              size="small"
              loading={report.isFetching}
              dataSource={rows}
              pagination={false}
              columns={columns}
              scroll={{ x: 1000 }}
              footer={() => (
                <TableFooter
                  total={total}
                  page={page}
                  pageSize={size}
                  onChange={setPage}
                />
              )}
            />
          </QueryContent>
        </>
      )}{" "}
      <Modal
        keyboard={!busy}
        closable={!busy}
        mask={{ closable: !busy }}
        cancelButtonProps={{ disabled: busy }}
        open={recording}
        title="登记支出"
        okText="登记"
        cancelText="取消"
        okButtonProps={{ disabled: busy }}
        onOk={() => void record()}
        onCancel={() => setRecording(false)}
      >
        {message && !message.endsWith("成功。") && (
          <Alert type="warning" title={message} />
        )}
        <Space direction="vertical" style={{ width: "100%" }}>
          <Select
            aria-label="支出类别"
            style={{ width: "100%" }}
            value={form.category}
            options={CATEGORIES.map((item) => ({
              value: item.value,
              label: item.label,
            }))}
            onChange={(value) => setForm((f) => ({ ...f, category: value }))}
          />
          <Input
            aria-label="金额"
            placeholder="金额，最多两位小数"
            value={form.amount}
            onChange={(event) =>
              setForm((f) => ({ ...f, amount: event.target.value }))
            }
          />
          <Input
            aria-label="发生日期"
            type="date"
            value={form.occurredOn}
            onChange={(event) => {
              setForm((f) => ({ ...f, occurredOn: event.target.value }));
            }}
          />
          <Select
            aria-label="校区"
            style={{ width: "100%" }}
            value={form.campusId}
            options={[
              { value: "", label: "全校（不指定校区）" },
              ...campusOptions.map((item) => ({
                value: item.id,
                label: item.name,
              })),
            ]}
            onChange={(value) => setForm((f) => ({ ...f, campusId: value }))}
          />
          <Input
            aria-label="供应商"
            placeholder="供应商（可选，最多 100 字）"
            maxLength={100}
            value={form.supplier}
            onChange={(event) =>
              setForm((f) => ({ ...f, supplier: event.target.value }))
            }
          />
          <Input
            aria-label="凭证号"
            placeholder="凭证号（可选，最多 60 字）"
            maxLength={60}
            value={form.voucherNo}
            onChange={(event) =>
              setForm((f) => ({ ...f, voucherNo: event.target.value }))
            }
          />
          <Input.TextArea
            aria-label="摘要"
            rows={2}
            maxLength={200}
            showCount
            placeholder="摘要（可选，最多 200 字）"
            value={form.memo}
            onChange={(event) =>
              setForm((f) => ({ ...f, memo: event.target.value }))
            }
          />
        </Space>
      </Modal>
      <Modal
        keyboard={!busy}
        closable={!busy}
        mask={{ closable: !busy }}
        cancelButtonProps={{ disabled: busy }}
        open={!!voiding}
        title={
          "作废 " +
          (voiding?.occurredOn ?? "") +
          " · " +
          (voiding?.categoryLabel ?? "")
        }
        okText="确认作废"
        cancelText="取消"
        okButtonProps={{ danger: true, disabled: busy }}
        onOk={() => void submitVoid()}
        onCancel={() => {
          setVoiding(undefined);
          setVoidReason("");
        }}
      >
        {message && !message.endsWith("成功。") && (
          <Alert type="warning" title={message} />
        )}
        <Space direction="vertical" style={{ width: "100%" }}>
          <Typography.Text type="secondary">
            {"作废后该记录保留痕迹，但不再计入汇总与导出合计；" +
              "金额 " +
              (voiding?.amount ?? "0.00") +
              " 元。"}
          </Typography.Text>
          <Input.TextArea
            aria-label="作废原因"
            rows={3}
            maxLength={200}
            showCount
            placeholder="填写作废原因（必填）"
            value={voidReason}
            onChange={(event) => setVoidReason(event.target.value)}
          />
        </Space>
      </Modal>
    </Page>
  );
}
