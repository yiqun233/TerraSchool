import { useFinanceRequest } from "../finance/useFinanceRequest";
import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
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
import type { TableColumnsType } from "antd";
import { api, csrf } from "../../shared/http";
import {
  Page,
  PageHeader,
  PageState,
  StatStrip,
  Toolbar,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";

/** 月结单：确认后金额与课时只读，重开需要独立动作。 */
interface MonthSettlementView {
  id: string;
  schoolId: string;
  period: string;
  status: string;
  receivable: string;
  collected: string;
  refunded: string;
  balance: string;
  lessonsPurchased: string;
  lessonsConsumed: string;
  lessonsRemaining: string;
  snapshot: string;
  confirmedBy: string | null;
  confirmedAt: string | null;
  reopenedBy: string | null;
  reopenedAt: string | null;
  reopenReason: string | null;
  createdAt: string;
  version: number;
}

/** 预结算：现算口径；settlement 为该月已固化快照，未固化时为 null。 */
interface MonthSettlementPreview {
  schoolId: string;
  period: string;
  generatedAt: string;
  receivable: string;
  receivableOriginal: string;
  receivableAdjustment: string;
  collected: string;
  refunded: string;
  balance: string;
  lessonsPurchased: string;
  lessonsConsumed: string;
  lessonsRemaining: string;
  chargeCount: number;
  enrollmentCount: number;
  receiptCount: number;
  pendingReceiptCount?: number;
  refundCount: number;
  consumptionCount: number;
  settlement: MonthSettlementView | null;
}

const STATUS_TEXT: Record<string, string> = {
  DRAFT: "草稿",
  CONFIRMED: "已确认",
};

function currentPeriod() {
  const now = new Date();
  return now.getFullYear() + "-" + String(now.getMonth() + 1).padStart(2, "0");
}

/** 把 ProblemDetail 的 code 翻成可执行的中文提示；不把原始报文甩给用户。 */
function problemMessage(
  status: number,
  code: string | undefined,
  action: string,
): string {
  if (status === 403)
    return "当前账号没有该操作权限，请核对学校范围与动作授权。";
  if (status === 404) return "该月结单不存在，可能已被其他账号处理，请刷新。";
  if (status === 409) {
    if (code === "SETTLEMENT_RECEIPT_REVIEW_REQUIRED")
      return "当月仍有未独立审核的收款，请完成缴费审核再刷新确认。";
    if (code === "PERIOD_LOCKED")
      return "该月份已锁月，不能重开月结；如需更正请先由财务解锁该月。";
    if (code === "VERSION_CONFLICT")
      return "该月结单已被他人修改，请刷新后重试。";
    return "操作被拒绝：" + (code ?? "状态冲突") + "。请刷新后重试。";
  }
  if (status === 400) return "请求不合法：" + (code ?? "参数有误") + "。";
  return action + "失败，请稍后重试。";
}

/**
 * 月结与预结算（H08-01）。
 *
 * <p>预览按当前事实重算应收/实收/退费/余额与课时三项；固化把预览写成 DRAFT 快照，确认后只读。
 * 重开是独立敏感动作，且已锁月的月份拒绝重开；右侧历史表按最近 24 个月列出已固化快照。
 */
export function MonthSettlementPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const queryClient = useQueryClient();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [period, setPeriod] = useState(currentPeriod);
  const [message, setMessage] = useState<string>();
  const request = useFinanceRequest();
  const [busy, setBusy] = useState(false);
  const [decision, setDecision] = useState<MonthSettlementView | "snapshot">();
  const [reopen, setReopen] = useState<MonthSettlementView>();
  const [reopenReason, setReopenReason] = useState("");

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
  const canMaintain = !!permissions?.grantedActions?.includes(
    "FINANCE_SETTLEMENT_MAINTAIN",
  );
  const canReopen = !!permissions?.grantedActions?.includes(
    "FINANCE_SETTLEMENT_REOPEN",
  );
  const validPeriod = /^\d{4}-(0[1-9]|1[0-2])$/.test(period);

  const preview = useQuery({
    queryKey: ["month-settlement-preview", current, period],
    enabled: !!current && validPeriod,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/finance/month-settlements/preview",
        { params: { query: { schoolId: current!, period } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new Error("当前账号没有该学校的月结查看权限");
      if (!response.ok || !data) throw new Error("无法读取预结算");
      return data as MonthSettlementPreview;
    },
  });

  const history = useQuery({
    queryKey: ["month-settlements", current],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/finance/month-settlements",
        {
          params: { query: { schoolId: current!, period: "" } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取月结历史");
      return data as MonthSettlementView[];
    },
  });

  async function run(
    action: string,
    send: (headers: Record<string, string>) => Promise<{
      response: Response;
      code?: string;
    }>,
  ) {
    if (busy) return false;
    setBusy(true);
    setMessage(undefined);
    try {
      const token = await csrf();
      const { response, code } = await send({
        [token.headerName!]: token.token!,
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setMessage(problemMessage(response.status, code, action));
        return;
      }
      request.complete();
      setMessage(action + "成功。");
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["month-settlements"] }),
        queryClient.invalidateQueries({
          queryKey: ["month-settlement-preview"],
        }),
      ]);
      return true;
    } catch {
      setMessage("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function solidly() {
    return run("固化月结快照", async (headers) => {
      const { response, error } = await api.POST(
        "/api/finance/month-settlements",
        {
          headers,
          body: {
            requestId: request.idFor("snapshot", current, period),
            schoolId: current!,
            period,
          },
        },
      );
      return { response, code: (error as { code?: string } | undefined)?.code };
    });
  }

  async function confirm(row: MonthSettlementView) {
    return run("确认月结", async (headers) => {
      const { response, error } = await api.POST(
        "/api/finance/month-settlements/{id}/confirm",
        {
          params: { path: { id: row.id } },
          headers,
          body: {
            requestId: request.idFor("confirm", row.id, row.version),
            expectedVersion: row.version,
          },
        },
      );
      return { response, code: (error as { code?: string } | undefined)?.code };
    });
  }

  async function submitReopen() {
    if (!reopen) return;
    const reason = reopenReason.trim();
    if (reason.length < 4) {
      setMessage("重开原因至少 4 个字，说明为什么必须重开已确认的月结。");
      return;
    }
    const row = reopen;
    const ok = await run("重开月结", async (headers) => {
      const { response, error } = await api.POST(
        "/api/finance/month-settlements/{id}/reopen",
        {
          params: { path: { id: row.id } },
          headers,
          body: {
            requestId: request.idFor("reopen", row.id, row.version, reason),
            reason,
            expectedVersion: row.version,
          },
        },
      );
      return { response, code: (error as { code?: string } | undefined)?.code };
    });
    if (ok) {
      setReopen(undefined);
      setReopenReason("");
    }
  }

  if (capabilities.error)
    return (
      <PageState
        title="月结与预结算"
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
      <PageState
        title="月结与预结算"
        description="正在读取学校范围。"
        loading
      />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="月结与预结算"
        stateTitle="当前范围内没有可月结的学校"
        stateHint="请先建校并给账号分配学校范围，月结与预结算才会可用。"
      />
    );

  const data = preview.isSuccess && validPeriod ? preview.data : undefined;
  const settlement = data?.settlement ?? null;
  const schoolName = schools.find((s) => s.id === current)?.name;
  const target =
    decision === "snapshot" ||
    (decision &&
      data?.period === decision.period &&
      data.settlement?.id === decision.id)
      ? data
      : undefined;
  const blocked =
    preview.isFetching ||
    !target ||
    (decision === "snapshot" ? !!settlement : !!target.pendingReceiptCount);
  const historyRows = history.isSuccess ? (history.data ?? []) : [];
  const historyColumns: TableColumnsType<MonthSettlementView> = [
    { title: "期间", dataIndex: "period", width: 96 },
    {
      title: "状态",
      dataIndex: "status",
      width: 96,
      render: (value: string) =>
        value === "CONFIRMED" ? (
          <Tag color="green">{STATUS_TEXT[value] ?? value}</Tag>
        ) : (
          <Tag>{STATUS_TEXT[value] ?? value}</Tag>
        ),
    },
    {
      title: "应收",
      dataIndex: "receivable",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "实收",
      dataIndex: "collected",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "退费",
      dataIndex: "refunded",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "余额",
      dataIndex: "balance",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "剩余课时",
      dataIndex: "lessonsRemaining",
      align: "right",
      className: "ts-numeric",
      width: 100,
    },
    {
      title: "确认时间",
      dataIndex: "confirmedAt",
      width: 170,
      render: (value: string | null) => value ?? "—",
    },
    {
      title: "操作",
      key: "actions",
      width: 150,
      render: (_, row) => (
        <Space size="small">
          {canMaintain && row.status === "DRAFT" ? (
            <Button
              size="small"
              disabled={busy}
              onClick={(e) => {
                e.stopPropagation();
                setMessage(undefined);
                setPeriod(row.period);
                setDecision(row);
              }}
            >
              确认
            </Button>
          ) : null}
          {canReopen && row.status === "CONFIRMED" ? (
            <Button
              size="small"
              danger
              disabled={busy}
              onClick={() => {
                setMessage(undefined);
                setReopen(row);
                setReopenReason("");
              }}
            >
              重开
            </Button>
          ) : null}
        </Space>
      ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="月结与预结算"
        description="按自然月结算：应收 = 报名应收（含服务费）± 调整；实收 = 当月已确认收款；退费 = 当月已支付退款；余额 = 实收 − 退费；课时取购买、消费与剩余。固化后为草稿，确认后只读，重开需要独立权限且已锁月不能重开。"
        actions={
          <Space>
            <Button
              disabled={!validPeriod || busy}
              onClick={() => {
                void preview.refetch();
                void history.refetch();
              }}
              loading={preview.isFetching}
            >
              刷新
            </Button>
            {canMaintain ? (
              <Button
                type="primary"
                disabled={busy || !data || preview.isFetching || !!settlement}
                onClick={() => {
                  setMessage(undefined);
                  setDecision("snapshot");
                }}
              >
                {settlement ? "本月已固化" : "固化为快照"}
              </Button>
            ) : null}
            {canMaintain && settlement?.status === "DRAFT" ? (
              <Button
                type="primary"
                disabled={
                  busy ||
                  preview.isFetching ||
                  !data ||
                  !!data.pendingReceiptCount
                }
                onClick={() => {
                  setMessage(undefined);
                  setDecision(settlement);
                }}
              >
                确认月结
              </Button>
            ) : null}
            {canReopen && settlement?.status === "CONFIRMED" ? (
              <Button
                danger
                disabled={busy}
                onClick={() => {
                  setMessage(undefined);
                  setReopen(settlement);
                  setReopenReason("");
                }}
              >
                重开月结
              </Button>
            ) : null}
          </Space>
        }
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 220 }}
            value={current}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => setSchoolId(value)}
          />
        )}
        <Input
          aria-label="结算月份"
          type="month"
          style={{ width: 160 }}
          value={period}
          onChange={(event) => {
            setMessage(undefined);
            setPeriod(event.target.value);
          }}
        />
        {!validPeriod ? (
          <Typography.Text type="danger">
            请选择 YYYY-MM 格式的结算月份
          </Typography.Text>
        ) : null}
        {settlement ? (
          <Tag color={settlement.status === "CONFIRMED" ? "green" : "gold"}>
            {"本月快照：" +
              (STATUS_TEXT[settlement.status] ?? settlement.status) +
              " · v" +
              settlement.version}
          </Tag>
        ) : data ? (
          <Tag>本月尚未固化</Tag>
        ) : null}
      </Toolbar>
      {!!data?.pendingReceiptCount && (
        <Alert
          type="warning"
          showIcon
          title={
            "当月有 " +
            data.pendingReceiptCount +
            " 笔收款尚未完成独立审核，请先在缴费审核中核对。"
          }
        />
      )}
      {preview.error ? (
        <Alert
          type="error"
          showIcon
          action={<Button onClick={() => void preview.refetch()}>重试</Button>}
          title={preview.error.message}
        />
      ) : null}
      {message ? (
        <Alert
          type={message.endsWith("成功。") ? "success" : "warning"}
          showIcon
          closable
          title={message}
          onClose={() => setMessage(undefined)}
        />
      ) : null}
      {preview.isLoading && <p role="status">正在计算本月汇总…</p>}
      {data && (
        <>
          {" "}
          <StatStrip
            items={[
              { label: "应收", value: financeAmount(data.receivable) },
              {
                label: "原始应收",
                value: financeAmount(data.receivableOriginal),
              },
              {
                label: "调整",
                value: financeAmount(data.receivableAdjustment),
              },
              { label: "实收", value: financeAmount(data.collected) },
              { label: "退费", value: financeAmount(data.refunded) },
              { label: "余额", value: financeAmount(data.balance) },
              { label: "购买课时", value: data?.lessonsPurchased ?? "0.00" },
              { label: "消费课时", value: data?.lessonsConsumed ?? "0.00" },
              { label: "剩余课时", value: data?.lessonsRemaining ?? "0.00" },
            ]}
          />
          <Typography.Text type="secondary">
            {"口径笔数：报名 " +
              (data?.enrollmentCount ?? 0) +
              " · 应收调整 " +
              (data?.chargeCount ?? 0) +
              " · 收款 " +
              (data?.receiptCount ?? 0) +
              " · 退款 " +
              (data?.refundCount ?? 0) +
              " · 消课 " +
              (data?.consumptionCount ?? 0) +
              (data?.generatedAt
                ? " · 生成于 " +
                  new Date(data.generatedAt).toLocaleString("zh-CN", {
                    timeZone: "Asia/Shanghai",
                  })
                : "")}
          </Typography.Text>
        </>
      )}
      {history.error ? (
        <Alert
          showIcon
          type="error"
          title={history.error.message}
          action={<Button onClick={() => void history.refetch()}>重试</Button>}
        />
      ) : (
        <Table<MonthSettlementView>
          rowKey="id"
          size="small"
          loading={history.isFetching}
          dataSource={historyRows}
          pagination={false}
          title={() => (
            <Typography.Text strong>
              最近 24 个月的月结快照（点击切换月份）
            </Typography.Text>
          )}
          onRow={(row) => ({
            tabIndex: 0,
            "aria-label": "查看 " + row.period + " 月结快照",
            onKeyDown: (event) => {
              if (
                event.target === event.currentTarget &&
                ["Enter", " "].includes(event.key)
              ) {
                event.preventDefault();
                setPeriod(row.period);
              }
            },
            onClick: (e) => {
              if (!(e.target as HTMLElement).closest("button")) {
                setMessage(undefined);
                setPeriod(row.period);
              }
            },
            style: { cursor: "pointer" },
          })}
          columns={historyColumns}
          scroll={{ x: 900 }}
          footer={() =>
            history.isSuccess && historyRows.length === 0 ? (
              <Typography.Text type="secondary">
                该学校尚无已固化的月结快照。
              </Typography.Text>
            ) : null
          }
        />
      )}
      {settlement && settlement.snapshot ? (
        <details>
          <summary>
            <Typography.Text strong>
              本月快照明细（固化口径 JSON）
            </Typography.Text>
          </summary>
          <pre className="ts-snapshot">{settlement.snapshot}</pre>
        </details>
      ) : null}
      {settlement?.reopenReason ? (
        <Alert
          type="info"
          showIcon
          title={"最近一次重开：" + settlement.reopenReason}
          description={
            "重开人 " +
            (settlement.reopenedBy ?? "—") +
            " · " +
            (settlement.reopenedAt ?? "—")
          }
        />
      ) : null}
      <Modal
        open={!!decision}
        title={decision === "snapshot" ? "固化月结快照？" : "确认月结？"}
        okText={decision === "snapshot" ? "确认固化" : "确认月结"}
        cancelText="取消"
        confirmLoading={busy}
        okButtonProps={{
          disabled: busy || blocked,
        }}
        onCancel={() => setDecision(undefined)}
        onOk={async () => {
          if (!decision || blocked || busy) return;
          const ok = await (decision === "snapshot"
            ? solidly()
            : confirm(decision));
          if (ok) setDecision(undefined);
        }}
      >
        <p>
          {schoolName} · {target?.period ?? period}
        </p>
        <p>
          应收 ¥{financeAmount(target?.receivable)}，实收 ¥
          {financeAmount(target?.collected)}，退费 ¥
          {financeAmount(target?.refunded)}，余额 ¥
          {financeAmount(target?.balance)}
        </p>
        <Alert
          type="warning"
          showIcon
          title={
            decision === "snapshot"
              ? "将按当前期间生成草稿快照，核对后仍需确认月结。"
              : "确认时按最新业务数据重新核算，确认后快照金额和课时只读。重开需要单独授权，已锁月期间不能重开。"
          }
        />
        {decision !== "snapshot" && !!target?.pendingReceiptCount && (
          <Alert type="error" title="请先完成该月的缴费审核。" />
        )}
        {preview.error && <Alert type="error" title={preview.error.message} />}
        {message && <Alert type="info" title={message} />}
      </Modal>
      <Modal
        open={!!reopen}
        title={schoolName + " · 重开 " + (reopen?.period ?? "") + " 月结"}
        okText="确认重开"
        cancelText="取消"
        okButtonProps={{ danger: true, disabled: busy }}
        onOk={() => void submitReopen()}
        onCancel={() => {
          setReopen(undefined);
          setReopenReason("");
        }}
      >
        <Space direction="vertical" style={{ width: "100%" }}>
          <Typography.Text type="secondary">
            重开会把已确认快照退回草稿，之后可重新固化和确认；已锁月的月份会被拒绝。
          </Typography.Text>
          {message && <Alert type="warning" title={message} />}
          <Input.TextArea
            disabled={busy}
            aria-label="重开原因"
            rows={3}
            maxLength={200}
            showCount
            placeholder="说明为什么必须重开（至少 4 个字）"
            value={reopenReason}
            onChange={(event) => setReopenReason(event.target.value)}
          />
        </Space>
      </Modal>
    </Page>
  );
}
