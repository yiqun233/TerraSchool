import { financeAmount } from "../finance/financeDisplay";
import { FinanceDateRange } from "../finance/FinanceDateRange";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Select, Space, Table, Typography } from "antd";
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
  type ClassRevenueReport,
  type RevenueCategory,
  type RevenueDetailRow,
} from "./financeReportApi";
import type { components } from "../../shared/generated/api";

type FinanceCapabilities = components["schemas"]["FinanceCapabilities"];
type ClassView = components["schemas"]["ClassView"];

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

function categoryAmount(report: ClassRevenueReport | undefined, code: string) {
  return financeAmount(
    report?.categories?.find((item) => item.code === code)?.amount ?? "0.00",
  );
}

/**
 * 班级收入报表：按类别（学费/服务费/团培分摊/更正差额）汇总并列出明细。
 * 金额口径与收款汇总一致，都是“按本期入账的金额”，不做课时消费推算。
 */
export function ClassRevenuePage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [classId, setClassId] = useState<string>();
  const [range, setRange] = useState(monthRange);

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
        throw new Error("当前账号没有财务期间权限，无法查看班级收入");
      if (!response.ok || !data) throw new Error("无法读取学校范围");
      return data as FinanceCapabilities;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;

  const classes = useQuery({
    queryKey: ["class-revenue-classes", current],
    enabled: !!current,
    queryFn: async ({ signal }): Promise<ClassView[]> => {
      const { data, response } = await api.GET("/api/teaching/classes", {
        params: { query: { schoolId: current! }, signal },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取班级列表");
      return data;
    },
  });

  const selectedClass = classId ?? classes.data?.[0]?.id;
  const ready =
    !!current &&
    classes.isSuccess &&
    !!selectedClass &&
    !!range.from &&
    !!range.to &&
    range.from <= range.to;

  const report = useQuery({
    queryKey: ["class-revenue", current, selectedClass, range.from, range.to],
    enabled: ready,
    queryFn: async () => {
      const query = new URLSearchParams({
        schoolId: current!,
        classId: selectedClass!,
        from: range.from,
        to: range.to,
      });
      try {
        return await getJson<ClassRevenueReport>(
          "/api/finance/reports/class-revenue?" + query.toString(),
        );
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  function exportCsv() {
    if (!current || !selectedClass) return;
    const query = new URLSearchParams({
      schoolId: current,
      classId: selectedClass,
      from: range.from,
      to: range.to,
    });
    void downloadCsv(
      "/api/finance/reports/class-revenue/export?" + query.toString(),
      "班级收入-" + range.from + "-" + range.to + ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="班级收入"
        description="按班级查看学费、服务费、团培分摊与更正差额。"
        stateTitle="无法读取学校范围"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState title="班级收入" description="正在读取学校范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="班级收入"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先给账号分配学校范围，班级收入才可用。"
      />
    );

  const categoryColumns: TableColumnsType<RevenueCategory> = [
    { title: "类别", dataIndex: "label" },
    {
      title: "笔数",
      dataIndex: "count",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "金额",
      dataIndex: "amount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
    },
  ];

  const detailColumns: TableColumnsType<RevenueDetailRow> = [
    { title: "类别", dataIndex: "categoryLabel", width: 96 },
    {
      title: "学员",
      dataIndex: "studentName",
      render: (value: string) => value || "—",
    },
    { title: "来源类型", dataIndex: "sourceTypeLabel", width: 110 },
    {
      title: "来源单据",
      dataIndex: "sourceLabel",
      render: (value: string) => value || "—",
    },
    { title: "财务月", dataIndex: "financePeriod", width: 92 },
    { title: "发生日期", dataIndex: "occurredOn", width: 112 },
    {
      title: "校区",
      dataIndex: "campusName",
      render: (value: string) => value || "未分校区",
    },
    {
      title: "金额",
      dataIndex: "amount",
      render: financeAmount,
      align: "right",
      className: "ts-numeric",
      width: 120,
    },
  ];

  return (
    <Page>
      <PageHeader
        title="班级收入"
        description="按班级汇总本期入账：学费与服务费按收款分配到报名的金额拆分，团培分摊按团培付款单计，更正差额取已生效的课次更正。同一笔收款不会在个人与团培里重复计。"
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
            onChange={(value) => {
              setSchoolId(value);
              setClassId(undefined);
            }}
          />
        )}
        <Select
          aria-label="班级"
          style={{ width: 240 }}
          value={selectedClass}
          loading={classes.isFetching}
          placeholder={classes.error ? "无法读取班级" : "选择班级"}
          options={(classes.data ?? []).map((item) => ({
            value: item.id,
            label:
              (item.name ?? "未命名班级") +
              (item.groupTraining ? "（团培）" : ""),
          }))}
          onChange={(value) => setClassId(value)}
        />
        <FinanceDateRange
          range={range}
          onChange={(next) => {
            setRange(next);
          }}
        />
      </Toolbar>
      {classes.isLoading && <LoadingBlock>正在读取班级…</LoadingBlock>}
      {classes.isSuccess && !classes.data.length && (
        <Alert type="info" title="当前学校还没有可查询的班级" />
      )}
      {classes.error ? (
        <Alert
          type="error"
          showIcon
          action={<Button onClick={() => void classes.refetch()}>重试</Button>}
          title={classes.error.message}
        />
      ) : null}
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
              {
                label: "学费",
                value: categoryAmount(report.data, "TUITION"),
              },
              {
                label: "服务费",
                value: categoryAmount(report.data, "SERVICE_FEE"),
              },
              {
                label: "团培分摊 / 更正差额",
                value:
                  categoryAmount(report.data, "GROUP_TRAINING") +
                  " / " +
                  categoryAmount(report.data, "CORRECTION"),
              },
            ]}
          />
          <Table<RevenueCategory>
            rowKey={(row) => row.code}
            size="small"
            loading={report.isFetching}
            dataSource={report.data?.categories ?? []}
            pagination={false}
            scroll={{ x: 480 }}
            columns={categoryColumns}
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
            scroll={{ x: 1100 }}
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
