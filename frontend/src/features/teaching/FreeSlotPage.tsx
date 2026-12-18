import { TeachingDates, FilterErrors } from "./TeachingFilters";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import type { ColumnsType } from "antd/es/table";
import {
  Alert,
  Button,
  Input,
  InputNumber,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api } from "../../shared/http";
import { checked, errorMessage } from "../shared/commercial";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  Toolbar,
} from "../../shared/ui/Page";
import type { components } from "../../shared/generated/api";

type FreeSlot = components["schemas"]["FreeSlot"];
type TeacherBrief = components["schemas"]["TeacherBrief"];
type CampusBrief = components["schemas"]["CampusBrief"];

type Kind = "TEACHER" | "ROOM";

/** 表格行：接口按日期分组返回，展开时把日期补回每一段。 */
type SlotRow = FreeSlot & { date: string; key: string };

/** 一次查询的固定条件；点「查询」时才固化，避免输入过程中反复请求。 */
type Submitted = {
  kind: Kind;
  campusId: string;
  teacherId?: string;
  from: string;
  to: string;
  weekday?: number;
  fromTime: string;
  toTime: string;
  durationMinutes: number;
};

const WEEKDAYS = [
  { value: 1, label: "周一" },
  { value: 2, label: "周二" },
  { value: 3, label: "周三" },
  { value: 4, label: "周四" },
  { value: 5, label: "周五" },
  { value: 6, label: "周六" },
  { value: 7, label: "周日" },
];

const TIME_PATTERN = /^([01]\d|2[0-3]):[0-5]\d$/;

function isoDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function addDays(date: Date, days: number) {
  const next = new Date(date);
  next.setDate(next.getDate() + days);
  return next;
}

/** 日期字符串对应的周内序号（1=周一），只用于展示与核对。 */
function weekdayOf(dateText: string) {
  const date = new Date(`${dateText}T12:00:00`);
  if (Number.isNaN(date.getTime())) return 0;
  return date.getDay() === 0 ? 7 : date.getDay();
}

function weekdayLabel(value: number) {
  return WEEKDAYS.find((item) => item.value === value)?.label ?? "—";
}

/**
 * 空闲查询：按教师或教室反查可用时段。
 *
 * 服务端已排除已排课次、资源不可用时间、学校停课与班级休息日，并把连续可用区间
 * 合并后只返回不短于指定时长的段；这里只负责传条件与展示。
 */
export function FreeSlotPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [kind, setKind] = useState<Kind>("TEACHER");
  const [campusId, setCampusId] = useState<string>();
  const [teacherId, setTeacherId] = useState<string>();
  const [from, setFrom] = useState(() => isoDate(new Date()));
  const [to, setTo] = useState(() => isoDate(addDays(new Date(), 6)));
  const [weekday, setWeekday] = useState<number>();
  const [fromTime, setFromTime] = useState("08:00");
  const [toTime, setToTime] = useState("21:00");
  const [durationMinutes, setDurationMinutes] = useState(60);
  const [formError, setFormError] = useState("");
  const [submitted, setSubmitted] = useState<Submitted>();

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
  const current = schoolId ?? schools[0]?.id;

  const campuses = useQuery({
    queryKey: ["teaching-campuses", current],
    enabled: Boolean(current),
    queryFn: async ({ signal }): Promise<CampusBrief[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/campuses",
        { params: { path: { schoolId: current! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取校区");
      return data;
    },
  });

  const teachers = useQuery({
    queryKey: ["teaching-teachers", current],
    enabled: Boolean(current),
    queryFn: async ({ signal }): Promise<TeacherBrief[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/teachers",
        { params: { path: { schoolId: current! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教师");
      return data;
    },
  });

  const slots = useQuery({
    queryKey: ["free-slots", submitted],
    enabled: Boolean(submitted),
    queryFn: async ({ signal }) => {
      const query = submitted!;
      const result = await api.GET("/api/teaching/free-slots", {
        params: {
          query: {
            kind: query.kind,
            campusId: query.campusId,
            from: query.from,
            to: query.to,
            weekday: query.weekday,
            fromTime: query.fromTime,
            toTime: query.toTime,
            durationMinutes: query.durationMinutes,
            teacherId: query.teacherId,
          },
        },
        signal,
      });
      return checked(result, "无法查询空闲时段");
    },
  });

  const campusOptions = (campuses.data ?? []).map((item) => ({
    value: item.id!,
    label: item.name,
  }));
  const teacherOptions = (teachers.data ?? []).map((item) => ({
    value: item.id!,
    label: item.name,
  }));

  const days = slots.data ?? [];
  const rows: SlotRow[] = days.flatMap((day) =>
    (day.slots ?? []).map((slot) => ({
      ...slot,
      date: day.date ?? "",
      key: `${day.date}|${slot.resourceId}|${slot.start}`,
    })),
  );

  function search() {
    if (!current) {
      setFormError("请先选择学校");
      return;
    }
    if (kind === "ROOM" && !campusId) {
      setFormError("教室空闲搜索需要选择校区");
      return;
    }
    if (!campusId && !(kind === "TEACHER" && teacherId)) {
      setFormError("请选择校区，或指定一名教师");
      return;
    }
    if (!from || !to) {
      setFormError("请选择开始和结束日期");
      return;
    }
    if (from > to) {
      setFormError("开始日期不能晚于结束日期");
      return;
    }
    if (!TIME_PATTERN.test(fromTime) || !TIME_PATTERN.test(toTime)) {
      setFormError("时间格式应为 HH:mm，例如 08:00");
      return;
    }
    if (fromTime >= toTime) {
      setFormError("结束时间必须晚于开始时间");
      return;
    }
    const duration = Math.round(durationMinutes);
    if (!(duration >= 5 && duration <= 720)) {
      setFormError("最短时长需在 5–720 分钟之间");
      return;
    }
    setFormError("");
    const next: Submitted = {
      kind,
      campusId: campusId ?? "",
      teacherId: kind === "TEACHER" ? teacherId : undefined,
      from,
      to,
      weekday,
      fromTime,
      toTime,
      durationMinutes: duration,
    };
    if (JSON.stringify(submitted) === JSON.stringify(next)) {
      void slots.refetch();
      return;
    }
    setSubmitted(next);
  }

  const columns: ColumnsType<SlotRow> = [
    {
      title: "日期",
      width: 150,
      render: (_, row) =>
        `${row.date} ${weekdayLabel(weekdayOf(row.date))}`.trim(),
      sorter: (left, right) => left.date.localeCompare(right.date),
    },
    {
      title: "时段",
      width: 130,
      render: (_, row) => `${row.start ?? ""}–${row.end ?? ""}`,
    },
    { title: "资源", dataIndex: "resourceName", width: 160 },
    {
      title: "校区",
      dataIndex: "campusName",
      width: 140,
      render: (value) => value || "—",
    },
    {
      title: "可授时段",
      width: 130,
      render: (_, row) =>
        submitted?.kind === "TEACHER" ? (
          row.templateCovered ? (
            <Tag color="green">在模板内</Tag>
          ) : (
            <Tag>模板外</Tag>
          )
        ) : (
          <Typography.Text type="secondary">—</Typography.Text>
        ),
    },
  ];

  if (capabilities.isLoading)
    return <LoadingBlock>正在读取教务权限</LoadingBlock>;
  if (capabilities.isError)
    return (
      <Page>
        <PageHeader title="空闲查询" description="按教师或教室反查可用时段" />
        <StateBlock
          action={
            <Button onClick={() => void capabilities.refetch()}>重试</Button>
          }
          title="无法读取权限"
          hint="请稍后重试或联系管理员。"
        />
      </Page>
    );

  return (
    <Page>
      <PageHeader
        title="空闲查询"
        description="按教师或教室反查可用时段，已排除已排课次、资源不可用、学校停课与班级休息日。"
      />
      <Toolbar>
        <Space wrap>
          <Select
            style={{ width: 140 }}
            value={kind}
            onChange={(value: Kind) => {
              setKind(value);
              setTeacherId(undefined);
              setSubmitted(undefined);
            }}
            options={[
              { value: "TEACHER", label: "按教师" },
              { value: "ROOM", label: "按教室" },
            ]}
          />
          {!globalSchool && (
            <Select
              style={{ width: 220 }}
              value={current}
              onChange={(value) => {
                setSchoolId(value);
                setCampusId(undefined);
                setTeacherId(undefined);
                setSubmitted(undefined);
              }}
              options={schools.map((school) => ({
                value: school.id!,
                label: school.name,
              }))}
              placeholder="选择学校"
            />
          )}
          <Select
            style={{ width: 200 }}
            allowClear
            value={campusId}
            onChange={setCampusId}
            options={campusOptions}
            placeholder="选择校区"
          />
          {kind === "TEACHER" ? (
            <Select
              style={{ width: 200 }}
              allowClear
              showSearch
              optionFilterProp="label"
              value={teacherId}
              onChange={setTeacherId}
              options={teacherOptions}
              placeholder="全部教师（可指定）"
            />
          ) : null}
          <TeachingDates from={from} to={to} onFrom={setFrom} onTo={setTo} />
          <Select
            style={{ width: 110 }}
            allowClear
            value={weekday}
            onChange={setWeekday}
            options={WEEKDAYS}
            placeholder="周内"
          />
          <Input
            style={{ width: 92 }}
            value={fromTime}
            onChange={(event) => setFromTime(event.target.value)}
            placeholder="08:00"
          />
          <Typography.Text type="secondary">至</Typography.Text>
          <Input
            style={{ width: 92 }}
            value={toTime}
            onChange={(event) => setToTime(event.target.value)}
            placeholder="21:00"
          />
          <InputNumber
            style={{ width: 130 }}
            min={5}
            max={720}
            value={durationMinutes}
            onChange={(value) => setDurationMinutes(value ?? 60)}
            addonAfter="分钟"
          />
          <Button type="primary" loading={slots.isFetching} onClick={search}>
            查询
          </Button>
        </Space>
      </Toolbar>
      <FilterErrors queries={{ 教师: teachers, 校区: campuses }} />
      {formError ? <Alert title={formError} type="warning" showIcon /> : null}
      <Alert
        type="info"
        showIcon
        title="区间按分钟合并：只返回连续可用且不短于最短时长的段。"
        description="教室侧还会排除已停用或不在有效期内的教室；教师侧的「在模板内」表示该段完整落在教师可授时段内。"
        style={{ marginBottom: 12 }}
      />
      {submitted && slots.isSuccess && (
        <StatStrip
          items={[
            { label: "覆盖日期", value: days.length },
            { label: "可用时段", value: rows.length },
            {
              label: "最短时长",
              value: submitted?.durationMinutes ?? durationMinutes,
            },
          ]}
        />
      )}
      <Panel
        head={
          submitted
            ? `可用时段 · ${submitted.kind === "ROOM" ? "教室" : "教师"} · ${submitted.from} 至 ${submitted.to} · ${submitted.fromTime}–${submitted.toTime}`
            : "可用时段"
        }
      >
        {!submitted ? (
          <StateBlock
            title="设置条件后点「查询」"
            hint="可按教师或教室、日期范围、周内与时段、最短时长筛选。"
          />
        ) : slots.isLoading ? (
          <LoadingBlock>正在计算空闲时段</LoadingBlock>
        ) : slots.isError ? (
          <StateBlock
            action={<Button onClick={() => void slots.refetch()}>重试</Button>}
            title="查询失败"
            hint={errorMessage(slots.error, onUnauthorized)}
          />
        ) : rows.length === 0 ? (
          <StateBlock
            title="该条件下没有可用时段"
            hint="可缩短时长、放宽日期范围，或检查是否被学校停课、班级休息日与资源不可用占满。"
          />
        ) : (
          <Table
            size="small"
            rowKey="key"
            dataSource={rows}
            columns={columns}
            pagination={{ pageSize: 50, showSizeChanger: false }}
            scroll={{ x: 780 }}
          />
        )}
      </Panel>
    </Page>
  );
}
