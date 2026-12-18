import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Button, Input, Modal, Select, Table, Typography, message } from "antd";
import type { TableColumnsType } from "antd";
import { api, csrf, downloadCsv, SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  StatStrip,
  StatusTag,
  FilterBar,
  FilterField,
  AccessDenied,
  QueryContent,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import type { components } from "../../shared/generated/api";
import { problemText } from "./reportCommon";

type MonthlyReport = components["schemas"]["MonthlyReport"];
type MonthlyBlock = components["schemas"]["MonthlyBlock"];
type MonthlyMetric = components["schemas"]["MonthlyMetric"];
type ReportScope = components["schemas"]["ReportScope"];

function currentMonth() {
  const now = new Date();
  return now.getFullYear() + "-" + String(now.getMonth() + 1).padStart(2, "0");
}

function isMonth(value: string) {
  return /^\d{4}-\d{2}$/.test(value);
}

function formatTime(value?: string) {
  if (!value) return "—";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value;
  return date.toLocaleString("zh-CN", {
    hour12: false,
    timeZone: "Asia/Shanghai",
  });
}

function metricOf(
  report: MonthlyReport | undefined,
  blockKey: string,
  metricKey: string,
) {
  return report?.blocks
    ?.find((block) => block.key === blockKey)
    ?.metrics?.find((metric) => metric.key === metricKey);
}

function metricText(
  report: MonthlyReport | undefined,
  blockKey: string,
  metricKey: string,
) {
  const metric = metricOf(report, blockKey, metricKey);
  if (!metric?.value) return "—";
  if (!metric.unit) return metric.value;
  if (metric.unit === "元") return financeAmount(metric.value) + " 元";
  return metric.unit === "%"
    ? metric.value + "%"
    : metric.value + " " + metric.unit;
}

/**
 * 月度运营报告：没有定稿快照时按当前业务事实实时计算并标注「实时计算」，
 * 定稿后读取 report.monthly_report 的冻结快照，页面只展示后端算好的指标，不在前端重算。
 */
export function MonthlyReportPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [period, setPeriod] = useState(currentMonth);
  const [busy, setBusy] = useState(false);
  const queryClient = useQueryClient();
  const { permissions } = useSession();
  const granted = permissions?.grantedActions ?? [];
  const canExport = granted.includes("REPORT_EXPORT");
  const canFinalize = granted.includes("REPORT_MONTHLY_FINALIZE");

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
  const ready = !!current && isMonth(period);

  const report = useQuery<MonthlyReport>({
    queryKey: ["monthly-report", current, period],
    enabled: ready,
    queryFn: async () => {
      const { data, response } = await api.GET("/api/reports/monthly", {
        params: { query: { schoolId: current!, period } },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new AccessDenied("当前账号没有统计报表权限");
      if (!response.ok || !data)
        throw new Error(await problemText(response, "无法读取月度运营报告"));
      return data;
    },
  });

  const data = ready && report.isSuccess ? report.data : undefined;
  const finalized = data?.status === "FINALIZED";

  function exportCsv() {
    if (!current) return;
    const query = new URLSearchParams({ schoolId: current, period });
    void downloadCsv(
      "/api/reports/monthly/export?" + query.toString(),
      "月度运营报告-" + period + ".csv",
    );
  }

  async function finalize() {
    if (!current) return;
    setBusy(true);
    try {
      const token = await csrf();
      const { data: saved, response } = await api.POST(
        "/api/reports/monthly/finalize",
        {
          headers: { [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "" },
          body: { schoolId: current, period, requestId: newRequestId() },
        },
      );
      if (!response.ok)
        throw new Error(await problemText(response, "定稿失败"));
      message.success("已定稿 " + (saved?.period ?? period) + " 月度报告");
      await queryClient.invalidateQueries({ queryKey: ["monthly-report"] });
    } catch (error) {
      if (error instanceof SessionExpired) {
        onUnauthorized();
        return;
      }
      message.error(error instanceof Error ? error.message : "定稿失败");
    } finally {
      setBusy(false);
    }
  }

  function confirmFinalize() {
    Modal.confirm({
      title:
        "定稿 " +
        (schools.find((item) => item.id === current)?.name ?? "") +
        " " +
        period +
        " 月度报告？",
      content:
        "定稿后该月数据固化为快照，后续业务变动不再改变已定稿内容；请核对学校和月份后再确认。",
      okText: "确认定稿",
      cancelText: "返回",
      onOk: finalize,
    });
  }

  if (capabilities.error)
    return (
      <PageState
        title="月度运营报告"
        description="按学校与月份查看招生、报名收款、退费、成本、课消与教师课时。"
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
        title="月度运营报告"
        description="正在读取学校范围。"
        loading
      />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="月度运营报告"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先给账号分配学校范围，月度运营报告才可用。"
      />
    );

  const metricColumns: TableColumnsType<MonthlyMetric> = [
    { title: "指标", dataIndex: "label" },
    {
      title: "本月",
      dataIndex: "value",
      render: (value: string | undefined, row: MonthlyMetric) =>
        row.unit === "元" ? financeAmount(value) : (value ?? "—"),
      align: "right",
      className: "ts-numeric",
      width: 128,
    },
    {
      title: "上月",
      dataIndex: "previous",
      render: (value: string | undefined, row: MonthlyMetric) =>
        row.unit === "元" ? financeAmount(value) : (value ?? "—"),
      align: "right",
      className: "ts-numeric",
      width: 128,
    },
    {
      title: "变化",
      dataIndex: "change",
      render: (value: string | undefined, row: MonthlyMetric) =>
        row.unit === "元" ? financeAmount(value) : (value ?? "—"),
      align: "right",
      className: "ts-numeric",
      width: 128,
    },
    {
      title: "变化率",
      align: "right",
      className: "ts-numeric",
      width: 96,
      render: (_: unknown, metric: MonthlyMetric) =>
        metric.changeRate ? metric.changeRate + "%" : "—",
    },
    { title: "单位", dataIndex: "unit", width: 72 },
  ];

  const blocks: MonthlyBlock[] = data?.blocks ?? [];

  return (
    <Page>
      <PageHeader
        title="月度运营报告"
        description="招生、报名与收款、退费、成本支出、课消与教师课时按月汇总，并给出上月对比；未定稿月份按当前业务事实实时计算。"
        actions={
          <>
            {data && !finalized && canFinalize ? (
              <Button
                type="primary"
                loading={busy}
                disabled={report.isFetching}
                onClick={confirmFinalize}
              >
                定稿本月报告
              </Button>
            ) : null}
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
        <FilterField label="报告月份">
          <Input
            aria-label="报告月份"
            type="month"
            value={period}
            onChange={(event) => setPeriod(event.target.value)}
          />
        </FilterField>
        {data ? (
          <StatusTag tone={finalized ? "ok" : "warn"}>
            {finalized ? "已定稿" : "实时计算"}
          </StatusTag>
        ) : null}
        {data?.finalizedAt ? (
          <Typography.Text type="secondary">
            定稿于 {formatTime(data.finalizedAt)}（北京时间）
            {data.finalizedByName ? " · " + data.finalizedByName : ""}
          </Typography.Text>
        ) : null}
      </FilterBar>
      <QueryContent
        invalid={ready ? undefined : "请选择报告月份"}
        error={report.error}
        loading={report.isPending}
        onRetry={() => void report.refetch()}
      >
        {" "}
        <StatStrip
          items={[
            {
              label: "转学员",
              value: metricText(data, "ADMISSIONS", "converted"),
            },
            {
              label: "实收金额",
              value: metricText(data, "ENROLLMENT", "receiptAmount"),
            },
            {
              label: "退款金额",
              value: metricText(data, "REFUND", "refundAmount"),
            },
            {
              label: "课消金额",
              value: metricText(data, "CONSUMPTION", "consumptionAmount"),
            },
          ]}
        />
        {data?.note ? (
          <Typography.Text type="secondary">{data.note}</Typography.Text>
        ) : null}
        {blocks.length === 0 ? (
          <Panel>
            <Typography.Text type="secondary">
              该月没有可展示的运营指标。
            </Typography.Text>
          </Panel>
        ) : (
          blocks.map((block) => (
            <Panel
              key={block.key}
              ariaLabel={block.label}
              head={<strong>{block.label}</strong>}
              footer={
                block.note ? (
                  <Typography.Text type="secondary">
                    {block.note}
                  </Typography.Text>
                ) : undefined
              }
            >
              <Table<MonthlyMetric>
                rowKey={(metric) => metric.key ?? metric.label ?? ""}
                size="small"
                loading={report.isFetching}
                dataSource={block.metrics ?? []}
                pagination={false}
                scroll={{ x: 720 }}
                columns={metricColumns}
              />
            </Panel>
          ))
        )}
      </QueryContent>
    </Page>
  );
}
