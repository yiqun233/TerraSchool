import { useQuery } from "@tanstack/react-query";
import { api } from "../../shared/http";
import { useState } from "react";
import type { StatusTone } from "../../shared/ui/Page";
import {
  Alert,
  Button,
  Card,
  Input,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import type { TeacherWorkbench, TeacherWorkbenchClass } from "./teachingTypes";

export const CLASS_STATUS: Record<string, { label: string; tone: StatusTone }> =
  {
    DRAFT: { label: "待定班", tone: "neutral" },
    ACTIVE: { label: "新班", tone: "info" },
    STARTED: { label: "已开班", tone: "ok" },
    CLOSED: { label: "已结班", tone: "neutral" },
    CANCELED: { label: "取消班", tone: "danger" },
  };
/** 课次状态的中文文案；工作台主列表与教师课表面板共用。 */
export const LESSON_STATUS: Record<string, string> = {
  DRAFT: "草稿",
  PUBLISHED: "已发布",
  CONFIRMED: "已确认",
  CLOSED: "已关闭",
  CANCELLED: "已取消",
};

/**
 * 教师本人课表与班级工作台。
 *
 * 纯展示：日期范围与查询结果都由主组件持有。工作台只读，不提交任何状态变更，
 * 点击班级时把选中的班级 id 交给主组件去打开抽屉。
 */
export function TeacherWorkbenchPanel({
  from,
  to,
  onFromChange,
  onToChange,
  data,
  error,
  fetching,
  onRefresh,
  onOpenClass,
}: {
  from: string;
  to: string;
  onFromChange: (value: string) => void;
  onToChange: (value: string) => void;
  data: TeacherWorkbench | undefined;
  error: Error | null;
  fetching: boolean;
  onRefresh: () => void;
  onOpenClass: (classId: string) => void;
}) {
  const [show, setShow] = useState(false);
  const mine = useQuery({
    queryKey: ["teacher-my-achievements", from, to],
    enabled: show && !!from && !!to && from <= to,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/me/achievements",
        { params: { query: { from, to } }, signal },
      );
      if (!response.ok || !data)
        throw new Error("本人业绩查询失败，请检查日期或权限");
      return data;
    },
  });
  return (
    <Card
      title="教师本人课表与班级工作台"
      size="small"
      style={{ marginBottom: 12 }}
    >
      <Space wrap style={{ marginBottom: 12 }}>
        <Input
          aria-label="教师课表开始日期"
          type="date"
          value={from}
          onChange={(event) => onFromChange(event.target.value)}
          style={{ width: 170 }}
        />
        <Input
          aria-label="教师课表结束日期"
          type="date"
          value={to}
          onChange={(event) => onToChange(event.target.value)}
          style={{ width: 170 }}
        />
        <Button
          onClick={() => {
            onRefresh();
            if (show && from && to && from <= to) void mine.refetch();
          }}
          loading={fetching}
        >
          刷新本人课表
        </Button>
        <Button onClick={() => setShow(!show)}>
          {show ? "收起本人业绩" : "查看本人业绩"}
        </Button>
      </Space>
      {show &&
        (mine.isError ? (
          <Alert type="error" title="本人业绩查询失败，请核对日期和权限" />
        ) : (
          <Table
            size="small"
            rowKey={(row) => row.teacherId!}
            pagination={false}
            loading={mine.isFetching}
            dataSource={mine.data ?? []}
            scroll={{ x: 640 }}
            columns={[
              { title: "本人业绩", dataIndex: "teacherName" },
              { title: "课次", dataIndex: "lessons" },
              { title: "课时", dataIndex: "hours" },
              { title: "在班报名数", dataIndex: "students" },
              {
                title: "出勤率",
                render: (_, r) =>
                  r.attendanceRecorded ? r.attendanceRate + "%" : "无考勤",
              },
              { title: "课消金额", dataIndex: "consumptionAmount" },
              { title: "活动酬劳", dataIndex: "activityPay" },
            ]}
          />
        ))}
      {error ? <Alert type="error" title={error.message} showIcon /> : null}
      <Table
        rowKey="id"
        size="small"
        loading={fetching}
        dataSource={data?.lessons ?? []}
        pagination={false}
        columns={[
          { title: "日期", dataIndex: "lessonDate" },
          {
            title: "时间",
            render: (
              _: unknown,
              row: NonNullable<TeacherWorkbench["lessons"]>[number],
            ) => `${row.startsAt}–${row.endsAt}`,
          },
          { title: "班级", dataIndex: "className" },
          { title: "课程", dataIndex: "curriculumName" },
          { title: "课题", dataIndex: "topic" },
          { title: "教室", dataIndex: "roomName" },
          {
            title: "状态",
            dataIndex: "status",
            render: (status: string) => (
              <Tag>{LESSON_STATUS[status] ?? status}</Tag>
            ),
          },
        ]}
        locale={{
          emptyText: "该时间范围内暂无本人授课课次，或账号尚未绑定教师资料",
        }}
      />
      <Typography.Text type="secondary">
        授课班级：
        {(data?.classes ?? [])
          .map((item) => `${item.name}（${item.lessonCount} 次）`)
          .join("、") || "暂无"}
      </Typography.Text>
      <Table
        rowKey="id"
        size="small"
        style={{ marginTop: 8 }}
        scroll={{ x: 560 }}
        dataSource={data?.classes ?? []}
        pagination={false}
        columns={[
          { title: "本人任教班级", dataIndex: "name" },
          { title: "课程", dataIndex: "curriculumName" },
          {
            title: "班级状态",
            dataIndex: "status",
            render: (status: string) => CLASS_STATUS[status]?.label ?? status,
          },
          {
            title: "工作台",
            render: (_: unknown, row: TeacherWorkbenchClass) => (
              <Button
                size="small"
                disabled={!row.id}
                onClick={() => {
                  if (row.id) onOpenClass(row.id);
                }}
              >
                查看班级工作台
              </Button>
            ),
          },
        ]}
        locale={{ emptyText: "暂无本人任教班级" }}
      />
    </Card>
  );
}
