import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Switch,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";
import { ScheduledTasksDrawer } from "./ScheduledTasksDrawer";

type SchedulePreview = components["schemas"]["SchedulePreview"];
type ScheduleSlot = components["schemas"]["ScheduleSlot"];
type ScheduleRule = components["schemas"]["ScheduleRule"];
type RoomOption = components["schemas"]["RoomOption"];

const DAY_TEXT = /^\d{4}-\d{2}-\d{2}$/;
const TIME_TEXT = /^([01]\d|2[0-3]):[0-5]\d$/;

/**
 * 教室候选只认完整的首日与起止时间；任一字段还不可用时先不请求，避免拿半截输入查错班级。
 */
function roomQueryForm(values: {
  day?: unknown;
  startsAt?: unknown;
  endsAt?: unknown;
}): { day: string; startsAt: string; endsAt: string } | null {
  const day = typeof values.day === "string" ? values.day.trim() : "";
  const startsAt =
    typeof values.startsAt === "string" ? values.startsAt.trim() : "";
  const endsAt = typeof values.endsAt === "string" ? values.endsAt.trim() : "";
  if (
    !DAY_TEXT.test(day) ||
    !TIME_TEXT.test(startsAt) ||
    !TIME_TEXT.test(endsAt)
  )
    return null;
  if (endsAt <= startsAt) return null;
  return { day, startsAt, endsAt };
}

/**
 * 候选标签固定展示名称、编码、校区和容量，供同名不同实体区分。
 * 首日占用/不可用只追加提示，不禁用选项：整段是否可排以逐时段预览和写入复查为准。
 */
function roomOptionLabel(option: RoomOption): string {
  const parts = [
    option.name ?? "未命名教室",
    option.code || "无编码",
    option.campusName || "未归属校区",
    option.capacity == null ? "容量未维护" : `容量 ${option.capacity}`,
  ];
  if (option.reason && option.reason !== "教室容量未维护") {
    parts.push(
      option.reason === "教室容量不足" ? option.reason : `首日${option.reason}`,
    );
  }
  return parts.join(" · ");
}

const WEEKDAYS = [
  { value: 1, label: "周一" },
  { value: 2, label: "周二" },
  { value: 3, label: "周三" },
  { value: 4, label: "周四" },
  { value: 5, label: "周五" },
  { value: 6, label: "周六" },
  { value: 7, label: "周日" },
];

const REASON_LABEL: Record<string, string> = {
  DUPLICATE: "该时段已存在课次",
  SCHOOL_CLOSED: "学校停课日",
  CLASS_REST_DAY_CONFLICT: "班级休息日",
  TEACHER_AVAILABILITY: "不在教师可授时段（提示）",
  LESSON_OUTSIDE_CLASS_PLAN: "超出班级计划日期",
  STUDENT_CLASH: "学员同一时段已有课",
  STUDENT_DISTANCE_CLASH: "学员跨校区通勤时间不足",
  TEACHER_DISTANCE_CLASH: "教师跨校区通勤时间不足",
  CAMPUS_DISTANCE_UNSET: "校区之间的通勤时间尚未维护",
  TEACHER_UNAVAILABLE: "教师该时段不可用（活动/休假）",
  ROOM_UNAVAILABLE: "教室该时段被预订",
  TEACHER_MIN_GAP: "与教师上一节课间隔不足",
  LESSON_OVERLAP: "同班时间重叠",
  TEACHER_CLASH: "教师已有课",
  ROOM_CLASH: "教室已占用",
  ROOM_BOOKED: "教室已被预订",
  NO_TEACHER_CANDIDATE: "学校内没有可用教师",
  NO_ROOM_CANDIDATE: "没有容量足够的可用教室",
  ROOM_CAPACITY_INSUFFICIENT: "所选教室容量不足以容纳当前班级学员",
  ROOM_CAPACITY_UNKNOWN: "教室容量未维护（提示）",
  NO_FEASIBLE_RESOURCE_PAIR: "所选日期范围内无可行的教师与教室组合",
};

/** 保存任务时记录的优化目标：默认选可用天数最多的组合，紧凑模式选日期跨度最小的组合。 */
const OBJECTIVES = [
  { value: "MAXIMIZE_DAYS", label: "优先可用天数最多（默认）" },
  { value: "COMPACT", label: "优先日期跨度最小（紧凑）" },
];

/**
 * 自动排课：按周几与固定时段生成课次。
 *
 * 先预览（不写库），确认后只把可用时段写为草稿课次；冲突时段给出原因，由教务决定是否换时间。
 */
export function SchedulePlanner({
  classId,
  schoolId,
  onClose,
  onScheduled,
  onUnauthorized,
}: {
  classId: string;
  /** 保存任务与最近任务按学校隔离；未传时只做即时预览与确认。 */
  schoolId?: string | null;
  onClose: () => void;
  onScheduled: () => void;
  onUnauthorized: () => void;
}) {
  const [preview, setPreview] = useState<SchedulePreview | null>(null);
  // 确认只复用这次预览真正使用的规则与班级，避免表单随后变化时把另一间教室/另一条规则提交出去。
  const [previewed, setPreviewed] = useState<{
    classId: string;
    rule: ScheduleRule;
  } | null>(null);
  const [busy, setBusy] = useState(false);
  const [tasksOpen, setTasksOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [message, setMessage] = useState("");
  const [form] = Form.useForm();
  const startDate = Form.useWatch("startDate", form);
  const objectiveValue = Form.useWatch("objective", form);
  const startsAtValue = Form.useWatch("startsAt", form);
  const endsAtValue = Form.useWatch("endsAt", form);
  const roomQuery = roomQueryForm({
    day: startDate,
    startsAt: startsAtValue,
    endsAt: endsAtValue,
  });

  const teachers = useQuery({
    queryKey: ["schedule-teachers"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}/options",
        {
          params: { path: { kind: "TEACHER" }, query: { type: "SCHOOL" } },
          signal,
        },
      );
      if (!response.ok || !data) return [];
      return data;
    },
  });
  const rooms = useQuery({
    queryKey: [
      "schedule-rooms",
      classId,
      roomQuery?.day,
      roomQuery?.startsAt,
      roomQuery?.endsAt,
    ],
    enabled: !!roomQuery,
    queryFn: async ({ signal }): Promise<RoomOption[]> => {
      const query = roomQuery;
      if (!query) return [];
      const { data, response } = await api.GET(
        "/api/teaching/classes/{id}/room-options",
        {
          params: {
            path: { id: classId },
            query: {
              day: query.day,
              startsAt: query.startsAt,
              endsAt: query.endsAt,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取可选教室");
      return data;
    },
  });

  // 首日或时段变化后旧候选可能已不含当前教室；清掉旧选择，避免把另一个实体留在表单里。
  useEffect(() => {
    if (!rooms.isSuccess) return;
    const selected = form.getFieldValue("roomId") as string | undefined;
    if (selected && !(rooms.data ?? []).some((item) => item.id === selected)) {
      form.setFieldValue("roomId", undefined);
      setPreview(null);
      setPreviewed(null);
    }
  }, [form, rooms.data, rooms.isSuccess]);

  async function buildRule(): Promise<ScheduleRule | null> {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return null;
    }
    return {
      startDate: values.startDate,
      endDate: values.endDate,
      weekdays: values.weekdays,
      startsAt: values.startsAt,
      endsAt: values.endsAt,
      hours: String(values.hours),
      teacherId: values.teacherId || undefined,
      roomId: values.roomId || undefined,
      teacherName: undefined,
      roomName: undefined,
      topic: values.topic || undefined,
      autoAssignResources: values.autoAssignResources ?? false,
    };
  }

  async function runPreview() {
    const rule = await buildRule();
    if (!rule) return;
    setBusy(true);
    setError("");
    setMessage("");
    setPreview(null);
    setPreviewed(null);
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/teaching/classes/{id}/schedule/preview",
        {
          params: { path: { id: classId } },
          headers: { [token.headerName!]: token.token! },
          body: rule,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        setError("排课规则不合法：请检查日期范围、周几与时段。");
        return;
      }
      if (!response.ok || !data) {
        setError("预览失败，请核对排课权限。");
        return;
      }
      setPreview(data);
      setPreviewed({ classId, rule });
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function runConfirm() {
    if (!previewed || previewed.classId !== classId) {
      setError("请先预览当前班级的排课结果。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/teaching/classes/{id}/schedule/confirm",
        {
          params: { path: { id: classId } },
          headers: { [token.headerName!]: token.token! },
          body: previewed.rule,
        },
      );
      if (!response.ok || !data) {
        setError("确认排课失败，请核对排课权限或稍后重试。");
        return;
      }
      setMessage(
        `已生成 ${data.created} 个草稿课次，跳过 ${data.skipped} 个时段。`,
      );
      setPreview(null);
      setPreviewed(null);
      onScheduled();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  /**
   * 保存任务：把当前规则存成带预览快照的排课任务，供稍后在「最近任务」里重跑或确认。
   *
   * 保存不会写课次；确认仍要走任务的确认动作，写入的是当时的规则快照。
   */
  async function saveTask() {
    const rule = await buildRule();
    if (!rule) return;
    setSaving(true);
    setError("");
    setMessage("");
    try {
      const token = await csrf();
      const response = await fetch("/api/teaching/scheduling-tasks", {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify({
          requestId: newRequestId(),
          kind: "SINGLE",
          schoolId: schoolId ?? undefined,
          classId,
          rule: { ...rule, objective: objectiveValue ?? "MAXIMIZE_DAYS" },
        }),
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 403) {
        setError("当前账号没有保存排课任务的权限。");
        return;
      }
      if (!response.ok) {
        setError("保存排课任务失败，请核对班级状态与规则后重试。");
        return;
      }
      const task = (await response.json()) as { status?: string };
      setMessage(
        task.status === "FAILED"
          ? "任务已保存，但当前数据排不出可用时段；请在「最近任务」里查看失败解释。"
          : "任务已保存，可在「最近任务」里打开、重跑或确认。",
      );
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setSaving(false);
    }
  }

  return (
    <Modal
      title="自动排课"
      open
      width={760}
      onCancel={onClose}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {message ? <Alert title={message} type="success" showIcon /> : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{ autoAssignResources: false }}
        style={{ marginTop: 12 }}
        onValuesChange={() => {
          // 任一输入变化都让旧预览失效，确认按钮随 preview 一起禁用。
          setPreview(null);
          setPreviewed(null);
        }}
      >
        <Space wrap>
          <Form.Item
            label="开始日期"
            name="startDate"
            rules={[{ required: true }]}
          >
            <Input
              placeholder="2026-05-02"
              maxLength={10}
              style={{ width: 140 }}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item
            label="结束日期"
            name="endDate"
            rules={[{ required: true }]}
          >
            <Input
              placeholder="2026-05-23"
              maxLength={10}
              style={{ width: 140 }}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item
            label="每周"
            name="weekdays"
            rules={[{ required: true, message: "选择周几" }]}
          >
            <Select
              mode="multiple"
              style={{ minWidth: 220 }}
              options={WEEKDAYS}
              disabled={busy}
              placeholder="选择周几"
            />
          </Form.Item>
        </Space>
        <Space wrap>
          <Form.Item
            label="开始时间"
            name="startsAt"
            rules={[{ required: true }]}
          >
            <Input
              placeholder="09:00"
              maxLength={5}
              style={{ width: 100 }}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item
            label="结束时间"
            name="endsAt"
            rules={[{ required: true }]}
          >
            <Input
              placeholder="10:00"
              maxLength={5}
              style={{ width: 100 }}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item
            label="每次课时"
            name="hours"
            rules={[{ required: true }]}
            initialValue={1}
          >
            <InputNumber
              min={0.01}
              precision={2}
              style={{ width: 110 }}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item label="教师" name="teacherId">
            <Select
              allowClear
              showSearch
              optionFilterProp="label"
              style={{ width: 150 }}
              options={(teachers.data ?? []).map((item) => ({
                value: item.id,
                label: item.name,
              }))}
              placeholder="可不选"
              disabled={busy}
            />
          </Form.Item>
          <Form.Item
            label="教室"
            name="roomId"
            extra="按首日时段列出真实教室；首日占用或不可用只作提示，逐时段以预览与写入复查为准。"
          >
            <Select
              allowClear
              showSearch
              optionFilterProp="label"
              style={{ width: 280 }}
              options={(rooms.data ?? []).map((item) => ({
                value: item.id,
                label: roomOptionLabel(item),
              }))}
              placeholder={
                roomQuery
                  ? "请选择教室（可不选）"
                  : "先填写有效的首日与起止时间"
              }
              loading={rooms.isFetching}
              notFoundContent={
                !roomQuery
                  ? "先填写有效的首日与起止时间"
                  : rooms.isFetching
                    ? "正在加载教室…"
                    : rooms.isError
                      ? "读取教室失败"
                      : "该班级在当前首日时段没有可选教室"
              }
              disabled={busy}
            />
          </Form.Item>
        </Space>
        {rooms.isError ? (
          <Alert
            type="warning"
            showIcon
            title="无法读取可选教室"
            description="请确认班级、首日与起止时间有效后重试；仅开启“自动选择教师与教室”时，才由系统逐时段选择。"
            action={
              <Button size="small" onClick={() => void rooms.refetch()}>
                重试
              </Button>
            }
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Form.Item
          label="自动选择教师与教室"
          name="autoAssignResources"
          valuePropName="checked"
          extra="按学校内启用状态、已有占用和教室容量，为整组周课选择可行资源。"
        >
          <Switch disabled={busy} />
        </Form.Item>
        <Form.Item
          label="优化目标"
          name="objective"
          initialValue="MAXIMIZE_DAYS"
          extra="自动选择教师与教室时使用；紧凑模式会让整组课尽量落在更短的日期跨度内。"
        >
          <Select options={OBJECTIVES} style={{ width: 260 }} disabled={busy} />
        </Form.Item>
        <Form.Item label="主题" name="topic">
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Space>
          <Button
            onClick={() => void runPreview()}
            loading={busy}
            disabled={busy}
          >
            预览
          </Button>
          <Button
            type="primary"
            onClick={() => void runConfirm()}
            loading={busy}
            disabled={busy || !preview || preview.available === 0}
          >
            确认生成
          </Button>
          <Button
            onClick={() => void saveTask()}
            loading={saving}
            disabled={busy || saving || !schoolId}
          >
            保存任务
          </Button>
          <Button
            onClick={() => setTasksOpen(true)}
            disabled={busy || !schoolId}
          >
            最近任务
          </Button>
          <Typography.Text type="secondary">
            确认后生成的是草稿课次，发布仍走原流程
          </Typography.Text>
        </Space>
      </Form>
      {preview ? <SchedulePreviewCard preview={preview} /> : null}
      {tasksOpen ? (
        <ScheduledTasksDrawer
          schoolId={schoolId ?? null}
          onClose={() => setTasksOpen(false)}
          onUnauthorized={onUnauthorized}
          onChanged={onScheduled}
        />
      ) : null}
    </Modal>
  );
}

/** 预览卡片：可排数量、跳过数量与逐时段原因（单独导出便于测试）。 */
export function SchedulePreviewCard({ preview }: { preview: SchedulePreview }) {
  const capacityUnmaintained =
    !!preview.roomName && preview.roomCapacity == null;
  return (
    <Card size="small" title="预览" style={{ marginTop: 12 }}>
      <Space wrap>
        <Tag color="blue">可排 {preview.available}</Tag>
        <Tag color="red">跳过 {preview.skipped}</Tag>
        <Typography.Text type="secondary">
          共 {preview.total} 个候选时段
        </Typography.Text>
      </Space>
      <Typography.Text
        type="secondary"
        style={{ display: "block", marginTop: 8 }}
      >
        教师：{preview.teacherName ?? "未分配"}；教室：
        {preview.roomName ?? "未分配"}
      </Typography.Text>
      {capacityUnmaintained ? (
        <Space wrap style={{ marginTop: 8 }}>
          <Tag color="orange">教室容量未维护</Tag>
          <Typography.Text type="secondary">
            所选教室没有容量记录，预览与写入不会因此阻断；确认前请复核教室是否满足班级人数。
          </Typography.Text>
        </Space>
      ) : null}
      <Table
        rowKey="lessonDate"
        size="small"
        style={{ marginTop: 8 }}
        dataSource={preview.slots ?? []}
        pagination={false}
        columns={[
          { title: "日期", dataIndex: "lessonDate" },
          {
            title: "时段",
            render: (_: unknown, slot: ScheduleSlot) =>
              `${slot.startsAt}-${slot.endsAt}`,
          },
          {
            title: "结果",
            dataIndex: "available",
            render: (available: boolean) =>
              available ? (
                <Tag color="green">可排</Tag>
              ) : (
                <Tag color="red">跳过</Tag>
              ),
          },
          {
            title: "原因",
            dataIndex: "reason",
            render: (reason?: string) =>
              reason ? (REASON_LABEL[reason] ?? reason) : "—",
          },
        ]}
      />
    </Card>
  );
}
