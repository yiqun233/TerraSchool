import { financeAmount } from "../finance/financeDisplay";
import { FinanceDateRange } from "../finance/FinanceDateRange";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import type { ColumnsType } from "antd/es/table";
import { useQuery } from "@tanstack/react-query";
import { Button, Select, Space, Table, Typography } from "antd";
import { api } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  QueryContent,
  StatStrip,
  StateBlock,
  Toolbar,
} from "../../shared/ui/Page";
import type { components } from "../../shared/generated/api";

type RevenueRow = components["schemas"]["RevenueRow"];
type RevenueDetail = components["schemas"]["RevenueDetail"];

function isoDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function monthStart() {
  const now = new Date();
  return isoDate(new Date(now.getFullYear(), now.getMonth(), 1));
}

export function RevenuePage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [from, setFrom] = useState(monthStart);
  const [to, setTo] = useState(() => isoDate(new Date()));
  const [selected, setSelected] = useState<{
    classId: string;
    className: string;
  }>();

  const capabilities = useQuery({
    queryKey: ["teaching-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教务权限");
      return data;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const effectiveSchool = schoolId ?? schools[0]?.id;

  const validRange =
    !!from &&
    !!to &&
    from <= to &&
    Date.parse(to) - Date.parse(from) <= 31 * 86400000;
  const revenue = useQuery({
    queryKey: ["revenue", effectiveSchool, from, to],
    enabled: Boolean(effectiveSchool) && validRange,
    queryFn: async ({ signal }): Promise<RevenueRow[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/revenue",
        {
          params: { query: { schoolId: effectiveSchool!, from, to } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取收入");
      return data;
    },
  });

  const details = useQuery({
    queryKey: ["revenue-details", effectiveSchool, selected?.classId, from, to],
    enabled:
      Boolean(effectiveSchool && selected?.classId) &&
      validRange &&
      revenue.isSuccess,
    queryFn: async ({ signal }): Promise<RevenueDetail[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/revenue/details",
        {
          params: {
            query: {
              schoolId: effectiveSchool!,
              classId: selected!.classId,
              from,
              to,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取明细");
      return data;
    },
  });

  const rows = revenue.data ?? [];
  const totals = rows.reduce<{
    lessons: number;
    hours: number;
    amount: number;
  }>(
    (acc, row) => ({
      lessons: acc.lessons + (row.lessons ?? 0),
      hours: acc.hours + Number(row.hours ?? 0),
      amount: acc.amount + Number(row.amount ?? 0),
    }),
    { lessons: 0, hours: 0, amount: 0 },
  );

  const summaryColumns: ColumnsType<RevenueRow> = [
    { title: "班级", dataIndex: "className", width: 180 },
    {
      title: "课程",
      dataIndex: "curriculumName",
      width: 140,
      render: (v) => v || "按总课时",
    },
    { title: "课次", dataIndex: "lessons", width: 90, align: "right" },
    {
      title: "课时",
      dataIndex: "hours",
      width: 100,
      align: "right",
      render: (value) => Number(value ?? 0).toFixed(2),
    },
    {
      title: "金额",
      dataIndex: "amount",
      width: 120,
      align: "right",
      render: (value) => financeAmount(value),
    },
    {
      title: "",
      width: 80,
      render: (_, row) => (
        <Button
          type="link"
          onClick={() =>
            setSelected({
              classId: row.classId!,
              className: row.className ?? "",
            })
          }
        >
          班级明细
        </Button>
      ),
    },
  ];

  const detailColumns: ColumnsType<RevenueDetail> = [
    { title: "日期", dataIndex: "lessonDate", width: 110 },
    { title: "班级", dataIndex: "className", width: 150 },
    { title: "学员", dataIndex: "studentName", width: 100 },
    {
      title: "记录",
      dataIndex: "source",
      render: (value) => (value === "CORRECTION" ? "课次更正" : "原消费"),
    },
    {
      title: "课程",
      dataIndex: "curriculumName",
      width: 120,
      render: (v) => v || "按总课时",
    },
    {
      title: "课时",
      dataIndex: "hours",
      width: 80,
      align: "right",
      render: (value) => Number(value ?? 0).toFixed(2),
    },
    {
      title: "金额",
      dataIndex: "amount",
      width: 100,
      align: "right",
      render: (value) => financeAmount(value),
    },
  ];

  if (capabilities.isLoading)
    return <LoadingBlock>正在读取教务权限</LoadingBlock>;

  if (capabilities.error)
    return (
      <Page>
        <PageHeader title="收入下钻" />
        <StateBlock
          title="学校范围读取失败"
          action={
            <Button onClick={() => void capabilities.refetch()}>重试</Button>
          }
        />
      </Page>
    );
  return (
    <Page>
      <PageHeader
        title="收入下钻"
        description="只统计已关课固化的消费：班级 × 课程汇总，选择“班级明细”查看该班全部课程的消费记录。"
      />
      <Toolbar>
        <Space wrap>
          {!globalSchool && (
            <Select
              style={{ width: 220 }}
              value={effectiveSchool}
              onChange={(value) => {
                setSelected(undefined);
                setSchoolId(value);
              }}
              options={schools.map((school) => ({
                value: school.id!,
                label: school.name,
              }))}
              placeholder="选择学校"
            />
          )}
          <FinanceDateRange
            range={{ from, to }}
            onChange={(next) => {
              setSelected(undefined);
              setFrom(next.from);
              setTo(next.to);
            }}
          />
          <Button
            disabled={!validRange || !effectiveSchool}
            loading={revenue.isFetching || details.isFetching}
            onClick={() => {
              void revenue.refetch();
              if (selected) void details.refetch();
            }}
          >
            刷新
          </Button>
        </Space>
      </Toolbar>
      <QueryContent
        embedded
        errorTitle="统计数据加载失败"
        invalid={
          !effectiveSchool
            ? "请选择学校"
            : !from || !to || from > to
              ? "请选择有效的起止日期"
              : Date.parse(to) - Date.parse(from) > 31 * 86400000
                ? "一次最多查询 31 天"
                : undefined
        }
        error={revenue.error}
        loading={revenue.isLoading}
        onRetry={() => void revenue.refetch()}
      >
        {" "}
        <StatStrip
          items={[
            { label: "课次", value: totals.lessons },
            { label: "课时", value: totals.hours.toFixed(2) },
            { label: "金额", value: financeAmount(totals.amount.toFixed(2)) },
          ]}
        />
        <Panel head="按班级 × 课程">
          {rows.length === 0 ? (
            <StateBlock title="暂无收入" hint="该日期段内没有已关课的消费。" />
          ) : (
            <Table
              scroll={{ x: 750 }}
              rowKey={(row) => `${row.classId}-${row.curriculumId ?? "total"}`}
              size="small"
              columns={summaryColumns}
              dataSource={rows}
              pagination={false}
            />
          )}
        </Panel>
        {selected ? (
          <Panel
            head={`${selected.className} · 全部课程消费明细`}
            headEnd={
              <Button onClick={() => setSelected(undefined)}>关闭</Button>
            }
          >
            {details.error ? (
              <StateBlock
                title="消费明细加载失败"
                hint={details.error.message}
                action={
                  <Button onClick={() => void details.refetch()}>重试</Button>
                }
              />
            ) : details.isLoading ? (
              <LoadingBlock>正在读取明细</LoadingBlock>
            ) : (details.data ?? []).length === 0 ? (
              <StateBlock
                title="暂无明细"
                hint="该班在该日期段内没有消费记录。"
              />
            ) : (
              <Table
                scroll={{ x: 750 }}
                rowKey={(row) =>
                  row.consumptionId ?? `${row.lessonId}-${row.studentName}`
                }
                size="small"
                columns={detailColumns}
                dataSource={details.data ?? []}
                pagination={{ pageSize: 50 }}
              />
            )}
            <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>
              消费记录有课程名称时显示该名称，未记录课程名称时显示“按总课时”。
            </Typography.Paragraph>
          </Panel>
        ) : null}
      </QueryContent>{" "}
    </Page>
  );
}
