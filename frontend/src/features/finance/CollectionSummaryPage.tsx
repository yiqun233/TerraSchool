import { FinanceDateRange } from "../finance/FinanceDateRange";
import { QueryContent } from "../../shared/ui/Page";
import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Button, Segmented, Select, Space, Table, Typography } from "antd";
import type { TableColumnsType } from "antd";
import { api, downloadCsv } from "../../shared/http";
import {
  Page,
  PageHeader,
  PageState,
  StatStrip,
  Toolbar,
} from "../../shared/ui/Page";
import {
  PAYMENT_METHODS,
  useSchoolDictionaryLabels,
} from "../shared/schoolDictionaryLabels";
import type { components } from "../../shared/generated/api";

type CollectionSummary = components["schemas"]["CollectionSummary"];
type CollectionSummaryRow = components["schemas"]["CollectionSummaryRow"];

const GROUPS = [
  { value: "CAMPUS", label: "按校区" },
  { value: "DAY", label: "按日期" },
  { value: "METHOD", label: "按收款方式" },
] as const;

type GroupBy = (typeof GROUPS)[number]["value"];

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

/** 收款汇总：在既有财务收款统计上增加校区/日期/方式分组，并以实收减退款给出净额。 */
export function CollectionSummaryPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [groupBy, setGroupBy] = useState<GroupBy>("CAMPUS");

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
  const summary = useQuery({
    queryKey: ["collection-summary", current, range.from, range.to, groupBy],
    enabled: !!current && validRange,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/finance/reports/collection-summary",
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
      if (response.status === 403)
        throw new Error("当前账号没有收款汇总权限（需要资金查看权限）");
      if (!response.ok || !data) throw new Error("无法读取收款汇总");
      return data as CollectionSummary;
    },
  });

  function exportCsv() {
    const query = new URLSearchParams({
      schoolId: current!,
      from: range.from,
      to: range.to,
      groupBy,
    });
    void downloadCsv(
      "/api/finance/reports/collection-summary/export?" + query.toString(),
      "收款汇总-" + groupBy + "-" + range.from + "-" + range.to + ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="收款汇总"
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
      <PageState title="收款汇总" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="收款汇总"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，收款汇总才会可用。"
      />
    );

  const rows = summary.data?.rows ?? [];
  const groupColumns: TableColumnsType<CollectionSummaryRow> =
    groupBy === "CAMPUS"
      ? [
          {
            title: "校区",
            dataIndex: "campusName",
            render: (value: string) => value || "未分配校区",
          },
        ]
      : groupBy === "DAY"
        ? [{ title: "日期", dataIndex: "day" }]
        : [
            {
              title: "收款方式",
              dataIndex: "method",
              render: (value: string) => methods.label(value),
            },
          ];

  return (
    <Page>
      <PageHeader
        title="收款汇总"
        description="按校区、日期或收款方式汇总实收与退款；净额 = 实收 − 退款。退款按已付款的现金退款单统计，科目归属方法维度时统一计入现金。"
        actions={
          <Space>
            <Button
              onClick={() => void summary.refetch()}
              disabled={!validRange}
              loading={summary.isFetching}
            >
              刷新
            </Button>
            <Button disabled={!summary.isSuccess} onClick={exportCsv}>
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
      <QueryContent
        embedded
        invalid={validRange ? undefined : "请选择有效的起止日期"}
        loading={summary.isLoading}
        error={summary.error}
        onRetry={() => void summary.refetch()}
      >
        {" "}
        {summary.isSuccess && (
          <>
            <StatStrip
              items={[
                {
                  label: "实收合计",
                  value: financeAmount(summary?.data?.receiptTotal),
                },
                {
                  label: "退款合计",
                  value: financeAmount(summary?.data?.refundTotal),
                },
                {
                  label: "净额",
                  value: financeAmount(summary?.data?.netTotal),
                },
              ]}
            />
            <Table<CollectionSummaryRow>
              rowKey={(row) =>
                row.day + "-" + row.method + "-" + (row.campusId ?? "none")
              }
              size="small"
              loading={summary.isFetching}
              dataSource={rows}
              pagination={{ pageSize: 50, showSizeChanger: false }}
              scroll={{ x: 960 }}
              columns={[
                ...groupColumns,
                {
                  title: "实收笔数",
                  dataIndex: "receiptCount",
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "实收金额",
                  dataIndex: "receiptAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "退款笔数",
                  dataIndex: "refundCount",
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "退款金额",
                  dataIndex: "refundAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
                {
                  title: "净额",
                  dataIndex: "netAmount",
                  render: financeAmount,
                  align: "right",
                  className: "ts-numeric",
                },
              ]}
              footer={() =>
                rows.length === 0 ? null : (
                  <Typography.Text type="secondary">
                    {"共 " +
                      rows.length +
                      " 行；净额合计 " +
                      financeAmount(summary?.data?.netTotal)}
                  </Typography.Text>
                )
              }
            />
          </>
        )}
      </QueryContent>{" "}
    </Page>
  );
}
