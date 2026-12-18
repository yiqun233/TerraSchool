import { useSchoolId } from "../../app/school";
import { Button, Space, Table, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { useMemo, useState } from "react";
import { useNavigate } from "react-router-dom";
import { api } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  Panel,
  StatStrip,
  QueryContent,
  StateBlock,
  StatusTag,
  TableFooter,
} from "../../shared/ui/Page";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";

const PAGE_SIZE = 20;
/** Asia/Shanghai 无夏令时，固定 +08:00 换算即可。 */
const SHANGHAI_OFFSET_MS = 8 * 60 * 60 * 1000;

type PlanPage = components["schemas"]["FollowupPlanPage"];
type PlanItem = NonNullable<PlanPage["items"]>[number];

/** 机构时区今天的零点（毫秒），用于把计划时间归入逾期/今天/未来。 */
function shanghaiTodayStart() {
  const shifted = new Date(Date.now() + SHANGHAI_OFFSET_MS);
  return (
    Date.UTC(
      shifted.getUTCFullYear(),
      shifted.getUTCMonth(),
      shifted.getUTCDate(),
    ) - SHANGHAI_OFFSET_MS
  );
}

function formatPlanTime(value: string | null | undefined) {
  if (!value) return "—";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return "—";
  return new Intl.DateTimeFormat("zh-CN", {
    timeZone: "Asia/Shanghai",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    weekday: "short",
    hour: "2-digit",
    minute: "2-digit",
    hourCycle: "h23",
  }).format(date);
}

/**
 * 待跟进计划：把有下次跟进时间的客户按逾期/今天/未来分组，
 * 用于到期提醒的站内入口（列表 + 角标），不新建消息发送通道。
 *
 * 口径与客户列表一致：只有本人与岗位范围内的客户，不含私海与已合并客户，
 * 因此角标数是“我能跟进的计划数”，不是全校汇总。
 */
export function FollowupPlanWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const navigate = useNavigate();
  const schools = useCustomerSchools(onUnauthorized);
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const current = schoolId ?? schools.schools[0]?.id;
  const [page, setPage] = useState(0);

  const plans = useQuery({
    queryKey: ["customer-followup-plans", current, page],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/followup-plans",
        {
          params: { query: { schoolId: current!, page, size: PAGE_SIZE } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取待跟进计划，请核对权限后重试。");
      return data;
    },
  });

  const data = schools.error || plans.error ? undefined : plans.data;
  const sections = useMemo(() => {
    const todayStart = shanghaiTodayStart();
    const tomorrowStart = todayStart + 24 * 60 * 60 * 1000;
    const groups: { key: string; title: string; items: PlanItem[] }[] = [
      { key: "overdue", title: "逾期", items: [] },
      { key: "today", title: "今天", items: [] },
      { key: "upcoming", title: "未来", items: [] },
    ];
    for (const item of data?.items ?? []) {
      const at = item.nextFollowupAt
        ? new Date(item.nextFollowupAt).getTime()
        : NaN;
      if (Number.isNaN(at)) continue;
      if (at < todayStart) groups[0].items.push(item);
      else if (at < tomorrowStart) groups[1].items.push(item);
      else groups[2].items.push(item);
    }
    return groups;
  }, [data]);

  function openCustomer(customerId: string) {
    if (!current) return;
    navigate(
      `/customers?schoolId=${encodeURIComponent(current)}&customerId=${encodeURIComponent(customerId)}`,
    );
  }

  const columns = [
    {
      title: "客户",
      render: (_: unknown, row: PlanItem) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text strong>
            {row.customerName ?? "未命名客户"}
          </Typography.Text>
          <Typography.Text type="secondary">
            {row.phone ?? "未登记电话"}
          </Typography.Text>
        </Space>
      ),
    },
    {
      title: "归属员工",
      render: (_: unknown, row: PlanItem) => row.ownerName ?? "未分配",
    },
    {
      title: "下次跟进",
      render: (_: unknown, row: PlanItem) => (
        <Typography.Text
          type={row.overdue ? "danger" : undefined}
          strong={!!row.overdue}
        >
          {formatPlanTime(row.nextFollowupAt)}
        </Typography.Text>
      ),
    },
    {
      title: "最近跟进",
      render: (_: unknown, row: PlanItem) =>
        row.lastFollowupAt ? formatPlanTime(row.lastFollowupAt) : "无记录",
    },
    {
      title: "状态",
      render: (_: unknown, row: PlanItem) =>
        row.overdue ? (
          <StatusTag tone="danger">逾期</StatusTag>
        ) : (
          <StatusTag tone="neutral">待跟进</StatusTag>
        ),
    },
    {
      title: "操作",
      render: (_: unknown, row: PlanItem) => (
        <Button type="link" onClick={() => openCustomer(row.customerId ?? "")}>
          打开客户
        </Button>
      ),
    },
  ];

  const total = data?.total ?? 0;
  const empty = !!data && (data.items ?? []).length === 0;

  return (
    <Page>
      <PageHeader
        title="待跟进计划"
        description="按跟进时约定的下次跟进时间排序：逾期在最前，其次今天与未来。范围与客户列表同口径，只含本人与岗位范围、未合并的客户。计划时间在客户跟进记录里填写或清除。"
      />
      <Panel ariaLabel="待跟进条件">
        <Space wrap>
          {!globalSchool && (
            <CustomerSchoolSelect
              schools={schools.schools}
              value={current}
              onChange={(value) => {
                setSchoolId(value);
                setPage(0);
              }}
            />
          )}
          <Button
            disabled={!current || !!schools.error}
            onClick={() => void plans.refetch()}
            loading={plans.isFetching}
          >
            刷新
          </Button>
        </Space>
      </Panel>
      {data ? (
        <StatStrip
          items={[
            {
              label: "逾期",
              value: data.overdue ?? 0,
              detail: data.overdue ? "需要优先处理" : "暂无逾期",
            },
            { label: "今天", value: data.dueToday ?? 0, detail: "今日到期" },
            { label: "合计", value: total, detail: "当前范围内全部计划" },
          ]}
        />
      ) : null}
      <Panel
        ariaLabel="待跟进计划列表"
        footer={
          data ? (
            <TableFooter
              total={total}
              page={page}
              pageSize={PAGE_SIZE}
              onChange={setPage}
              unit="位客户"
              noun="待跟进计划"
            />
          ) : null
        }
      >
        <QueryContent
          embedded
          error={schools.error ?? plans.error}
          loading={schools.isPending || (!!current && plans.isLoading)}
          onRetry={() => void (schools.error ? schools : plans).refetch()}
          invalid={
            !schools.isPending && !schools.error && !current
              ? "没有可查看的学校"
              : undefined
          }
        >
          {empty ? (
            <StateBlock
              title="当前范围内没有跟进计划"
              hint="在客户跟进记录里填写下次跟进时间后，客户会出现在这里。"
            />
          ) : (
            <Space orientation="vertical" size={16} style={{ width: "100%" }}>
              {sections.map((section) =>
                section.items.length === 0 ? null : (
                  <div key={section.key}>
                    <Space style={{ marginBottom: 8 }}>
                      <Typography.Text strong>{section.title}</Typography.Text>
                      <Typography.Text type="secondary">
                        本页 {section.items.length} 条
                      </Typography.Text>
                    </Space>
                    <Table<PlanItem>
                      scroll={{ x: 960 }}
                      rowKey={(row) => row.customerId ?? "unknown"}
                      dataSource={section.items}
                      pagination={false}
                      size="small"
                      onRow={(row) => ({
                        onClick: () => openCustomer(row.customerId ?? ""),
                        style: { cursor: "pointer" },
                      })}
                      columns={columns}
                    />
                  </div>
                ),
              )}
            </Space>
          )}
        </QueryContent>
      </Panel>
    </Page>
  );
}
