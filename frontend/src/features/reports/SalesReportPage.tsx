import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Button, Input, Segmented, Select, Table, Typography } from "antd";
import type { TableColumnsType } from "antd";
import { api, downloadCsv } from "../../shared/http";
import {
  Page,
  PageHeader,
  PageState,
  StatStrip,
  FilterBar,
  FilterField,
  AccessDenied,
  QueryContent,
  Panel,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import type { components } from "../../shared/generated/api";
import { problemText } from "./reportCommon";

type SalesReport = components["schemas"]["SalesReport"];
type SalesGroup = components["schemas"]["SalesGroup"];
type ReportScope = components["schemas"]["ReportScope"];

const GROUPS = [
  { value: "SCHOOL", label: "按学校" },
  { value: "CAMPUS", label: "按校区" },
  { value: "MONTH", label: "按月" },
  { value: "PRODUCT", label: "按产品" },
  { value: "CONSULTANT", label: "按顾问" },
] as const;

type GroupBy = (typeof GROUPS)[number]["value"];

const GROUP_TITLE: Record<GroupBy, string> = {
  SCHOOL: "学校",
  CAMPUS: "校区",
  MONTH: "月份",
  PRODUCT: "产品",
  CONSULTANT: "顾问",
};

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

/**
 * 销售额与业务构成：只以资金事实计收入（已确认收款减已付款退款），
 * 产品归属取报名价格快照商品名，没有归属的收退款单列「未归属」，保证金额不丢。
 */
export function SalesReportPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [groupBy, setGroupBy] = useState<GroupBy>("SCHOOL");
  const { permissions } = useSession();
  const canExport = (permissions?.grantedActions ?? []).includes(
    "REPORT_EXPORT",
  );

  const capabilities = useQuery({
    queryKey: ["report-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/reports/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new AccessDenied("当前账号没有统计报表权限");
      if (!response.ok || !data) throw new Error("无法读取学校范围");
      return data as ReportScope;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;
  const ready =
    !!current && !!range.from && !!range.to && range.from <= range.to;

  const report = useQuery<SalesReport>({
    queryKey: ["sales-report", current, range.from, range.to, groupBy],
    enabled: ready,
    queryFn: async () => {
      const { data, response } = await api.GET("/api/reports/sales", {
        params: {
          query: {
            schoolId: current!,
            from: range.from,
            to: range.to,
            groupBy,
          },
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new AccessDenied("当前账号没有统计报表权限");
      if (!response.ok || !data)
        throw new Error(await problemText(response, "无法读取销售额报表"));
      return data;
    },
  });

  const data = ready && report.isSuccess ? report.data : undefined;

  function exportCsv() {
    if (!current) return;
    const query = new URLSearchParams({
      schoolId: current,
      from: range.from,
      to: range.to,
      groupBy,
    });
    void downloadCsv(
      "/api/reports/sales/export?" + query.toString(),
      "销售额-" + groupBy + "-" + range.from + "-" + range.to + ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="销售额与业务构成"
        description="按学校、校区、月份、产品与顾问查看实收、退款与净额。"
        stateTitle={
          capabilities.error instanceof AccessDenied
            ? "无权查看报表"
            : "无法读取学校范围"
        }
        stateHint={capabilities.error.message}
        action={
          !(capabilities.error instanceof AccessDenied) && (
            <Button onClick={() => void capabilities.refetch()}>重试</Button>
          )
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState
        title="销售额与业务构成"
        description="正在读取学校范围。"
        loading
      />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="销售额与业务构成"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先给账号分配学校范围，销售额报表才可用。"
      />
    );

  const columns: TableColumnsType<SalesGroup> = [
    { title: GROUP_TITLE[groupBy], dataIndex: "label" },
    {
      title: "实收笔数",
      dataIndex: "receiptCount",
      align: "right",
      className: "ts-numeric",
      width: 96,
    },
    {
      title: "实收金额",
      dataIndex: "collected",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
    {
      title: "学费实收",
      dataIndex: "tuitionCollected",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
    {
      title: "服务费实收",
      dataIndex: "serviceFeeCollected",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
    {
      title: "退款笔数",
      dataIndex: "refundCount",
      align: "right",
      className: "ts-numeric",
      width: 96,
    },
    {
      title: "退款金额",
      dataIndex: "refunded",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
    {
      title: "净额",
      dataIndex: "net",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
    {
      title: "学费净额",
      dataIndex: "tuitionNet",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
    {
      title: "服务费净额",
      dataIndex: "serviceFeeNet",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
  ];

  return (
    <Page>
      <PageHeader
        title="销售额与业务构成"
        description="实收取已确认收款并按收款发生日归期，退款取已付款现金退款并按付款日归期，净额=实收−退款；学费与服务费按报名价费拆分，产品归属取报名价格快照商品名。"
        actions={
          <>
            <Button
              onClick={() => void report.refetch()}
              disabled={!ready || report.error instanceof AccessDenied}
              loading={report.isFetching}
            >
              刷新
            </Button>
            {canExport ? (
              <Button onClick={exportCsv} disabled={!data || report.isFetching}>
                导出 CSV
              </Button>
            ) : null}
          </>
        }
      />
      <FilterBar>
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
        <FilterField label="开始日期">
          <Input
            aria-label="开始日期"
            type="date"
            value={range.from}
            onChange={(event) =>
              setRange((value) => ({ ...value, from: event.target.value }))
            }
          />
        </FilterField>
        <FilterField label="结束日期">
          <Input
            aria-label="结束日期"
            type="date"
            value={range.to}
            onChange={(event) =>
              setRange((value) => ({ ...value, to: event.target.value }))
            }
          />
        </FilterField>
        <FilterField label="分组">
          <Segmented
            value={groupBy}
            options={GROUPS.map((item) => ({
              value: item.value,
              label: item.label,
            }))}
            onChange={(value) => setGroupBy(value as GroupBy)}
          />
        </FilterField>
      </FilterBar>
      <QueryContent
        invalid={
          ready
            ? undefined
            : !range.from || !range.to
              ? "请选择开始和结束日期"
              : "开始日期不能晚于结束日期"
        }
        error={report.error}
        loading={report.isPending}
        onRetry={() => void report.refetch()}
      >
        {" "}
        <StatStrip
          items={[
            {
              label: "实收金额",
              value: financeAmount(data?.collected),
              detail: "收款 " + (data?.receiptCount ?? "—") + " 笔",
            },
            {
              label: "退款金额",
              value: financeAmount(data?.refunded),
              detail: "退款 " + (data?.refundCount ?? "—") + " 笔",
            },
            { label: "净额", value: financeAmount(data?.net) },
            {
              label: "学费 / 服务费实收",
              value:
                financeAmount(data?.tuitionCollected) +
                " / " +
                financeAmount(data?.serviceFeeCollected),
            },
          ]}
        />
        <Panel ariaLabel="销售额明细" head={<strong>销售额明细</strong>}>
          <Table<SalesGroup>
            locale={{ emptyText: "当前日期范围内没有销售记录" }}
            rowKey={(row) => row.key ?? row.label ?? ""}
            size="small"
            loading={report.isFetching}
            dataSource={data?.rows ?? []}
            pagination={{ pageSize: 50, showSizeChanger: false }}
            scroll={{ x: 1160 }}
            columns={columns}
            footer={() =>
              (data?.rows?.length ?? 0) === 0 ? null : (
                <Typography.Text type="secondary">
                  {"合计：实收 " +
                    financeAmount(data?.collected) +
                    " 元 · 退款 " +
                    financeAmount(data?.refunded) +
                    " 元 · 净额 " +
                    financeAmount(data?.net) +
                    " 元 · 学费净额 " +
                    financeAmount(data?.tuitionNet) +
                    " 元 · 服务费净额 " +
                    financeAmount(data?.serviceFeeNet) +
                    " 元"}
                </Typography.Text>
              )
            }
          />
        </Panel>
        {data?.note ? (
          <Typography.Text type="secondary">{data.note}</Typography.Text>
        ) : null}
      </QueryContent>
    </Page>
  );
}
