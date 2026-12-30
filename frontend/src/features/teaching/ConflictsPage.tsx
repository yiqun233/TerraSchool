import { teachingRangeError, listRooms } from "./roomBookingClient";
import { TeachingDates, FilterErrors } from "./TeachingFilters";
import { useSchoolId } from "../../app/school";
import { useMemo, useState } from "react";
import type { ColumnsType } from "antd/es/table";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Select, Space, Table, Tag, Typography } from "antd";
import { api } from "../../shared/http";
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

/** severity 是本路新增字段：跨校教师通勤不足为 WARN，不阻断排课。 */
type Conflict = components["schemas"]["SchoolConflict"] & { severity?: string };
type ClassOption = components["schemas"]["ClassView"];
type TeacherOption = components["schemas"]["TeacherOption"];
type CampusOption = components["schemas"]["CampusBrief"];

const TYPES = [
  { value: "", label: "全部类型" },
  { value: "CLASS_OVERLAP", label: "同班重叠" },
  { value: "TEACHER_CLASH", label: "教师冲突" },
  { value: "ROOM_CLASH", label: "教室冲突" },
  { value: "STUDENT_CLASH", label: "学员冲突" },
  { value: "SCHOOL_CLOSED", label: "学校停课" },
  { value: "CLASS_REST_DAY_CONFLICT", label: "班级休息日" },
  { value: "TEACHER_UNAVAILABLE", label: "教师不可用" },
  { value: "ROOM_UNAVAILABLE", label: "教室不可用" },
  { value: "TRAVEL_TOO_SHORT", label: "跨校通勤不足" },
];

const TYPE_LABEL: Record<string, string> = Object.fromEntries(
  TYPES.filter((item) => item.value).map((item) => [item.value, item.label]),
);

function LessonReasons({
  row,
  onUnauthorized,
}: {
  row: Conflict;
  onUnauthorized: () => void;
}) {
  const details = useQuery({
    queryKey: ["lesson-conflicts", row.lessonId],
    enabled: !!row.lessonId,
    retry: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/lessons/{id}/conflicts",
        { params: { path: { id: row.lessonId! } }, signal },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("无法读取课次冲突原因");
      return data;
    },
  });
  if (details.isFetching) return <LoadingBlock>正在核对课次冲突…</LoadingBlock>;
  if (details.isError)
    return (
      <Alert
        type="error"
        title="无法读取课次冲突原因"
        action={<Button onClick={() => void details.refetch()}>重试</Button>}
      />
    );
  if (!details.data?.length)
    return <Typography.Text>当前课次已无冲突，请刷新列表。</Typography.Text>;
  return (
    <Space orientation="vertical">
      {details.data.map((item, index) => (
        <Alert
          key={index}
          type={item.warning ? "warning" : "error"}
          title={(item.warning ? "提示：" : "阻断：") + item.message}
          description={[
            item.otherClassName,
            item.otherLessonDate,
            item.otherStartsAt,
          ]
            .filter(Boolean)
            .join(" ")}
        />
      ))}
    </Space>
  );
}

function isoDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function weekStart(offsetWeeks: number) {
  const today = new Date();
  today.setHours(12, 0, 0, 0);
  const day = today.getDay();
  const monday = new Date(today);
  monday.setDate(
    today.getDate() + (day === 0 ? -6 : 1 - day) + offsetWeeks * 7,
  );
  return monday;
}

function addDays(date: Date, days: number) {
  const next = new Date(date);
  next.setDate(next.getDate() + days);
  return next;
}

export function ConflictsPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [from, setFrom] = useState(() => isoDate(weekStart(0)));
  const [to, setTo] = useState(() => isoDate(addDays(weekStart(0), 6)));
  const [type, setType] = useState("");
  const [classId, setClassId] = useState<string>();
  const [teacherId, setTeacherId] = useState<string>();
  const [roomId, setRoomId] = useState<string>();

  const [campusId, setCampusId] = useState<string>();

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

  const rooms = useQuery({
    queryKey: ["teaching-rooms", effectiveSchool],
    enabled: !!effectiveSchool,
    retry: false,
    queryFn: () => listRooms(effectiveSchool!),
  });
  const classOptions = useQuery({
    queryKey: ["teaching-classes", effectiveSchool],
    enabled: Boolean(effectiveSchool),
    queryFn: async ({ signal }): Promise<ClassOption[]> => {
      const { data, response } = await api.GET("/api/teaching/classes", {
        params: { query: { schoolId: effectiveSchool! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取筛选项");
      return data ?? [];
    },
  });
  const teacherOptions = useQuery({
    queryKey: ["teaching-teachers", effectiveSchool],
    enabled: Boolean(effectiveSchool),
    queryFn: async ({ signal }): Promise<TeacherOption[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/teachers",
        { params: { path: { schoolId: effectiveSchool! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取筛选项");
      return data ?? [];
    },
  });
  const campusOptions = useQuery({
    queryKey: ["teaching-campuses", effectiveSchool],
    enabled: Boolean(effectiveSchool),
    queryFn: async ({ signal }): Promise<CampusOption[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/campuses",
        { params: { path: { schoolId: effectiveSchool! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取筛选项");
      return data ?? [];
    },
  });

  const rangeError = teachingRangeError(from, to);
  const conflicts = useQuery({
    queryKey: [
      "school-conflicts",
      effectiveSchool,
      from,
      to,
      type,
      classId,
      teacherId,
      roomId,
      campusId,
    ],
    enabled: Boolean(effectiveSchool && !rangeError),
    queryFn: async ({ signal }): Promise<Conflict[]> => {
      // classId/teacherId/roomId/campusId 是本路新增的筛选参数，契约生成器还没收录，直接拼查询串。
      const query = new URLSearchParams({
        schoolId: effectiveSchool!,
        from,
        to,
      });
      if (type) query.set("type", type);
      if (classId) query.set("classId", classId);
      if (teacherId) query.set("teacherId", teacherId);
      if (roomId) query.set("roomId", roomId);
      if (campusId) query.set("campusId", campusId);
      const response = await fetch(
        `/api/teaching/conflicts?${query.toString()}`,
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取冲突");
      return (await response.json()) as Conflict[];
    },
  });

  const rows = conflicts.data ?? [];
  const counts = useMemo(() => {
    const byType = new Map<string, number>();
    for (const row of rows)
      byType.set(row.type ?? "", (byType.get(row.type ?? "") ?? 0) + 1);
    return byType;
  }, [rows]);

  const columns: ColumnsType<Conflict> = [
    { title: "日期", dataIndex: "lessonDate", width: 110 },
    {
      title: "时间",
      width: 120,
      render: (_, row) => `${row.startsAt ?? ""}–${row.endsAt ?? ""}`,
    },
    { title: "班级", dataIndex: "className", width: 150 },
    {
      title: "教师",
      dataIndex: "teacherName",
      width: 100,
      render: (v) => v || "—",
    },
    {
      title: "教室",
      dataIndex: "roomName",
      width: 100,
      render: (v) => v || "—",
    },
    {
      title: "类型",
      dataIndex: "type",
      width: 120,
      render: (value: string, row) => (
        <Tag color={row.severity === "WARN" ? "gold" : "red"}>
          {TYPE_LABEL[value] ?? value}
        </Tag>
      ),
    },
    { title: "说明", dataIndex: "message" },
    {
      title: "冲突课次",
      width: 220,
      render: (_, row) =>
        row.otherLessonId ? (
          <Typography.Text type="secondary">
            {row.otherClassName} {row.otherLessonDate} {row.otherStartsAt}
          </Typography.Text>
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
        <PageHeader title="冲突中心" description="全校课次冲突检测" />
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
        title="冲突中心"
        description="全校课次冲突：同班、教师、教室、学员、停课与资源不可用一次算完；已排课次遇班级休息日或跨校通勤不足时显示黄色提示。"
      />
      <Toolbar>
        <Space wrap>
          {!globalSchool && (
            <Select
              style={{ width: 220 }}
              value={effectiveSchool}
              onChange={(id) => {
                setSchoolId(id);
                setRoomId(undefined);
                setClassId(undefined);
                setTeacherId(undefined);
                setCampusId(undefined);
              }}
              options={schools.map((school) => ({
                value: school.id!,
                label: school.name,
              }))}
              placeholder="选择学校"
            />
          )}
          <TeachingDates from={from} to={to} onFrom={setFrom} onTo={setTo} />
          <Select
            style={{ width: 150 }}
            value={type}
            onChange={setType}
            options={TYPES}
          />
          <Select
            style={{ width: 200 }}
            allowClear
            showSearch
            optionFilterProp="label"
            placeholder="全部班级"
            value={classId}
            onChange={setClassId}
            options={(classOptions.data ?? []).map((item) => ({
              value: item.id ?? "",
              label: item.name ?? "",
            }))}
          />
          <Select
            style={{ width: 160 }}
            allowClear
            showSearch
            optionFilterProp="label"
            placeholder="全部教师"
            value={teacherId}
            onChange={setTeacherId}
            options={(teacherOptions.data ?? []).map((item) => ({
              value: item.id ?? "",
              label: item.name ?? "",
            }))}
          />
          <Select
            style={{ width: 160 }}
            allowClear
            placeholder="全部校区"
            value={campusId}
            onChange={setCampusId}
            options={(campusOptions.data ?? []).map((item) => ({
              value: item.id ?? "",
              label: item.name ?? "",
            }))}
          />
          <Select
            aria-label="筛选教室"
            allowClear
            showSearch
            optionFilterProp="label"
            style={{ width: 220 }}
            value={roomId}
            onChange={setRoomId}
            loading={rooms.isFetching}
            placeholder="全部教室"
            options={(rooms.data ?? []).map((r) => ({
              value: r.id,
              label: [r.campusName, r.name, r.code].filter(Boolean).join(" · "),
            }))}
          />
          <Button
            disabled={!effectiveSchool || !!rangeError}
            loading={conflicts.isFetching}
            onClick={() => void conflicts.refetch()}
          >
            刷新
          </Button>
        </Space>
      </Toolbar>
      <FilterErrors
        queries={{
          班级: classOptions,
          教师: teacherOptions,
          校区: campusOptions,
          教室: rooms,
        }}
      />

      {!rangeError && conflicts.isSuccess && (
        <StatStrip
          items={[
            { label: "冲突总数", value: rows.length },
            ...TYPES.filter((item) => item.value).map((item) => ({
              label: item.label,
              value: counts.get(item.value) ?? 0,
            })),
          ]}
        />
      )}

      <Panel head="冲突明细">
        {rangeError ? (
          <StateBlock title={rangeError} />
        ) : !effectiveSchool ? (
          <StateBlock title="请选择学校" />
        ) : conflicts.isLoading ? (
          <LoadingBlock>正在检测</LoadingBlock>
        ) : conflicts.isError ? (
          <StateBlock
            title="检测失败"
            hint={conflicts.error.message}
            action={
              <Button onClick={() => void conflicts.refetch()}>重试</Button>
            }
          />
        ) : rows.length === 0 ? (
          <StateBlock title="没有冲突" hint="当前日期段内未发现冲突。" />
        ) : (
          <Table
            rowKey={(row) =>
              `${row.lessonId}-${row.otherLessonId ?? ""}-${row.type}`
            }
            size="small"
            expandable={{
              expandedRowRender: (row) => (
                <LessonReasons row={row} onUnauthorized={onUnauthorized} />
              ),
              rowExpandable: (row) => !!row.lessonId,
              columnWidth: 100,
              expandIcon: ({ expanded, onExpand, record }) => (
                <Button
                  type="link"
                  size="small"
                  disabled={!record.lessonId}
                  onClick={(event) => onExpand(record, event)}
                >
                  {expanded ? "收起" : "查看原因"}
                </Button>
              ),
            }}
            columns={columns}
            dataSource={rows}
            scroll={{ x: 960 }}
            pagination={{ pageSize: 50 }}
          />
        )}
      </Panel>
    </Page>
  );
}
