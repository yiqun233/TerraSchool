import { FinanceDateRange } from "../finance/FinanceDateRange";
import { QueryContent } from "../../shared/ui/Page";
import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Segmented,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import type { TableColumnsType } from "antd";
import { api, downloadCsv } from "../../shared/http";
import {
  Page,
  PageHeader,
  PageState,
  StatStrip,
  Toolbar,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";

/** 全校区间汇总块；金额与课时都是后端格式化好的十进制字符串。 */
interface BalanceCheckSummary {
  schoolId: string;
  from: string;
  to: string;
  openingAmount: string;
  receiptAmount: string;
  cashRefundAmount: string;
  allocatedAmount: string;
  accountBalanceAmount: string;
  receivableAmount: string;
  consumedAmount: string;
  refundedAmount: string;
  bookDifferenceAmount: string;
  purchasedHours: string;
  consumedHours: string;
  cancelledHours: string;
  remainingHours: string;
}

interface BalanceCheckRow {
  enrollmentId: string;
  studentId: string;
  studentName: string;
  campusName: string;
  settlementMode: number;
  receivableAmount: string;
  receivedAmount: string;
  allocatedAmount: string;
  consumedAmount: string;
  refundedAmount: string;
  accountBalanceAmount: string;
  fundDifferenceAmount: string;
  purchasedHours: string;
  consumedHours: string;
  remainingHours: string;
  hoursDifference: string;
}

interface BalanceCheckGroup {
  dimension: string;
  key: string;
  label: string;
  rowCount: number;
  fundDifferenceAmount: string;
  hoursDifference: string;
}

interface BalanceCheckReport {
  summary: BalanceCheckSummary;
  rows: BalanceCheckRow[];
  page: number;
  size: number;
  total: number;
  settlementModeGroups: BalanceCheckGroup[];
  campusGroups: BalanceCheckGroup[];
}

const FILTERS = [
  { value: "mismatch", label: "只看差异" },
  { value: "all", label: "全部报名" },
] as const;

type Filter = (typeof FILTERS)[number]["value"];

const MODE_TEXT: Record<number, string> = {
  0: "自动",
  1: "平均价格",
  2: "课程匹配",
  3: "完全匹配",
  4: "平均价格·退课后实际费用",
  5: "完全匹配·退课后实际费用",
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
    throw new Error(
      "当前账号没有资金课时对账权限（需要财务报表查看与资金查看）",
    );
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as {
      detail?: string;
    } | null;
    throw new Error(problem?.detail ?? "无法读取对账报表");
  }
  return (await response.json()) as T;
}

/**
 * 资金、课时与差异核对（H14-01）。
 *
 * <p>顶部汇总不受分页影响；明细只列有差异的报名（可切到全部），差异分组给出按结算方式与按校区的小计。
 * 对账只读，锁月期间也能查。
 */
export function BalanceCheckPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [filter, setFilter] = useState<Filter>("mismatch");
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(50);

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
      if (!response.ok || !data) throw new Error("无法读取学校范围");
      return data;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;
  const canExport = !!permissions?.grantedActions?.includes(
    "FINANCE_REPORT_READ",
  );
  const validRange = !!range.from && !!range.to && range.from <= range.to;

  const report = useQuery({
    queryKey: [
      "balance-check",
      current,
      range.from,
      range.to,
      filter,
      page,
      size,
    ],
    enabled: !!current && validRange,
    queryFn: () => {
      const query = new URLSearchParams({
        schoolId: current!,
        from: range.from,
        to: range.to,
        filter,
        page: String(page),
        size: String(size),
      });
      return readJson<BalanceCheckReport>(
        "/api/finance/reports/balance-check?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  function exportCsv() {
    const query = new URLSearchParams({
      schoolId: current!,
      from: range.from,
      to: range.to,
      filter,
    });
    void downloadCsv(
      "/api/finance/reports/balance-check/export?" + query.toString(),
      "资金课时对账-" + range.from + "-" + range.to + ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="资金课时对账"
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
        title="资金课时对账"
        description="正在读取学校范围。"
        loading
      />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="资金课时对账"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，对账报表才会可用。"
      />
    );

  const summary = report.data?.summary;
  const rows = report.data?.rows ?? [];
  const groupColumns: TableColumnsType<BalanceCheckGroup> = [
    { title: "分组", dataIndex: "label" },
    { title: "条数", dataIndex: "rowCount", align: "right" },
    {
      title: "资金差异合计",
      dataIndex: "fundDifferenceAmount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "课时差异合计",
      dataIndex: "hoursDifference",
      align: "right",
      className: "ts-numeric",
    },
  ];

  return (
    <Page>
      <PageHeader
        title="资金课时对账"
        description="从原始凭证重算资金与课时平衡：账面差异 = 实收 − 现金退款 − 已消费 − 账户余额；逐笔资金差异 = 扣除原单已付退款后的净已收 − 有效分配。课时按结算方式核对报名与课程课时。"
        actions={
          <Space>
            <Button
              onClick={() => void report.refetch()}
              disabled={!validRange}
              loading={report.isFetching}
            >
              刷新
            </Button>
            {canExport ? (
              <Button disabled={!report.isSuccess} onClick={exportCsv}>
                导出 CSV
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
        <Segmented
          value={filter}
          options={FILTERS.map((item) => ({
            value: item.value,
            label: item.label,
          }))}
          onChange={(value) => {
            setFilter(value as Filter);
            setPage(0);
          }}
        />
      </Toolbar>
      <QueryContent
        embedded
        invalid={validRange ? undefined : "请选择有效的起止日期"}
        loading={report.isLoading}
        error={report.error}
        onRetry={() => void report.refetch()}
      >
        {" "}
        {report.isSuccess && (
          <>
            {Number(summary?.bookDifferenceAmount) !== 0 &&
              summary?.bookDifferenceAmount && (
                <Alert
                  type="info"
                  showIcon
                  title="账面差异与逐笔资金差异的计算口径不同"
                  description="已分配但尚未消课的金额仍计入账面差异。逐笔核对只比较净已收和已分配，核查时请同时查看消费记录。"
                />
              )}
            <StatStrip
              items={[
                { label: "期初", value: financeAmount(summary?.openingAmount) },
                { label: "实收", value: financeAmount(summary?.receiptAmount) },
                {
                  label: "现金退款",
                  value: financeAmount(summary?.cashRefundAmount),
                },
                {
                  label: "有效分配",
                  value: financeAmount(summary?.allocatedAmount),
                },
                {
                  label: "账户余额",
                  value: financeAmount(summary?.accountBalanceAmount),
                },
                {
                  label: "应收总额",
                  value: financeAmount(summary?.receivableAmount),
                },
                {
                  label: "已消费",
                  value: financeAmount(summary?.consumedAmount),
                },
                {
                  label: "已退总额",
                  value: financeAmount(summary?.refundedAmount),
                },
                {
                  label: "账面差异（含已分配未消费）",
                  value: financeAmount(summary?.bookDifferenceAmount),
                },
                { label: "已购课时", value: summary?.purchasedHours ?? "0.0" },
                { label: "已消费课时", value: summary?.consumedHours ?? "0.0" },
                {
                  label: "已取消课时",
                  value: summary?.cancelledHours ?? "0.0",
                },
                { label: "剩余课时", value: summary?.remainingHours ?? "0.0" },
              ]}
            />
            <Table<BalanceCheckRow>
              rowKey={(row) => row.enrollmentId}
              size="small"
              loading={report.isFetching}
              dataSource={rows}
              pagination={{
                current: page + 1,
                pageSize: size,
                total: report.data?.total ?? 0,
                showSizeChanger: false,
                onChange: (next, nextSize) => {
                  setPage(next - 1);
                  setSize(nextSize);
                },
              }}
              scroll={{ x: 1560 }}
              columns={[
                {
                  title: "学员",
                  dataIndex: "studentName",
                  fixed: "left",
                  width: 120,
                },
                {
                  title: "模式",
                  dataIndex: "settlementMode",
                  width: 150,
                  render: (value: number) => MODE_TEXT[value] ?? "模式" + value,
                },
                {
                  title: "校区",
                  dataIndex: "campusName",
                  width: 120,
                  render: (value: string) => value || "未分配校区",
                },
                {
                  title: "应收",
                  dataIndex: "receivableAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "净已收",
                  dataIndex: "receivedAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "已分配",
                  dataIndex: "allocatedAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "已消费",
                  dataIndex: "consumedAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "已退",
                  dataIndex: "refundedAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "已分配减期间消费",
                  dataIndex: "accountBalanceAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "资金差异",
                  dataIndex: "fundDifferenceAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "已购课时",
                  dataIndex: "purchasedHours",
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "已消费课时",
                  dataIndex: "consumedHours",
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "剩余课时",
                  dataIndex: "remainingHours",
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "课时差异",
                  dataIndex: "hoursDifference",
                  align: "right",
                  className: "ts-numeric",
                },
              ]}
              footer={() =>
                rows.length === 0 ? (
                  <Typography.Text type="secondary">
                    {filter === "mismatch"
                      ? "逐笔核对未发现已收与分配不符或课程课时不符。"
                      : "没有报名数据。"}
                  </Typography.Text>
                ) : (
                  <Typography.Text type="secondary">
                    {"共 " +
                      (report.data?.total ?? 0) +
                      " 条差异；账面差异 " +
                      financeAmount(summary?.bookDifferenceAmount)}
                  </Typography.Text>
                )
              }
            />
            <Table<BalanceCheckGroup>
              scroll={{ x: 580 }}
              rowKey={(row) => row.dimension + "-" + row.key + "-mode"}
              size="small"
              loading={report.isFetching}
              title={() => (
                <Typography.Text strong>按结算方式的差异小计</Typography.Text>
              )}
              dataSource={report.data?.settlementModeGroups ?? []}
              pagination={false}
              columns={groupColumns}
            />
            <Table<BalanceCheckGroup>
              scroll={{ x: 580 }}
              rowKey={(row) => row.dimension + "-" + row.key + "-campus"}
              size="small"
              loading={report.isFetching}
              title={() => (
                <Typography.Text strong>按校区的差异小计</Typography.Text>
              )}
              dataSource={report.data?.campusGroups ?? []}
              pagination={false}
              columns={groupColumns}
            />
          </>
        )}
      </QueryContent>{" "}
    </Page>
  );
}
