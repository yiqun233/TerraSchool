import { financeAmount } from "../finance/financeDisplay";
import { csrf } from "../../shared/http";
import { Popconfirm } from "antd";
import { FinanceDateRange } from "../finance/FinanceDateRange";
import { useSchoolId } from "../../app/school";
import { useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  Input,
  Modal,
  Tabs,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import type { TableColumnsType } from "antd";
import {
  Page,
  PageHeader,
  PageState,
  LoadingBlock,
  Panel,
  StatStrip,
  Toolbar,
} from "../../shared/ui/Page";
import { PersistentCsvExportButton } from "../shared/PersistentCsvExportButton";
import { useSession } from "../../app/session";
import styles from "./reports.module.css";

type Metrics = {
  registeredCount: number;
  enrolledCount: number;
  receiptCount: number;
  receiptAmount: string;
  refundCount: number;
  refundAmount: string;
  lessonCount: number;
  consumptionHours: string;
  consumptionAmount: string;
  attendanceCount: number;
  presentCount: number;
  partialCount: number;
  absentCount: number;
  leaveCount: number;
  activeStudentCount: number;
};

type CampusOption = { id: string; name: string };
type SchoolOption = { id: string; name: string; campuses: CampusOption[] };
type ReportScope = { schools: SchoolOption[] };

type DailyOperations = {
  schoolId: string;
  schoolName: string;
  from: string;
  to: string;
  rows: { day: string; metrics: Metrics }[];
  campuses: {
    campusId?: string | null;
    campusName: string;
    metrics: Metrics;
  }[];
  totals: Metrics;
};

type BusinessSummary = {
  schoolId: string;
  schoolName: string;
  from: string;
  to: string;
  groupBy: string;
  module: string;
  metrics: string[];
  rows: { groupKey: string; groupLabel: string; metrics: Metrics }[];
  totals: Metrics;
};

type MetricDetails = {
  metric: string;
  groupKey: string;
  page: number;
  size: number;
  total: number;
  rows: {
    occurredOn: string;
    studentNo: string;
    studentName: string;
    className: string;
    description: string;
    amount: string;
    quantity: number;
  }[];
};

type AcademicClass = {
  classId: string;
  className: string;
  status: string;
  statusLabel: string;
  teacherName: string;
  lessonCount: number;
  attendanceRate: string;
  studentCount: number;
  totalHours: string;
  consumedHours: string;
  hoursBalance: string;
  totalAmount: string;
  consumedAmount: string;
  amountBalance: string;
};

type AcademicOverview = {
  classCount: number;
  classStatusCounts: { status: string; label: string; count: number }[];
  lessonCount: number;
  closedLessonCount: number;
  attendanceCount: number;
  presentCount: number;
  partialCount: number;
  absentCount: number;
  leaveCount: number;
  attendanceRate: string;
  activeStudentCount: number;
  activeEnrollmentCount: number;
  totalAmount: string;
  consumedAmount: string;
  amountBalance: string;
  totalHours: string;
  consumedHours: string;
  hoursBalance: string;
  withdrawnCount: number;
  transferredCount: number;
  classes: AcademicClass[];
};

type AttendanceRow = {
  period: string;
  className: string;
  teacherName: string;
  campusName: string;
  lessonCount: number;
  enrollmentCount: number;
  presentCount: number;
  partialCount: number;
  absentCount: number;
  leaveCount: number;
  attendanceRate: string;
};

type Attendance = {
  schoolId: string;
  from: string;
  to: string;
  asOf: string;
  lessonCount: number;
  enrollmentCount: number;
  presentCount: number;
  partialCount: number;
  absentCount: number;
  leaveCount: number;
  attendanceRate: string;
  rows: AttendanceRow[];
};

type RoomSlot = {
  startsAt: string;
  endsAt: string;
  className: string;
  teacherName: string;
  topic: string;
  status: string;
};

type RoomRow = {
  roomId: string;
  roomName: string;
  capacity?: number | null;
  lessonCount: number;
  busyHours: string;
  slots: RoomSlot[];
};

type RoomSchedule = {
  schoolId: string;
  schoolName: string;
  from: string;
  to: string;
  campusNames: string[];
  days: { day: string; campusName: string; rooms: RoomRow[] }[];
};

type SummaryRowView = {
  groupKey: string;
  groupLabel: string;
  metrics: Metrics;
};

type ColumnOption = { key: string; label: string; kind: string };
type TemplateColumn = {
  key: string;
  label: string;
  visible: boolean;
  order: number;
};
type ColumnTemplate = {
  schoolId: string;
  reportKey: string;
  reportName: string;
  options: ColumnOption[];
  columns: TemplateColumn[];
  updatedAt?: string | null;
};

const TABS = [
  { value: "daily", label: "每日运营概况" },
  { value: "summary", label: "经营汇总表" },
  { value: "academic", label: "教务综合" },
  { value: "attendance", label: "考勤统计" },
  { value: "room", label: "教室安排" },
  { value: "templates", label: "列模板" },
] as const;

type TabKey = (typeof TABS)[number]["value"];

const GROUPS = [
  { value: "SCHOOL", label: "按学校" },
  { value: "CAMPUS", label: "按校区" },
  { value: "MONTH", label: "按月" },
  { value: "DAY", label: "按日" },
];

const MODULES = [
  { value: "", label: "全部指标" },
  { value: "ADMISSION", label: "招生" },
  { value: "TEACHING", label: "教务" },
  { value: "FINANCE", label: "财务" },
];

const METRIC_LABEL: Record<string, string> = {
  registeredCount: "登记",
  enrolledCount: "报名",
  receiptCount: "收款笔数",
  receiptAmount: "收款金额",
  refundCount: "退费笔数",
  refundAmount: "退费金额",
  lessonCount: "课次",
  consumptionHours: "耗课课时",
  consumptionAmount: "耗课金额",
  attendanceCount: "考勤记录",
  presentCount: "出勤",
  partialCount: "部分出勤",
  absentCount: "缺勤",
  leaveCount: "请假",
  activeStudentCount: "在读学员",
};

const METRIC_ORDER = Object.keys(METRIC_LABEL);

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

function metricCell(value: string | number) {
  return <span className="ts-numeric">{value}</span>;
}

function metricColumns<T extends { metrics: Metrics }>(
  metricKeys: string[],
): TableColumnsType<T> {
  return metricKeys
    .filter((key) => METRIC_LABEL[key])
    .map((key) => ({
      title: METRIC_LABEL[key],
      key,
      align: "right" as const,
      render: (_: unknown, row: T) =>
        metricCell(
          key.endsWith("Amount")
            ? financeAmount(row.metrics[key as keyof Metrics])
            : row.metrics[key as keyof Metrics],
        ),
    }));
}

async function readJson<T>(
  path: string,
  onUnauthorized: () => void,
): Promise<T> {
  const response = await fetch(path, { credentials: "same-origin" });
  if (response.status === 401) {
    onUnauthorized();
    throw new Error("登录已失效，请重新登录");
  }
  if (response.status === 403) throw new Error("当前账号没有统计报表权限");
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as {
      detail?: string;
    } | null;
    throw new Error(problem?.detail ?? "无法读取报表数据");
  }
  return (await response.json()) as T;
}

/**
 * 统计报表：六项 P0 报表共用「学校/校区 × 日期段 + 七项指标」口径。
 *
 * <p>每张报表都带持久导出（CSV/XLSX/PDF），导出条件随任务快照保存；列模板由 K22-01 统一维护。
 * 教室安排提供 A4 打印版式，打印时只保留课表区域。
 */
export function ReportsPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const [tab, setTab] = useState<TabKey>("daily");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [range, setRange] = useState(monthRange);
  const [campusId, setCampusId] = useState<string>();
  const [groupBy, setGroupBy] = useState("SCHOOL");
  const [module, setModule] = useState("");
  const [asOf, setAsOf] = useState("");
  const [teacherName, setTeacherName] = useState("");
  const [roomCampuses, setRoomCampuses] = useState<string[]>([]);
  const [drill, setDrill] = useState<{
    metric: string;
    groupKey: string;
    page: number;
  }>();
  const [templateKey, setTemplateKey] = useState("DAILY");
  const [edited, setEdited] = useState<TemplateColumn[]>();
  const [feedback, setFeedback] = useState<{
    type: "error" | "success";
    text: string;
  }>();
  const [saving, setSaving] = useState(false);

  const capabilities = useQuery({
    queryKey: ["report-capabilities"],
    queryFn: () =>
      readJson<ReportScope>("/api/reports/capabilities", onUnauthorized),
  });

  const schools = capabilities.data?.schools ?? [];
  const school = schoolId
    ? schools.find((item) => item.id === schoolId)
    : schools[0];
  const current = school?.id;
  const campusOptions = school?.campuses ?? [];
  const validRange = !!range.from && !!range.to && range.from <= range.to;

  const baseQuery = {
    schoolId: current ?? "",
    from: range.from,
    to: range.to,
  };

  const daily = useQuery({
    queryKey: ["report-daily", current, range.from, range.to, campusId],
    enabled: tab === "daily" && !!current && validRange,
    queryFn: () => {
      const query = new URLSearchParams({ ...baseQuery });
      if (campusId) query.set("campusId", campusId);
      return readJson<DailyOperations>(
        "/api/reports/daily?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const summary = useQuery({
    queryKey: [
      "report-summary",
      current,
      range.from,
      range.to,
      groupBy,
      module,
    ],
    enabled: tab === "summary" && !!current && validRange,
    queryFn: () => {
      const query = new URLSearchParams({ ...baseQuery, groupBy, module });
      return readJson<BusinessSummary>(
        "/api/reports/summary?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const details = useQuery({
    queryKey: [
      "report-summary-details",
      current,
      range.from,
      range.to,
      groupBy,
      drill?.metric,
      drill?.groupKey,
      drill?.page,
    ],
    enabled: !!current && !!drill && validRange,
    queryFn: () => {
      const query = new URLSearchParams({
        ...baseQuery,
        groupBy,
        groupKey: drill!.groupKey,
        metric: drill!.metric,
        page: String(drill!.page),
        size: "20",
      });
      return readJson<MetricDetails>(
        "/api/reports/summary/details?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const academic = useQuery({
    queryKey: ["report-academic", current, range.from, range.to, campusId],
    enabled: tab === "academic" && !!current && validRange,
    queryFn: () => {
      const query = new URLSearchParams({ ...baseQuery });
      if (campusId) query.set("campusId", campusId);
      return readJson<AcademicOverview>(
        "/api/reports/academic?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const attendance = useQuery({
    queryKey: [
      "report-attendance",
      current,
      range.from,
      range.to,
      campusId,
      asOf,
      teacherName,
    ],
    enabled: tab === "attendance" && !!current && validRange,
    queryFn: () => {
      const query = new URLSearchParams({ ...baseQuery });
      if (campusId) query.set("campusId", campusId);
      if (asOf) query.set("asOf", asOf);
      if (teacherName) query.set("teacherName", teacherName);
      return readJson<Attendance>(
        "/api/reports/attendance?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const room = useQuery({
    queryKey: [
      "report-room",
      current,
      range.from,
      range.to,
      roomCampuses.join(","),
    ],
    enabled: tab === "room" && !!current && validRange,
    queryFn: () => {
      const query = new URLSearchParams({ ...baseQuery });
      for (const id of roomCampuses) query.append("campusIds", id);
      return readJson<RoomSchedule>(
        "/api/reports/room?" + query.toString(),
        onUnauthorized,
      );
    },
  });

  const template = useQuery({
    queryKey: ["report-template", current, templateKey],
    enabled: tab === "templates" && !!current,
    queryFn: async () => {
      const query = new URLSearchParams({ schoolId: current! });
      const view = await readJson<ColumnTemplate>(
        "/api/reports/templates/" + templateKey + "?" + query.toString(),
        onUnauthorized,
      );

      return view;
    },
  });

  const draft = edited ?? template.data?.columns ?? [];
  function setDraft(change: (list: TemplateColumn[]) => TemplateColumn[]) {
    setEdited((prev) => change(prev ?? template.data?.columns ?? []));
  }
  const active = {
    daily,
    summary,
    academic,
    attendance,
    room,
    templates: template,
  }[tab];
  const reportParams = useMemo(
    () =>
      JSON.stringify({
        ...(["daily", "academic", "attendance"].includes(tab) && campusId
          ? { campusId }
          : {}),
        ...(tab === "attendance" && asOf ? { asOf } : {}),
        ...(tab === "attendance" && teacherName ? { teacherName } : {}),
        ...(tab === "summary" ? { groupBy } : {}),
      }),
    [tab, campusId, asOf, teacherName, groupBy],
  );
  const canExport = !!permissions?.grantedActions?.includes("REPORT_EXPORT");
  const canMaintain = !!permissions?.grantedActions?.includes(
    "REPORT_TEMPLATE_MAINTAIN",
  );

  function exportButton(exportType: string) {
    if (!canExport || !current || !validRange) return null;
    if (!active.isSuccess || active.isFetching) return null;
    return (
      <PersistentCsvExportButton
        exportType={exportType as never}
        schoolId={current}
        from={range.from}
        to={range.to}
        reportParams={reportParams}
        onUnauthorized={onUnauthorized}
      />
    );
  }

  async function writeTemplate(reset: boolean) {
    if (
      !current ||
      !canMaintain ||
      !template.isSuccess ||
      saving ||
      template.isFetching
    )
      return;
    setSaving(true);
    setFeedback(undefined);
    try {
      const token = await csrf();
      const response = await fetch(
        "/api/reports/templates/" +
          templateKey +
          "?schoolId=" +
          encodeURIComponent(current),
        {
          method: reset ? "DELETE" : "PUT",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: reset ? undefined : JSON.stringify({ columns: draft }),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setFeedback({
          type: "error",
          text: reset
            ? "恢复默认模板失败，请核对权限后重试。"
            : "保存模板失败，请核对列配置及权限。",
        });
        return;
      }
      setEdited(undefined);
      await template.refetch();
      setFeedback({
        type: "success",
        text: reset ? "已恢复默认模板" : "列模板已保存",
      });
    } catch {
      setFeedback({ type: "error", text: "请求未完成，请刷新核对模板。" });
    } finally {
      setSaving(false);
    }
  }
  if (capabilities.error)
    return (
      <PageState
        title="统计报表"
        description="正在确认当前账号的报表范围。"
        stateTitle="无法读取报表范围"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState title="统计报表" description="正在读取报表范围。" loading />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="统计报表"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，报表才会可用。"
      />
    );

  const campusSelect = (
    <Select
      aria-label="校区"
      allowClear
      placeholder="全部校区"
      style={{ width: 180 }}
      value={campusId}
      options={campusOptions.map((item) => ({
        value: item.id,
        label: item.name,
      }))}
      onChange={(value) => {
        setCampusId(value);
        setDrill(undefined);
      }}
    />
  );

  return (
    <Page>
      <PageHeader
        title="统计报表"
        description="按学校和日期查看招生、财务及教务数据。统计日期以北京时间为准。"
        actions={
          <Space wrap>
            <Button
              onClick={() => void active.refetch()}
              disabled={
                saving || (tab === "templates" ? !!edited : !validRange)
              }
              loading={active.isFetching}
            >
              刷新报表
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
              setCampusId(undefined);
              setRoomCampuses([]);
              setEdited(undefined);
              setFeedback(undefined);
              setDrill(undefined);
            }}
          />
        )}
        {tab !== "templates" && (
          <FinanceDateRange
            range={range}
            onChange={(next) => {
              setDrill(undefined);
              setRange(next);
            }}
          />
        )}
      </Toolbar>
      <Tabs
        activeKey={tab}
        items={TABS.map((item) => ({
          key: item.value,
          label: item.label,
          disabled: saving,
        }))}
        onChange={(key) => {
          setTab(key as TabKey);
          setDrill(undefined);
        }}
      />
      {tab !== "templates" && !validRange ? (
        <Alert type="warning" showIcon title="请选择有效的起止日期" />
      ) : null}

      {tab === "daily" ? (
        <Panel
          ariaLabel="每日运营概况"
          head={<Typography.Title level={4}>每日运营概况</Typography.Title>}
          headEnd={
            <Space wrap>
              {campusSelect}
              {exportButton("REPORT_DAILY")}
            </Space>
          }
        >
          {daily.error ? (
            <Alert
              type="error"
              showIcon
              action={
                <Button onClick={() => void daily.refetch()}>重试</Button>
              }
              title={daily.error.message}
            />
          ) : null}
          {daily.isLoading && <LoadingBlock>正在加载报表…</LoadingBlock>}
          {daily.isSuccess && (
            <>
              <StatStrip
                items={[
                  {
                    label: "报名",
                    value: daily.data?.totals.enrolledCount ?? 0,
                  },
                  {
                    label: "收款金额",
                    value: financeAmount(daily.data?.totals.receiptAmount),
                  },
                  {
                    label: "退费金额",
                    value: financeAmount(daily.data?.totals.refundAmount),
                  },
                  { label: "课次", value: daily.data?.totals.lessonCount ?? 0 },
                  {
                    label: "耗课课时",
                    value: daily.data?.totals.consumptionHours ?? "0.0",
                  },
                  {
                    label: "在读学员",
                    value: daily.data?.totals.activeStudentCount ?? 0,
                  },
                ]}
              />
              <Table<{ day: string; metrics: Metrics }>
                rowKey={(row) => row.day}
                size="small"
                loading={daily.isFetching}
                dataSource={daily.data?.rows ?? []}
                pagination={false}
                scroll={{ x: 1200 }}
                columns={[
                  {
                    title: "日期",
                    dataIndex: "day",
                    fixed: "left",
                    width: 120,
                  },
                  ...metricColumns<{ day: string; metrics: Metrics }>(
                    METRIC_ORDER,
                  ),
                ]}
              />
              <Typography.Title level={5}>区间内各校区合计</Typography.Title>
              <Table<{ campusName: string; metrics: Metrics }>
                rowKey={(row) => row.campusName}
                size="small"
                dataSource={daily.data?.campuses ?? []}
                pagination={false}
                scroll={{ x: 1200 }}
                columns={[
                  {
                    title: "校区",
                    dataIndex: "campusName",
                    fixed: "left",
                    width: 160,
                  },
                  ...metricColumns<{ campusName: string; metrics: Metrics }>(
                    METRIC_ORDER,
                  ),
                ]}
              />
            </>
          )}
        </Panel>
      ) : null}

      {tab === "summary" ? (
        <Panel
          ariaLabel="多维经营汇总表"
          head={<Typography.Title level={4}>多维经营汇总表</Typography.Title>}
          headEnd={
            <Space wrap>
              <Select
                aria-label="分组维度"
                style={{ width: 140 }}
                value={groupBy}
                options={GROUPS}
                onChange={(value) => {
                  setGroupBy(value);
                  setDrill(undefined);
                }}
              />
              <Select
                aria-label="指标模块"
                style={{ width: 140 }}
                value={module}
                options={MODULES}
                onChange={(value) => {
                  setModule(value);
                  setDrill(undefined);
                }}
              />
              {canExport && module && (
                <Typography.Text type="secondary">
                  导出包含全部指标。
                </Typography.Text>
              )}
              {exportButton("REPORT_SUMMARY")}
            </Space>
          }
        >
          {summary.error ? (
            <Alert
              type="error"
              showIcon
              action={
                <Button onClick={() => void summary.refetch()}>重试</Button>
              }
              title={summary.error.message}
            />
          ) : null}
          {summary.isLoading && <LoadingBlock>正在加载报表…</LoadingBlock>}
          {summary.isSuccess && (
            <>
              <StatStrip
                items={[
                  { label: "分组数", value: summary.data?.rows.length ?? 0 },
                  {
                    label: "报名",
                    value: summary.data?.totals.enrolledCount ?? 0,
                  },
                  {
                    label: "收款金额",
                    value: financeAmount(summary.data?.totals.receiptAmount),
                  },
                  {
                    label: "课次",
                    value: summary.data?.totals.lessonCount ?? 0,
                  },
                ]}
              />
              <Table<{ groupKey: string; groupLabel: string; metrics: Metrics }>
                rowKey={(row) => row.groupKey || "全部"}
                size="small"
                loading={summary.isFetching}
                dataSource={summary.data?.rows ?? []}
                pagination={false}
                scroll={{ x: 1400 }}
                columns={[
                  {
                    title: "分组",
                    dataIndex: "groupLabel",
                    fixed: "left",
                    width: 180,
                  },
                  ...metricColumns<SummaryRowView>(
                    summary.data?.metrics ?? METRIC_ORDER,
                  ),
                  {
                    title: "下钻",
                    key: "drill",
                    width: 160,
                    render: (_: unknown, row: { groupKey: string }) => (
                      <Space wrap>
                        <Select
                          size="small"
                          placeholder="选择指标"
                          style={{ width: 110 }}
                          options={(summary.data?.metrics ?? METRIC_ORDER)
                            .filter((key) => METRIC_LABEL[key])
                            .map((key) => ({
                              value: key,
                              label: METRIC_LABEL[key],
                            }))}
                          onChange={(metric) =>
                            setDrill({
                              metric,
                              groupKey: row.groupKey,
                              page: 1,
                            })
                          }
                        />
                      </Space>
                    ),
                  },
                ]}
              />
            </>
          )}
        </Panel>
      ) : null}

      {tab === "academic" ? (
        <Panel
          ariaLabel="教务综合情况"
          head={<Typography.Title level={4}>教务综合情况</Typography.Title>}
          headEnd={
            <Space wrap>
              {campusSelect}
              {exportButton("REPORT_ACADEMIC")}
            </Space>
          }
        >
          {academic.error ? (
            <Alert
              type="error"
              showIcon
              action={
                <Button onClick={() => void academic.refetch()}>重试</Button>
              }
              title={academic.error.message}
            />
          ) : null}
          {academic.isLoading && <LoadingBlock>正在加载报表…</LoadingBlock>}
          {academic.isSuccess && (
            <>
              <StatStrip
                items={[
                  { label: "班级", value: academic.data?.classCount ?? 0 },
                  { label: "课次", value: academic.data?.lessonCount ?? 0 },
                  {
                    label: "出勤率",
                    value: academic.data?.attendanceRate ?? "0.0%",
                  },
                  { label: "退班", value: academic.data?.withdrawnCount ?? 0 },
                  {
                    label: "转班",
                    value: academic.data?.transferredCount ?? 0,
                  },
                  {
                    label: "课时余量",
                    value: academic.data?.hoursBalance ?? "0.0",
                  },
                  {
                    label: "金额余量",
                    value: academic.data?.amountBalance ?? "0.00",
                  },
                ]}
              />
              <Typography.Title level={5}>班级状态分布</Typography.Title>
              <Table<{ status: string; label: string; count: number }>
                rowKey={(row) => row.status}
                size="small"
                pagination={false}
                dataSource={academic.data?.classStatusCounts ?? []}
                columns={[
                  { title: "状态", dataIndex: "label", width: 160 },
                  { title: "班级数", dataIndex: "count", align: "right" },
                ]}
              />
              <Typography.Title level={5}>班级明细</Typography.Title>
              <Table<AcademicClass>
                rowKey={(row) => row.classId}
                size="small"
                loading={academic.isFetching}
                dataSource={academic.data?.classes ?? []}
                pagination={false}
                scroll={{ x: 1200 }}
                columns={[
                  {
                    title: "班级",
                    dataIndex: "className",
                    fixed: "left",
                    width: 200,
                  },
                  {
                    title: "状态",
                    dataIndex: "statusLabel",
                    width: 100,
                    render: (value: string) => <Tag>{value}</Tag>,
                  },
                  { title: "教师", dataIndex: "teacherName", width: 120 },
                  {
                    title: "课次",
                    dataIndex: "lessonCount",
                    align: "right",
                    width: 90,
                  },
                  {
                    title: "出勤率",
                    dataIndex: "attendanceRate",
                    align: "right",
                    width: 100,
                  },
                  {
                    title: "学员",
                    dataIndex: "studentCount",
                    align: "right",
                    width: 90,
                  },
                  {
                    title: "总课时",
                    dataIndex: "totalHours",
                    align: "right",
                    width: 110,
                  },
                  {
                    title: "已耗课时",
                    dataIndex: "consumedHours",
                    align: "right",
                    width: 110,
                  },
                  {
                    title: "课时余量",
                    dataIndex: "hoursBalance",
                    align: "right",
                    width: 110,
                  },
                  {
                    title: "总金额",
                    dataIndex: "totalAmount",
                    align: "right",
                    width: 130,
                  },
                  {
                    title: "已耗金额",
                    dataIndex: "consumedAmount",
                    align: "right",
                    width: 130,
                  },
                  {
                    title: "金额余量",
                    dataIndex: "amountBalance",
                    align: "right",
                    width: 130,
                  },
                ]}
              />
            </>
          )}
        </Panel>
      ) : null}

      {tab === "attendance" ? (
        <Panel
          ariaLabel="上课与考勤统计"
          head={
            <Typography.Title level={4}>
              上课 / 签到 / 缺勤统计
            </Typography.Title>
          }
          headEnd={
            <Space wrap>
              {campusSelect}
              <Input
                aria-label="统计截止点"
                type="date"
                placeholder="统计截止点"
                value={asOf}
                onChange={(event) => setAsOf(event.target.value)}
              />
              <Input
                aria-label="教师姓名"
                placeholder="教师姓名"
                value={teacherName}
                onChange={(event) => setTeacherName(event.target.value)}
              />
              {exportButton("REPORT_ATTENDANCE")}
            </Space>
          }
        >
          {attendance.error ? (
            <Alert
              type="error"
              showIcon
              action={
                <Button onClick={() => void attendance.refetch()}>重试</Button>
              }
              title={attendance.error.message}
            />
          ) : null}
          {attendance.isLoading && <LoadingBlock>正在加载报表…</LoadingBlock>}
          {attendance.isSuccess && (
            <>
              <StatStrip
                items={[
                  { label: "课次", value: attendance.data?.lessonCount ?? 0 },
                  {
                    label: "应到人次",
                    value: attendance.data?.enrollmentCount ?? 0,
                  },
                  { label: "出勤", value: attendance.data?.presentCount ?? 0 },
                  { label: "缺勤", value: attendance.data?.absentCount ?? 0 },
                  { label: "请假", value: attendance.data?.leaveCount ?? 0 },
                  {
                    label: "出勤率",
                    value: attendance.data?.attendanceRate ?? "0.0%",
                  },
                  {
                    label: "统计截止点",
                    value: attendance.data?.asOf ?? (asOf || "-"),
                  },
                ]}
              />
              <Table<AttendanceRow>
                rowKey={(row) =>
                  row.period + "|" + row.className + "|" + row.teacherName
                }
                size="small"
                loading={attendance.isFetching}
                dataSource={attendance.data?.rows ?? []}
                pagination={false}
                scroll={{ x: 1200 }}
                columns={[
                  {
                    title: "时段",
                    dataIndex: "period",
                    fixed: "left",
                    width: 120,
                  },
                  { title: "班级", dataIndex: "className", width: 200 },
                  { title: "教师", dataIndex: "teacherName", width: 120 },
                  { title: "校区", dataIndex: "campusName", width: 140 },
                  {
                    title: "课次",
                    dataIndex: "lessonCount",
                    align: "right",
                    width: 90,
                  },
                  {
                    title: "应到",
                    dataIndex: "enrollmentCount",
                    align: "right",
                    width: 90,
                  },
                  {
                    title: "出勤",
                    dataIndex: "presentCount",
                    align: "right",
                    width: 90,
                  },
                  {
                    title: "部分",
                    dataIndex: "partialCount",
                    align: "right",
                    width: 90,
                  },
                  {
                    title: "缺勤",
                    dataIndex: "absentCount",
                    align: "right",
                    width: 90,
                  },
                  {
                    title: "请假",
                    dataIndex: "leaveCount",
                    align: "right",
                    width: 90,
                  },
                  {
                    title: "出勤率",
                    dataIndex: "attendanceRate",
                    align: "right",
                    width: 100,
                  },
                ]}
              />
            </>
          )}
        </Panel>
      ) : null}

      {tab === "room" ? (
        <Panel
          ariaLabel="教室每日安排表"
          head={<Typography.Title level={4}>教室每日安排表</Typography.Title>}
          headEnd={
            <Space wrap>
              <Select
                aria-label="校區组合"
                mode="multiple"
                allowClear
                placeholder="全部校区（可跨区组合）"
                style={{ minWidth: 220 }}
                value={roomCampuses}
                options={campusOptions.map((item) => ({
                  value: item.id,
                  label: item.name,
                }))}
                onChange={(value) => setRoomCampuses(value)}
              />
              <Button
                disabled={!room.isSuccess || room.isFetching}
                onClick={() => window.print()}
              >
                打印（A4）
              </Button>
              {canExport && roomCampuses.length > 0 ? (
                <Typography.Text type="secondary">
                  导出仅支持全校，请清空校区筛选后导出。可打印当前筛选结果。
                </Typography.Text>
              ) : (
                exportButton("REPORT_ROOM")
              )}
            </Space>
          }
        >
          {room.error ? (
            <Alert
              type="error"
              showIcon
              action={<Button onClick={() => void room.refetch()}>重试</Button>}
              title={room.error.message}
            />
          ) : null}
          {room.isLoading && <LoadingBlock>正在加载教室安排…</LoadingBlock>}
          {room.isSuccess && (
            <div className={styles.printArea}>
              <Typography.Paragraph type="secondary">
                共 {(room.data?.days ?? []).length}{" "}
                个日期段；打印版式按校区、日期、教室顺序排列，A4 纵向。
              </Typography.Paragraph>
              {(room.data?.days ?? []).map((day) => (
                <section
                  key={day.day + day.campusName}
                  className={styles.dayBlock}
                >
                  <Typography.Title level={5}>
                    {day.day} · {day.campusName}
                  </Typography.Title>
                  <Table<RoomRow>
                    rowKey={(row) => row.roomId + day.day}
                    size="small"
                    pagination={false}
                    dataSource={day.rooms}
                    expandable={{
                      expandedRowRender: (row) => (
                        <Table<RoomSlot>
                          rowKey={(slot) =>
                            row.roomId + slot.startsAt + slot.className
                          }
                          size="small"
                          pagination={false}
                          dataSource={row.slots}
                          columns={[
                            { title: "开始", dataIndex: "startsAt", width: 90 },
                            { title: "结束", dataIndex: "endsAt", width: 90 },
                            {
                              title: "班级",
                              dataIndex: "className",
                              width: 200,
                            },
                            {
                              title: "教师",
                              dataIndex: "teacherName",
                              width: 120,
                            },
                            { title: "主题", dataIndex: "topic", width: 220 },
                            { title: "状态", dataIndex: "status", width: 100 },
                          ]}
                        />
                      ),
                    }}
                    columns={[
                      { title: "教室", dataIndex: "roomName", width: 200 },
                      {
                        title: "容量",
                        dataIndex: "capacity",
                        align: "right",
                        width: 90,
                      },
                      {
                        title: "课次",
                        dataIndex: "lessonCount",
                        align: "right",
                        width: 90,
                      },
                      {
                        title: "占用课时",
                        dataIndex: "busyHours",
                        align: "right",
                        width: 120,
                      },
                    ]}
                  />
                </section>
              ))}
            </div>
          )}
        </Panel>
      ) : null}

      {tab === "templates" ? (
        <Panel
          ariaLabel="报表列模板"
          head={<Typography.Title level={4}>各校报表列模板</Typography.Title>}
          headEnd={
            <Space wrap>
              <Select
                aria-label="报表"
                style={{ width: 190 }}
                value={templateKey}
                options={[
                  { value: "DAILY", label: "每日运营概况" },
                  { value: "SUMMARY", label: "经营汇总表" },
                  { value: "ACADEMIC", label: "教务综合情况" },
                  { value: "ATTENDANCE", label: "考勤统计" },
                  { value: "ROOM", label: "教室每日安排" },
                ]}
                disabled={saving}
                onChange={(value) => {
                  setEdited(undefined);
                  setFeedback(undefined);
                  setTemplateKey(value);
                }}
              />
              <Button
                type="primary"
                disabled={
                  !canMaintain ||
                  !draft.length ||
                  !template.isSuccess ||
                  template.isFetching
                }
                loading={saving}
                onClick={() => void writeTemplate(false)}
              >
                保存模板
              </Button>
              <Popconfirm
                title="恢复默认列模板？"
                description="当前学校所选报表的自定义列、别名和排序将被替换。"
                okText="确认恢复"
                cancelText="取消"
                onConfirm={() => writeTemplate(true)}
              >
                <Button
                  disabled={
                    !canMaintain ||
                    saving ||
                    !template.isSuccess ||
                    template.isFetching
                  }
                >
                  恢复默认
                </Button>
              </Popconfirm>{" "}
            </Space>
          }
        >
          {feedback && <Alert type={feedback.type} title={feedback.text} />}
          {template.error ? (
            <Alert
              type="error"
              showIcon
              action={
                <Button onClick={() => void template.refetch()}>重试</Button>
              }
              title={template.error.message}
            />
          ) : null}
          <Typography.Paragraph type="secondary">
            列模板按学校保存：勾选可见列、修改表头别名、调整顺序；导出与预览都会使用同一套列配置。
          </Typography.Paragraph>
          {!template.error && (
            <Table<TemplateColumn>
              scroll={{ x: 680 }}
              rowKey={(row) => row.key}
              size="small"
              pagination={false}
              loading={template.isFetching}
              dataSource={draft}
              columns={[
                {
                  title: "可见",
                  key: "visible",
                  width: 70,
                  render: (_: unknown, row: TemplateColumn, index: number) => (
                    <Checkbox
                      disabled={!canMaintain || saving}
                      checked={row.visible}
                      aria-label={"可见 " + row.key}
                      onChange={(event) =>
                        setDraft((list) =>
                          list.map((item, at) =>
                            at === index
                              ? { ...item, visible: event.target.checked }
                              : item,
                          ),
                        )
                      }
                    />
                  ),
                },
                { title: "列", dataIndex: "key", width: 200 },
                {
                  title: "表头别名",
                  key: "label",
                  render: (_: unknown, row: TemplateColumn, index: number) => (
                    <Input
                      disabled={!canMaintain || saving}
                      aria-label={"别名 " + row.key}
                      value={row.label}
                      onChange={(event) =>
                        setDraft((list) =>
                          list.map((item, at) =>
                            at === index
                              ? { ...item, label: event.target.value }
                              : item,
                          ),
                        )
                      }
                    />
                  ),
                },
                {
                  title: "顺序",
                  key: "order",
                  width: 200,
                  render: (_: unknown, _row: TemplateColumn, index: number) => (
                    <Space wrap>
                      <Button
                        size="small"
                        disabled={!canMaintain || saving || index === 0}
                        onClick={() =>
                          setDraft((list) => {
                            const next = [...list];
                            [next[index - 1], next[index]] = [
                              next[index],
                              next[index - 1],
                            ];
                            return next.map((item, at) => ({
                              ...item,
                              order: at,
                            }));
                          })
                        }
                      >
                        上移
                      </Button>
                      <Button
                        size="small"
                        disabled={
                          !canMaintain || saving || index === draft.length - 1
                        }
                        onClick={() =>
                          setDraft((list) => {
                            const next = [...list];
                            [next[index], next[index + 1]] = [
                              next[index + 1],
                              next[index],
                            ];
                            return next.map((item, at) => ({
                              ...item,
                              order: at,
                            }));
                          })
                        }
                      >
                        下移
                      </Button>
                    </Space>
                  ),
                },
              ]}
            />
          )}
        </Panel>
      ) : null}

      <Modal
        open={!!drill}
        width={960}
        title={
          "下钻明细：" +
          (drill ? (METRIC_LABEL[drill.metric] ?? drill.metric) : "") +
          (drill?.groupKey ? " · " + drill.groupKey : "")
        }
        footer={<Button onClick={() => setDrill(undefined)}>关闭</Button>}
        onCancel={() => setDrill(undefined)}
      >
        {details.error ? (
          <Alert
            type="error"
            showIcon
            action={
              <Button onClick={() => void details.refetch()}>重试</Button>
            }
            title={details.error.message}
          />
        ) : null}
        {!details.error && (
          <Table
            scroll={{ x: 900 }}
            rowKey={(row) =>
              row.occurredOn + row.studentNo + row.className + row.description
            }
            size="small"
            loading={details.isFetching}
            dataSource={details.data?.rows ?? []}
            pagination={{
              current: drill?.page ?? 1,
              pageSize: 20,
              total: details.data?.total ?? 0,
              onChange: (page) =>
                setDrill((current) =>
                  current ? { ...current, page } : current,
                ),
            }}
            columns={[
              { title: "日期", dataIndex: "occurredOn", width: 110 },
              { title: "学员编号", dataIndex: "studentNo", width: 120 },
              { title: "学员", dataIndex: "studentName", width: 120 },
              { title: "班级", dataIndex: "className", width: 180 },
              { title: "说明", dataIndex: "description", width: 220 },
              {
                title: "金额",
                dataIndex: "amount",
                align: "right",
                width: 120,
              },
              {
                title: "数量",
                dataIndex: "quantity",
                align: "right",
                width: 100,
              },
            ]}
          />
        )}
      </Modal>
    </Page>
  );
}
