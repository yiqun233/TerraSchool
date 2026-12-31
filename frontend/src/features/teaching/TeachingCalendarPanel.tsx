import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api } from "../../shared/http";
import type { components } from "../../shared/generated/api";

import { CLASS_STATUS, LESSON_STATUS } from "./TeachingPanels";
import { SCHEDULABLE_CLASS_STATUS } from "./teachingTypes";

type Group = components["schemas"]["ClassView"];
type Entry = components["schemas"]["CalendarEntry"];
function localDay(d: Date) {
  return [
    d.getFullYear(),
    String(d.getMonth() + 1).padStart(2, "0"),
    String(d.getDate()).padStart(2, "0"),
  ].join("-");
}
export function period(day: string, span: string) {
  const start = new Date(day + "T12:00:00");
  if (span === "周")
    start.setDate(start.getDate() - ((start.getDay() + 6) % 7));
  if (span === "月") start.setDate(1);
  const end = new Date(start);
  if (span === "周") end.setDate(start.getDate() + 6);
  if (span === "月") end.setMonth(start.getMonth() + 1, 0);
  return { from: localDay(start), to: localDay(end) };
}
export function TeachingCalendarPanel({
  schoolId,
  planner = false,
  optimize,
  maintainable,
  onOpen,
}: {
  schoolId: string;
  planner?: boolean;
  optimize: boolean;
  maintainable: boolean;
  onOpen: (group: Group, action?: string) => void;
}) {
  const [day, setDay] = useState(localDay(new Date()));
  const [span, setSpan] = useState("月");
  const [teamView, setTeamView] = useState("本人负责");
  const [filter, setFilter] = useState("全部");
  const [campus, setCampus] = useState<string>();
  const [keyword, setKeyword] = useState("");
  const { from, to } = period(day, span);
  const [exporting, setExporting] = useState(false);
  const [exportError, setExportError] = useState("");
  async function download() {
    setExporting(true);
    setExportError("");
    try {
      const params = new URLSearchParams({ schoolId, from, to });
      if (campus === "none") params.set("noCampus", "true");
      else if (campus) params.set("campusId", campus);
      const res = await fetch(
        "/api/teaching/class-calendar/export?" + params.toString(),
      );
      if (!res.ok || !res.headers.get("content-type")?.includes("text/csv")) {
        setExportError(
          res.status === 403
            ? "没有本校课次导出权限"
            : "工作日历导出失败，请核对权限或缩小日期范围",
        );
        return;
      }
      const url = URL.createObjectURL(
        new Blob(["\ufeff", await res.blob()], {
          type: "text/csv;charset=utf-8",
        }),
      );
      const link = document.createElement("a");
      link.href = url;
      link.download = "教务工作日历-" + from + "-" + to + ".csv";
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch {
      setExportError("导出失败，请检查网络后重试");
    } finally {
      setExporting(false);
    }
  }
  const query = useQuery({
    queryKey: ["teaching-classes", "calendar", schoolId, from, to],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/class-calendar", {
        params: { query: { schoolId, from, to } },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取教务工作日历");
      return data;
    },
  });
  const campuses = new Map<string, string>();
  const groups = new Map<
    string,
    { group: Group; campus: string; scheduled: boolean; lessons: Entry[] }
  >();
  for (const e of query.data ?? []) {
    if (
      planner &&
      e.responsibility !== (teamView === "本人负责" ? "SELF" : "TEAM")
    )
      continue;
    const g = e.group;
    if (!g?.id) continue;
    const key = e.campusId ?? "none",
      name = e.campusName ?? "未指定校区";
    campuses.set(key, name);
    if (campus && campus !== key) continue;
    if (![g.name, g.curriculumName].join(" ").includes(keyword.trim()))
      continue;
    if (!groups.has(g.id))
      groups.set(g.id, {
        group: g,
        campus: name,
        scheduled: !!e.scheduled,
        lessons: [],
      });
    if (e.lessonId) groups.get(g.id)?.lessons.push(e);
  }
  const inside = (d?: string) => !!d && d >= from && d <= to;
  const list = [...groups.values()];
  const available = list.filter(
    (r) =>
      r.group.classType !== "ONE_ON_ONE" &&
      SCHEDULABLE_CLASS_STATUS.has(r.group.status ?? ""),
  );
  const resources = available.filter((r) =>
    filter === "待开课"
      ? r.group.status === "ACTIVE" && inside(r.group.beginsOn)
      : filter === "正在上课"
        ? r.group.status === "STARTED"
        : filter === "第二次排课"
          ? r.lessons.some((e) => e.sequence === 2)
          : filter === "未排课"
            ? !r.scheduled
            : true,
  );
  const events = list
    .flatMap(({ group, campus, lessons }) =>
      [
        ...(inside(group.beginsOn)
          ? [{ day: group.beginsOn!, kind: "计划开班", lesson: undefined }]
          : []),
        ...(inside(group.endsOn)
          ? [{ day: group.endsOn!, kind: "计划结班", lesson: undefined }]
          : []),
        ...lessons.map((lesson) => ({
          day: lesson.day!,
          kind: "课次",
          lesson,
        })),
      ].map((e) => ({ ...e, group, campus })),
    )
    .sort((a, b) =>
      (a.day + (a.lesson?.startsAt ?? "")).localeCompare(
        b.day + (b.lesson?.startsAt ?? ""),
      ),
    );
  const open = (g: Group) => (
    <Button type="link" onClick={() => onOpen(g)}>
      {g.name}
    </Button>
  );
  return (
    <Space orientation="vertical" style={{ width: "100%" }}>
      <Space wrap>
        <Input
          type="date"
          aria-label="日历日期"
          value={day}
          onChange={(e) => {
            if (e.target.value) setDay(e.target.value);
          }}
        />
        <Select
          aria-label="查看周期"
          value={span}
          options={["日", "周", "月"].map((value) => ({ value }))}
          onChange={setSpan}
        />
        <Select
          aria-label="日历校区"
          placeholder="全部校区"
          allowClear
          style={{ minWidth: 140 }}
          value={campus}
          onChange={setCampus}
          options={[...campuses].map(([value, label]) => ({ value, label }))}
        />
        <Input.Search
          aria-label="日历班级课程"
          placeholder="班级或课程"
          allowClear
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
        />
        {planner && (
          <Select
            aria-label="规划工作范围"
            style={{ width: 160 }}
            value={teamView}
            options={["本人负责", "下属负责"].map((value) => ({ value }))}
            onChange={setTeamView}
          />
        )}
        {optimize && (
          <Select
            aria-label="资源筛选"
            value={filter}
            onChange={setFilter}
            style={{ width: 145 }}
            options={["全部", "待开课", "正在上课", "第二次排课", "未排课"].map(
              (value) => ({ value }),
            )}
          />
        )}
        <Button onClick={() => void query.refetch()}>
          {planner ? "刷新班级" : "刷新日历"}
        </Button>
        {!planner && (
          <Button loading={exporting} onClick={() => void download()}>
            导出工作日历
          </Button>
        )}
      </Space>
      <Typography.Text type="secondary">
        {from} 至 {to} ·{" "}
        {optimize
          ? "仅显示普通班。待开课按期内计划开班的新班统计，第二次按全班有效排课顺序（含草稿），未排课按全时段统计。"
          : planner
            ? ""
            : "按计划日期和课次时间排列。"}
        {planner
          ? "按班级责任人及授权下属范围展示。点击班名查看课次和学员。"
          : "导出包含所选学校、校区的全部可见班级计划及期间课次，不受关键词和资源筛选限制。"}
      </Typography.Text>
      {exportError && <Alert type="error" title={exportError} />}
      {query.isError ? (
        <Alert type="error" title="日历读取失败，请刷新重试" />
      ) : planner ? (
        <Table
          rowKey={(r) => r.group.id!}
          loading={query.isFetching}
          dataSource={list}
          scroll={{ x: 910 }}
          locale={{ emptyText: "当前范围没有负责的班级" }}
          columns={[
            { title: "负责班级", render: (_, r) => open(r.group) },
            {
              title: "课程与校区",
              render: (_, r) => r.group.curriculumName + " · " + r.campus,
            },
            {
              title: "班级状态",
              render: (_, r) => CLASS_STATUS[r.group.status ?? ""]?.label,
            },
            { title: "在班人数", render: (_, r) => r.group.memberCount },
            {
              title: "计划开结班",
              render: (_, r) =>
                (r.group.beginsOn ?? "未定") +
                " 至 " +
                (r.group.endsOn ?? "未定"),
            },
            {
              title: "期间排课",
              render: (_, r) =>
                r.scheduled
                  ? r.lessons.filter((e) => e.status !== "CANCELLED").length +
                    " 节"
                  : "未排课",
            },
            {
              title: "待处理",
              render: (_, r) => {
                const pending = r.lessons.filter(
                  (e) => e.status === "DRAFT" || e.status === "PUBLISHED",
                );
                return pending.length
                  ? pending.length + " 节 · 最早 " + pending[0].day
                  : "—";
              },
            },
          ]}
        />
      ) : optimize ? (
        <Table
          loading={query.isFetching}
          dataSource={resources}
          rowKey={(r) => r.group.id!}
          scroll={{ x: 900 }}
          columns={[
            { title: "班级", render: (_, r) => open(r.group) },
            {
              title: "校区与课程",
              render: (_, r) => r.campus + " · " + r.group.curriculumName,
            },
            { title: "计划开班", render: (_, r) => r.group.beginsOn ?? "未定" },
            {
              title: "在班 / 容量",
              render: (_, r) =>
                (r.group.memberCount ?? 0) +
                " / " +
                (r.group.capacity ?? "未设"),
            },
            {
              title: "排课情况",
              render: (_, r) => (
                <>
                  {CLASS_STATUS[r.group.status ?? ""]?.label} ·{" "}
                  {r.group.scheduleLocked && <Tag>锁定</Tag>}
                  {!r.scheduled
                    ? "未排课"
                    : "期内 " +
                      r.lessons.filter((l) => l.status !== "CANCELLED").length +
                      " 节"}{" "}
                  {r.lessons.find((e) => e.sequence === 2)?.day &&
                    "第二次 " + r.lessons.find((e) => e.sequence === 2)?.day}
                </>
              ),
            },
            {
              title: "操作",
              render: (_, r) =>
                maintainable ? (
                  <Space>
                    <Button onClick={() => onOpen(r.group, "assign")}>
                      分配学员
                    </Button>
                    {r.group.status === "ACTIVE" && (
                      <Button onClick={() => onOpen(r.group, "merge")}>
                        合并
                      </Button>
                    )}
                  </Space>
                ) : (
                  "只读"
                ),
            },
          ]}
        />
      ) : (
        <Table
          loading={query.isFetching}
          dataSource={events}
          rowKey={(r) => r.lesson?.lessonId ?? r.group.id + r.kind}
          scroll={{ x: 960 }}
          columns={[
            { title: "日期", render: (_, r) => r.day },
            {
              title: "安排",
              render: (_, r) =>
                r.lesson
                  ? r.lesson.startsAt?.slice(0, 5) +
                    "–" +
                    r.lesson.endsAt?.slice(0, 5)
                  : r.kind,
            },
            { title: "校区", dataIndex: "campus" },
            { title: "班级", render: (_, r) => open(r.group) },
            {
              title: "状态",
              render: (_, r) =>
                r.lesson
                  ? LESSON_STATUS[r.lesson.status ?? ""]
                  : CLASS_STATUS[r.group.status ?? ""]?.label,
            },
            {
              title: "课题 / 教师 / 教室",
              render: (_, r) =>
                r.lesson ? (
                  <>
                    {[r.lesson.topic, r.lesson.teacher, r.lesson.room]
                      .filter(Boolean)
                      .join(" · ")}{" "}
                    {r.lesson.clashFlags && <Tag color="orange">冲突提示</Tag>}
                  </>
                ) : (
                  r.group.curriculumName
                ),
            },
          ]}
        />
      )}
    </Space>
  );
}
