import { FinanceDateRange } from "../finance/FinanceDateRange";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import type { ColumnsType } from "antd/es/table";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  Input,
  Select,
  Space,
  Table,
  Tabs,
  Typography,
} from "antd";
import { api, downloadCsv } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  Toolbar,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import { LESSON_STATUS } from "./TeachingPanels";
import type { components } from "../../shared/generated/api";

type AchievementReport = components["schemas"]["TeacherAchievementReport"];
type AchievementRow = components["schemas"]["TeacherAchievementRow"];
type WorkloadReport = components["schemas"]["TeacherWorkloadReport"];
type WorkloadRow = components["schemas"]["TeacherWorkloadRow"];
type DailySchedule = components["schemas"]["TeacherDailySchedule"];
type DailyLesson = components["schemas"]["TeacherDailyLesson"];
type TeacherBrief = components["schemas"]["TeacherBrief"];

type TabKey = "achievement" | "workload" | "daily";

function pad(value: number) {
  return String(value).padStart(2, "0");
}

/** 按本地日期取 yyyy-MM-dd：报表口径是校区当天，不能拿 UTC 换算。 */
function dayText(offsetDays = 0) {
  const date = new Date();
  date.setDate(date.getDate() + offsetDays);
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
}

function money(value: string | undefined) {
  return `¥${Number(value ?? 0).toFixed(2)}`;
}

function number(value: string | number | undefined) {
  return Number(value ?? 0);
}

/**
 * 教师报表：教师业绩、工作量与每日安排三张只读报表。
 *
 * <p>统计口径全部在后端：课次只算已发布/已确认/已关闭，出勤率剔除请假，
 * 课消按课次归属教师，请假时长只算已批准区间。页面不再二次加工数字，
 * 只负责筛选与展示，避免同一口径在前后端出现两套实现。
 */
export function TeacherReportWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const canExport =
    permissions?.grantedActions?.includes("TEACHER_REPORT_EXPORT") ?? false;
  const [tab, setTab] = useState<TabKey>("achievement");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [teacherId, setTeacherId] = useState<string>();
  const [from, setFrom] = useState(dayText(-29));
  const [to, setTo] = useState(dayText());
  const [day, setDay] = useState(dayText());
  const [exported, setExported] = useState("");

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
      if (!response.ok || !data) throw new Error("无法读取教师报表权限");
      return data;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const effectiveSchool = schoolId ?? schools[0]?.id;

  const teachers = useQuery({
    queryKey: ["teacher-report-teachers", effectiveSchool],
    enabled: Boolean(effectiveSchool),
    queryFn: async ({ signal }): Promise<TeacherBrief[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/teachers",
        { params: { path: { schoolId: effectiveSchool! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教师列表");
      return data;
    },
  });

  const validRange =
    !!from &&
    !!to &&
    from <= to &&
    Date.parse(to) - Date.parse(from) <= 365 * 86400000;
  const achievement = useQuery({
    queryKey: [
      "teacher-report-achievement",
      effectiveSchool,
      from,
      to,
      teacherId,
    ],
    enabled: tab === "achievement" && Boolean(effectiveSchool) && validRange,
    queryFn: async ({ signal }): Promise<AchievementReport> => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/teacher-achievement",
        {
          params: {
            query: {
              schoolId: effectiveSchool!,
              from,
              to,
              teacherId,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教师业绩");
      return data;
    },
  });

  const workload = useQuery({
    queryKey: ["teacher-report-workload", effectiveSchool, from, to, teacherId],
    enabled: tab === "workload" && Boolean(effectiveSchool) && validRange,
    queryFn: async ({ signal }): Promise<WorkloadReport> => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/teacher-workload",
        {
          params: {
            query: {
              schoolId: effectiveSchool!,
              from,
              to,
              teacherId,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教师工作量");
      return data;
    },
  });

  const [includeActivity, setActivity] = useState(false);
  const [includeLeave, setLeave] = useState(false);
  const daily = useQuery({
    queryKey: [
      "teacher-report-daily",
      effectiveSchool,
      day,
      teacherId,
      includeActivity,
      includeLeave,
    ],
    enabled: tab === "daily" && Boolean(effectiveSchool) && Boolean(day),
    queryFn: async ({ signal }): Promise<DailySchedule> => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/teacher-daily",
        {
          params: {
            query: {
              schoolId: effectiveSchool!,
              date: day,
              teacherId,
              includeActivity,
              includeLeave,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取每日安排");
      return data;
    },
  });

  const active = { achievement, workload, daily }[tab];
  const valid = tab === "daily" ? !!day : validRange;
  const [exporting, setExporting] = useState(false);
  async function exportDaily() {
    if (!effectiveSchool || !daily.isSuccess || exporting) return;
    setExporting(true);
    try {
      const query = new URLSearchParams({
        schoolId: effectiveSchool,
        date: day,
      });
      if (includeActivity) query.set("includeActivity", "true");
      if (includeLeave) query.set("includeLeave", "true");
      if (teacherId) query.set("teacherId", teacherId);
      const ok = await downloadCsv(
        `/api/teaching/reports/teacher-daily/export?${query.toString()}`,
        `教师每日安排-${day}.csv`,
      );
      if (ok) setExported("已导出 " + day + " 的每日安排");
    } finally {
      setExporting(false);
    }
  }

  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader title="教师报表" description="正在确认教师报表权限…" />
        <LoadingBlock>正在确认教师报表权限…</LoadingBlock>
      </Page>
    );
  if (capabilities.error)
    return (
      <Page>
        <PageHeader
          title="教师报表"
          description="按教师看课次、课时、出勤、课消与工作量。"
        />
        <Panel>
          <StateBlock
            title="无法读取教师报表权限"
            hint={capabilities.error.message}
            action={
              <Button onClick={() => void capabilities.refetch()}>重试</Button>
            }
          />
        </Panel>
      </Page>
    );
  if (schools.length === 0)
    return (
      <Page>
        <PageHeader
          title="教师报表"
          description="按教师看课次、课时、出勤、课消与工作量。"
        />
        <Panel>
          <StateBlock
            title="当前范围内没有学校"
            hint="请先建校并给账号分配学校范围，教师报表才有数据。"
          />
        </Panel>
      </Page>
    );

  const achievementRows = achievement.data?.teachers ?? [];
  const workloadRows = workload.data?.teachers ?? [];
  const dailyRows = daily.data?.lessons ?? [];
  function teacherLabel(name?: string, id?: string) {
    return id && teachers.data?.some((t) => t.name === name && t.id !== id)
      ? name + " · " + id.slice(-6)
      : (name ?? "—");
  }
  const teacherOptions = [
    { value: "", label: "全部教师" },
    ...(teachers.data ?? []).map((item) => ({
      value: item.id!,
      label: teacherLabel(item.name, item.id),
    })),
  ];

  const achievementTotals = achievementRows.reduce(
    (acc, row) => ({
      lessons: acc.lessons + number(row.lessons),
      hours: acc.hours + number(row.hours),
      consumption: acc.consumption + number(row.consumptionAmount),
      activityPay: acc.activityPay + number(row.activityPay),
    }),
    { lessons: 0, hours: 0, consumption: 0, activityPay: 0 },
  );
  const workloadTotals = workloadRows.reduce(
    (acc, row) => ({
      lessons: acc.lessons + number(row.lessons),
      hours: acc.hours + number(row.hours),
      minutes: acc.minutes + number(row.activityMinutes),
      leaveHours: acc.leaveHours + number(row.leaveHours),
    }),
    { lessons: 0, hours: 0, minutes: 0, leaveHours: 0 },
  );
  const dailyStudents = dailyRows.reduce(
    (total, row) => total + number(row.students),
    0,
  );

  const achievementColumns: ColumnsType<AchievementRow> = [
    {
      title: "教师",
      dataIndex: "teacherName",
      render: (value, row) => teacherLabel(value, row.teacherId),
    },
    { title: "课次", dataIndex: "lessons", align: "right" },
    { title: "课时", dataIndex: "hours", align: "right" },
    { title: "学员数", dataIndex: "students", align: "right" },
    {
      title: "出勤率",
      dataIndex: "attendanceRate",
      align: "right",
      render: (_: unknown, row) => (
        <Typography.Text
          type={row.attendanceRecorded === 0 ? "secondary" : undefined}
        >
          {row.attendanceRecorded === 0 ? "无考勤" : `${row.attendanceRate}%`}
        </Typography.Text>
      ),
    },
    {
      title: "课消金额",
      dataIndex: "consumptionAmount",
      align: "right",
      render: (value?: string) => money(value),
    },
    {
      title: "活动酬劳",
      dataIndex: "activityPay",
      align: "right",
      render: (value?: string) => money(value),
    },
  ];

  const workloadColumns: ColumnsType<WorkloadRow> = [
    {
      title: "教师",
      dataIndex: "teacherName",
      render: (value, row) => teacherLabel(value, row.teacherId),
    },
    { title: "课次", dataIndex: "lessons", align: "right" },
    { title: "课时", dataIndex: "hours", align: "right" },
    { title: "活动时长（分钟）", dataIndex: "activityMinutes", align: "right" },
    {
      title: "活动酬劳",
      dataIndex: "activityPay",
      align: "right",
      render: (value?: string) => money(value),
    },
    { title: "请假时长（小时）", dataIndex: "leaveHours", align: "right" },
  ];

  const dailyColumns: ColumnsType<DailyLesson> = [
    {
      title: "时间",
      dataIndex: "startsAt",
      render: (_: unknown, row) =>
        row.startsAt === "全天"
          ? "全天"
          : `${row.startsAt ?? "—"}–${row.endsAt ?? "—"}`,
    },
    {
      title: "教师",
      dataIndex: "teacherName",
      render: (value, row) => teacherLabel(value, row.teacherId),
    },
    {
      title: includeActivity || includeLeave ? "班级或事项" : "班级",
      dataIndex: "className",
      render: (value?: string) => value ?? "—",
    },
    {
      title: "教室",
      dataIndex: "roomName",
      render: (value?: string) => value ?? "—",
    },
    {
      title: "状态",
      dataIndex: "status",
      render: (value?: string) =>
        value === "ACTIVITY"
          ? "已登记"
          : value === "LEAVE"
            ? "已批准"
            : value
              ? (LESSON_STATUS[value] ?? value)
              : "—",
    },
    { title: "学员数", dataIndex: "students", align: "right" },
  ];

  function rangeToolbar() {
    return (
      <Space wrap>
        <FinanceDateRange
          range={{ from, to }}
          onChange={(next) => {
            setExported("");
            setFrom(next.from);
            setTo(next.to);
          }}
        />
      </Space>
    );
  }

  return (
    <Page>
      <PageHeader
        title="教师报表"
        description="已发布课次按排课教师统计，确认后归实际授课教师。排除草稿和取消课次。未关联教师的课次单列且不计入教师人数，跨度最多 366 天。"
        actions={
          <Button
            disabled={!valid}
            loading={active.isFetching}
            onClick={() => void active.refetch()}
          >
            刷新
          </Button>
        }
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 220 }}
            value={effectiveSchool}
            options={schools.map((item) => ({
              value: item.id!,
              label: item.name!,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              setTeacherId(undefined);
              setExported("");
            }}
          />
        )}
        <Select
          aria-label="教师"
          style={{ width: 200 }}
          allowClear
          showSearch
          optionFilterProp="label"
          placeholder="全部教师"
          value={teacherId ?? ""}
          options={teacherOptions}
          onChange={(value) => {
            setExported("");
            setTeacherId(value || undefined);
          }}
        />
        {tab === "daily" ? (
          <Space wrap>
            <Input
              type="date"
              aria-label="安排日期"
              value={day}
              onChange={(event) => {
                setExported("");
                setDay(event.target.value);
              }}
            />
            <Checkbox
              checked={includeActivity}
              onChange={(e) => {
                setActivity(e.target.checked);
                setExported("");
              }}
            >
              包含活动
            </Checkbox>
            <Checkbox
              checked={includeLeave}
              onChange={(e) => {
                setLeave(e.target.checked);
                setExported("");
              }}
            >
              包含休假
            </Checkbox>
            {canExport ? (
              <Button
                onClick={() => void exportDaily()}
                loading={exporting}
                disabled={
                  !effectiveSchool || !daily.isSuccess || daily.isFetching
                }
              >
                导出 CSV
              </Button>
            ) : null}
          </Space>
        ) : (
          rangeToolbar()
        )}
      </Toolbar>
      {teachers.error && (
        <Alert
          type="warning"
          title="教师选项加载失败"
          action={<Button onClick={() => void teachers.refetch()}>重试</Button>}
        />
      )}
      {!valid && (
        <Alert
          type="warning"
          title={
            tab === "daily"
              ? "请选择安排日期"
              : "请选择有效的起止日期，最多 366 天"
          }
        />
      )}
      {exported ? (
        <Alert
          type="success"
          title={exported}
          showIcon
          closable
          onClose={() => setExported("")}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Tabs
        activeKey={tab}
        onChange={(key) => {
          setExported("");
          setTab(key as TabKey);
        }}
        items={[
          {
            key: "achievement",
            label: "教师业绩",
            children: (
              <>
                {valid && (
                  <>
                    {achievement.isSuccess && (
                      <StatStrip
                        items={[
                          {
                            label: "教师数",
                            value: achievementRows.filter(
                              (row) => row.teacherId,
                            ).length,
                          },
                          {
                            label: "课次合计",
                            value: achievementTotals.lessons,
                          },
                          {
                            label: "课时合计",
                            value: achievementTotals.hours.toFixed(2),
                          },
                          {
                            label: "课消金额合计",
                            value: `¥${achievementTotals.consumption.toFixed(2)}`,
                          },
                          {
                            label: "活动酬劳合计",
                            value: `¥${achievementTotals.activityPay.toFixed(2)}`,
                          },
                        ]}
                      />
                    )}
                    <Panel ariaLabel="教师业绩">
                      {achievement.error ? (
                        <StateBlock
                          title="教师业绩加载失败"
                          hint={achievement.error.message}
                          action={
                            <Button onClick={() => void achievement.refetch()}>
                              重试
                            </Button>
                          }
                        />
                      ) : (
                        <Table<AchievementRow>
                          scroll={{ x: 1050 }}
                          rowKey={(row) => row.teacherId ?? "unassigned"}
                          loading={achievement.isPending}
                          dataSource={achievementRows}
                          columns={achievementColumns}
                          locale={{ emptyText: "该区间没有课次或活动" }}
                          pagination={false}
                          size="middle"
                        />
                      )}
                    </Panel>
                  </>
                )}
              </>
            ),
          },
          {
            key: "workload",
            label: "工作量",
            children: (
              <>
                {valid && (
                  <>
                    {workload.isSuccess && (
                      <StatStrip
                        items={[
                          {
                            label: "教师数",
                            value: workloadRows.filter((row) => row.teacherId)
                              .length,
                          },
                          { label: "课次合计", value: workloadTotals.lessons },
                          {
                            label: "课时合计",
                            value: workloadTotals.hours.toFixed(2),
                          },
                          {
                            label: "活动时长（分钟）",
                            value: workloadTotals.minutes,
                          },
                          {
                            label: "请假时长（小时）",
                            value: workloadTotals.leaveHours.toFixed(2),
                          },
                        ]}
                      />
                    )}
                    <Panel ariaLabel="教师工作量">
                      {workload.error ? (
                        <StateBlock
                          title="教师工作量加载失败"
                          hint={workload.error.message}
                          action={
                            <Button onClick={() => void workload.refetch()}>
                              重试
                            </Button>
                          }
                        />
                      ) : (
                        <Table<WorkloadRow>
                          scroll={{ x: 1050 }}
                          rowKey={(row) => row.teacherId ?? "unassigned"}
                          loading={workload.isPending}
                          dataSource={workloadRows}
                          columns={workloadColumns}
                          locale={{ emptyText: "该区间没有课次或活动" }}
                          pagination={false}
                          size="middle"
                        />
                      )}
                    </Panel>
                  </>
                )}
              </>
            ),
          },
          {
            key: "daily",
            label: "每日安排",
            children: (
              <>
                {valid && (
                  <>
                    {daily.isSuccess && (
                      <StatStrip
                        items={[
                          {
                            label: "课节数",
                            value: dailyRows.filter(
                              (r) =>
                                r.status !== "ACTIVITY" && r.status !== "LEAVE",
                            ).length,
                          },
                          {
                            label: "教师数",
                            value: daily.data?.teacherCount ?? 0,
                          },
                          { label: "在班学员数合计", value: dailyStudents },
                        ]}
                      />
                    )}
                    <Panel ariaLabel="教师每日安排">
                      {daily.error ? (
                        <StateBlock
                          title="每日安排加载失败"
                          hint={daily.error.message}
                          action={
                            <Button onClick={() => void daily.refetch()}>
                              重试
                            </Button>
                          }
                        />
                      ) : (
                        <Table<DailyLesson>
                          scroll={{ x: 1050 }}
                          rowKey={(row) => row.lessonId!}
                          loading={daily.isPending}
                          dataSource={dailyRows}
                          columns={dailyColumns}
                          locale={{ emptyText: `${day} 没有排课` }}
                          pagination={false}
                          size="middle"
                        />
                      )}
                    </Panel>
                  </>
                )}
              </>
            ),
          },
        ]}
      />
    </Page>
  );
}
