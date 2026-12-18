import { financeAmount } from "../finance/financeDisplay";
import { FinanceDateRange } from "../finance/FinanceDateRange";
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
  LoadingBlock,
  StatStrip,
  Toolbar,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";

/** 学员消费明细行；金额与课时都是后端格式化好的十进制字符串。 */
interface ConsumptionRow {
  enrollmentId: string;
  studentId: string;
  studentName: string;
  enrollmentStatus: string;
  settlementMode: number;
  price: string;
  purchasedHours: string;
  consumedHours: string;
  consumedAmount: string;
  cancelledHours: string;
  remainingHours: string;
  refundedAmount: string;
  serviceFeeAmount: string;
  extraAmount: string;
  differenceAmount: string;
  netConsumption: string;
  remainingReceivable: string;
}

interface ConsumptionPage {
  items: ConsumptionRow[];
  page: number;
  size: number;
  total: number;
}

/** 汇总分组行；最后一行合计由后端的 total 给出。 */
interface ConsumptionSummaryRow {
  groupKey: string;
  groupLabel: string;
  studentCount: number;
  enrollmentCount: number;
  consumedHours: string;
  lessonAmount: string;
  serviceFeeAmount: string;
  extraAmount: string;
  refundedAmount: string;
  differenceAmount: string;
  netConsumption: string;
}

interface ConsumptionSummary {
  from: string;
  to: string;
  groupBy: string;
  rows: ConsumptionSummaryRow[];
  total: ConsumptionSummaryRow;
}

const GROUPS = [
  { value: "ENROLLMENT", label: "按报名" },
  { value: "STUDENT", label: "按学员" },
  { value: "MODE", label: "按结算方式" },
  { value: "MONTH", label: "按月份" },
] as const;

type GroupBy = (typeof GROUPS)[number]["value"];

const MODES = [
  { value: "", label: "全部结算方式" },
  { value: "0", label: "自动" },
  { value: "1", label: "平均价格" },
  { value: "2", label: "课程匹配" },
  { value: "3", label: "完全匹配" },
  { value: "4", label: "平均价格·退课时后实际费用" },
  { value: "5", label: "完全匹配·退课时后实际费用" },
] as const;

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
      "当前账号没有学员消费报表权限（需要财务报表查看与资金查看）",
    );
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as {
      detail?: string;
    } | null;
    throw new Error(problem?.detail ?? "无法读取学员消费报表");
  }
  return (await response.json()) as T;
}

/**
 * 学员消费明细与汇总（H12-01）。
 *
 * <p>明细按报名一行，日期区间只筛选五类消费事件（课次、服务费、额外消费、已批准差额、现金退款），
 * 不在区间内发生的报名仍会列出但金额为 0，保证汇总合计与明细可对得上。
 */
export function ConsumptionReportPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [groupBy, setGroupBy] = useState<GroupBy>("ENROLLMENT");
  const [mode, setMode] = useState<string>("");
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

  const detail = useQuery({
    queryKey: [
      "student-consumption",
      current,
      range.from,
      range.to,
      mode,
      page,
      size,
    ],
    enabled: !!current && validRange,
    queryFn: () => {
      const query = new URLSearchParams({
        schoolId: current!,
        from: range.from,
        to: range.to,
        page: String(page),
        size: String(size),
      });
      if (mode) query.set("settlementMode", mode);
      return readJson<ConsumptionPage>(
        "/api/teaching/reports/student-consumption?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const summary = useQuery({
    queryKey: [
      "student-consumption-summary",
      current,
      range.from,
      range.to,
      groupBy,
    ],
    enabled: !!current && validRange,
    queryFn: () => {
      const query = new URLSearchParams({
        schoolId: current!,
        from: range.from,
        to: range.to,
        groupBy,
      });
      return readJson<ConsumptionSummary>(
        "/api/teaching/reports/student-consumption/summary?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  function exportCsv(kind: "detail" | "summary") {
    const query = new URLSearchParams({
      schoolId: current!,
      from: range.from,
      to: range.to,
    });
    if (kind === "summary") query.set("groupBy", groupBy);
    else if (mode) query.set("settlementMode", mode);
    void downloadCsv(
      "/api/teaching/reports/student-consumption/" +
        (kind === "summary" ? "export-summary" : "export") +
        "?" +
        query.toString(),
      "学员消费" +
        (kind === "summary" ? "汇总" : "明细") +
        "-" +
        range.from +
        "-" +
        range.to +
        ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="学员消费"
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
      <PageState title="学员消费" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="学员消费"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，学员消费报表才会可用。"
      />
    );

  const rows = detail.data?.items ?? [];
  const total = summary.data?.total;

  const columns: TableColumnsType<ConsumptionRow> = [
    { title: "学员", dataIndex: "studentName", fixed: "left", width: 120 },
    {
      title: "结算方式",
      dataIndex: "settlementMode",
      width: 150,
      render: (value: number) => MODE_TEXT[value] ?? "模式" + value,
    },
    {
      title: "应收",
      dataIndex: "price",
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
      title: "课次消费",
      dataIndex: "consumedAmount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "消费课时",
      dataIndex: "consumedHours",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "服务费消费",
      dataIndex: "serviceFeeAmount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "额外消费",
      dataIndex: "extraAmount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "差额",
      dataIndex: "differenceAmount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "净消费合计",
      dataIndex: "netConsumption",
      render: financeAmount,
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
      title: "剩余应收",
      dataIndex: "remainingReceivable",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
  ];

  return (
    <Page>
      <PageHeader
        title="学员消费"
        description="按消费发生日期统计学员的课次、服务费、额外消费与已批准差额；净消费合计 = 课次 + 服务费 + 额外 + 差额，剩余应收 = 应收 − 已退 − 净消费合计。"
        actions={
          <Space>
            <Button
              onClick={() => {
                void detail.refetch();
                void summary.refetch();
              }}
              disabled={!validRange}
              loading={detail.isFetching || summary.isFetching}
            >
              刷新
            </Button>
            {canExport ? (
              <>
                <Button
                  disabled={!(summary.isSuccess && detail.isSuccess)}
                  onClick={() => exportCsv("detail")}
                >
                  导出明细
                </Button>
                <Button
                  disabled={!(summary.isSuccess && detail.isSuccess)}
                  onClick={() => exportCsv("summary")}
                >
                  导出汇总
                </Button>
              </>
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
        <Select
          aria-label="结算方式"
          style={{ width: 200 }}
          value={mode}
          options={MODES.map((item) => ({
            value: item.value,
            label: item.label,
          }))}
          onChange={(value) => {
            setMode(value);
            setPage(0);
          }}
        />
        <Segmented
          value={groupBy}
          options={GROUPS.map((item) => ({
            value: item.value,
            label: item.label,
          }))}
          onChange={(value) => setGroupBy(value as GroupBy)}
        />
      </Toolbar>
      {detail.error ? (
        <Alert
          type="error"
          showIcon
          action={<Button onClick={() => void detail.refetch()}>重试</Button>}
          title={detail.error.message}
        />
      ) : null}
      {summary.error ? (
        <Alert
          type="error"
          showIcon
          action={<Button onClick={() => void summary.refetch()}>重试</Button>}
          title={summary.error.message}
        />
      ) : null}
      {!range.from || !range.to || range.from > range.to ? (
        <Alert type="warning" showIcon title="请选择有效的起止日期" />
      ) : null}
      {(summary.isLoading || detail.isLoading) && (
        <LoadingBlock>正在加载报表…</LoadingBlock>
      )}
      {summary.isSuccess && detail.isSuccess && (
        <>
          <StatStrip
            items={[
              { label: "课次消费", value: financeAmount(total?.lessonAmount) },
              {
                label: "服务费消费",
                value: financeAmount(total?.serviceFeeAmount),
              },
              { label: "额外消费", value: financeAmount(total?.extraAmount) },
              { label: "已退", value: financeAmount(total?.refundedAmount) },
              { label: "差额", value: financeAmount(total?.differenceAmount) },
              {
                label: "净消费合计",
                value: financeAmount(total?.netConsumption),
              },
            ]}
          />
          <Table<ConsumptionRow>
            rowKey={(row) => row.enrollmentId}
            size="small"
            loading={detail.isFetching}
            dataSource={rows}
            pagination={{
              current: page + 1,
              pageSize: size,
              total: detail.data?.total ?? 0,
              showSizeChanger: false,
              onChange: (next, nextSize) => {
                setPage(next - 1);
                setSize(nextSize);
              },
            }}
            scroll={{ x: 1320 }}
            columns={columns}
            footer={() =>
              rows.length === 0 ? null : (
                <Typography.Text type="secondary">
                  {"共 " +
                    (detail.data?.total ?? 0) +
                    " 个报名；净消费合计 " +
                    financeAmount(total?.netConsumption)}
                </Typography.Text>
              )
            }
          />
          <Table<ConsumptionSummaryRow>
            rowKey={(row) => row.groupKey}
            size="small"
            loading={summary.isFetching}
            title={() => (
              <Typography.Text strong>
                {"消费汇总（" +
                  GROUPS.find((item) => item.value === groupBy)?.label +
                  "）"}
              </Typography.Text>
            )}
            dataSource={
              summary.data ? [...summary.data.rows, summary.data.total] : []
            }
            pagination={false}
            scroll={{ x: 1080 }}
            columns={[
              { title: "分组", dataIndex: "groupLabel" },
              { title: "人数", dataIndex: "studentCount", align: "right" },
              { title: "报名数", dataIndex: "enrollmentCount", align: "right" },
              {
                title: "课次金额",
                dataIndex: "lessonAmount",
                render: financeAmount,
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "服务费金额",
                dataIndex: "serviceFeeAmount",
                render: financeAmount,
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "额外消费",
                dataIndex: "extraAmount",
                render: financeAmount,
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "已退金额",
                dataIndex: "refundedAmount",
                render: financeAmount,
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "差额",
                dataIndex: "differenceAmount",
                render: financeAmount,
                align: "right",
                className: "ts-numeric",
              },
              {
                title: "净消费合计",
                dataIndex: "netConsumption",
                render: financeAmount,
                align: "right",
                className: "ts-numeric",
              },
            ]}
          />
        </>
      )}
    </Page>
  );
}
