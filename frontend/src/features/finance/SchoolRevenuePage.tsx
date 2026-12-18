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
import { api, downloadCsv, SessionExpired } from "../../shared/http";
import {
  Page,
  PageHeader,
  PageState,
  LoadingBlock,
  StatStrip,
  Toolbar,
} from "../../shared/ui/Page";
import {
  getJson,
  type RevenueCategory,
  type RevenueDetailRow,
  type SchoolRevenueGroup,
  type SchoolRevenueReport,
} from "./financeReportApi";
import type { components } from "../../shared/generated/api";

type FinanceCapabilities = components["schemas"]["FinanceCapabilities"];

const GROUPS = [
  { value: "MONTH", label: "按财务月" },
  { value: "CAMPUS", label: "按校区" },
  { value: "CLASS", label: "按班级" },
] as const;

type GroupBy = (typeof GROUPS)[number]["value"];

function monthRange() {
  const now = new Date();
  const year = now.getFullYear();
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const lastDay = new Date(year, now.getMonth() + 1, 0).getDate();
  return {
    from: year + "-" + month + "-01",
    to: year + "-" + month + "-" + String(lastDay).padStart(2, "0"),
  };
}

function amountOf(items: RevenueCategory[] | undefined, code: string) {
  return financeAmount(
    items?.find((item) => item.code === code)?.amount ?? "0.00",
  );
}

/** 学校收入：先看汇总，再按财务月/校区/班级分组下钻，明细与合计来自同一份计算。 */
export function SchoolRevenuePage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [groupBy, setGroupBy] = useState<GroupBy>("MONTH");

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
      if (response.status === 403)
        throw new Error("当前账号没有财务期间权限，无法查看学校收入");
      if (!response.ok || !data) throw new Error("无法读取学校范围");
      return data as FinanceCapabilities;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;
  const ready =
    !!current && !!range.from && !!range.to && range.from <= range.to;

  const report = useQuery({
    queryKey: ["school-revenue", current, range.from, range.to, groupBy],
    enabled: ready,
    queryFn: async () => {
      const query = new URLSearchParams({
        schoolId: current!,
        from: range.from,
        to: range.to,
        groupBy,
      });
      try {
        return await getJson<SchoolRevenueReport>(
          "/api/finance/reports/school-revenue?" + query.toString(),
        );
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  function exportCsv() {
    if (!current) return;
    const query = new URLSearchParams({
      schoolId: current,
      from: range.from,
      to: range.to,
      groupBy,
    });
    void downloadCsv(
      "/api/finance/reports/school-revenue/export?" + query.toString(),
      "学校收入-" + groupBy + "-" + range.from + "-" + range.to + ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="学校收入"
        description="按财务月、校区与班级查看学校收入。"
        stateTitle="无法读取学校范围"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState title="学校收入" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="学校收入"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先给账号分配学校范围，学校收入才可用。"
      />
    );

  const groupColumns: TableColumnsType<SchoolRevenueGroup> = [
    {
      title:
        groupBy === "MONTH" ? "财务月" : groupBy === "CAMPUS" ? "校区" : "班级",
      dataIndex: "label",
    },
    {
      title: "笔数",
      dataIndex: "count",
      align: "right",
      className: "ts-numeric",
      width: 96,
    },
    {
      title: "学费",
      align: "right",
      className: "ts-numeric",
      render: (_: unknown, row: SchoolRevenueGroup) =>
        amountOf(row.categories, "TUITION"),
    },
    {
      title: "服务费",
      align: "right",
      className: "ts-numeric",
      render: (_: unknown, row: SchoolRevenueGroup) =>
        amountOf(row.categories, "SERVICE_FEE"),
    },
    {
      title: "团培分摊",
      align: "right",
      className: "ts-numeric",
      render: (_: unknown, row: SchoolRevenueGroup) =>
        amountOf(row.categories, "GROUP_TRAINING"),
    },
    {
      title: "更正差额",
      align: "right",
      className: "ts-numeric",
      render: (_: unknown, row: SchoolRevenueGroup) =>
        amountOf(row.categories, "CORRECTION"),
    },
    {
      title: "合计",
      dataIndex: "total",
      align: "right",
      className: "ts-numeric",
    },
  ];

  const detailColumns: TableColumnsType<RevenueDetailRow> = [
    { title: "类别", dataIndex: "categoryLabel", width: 92 },
    {
      title: "学员",
      dataIndex: "studentName",
      render: (value: string) => value || "—",
    },
    { title: "来源类型", dataIndex: "sourceTypeLabel", width: 104 },
    { title: "财务月", dataIndex: "financePeriod", width: 88 },
    { title: "发生日期", dataIndex: "occurredOn", width: 108 },
    {
      title: "校区",
      dataIndex: "campusName",
      render: (value: string) => value || "未分校区",
    },
    {
      title: "班级",
      dataIndex: "className",
      render: (value: string) => value || "未分班",
    },
    {
      title: "金额",
      dataIndex: "amount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 116,
    },
  ];

  return (
    <Page>
      <PageHeader
        title="学校收入"
        description="学校收入 = 本期入账的学费 + 服务费 + 团培分摊 + 更正差额；按班级或校区下钻时，未进班的收款与未定校区的记录分别归入「未分班」「未分校区」，保证合计不丢行。"
        actions={
          <Space>
            <Button
              disabled={!ready}
              onClick={() => void report.refetch()}
              loading={report.isFetching}
            >
              刷新
            </Button>
            <Button
              disabled={!ready || !report.isSuccess || report.isFetching}
              onClick={exportCsv}
            >
              导出 CSV
            </Button>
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
        <Segmented
          value={groupBy}
          options={GROUPS.map((item) => ({
            value: item.value,
            label: item.label,
          }))}
          onChange={(value) => setGroupBy(value as GroupBy)}
        />
      </Toolbar>
      {report.error ? (
        <Alert
          type="error"
          showIcon
          action={<Button onClick={() => void report.refetch()}>重试</Button>}
          title={report.error.message}
        />
      ) : null}
      {!range.from || !range.to || range.from > range.to ? (
        <Alert type="warning" showIcon title="请选择有效的起止日期" />
      ) : null}
      {report.isLoading && <LoadingBlock>正在加载报表…</LoadingBlock>}
      {report.isSuccess && (
        <>
          <StatStrip
            items={[
              { label: "收入合计", value: financeAmount(report.data?.total) },
              { label: "笔数", value: report.data?.count ?? 0 },
              {
                label: "学费 / 服务费",
                value:
                  amountOf(report.data?.categories, "TUITION") +
                  " / " +
                  amountOf(report.data?.categories, "SERVICE_FEE"),
              },
              {
                label: "团培分摊 / 更正差额",
                value:
                  amountOf(report.data?.categories, "GROUP_TRAINING") +
                  " / " +
                  amountOf(report.data?.categories, "CORRECTION"),
              },
            ]}
          />
          <Table<SchoolRevenueGroup>
            rowKey={(row) => row.key}
            size="small"
            loading={report.isFetching}
            dataSource={report.data?.groups ?? []}
            pagination={false}
            scroll={{ x: 900 }}
            columns={groupColumns}
          />
          <Table<RevenueDetailRow>
            rowKey={(row) =>
              row.sourceType +
              "-" +
              (row.sourceId ?? "") +
              "-" +
              row.category +
              "-" +
              (row.enrollmentId ?? "")
            }
            size="small"
            loading={report.isFetching}
            dataSource={report.data?.details ?? []}
            pagination={{ pageSize: 50, showSizeChanger: false }}
            scroll={{ x: 1000 }}
            columns={detailColumns}
            footer={() =>
              (report.data?.details?.length ?? 0) === 0 ? null : (
                <Typography.Text type="secondary">
                  {"共 " +
                    (report.data?.details?.length ?? 0) +
                    " 行；合计 " +
                    financeAmount(report.data?.total)}
                </Typography.Text>
              )
            }
          />
        </>
      )}
    </Page>
  );
}
