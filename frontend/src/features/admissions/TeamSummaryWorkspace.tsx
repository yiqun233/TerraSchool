import { useSchoolId } from "../../app/school";
import { Button, Input, Space, Table, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { api, downloadCsv } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  Panel,
  StatStrip,
  QueryContent,
} from "../../shared/ui/Page";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";

type Summary = components["schemas"]["CustomerTeamSummary"];
type Row = NonNullable<Summary["rows"]>[number];

function isoDay(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function rate(value: number | undefined | null) {
  return `${(Number(value ?? 0) * 100).toFixed(2)}%`;
}

/**
 * 主管团队工作跟踪看板。
 *
 * 口径与客户转化统计完全一致（本人 + 岗位范围），所以顾问只看到自己、主管看到团队、
 * 租户管理员只看到本人与岗位范围；跟进次数与最后跟进时间只统计区间内的记录。
 */
export function TeamSummaryWorkspace({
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
  const invalid =
    !from || !to
      ? "请选择开始日期和结束日期"
      : from > to
        ? "结束日期不能早于开始日期"
        : undefined;
  const [exporting, setExporting] = useState(false);
  const [notice, setNotice] = useState("");

  async function exportCsv() {
    if (!current) return;
    setExporting(true);
    setNotice("");
    try {
      const query = new URLSearchParams({ schoolId: current, from, to });
      const ok = await downloadCsv(
        `/api/admissions/customers/team-summary/export?${query.toString()}`,
        `团队工作跟踪-${from}-${to}.csv`,
      );
      if (ok) setNotice("导出完成；本次导出已写入客户审计。");
    } finally {
      setExporting(false);
    }
  }

  const summary = useQuery({
    queryKey: ["customer-team-summary", current, from, to],
    enabled: !!current && !invalid,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/team-summary",
        { params: { query: { schoolId: current!, from, to } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (response.status === 403)
        throw new Error(
          "当前账号没有团队工作看板的查看权限，请联系管理员授权。",
        );
      if (!response.ok || !data)
        throw new Error("无法读取团队工作数据，请核对权限与日期范围。");
      return data;
    },
  });

  const total =
    schools.error || summary.error ? undefined : summary.data?.total;
  const rows = summary.data?.rows ?? [];

  return (
    <Page>
      <PageHeader
        title="团队工作跟踪"
        description="按负责人查看区间内的登记、有效咨询、转学员与跟进情况。数据范围与客户列表同口径（本人 + 岗位范围），不是全校总盘。"
      />
      <Panel ariaLabel="看板条件">
        <Space wrap>
          {!globalSchool && (
            <CustomerSchoolSelect
              schools={schools.schools}
              value={current}
              onChange={setSchoolId}
            />
          )}
          <Input
            aria-label="开始日期"
            type="date"
            style={{ width: 150 }}
            value={from}
            onChange={(event) => setFrom(event.target.value)}
          />
          <Typography.Text type="secondary">至</Typography.Text>
          <Input
            aria-label="结束日期"
            type="date"
            style={{ width: 150 }}
            value={to}
            onChange={(event) => setTo(event.target.value)}
          />
          <Button
            disabled={!current || !!schools.error || !!invalid}
            onClick={() => void summary.refetch()}
            loading={summary.isFetching}
          >
            刷新
          </Button>
          <Button
            disabled={
              !current || !!invalid || !summary.isSuccess || summary.isFetching
            }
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
      {total ? (
        <StatStrip
          items={[
            { label: "登记客户", value: total.registered ?? 0 },
            { label: "有效咨询", value: total.effectiveConsult ?? 0 },
            { label: "转学员", value: total.converted ?? 0 },
            {
              label: "转化率",
              value: rate(total.conversionRate),
              detail: "转学员 / 登记客户",
            },
          ]}
        />
      ) : null}
      <Panel ariaLabel="团队明细">
        <QueryContent
          embedded
          error={schools.error ?? summary.error}
          loading={schools.isPending || (!!current && summary.isLoading)}
          onRetry={() => void (schools.error ? schools : summary).refetch()}
          invalid={
            !schools.isPending && !schools.error && !current
              ? "没有可查看的学校"
              : invalid
          }
        >
          <Table<Row>
            scroll={{ x: 980 }}
            rowKey={(row) => row.ownerId ?? "pool"}
            loading={summary.isFetching}
            dataSource={rows}
            pagination={false}
            locale={{ emptyText: "该区间内没有客户数据" }}
            columns={[
              {
                title: "负责人",
                render: (_, row) => row.ownerName ?? "未分配",
              },
              { title: "登记数", dataIndex: "registered" },
              { title: "有效咨询", dataIndex: "effectiveConsult" },
              { title: "转学员", dataIndex: "converted" },
              { title: "转化率", render: (_, row) => rate(row.conversionRate) },
              { title: "跟进次数", dataIndex: "followupCount" },
              {
                title: "最后跟进",
                render: (_, row) => row.lastFollowupAt ?? "—",
              },
            ]}
            footer={() =>
              total ? (
                <Space size="large" wrap>
                  <Typography.Text strong>合计</Typography.Text>
                  <Typography.Text>
                    登记 {total.registered ?? 0}
                  </Typography.Text>
                  <Typography.Text>
                    有效咨询 {total.effectiveConsult ?? 0}
                  </Typography.Text>
                  <Typography.Text>
                    转学员 {total.converted ?? 0}
                  </Typography.Text>
                  <Typography.Text>
                    转化率 {rate(total.conversionRate)}
                  </Typography.Text>
                  <Typography.Text>
                    跟进 {total.followupCount ?? 0}
                  </Typography.Text>
                </Space>
              ) : null
            }
          />
        </QueryContent>
      </Panel>
    </Page>
  );
}
