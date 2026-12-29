import { usePortalStudent } from "./usePortalStudent";
import { useEffect, useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import type { ColumnsType } from "antd/es/table";
import { Alert, Select, Table, Tag } from "antd";
import { SessionExpired } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StateBlock,
  Toolbar,
} from "../../shared/ui/Page";
import {
  type PortalLesson,
  lessonStatusLabel,
  portalTimetable,
} from "./portalClient";

/**
 * 家长/学员课表（G10-01）。
 *
 * <p>只读：课次来自学员所在班的排课，草稿课次不下发。范围由后端按绑定关系收窄，
 * 页面不做任何“选学员”式越权尝试——多学员时只提供切换查看。
 */
export function PortalTimetable({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const today = useMemo(() => new Date(), []);
  const [from, setFrom] = useState(isoDate(addDays(today, -7)));
  const [to, setTo] = useState(isoDate(addDays(today, 30)));
  const { students, studentId, setStudentId } = usePortalStudent();
  const rangeValid = from <= to;
  const lessons = useQuery({
    queryKey: ["portal-timetable", studentId ?? "", from, to],
    queryFn: () => portalTimetable({ studentId, from, to }),
    enabled: rangeValid && !students.isPending,
    staleTime: 0,
    gcTime: 0,
  });

  // 会话失效统一交回壳层：页面不自己弹登录框，避免两处抢路由。
  const unauthorized =
    students.error instanceof SessionExpired ||
    lessons.error instanceof SessionExpired;
  useEffect(() => {
    if (unauthorized) onUnauthorized();
  }, [unauthorized, onUnauthorized]);

  const columns: ColumnsType<PortalLesson> = [
    { title: "日期", dataIndex: "lessonDate", width: 120 },
    {
      title: "时间",
      width: 120,
      render: (_, row) =>
        `${row.startsAt.slice(0, 5)}–${row.endsAt.slice(0, 5)}`,
    },
    { title: "班级", dataIndex: "className", width: 160 },
    { title: "学员", dataIndex: "studentName", width: 120 },
    { title: "主题", dataIndex: "topic", render: (value) => value || "—" },
    {
      title: "教师",
      dataIndex: "teacherName",
      width: 120,
      render: (v) => v || "—",
    },
    {
      title: "教室",
      dataIndex: "roomName",
      width: 120,
      render: (v) => v || "—",
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 110,
      render: (value: string) => <Tag>{lessonStatusLabel(value)}</Tag>,
    },
  ];

  if (students.isPending || lessons.isPending)
    return (
      <Page>
        <PageHeader title="我的课表" />
        <LoadingBlock>正在加载课表…</LoadingBlock>
      </Page>
    );

  const visibleStudents = students.data ?? [];
  if (students.isError)
    return (
      <Page>
        <PageHeader title="我的课表" />
        <Panel>
          <StateBlock
            title="课表没有加载出来"
            hint="请刷新页面；如果仍然失败，请联系机构管理员确认账号绑定。"
          />
        </Panel>
      </Page>
    );

  return (
    <Page>
      <PageHeader
        title="我的课表"
        description="已排定与已确认的课次会出现在这里；草稿课次在发布前不展示。"
      />
      <Panel
        head={
          <Toolbar>
            {visibleStudents.length > 1 ? (
              <Select
                allowClear
                placeholder="全部学员"
                aria-label="选择学员"
                style={{ minWidth: 160 }}
                value={studentId}
                onChange={setStudentId}
                options={visibleStudents.map((student) => ({
                  value: student.id,
                  label: `${student.name}（${student.studentNo}）`,
                }))}
              />
            ) : null}
            <label>
              从{" "}
              <input
                type="date"
                aria-label="开始日期"
                value={from}
                onChange={(event) => setFrom(event.target.value)}
              />
            </label>
            <label>
              到{" "}
              <input
                type="date"
                aria-label="结束日期"
                value={to}
                onChange={(event) => setTo(event.target.value)}
              />
            </label>
          </Toolbar>
        }
        headEnd={<span>共 {lessons.data?.length ?? 0} 节课</span>}
      >
        {!rangeValid ? (
          <Alert type="warning" showIcon message="结束日期不能早于开始日期" />
        ) : lessons.isError ? (
          <StateBlock
            title="课表没有加载出来"
            hint={
              lessons.error instanceof Error
                ? lessons.error.message
                : "请稍后重试。"
            }
          />
        ) : (
          <Table<PortalLesson>
            rowKey={(row) =>
              `${row.studentId}-${row.classId}-${row.lessonDate}-${row.startsAt}`
            }
            size="middle"
            columns={columns}
            dataSource={lessons.data ?? []}
            pagination={false}
            locale={{ emptyText: "这段时间没有安排课次。" }}
          />
        )}
      </Panel>
    </Page>
  );
}

function isoDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function addDays(date: Date, days: number) {
  const next = new Date(date);
  next.setDate(next.getDate() + days);
  return next;
}
