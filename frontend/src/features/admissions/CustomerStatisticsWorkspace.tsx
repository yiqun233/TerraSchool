import { FinanceDateRange } from "../finance/FinanceDateRange";
import { useSchoolId } from "../../app/school";
import { Alert, Button, Segmented, Space, Table, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { api, downloadCsv } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  Panel,
  QueryContent,
  StatStrip,
  StateBlock,
} from "../../shared/ui/Page";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";

type Statistics = components["schemas"]["CustomerStatistics"];
type Group = NonNullable<Statistics["groups"]>[number];

function isoDay(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

/**
 * 客户资源与转化统计。
 *
 * 口径与客户列表一致（本人 + 岗位范围），不是全校汇总；所以页面把「数据范围」写清楚，
 * 避免把某位顾问看到的数字误当成机构总盘。
 */
export function CustomerStatisticsWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const schools = useCustomerSchools(onUnauthorized);
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const current = schoolId ?? schools.schools[0]?.id;
  const today = new Date();
  const [from, setFrom] = useState(() =>
    isoDay(new Date(today.getFullYear(), today.getMonth(), 1)),
  );
  const [to, setTo] = useState(() => isoDay(today));
  const [groupBy, setGroupBy] = useState<"CHANNEL" | "OWNER">("CHANNEL");
  const [exporting, setExporting] = useState(false);
  const [notice, setNotice] = useState("");

  async function exportCsv() {
    if (!current) return;
    setExporting(true);
    setNotice("");
    try {
      const query = new URLSearchParams({
        schoolId: current,
        from,
        to,
        groupBy,
      });
      const ok = await downloadCsv(
        `/api/admissions/customers/statistics/export?${query.toString()}`,
        `客户转化统计-${from}-${to}.csv`,
      );
      if (ok) setNotice("导出完成；本次导出已写入客户审计。");
    } finally {
      setExporting(false);
    }
  }

  const validRange = !!from && !!to && from <= to;
  const stats = useQuery({
    queryKey: ["customer-statistics", current, from, to, groupBy],
    enabled: !!current && validRange,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/statistics",
        {
          params: {
            query: { schoolId: current!, from, to, groupBy },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取转化统计，请核对权限与日期范围。");
      return data;
    },
  });

  const total = stats.data?.total;
  const groups = stats.data?.groups ?? [];

  return (
    <Page>
      <PageHeader
        title="客户转化统计"
        description="按登记日期统计客户资源：登记数、有效咨询数、转学员数与转化率。按当前授权范围汇总，未分配的公海客户可能计入统计，已合并客户不计入。"
      />
      {schools.error ? (
        <Alert
          type="error"
          title={schools.error.message}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Panel ariaLabel="统计条件">
        <Space wrap style={{ padding: 12 }}>
          {!globalSchool && (
            <CustomerSchoolSelect
              schools={schools.schools}
              value={current}
              onChange={setSchoolId}
            />
          )}
          <FinanceDateRange
            range={{ from, to }}
            onChange={(next) => {
              setNotice("");
              setFrom(next.from);
              setTo(next.to);
            }}
          />
          <Segmented
            value={groupBy}
            onChange={(value) => {
              setNotice("");
              setGroupBy(value as "CHANNEL" | "OWNER");
            }}
            options={[
              { value: "CHANNEL", label: "按渠道" },
              { value: "OWNER", label: "按归属员工" },
            ]}
          />
          <Button
            disabled={!validRange || !current}
            onClick={() => void stats.refetch()}
            loading={stats.isFetching}
          >
            刷新
          </Button>
          <Button
            disabled={!current || !stats.isSuccess || stats.isFetching}
            loading={exporting}
            onClick={() => void exportCsv()}
          >
            导出 CSV
          </Button>
        </Space>
        {notice ? (
          <Typography.Text
            type="secondary"
            style={{ display: "block", marginTop: 8 }}
          >
            {notice}
          </Typography.Text>
        ) : null}
      </Panel>
      <QueryContent
        embedded
        errorTitle="统计数据加载失败"
        invalid={!validRange ? "请选择有效的起止日期" : undefined}
        error={stats.error}
        loading={stats.isLoading}
        onRetry={() => void stats.refetch()}
      >
        {" "}
        {total ? (
          <StatStrip
            items={[
              { label: "登记客户", value: total.registered ?? 0 },
              { label: "有效咨询", value: total.effectiveConsult ?? 0 },
              { label: "转学员", value: total.converted ?? 0 },
              {
                label: "转化率",
                value: `${(Number(total.conversionRate ?? 0) * 100).toFixed(2)}%`,
                detail: "转学员 / 登记客户",
              },
            ]}
          />
        ) : null}
        <Panel ariaLabel="分组统计">
          {!current ? (
            <StateBlock
              title="没有可统计的学校"
              hint="请先在组织目录建校并授权。"
            />
          ) : stats.isPending ? (
            <Typography.Text type="secondary">正在统计…</Typography.Text>
          ) : (
            <Table<Group>
              scroll={{ x: 680 }}
              rowKey={(row) => row.key ?? row.label ?? "none"}
              loading={stats.isFetching}
              dataSource={groups}
              pagination={false}
              locale={{ emptyText: "该区间内没有客户数据" }}
              columns={[
                {
                  title: groupBy === "CHANNEL" ? "渠道" : "归属员工",
                  render: (_, row) => row.label ?? "未登记",
                },
                { title: "登记数", dataIndex: "registered" },
                { title: "有效咨询", dataIndex: "effectiveConsult" },
                { title: "转学员", dataIndex: "converted" },
                {
                  title: "转化率",
                  render: (_, row) =>
                    `${(Number(row.conversionRate ?? 0) * 100).toFixed(2)}%`,
                },
              ]}
            />
          )}
        </Panel>
      </QueryContent>{" "}
    </Page>
  );
}
