import { useCallback, useEffect, useState } from "react";
import {
  Alert,
  Button,
  Card,
  Drawer,
  Popconfirm,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

/** 后端 SchedulingTaskHttp 的返回结构；新端点未进生成契约，这里就地定义。 */
interface ReasonGroup {
  reason: string;
  severity: string;
  count: number;
  advice: string;
}

interface SummarySnapshot {
  kind?: string;
  classCount?: number;
  total?: number;
  available?: number;
  unavailable?: number;
  reasons?: ReasonGroup[];
  error?: string;
  confirmedCreated?: number;
  confirmedSkipped?: number;
}

interface PreviewSnapshot {
  classId?: string;
  total?: number;
  available?: number;
  skipped?: number;
  teacherName?: string | null;
  roomName?: string | null;
  roomCapacity?: number | null;
  error?: string;
  classes?: PreviewSnapshot[];
}

interface TaskView {
  id: string;
  schoolId: string;
  kind: string;
  status: string;
  createdAt?: string | null;
  confirmedAt?: string | null;
  rerunOf?: string | null;
  preview?: PreviewSnapshot | null;
  summary?: SummarySnapshot | null;
  version?: number;
}

interface TaskPage {
  items: TaskView[];
  total: number;
  page: number;
  size: number;
}

const STATUS_LABEL: Record<string, string> = {
  PREVIEW: "待确认",
  CONFIRMED: "已确认",
  FAILED: "生成失败",
  STALE: "已过期",
};

const STATUS_COLOR: Record<string, string> = {
  PREVIEW: "blue",
  CONFIRMED: "green",
  FAILED: "red",
  STALE: "orange",
};

const KIND_LABEL: Record<string, string> = {
  SINGLE: "单班",
  BATCH: "多班",
};

const SEVERITY_LABEL: Record<string, string> = {
  HARD: "阻断",
  WARN: "提示",
  ERROR: "错误",
};

const REASON_LABEL: Record<string, string> = {
  DUPLICATE: "该时段已存在课次",
  SCHOOL_CLOSED: "学校停课日",
  CLASS_REST_DAY_CONFLICT: "班级休息日",
  TEACHER_AVAILABILITY: "不在教师可授时段",
  LESSON_OUTSIDE_CLASS_PLAN: "超出班级计划日期",
  TEACHER_UNAVAILABLE: "教师该时段不可用",
  ROOM_UNAVAILABLE: "教室该时段被预订",
  TEACHER_MIN_GAP: "与教师上一节课间隔不足",
  LESSON_OVERLAP: "同班时间重叠",
  TEACHER_CLASH: "教师已有课",
  ROOM_CLASH: "教室已占用",
  ROOM_BOOKED: "教室已被预订",
  ROOM_BOOKING_CONFLICT: "教室已有预订",
  NO_TEACHER_CANDIDATE: "学校内没有可用教师",
  NO_ROOM_CANDIDATE: "没有容量足够的可用教室",
  ROOM_CAPACITY_INSUFFICIENT: "教室容量不足",
  ROOM_CAPACITY_UNKNOWN: "教室容量未维护",
  CLASS_NOT_ACTIVE: "班级不在可排课状态",
  CLASS_SCHEDULE_LOCKED: "班级课表已锁定",
};

const CODE_MESSAGE: Record<string, string> = {
  SCHEDULING_TASK_ALREADY_CONFIRMED: "该任务已经确认过，不能重复确认。",
  SCHEDULING_TASK_STALE: "该任务已过期，请重跑后再确认。",
  SCHEDULING_TASK_NOT_PREVIEW: "只有待确认的任务可以确认。",
  IDEMPOTENCY_MISMATCH: "同一请求号对应了不同内容，请刷新后重试。",
};

/**
 * 排课任务抽屉：列出保存过的预览快照，可打开、重跑与确认。
 *
 * 失败解释只读任务里的 summary 快照：按原因聚合计数并给一句建议，不改逐时段结构。
 */
export function ScheduledTasksDrawer({
  schoolId,
  onClose,
  onUnauthorized,
  onChanged,
}: {
  schoolId: string | null;
  onClose: () => void;
  onUnauthorized: () => void;
  onChanged?: () => void;
}) {
  const [tasks, setTasks] = useState<TaskView[]>([]);
  const [status, setStatus] = useState<string | undefined>(undefined);
  const [selected, setSelected] = useState<TaskView | null>(null);
  const [busy, setBusy] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [message, setMessage] = useState("");

  const load = useCallback(async () => {
    if (!schoolId) return;
    setLoading(true);
    setError("");
    try {
      const query =
        "/api/teaching/scheduling-tasks?schoolId=" +
        encodeURIComponent(schoolId) +
        "&page=1&size=50" +
        (status ? "&status=" + encodeURIComponent(status) : "");
      const response = await fetch(query, { credentials: "same-origin" });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError("无法读取排课任务，请核对权限后重试。");
        return;
      }
      const page = (await response.json()) as TaskPage;
      setTasks(page.items ?? []);
    } catch {
      setError("网络中断，无法读取排课任务。");
    } finally {
      setLoading(false);
    }
  }, [onUnauthorized, schoolId, status]);

  useEffect(() => {
    void load();
  }, [load]);

  async function act(task: TaskView, action: "rerun" | "confirm") {
    setBusy(true);
    setError("");
    setMessage("");
    try {
      const token = await csrf();
      const response = await fetch(
        "/api/teaching/scheduling-tasks/" + task.id + "/" + action,
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({ requestId: newRequestId() }),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        let code = "";
        try {
          const body = (await response.json()) as { code?: string };
          code = body.code ?? "";
        } catch {
          code = "";
        }
        setError(
          CODE_MESSAGE[code] ??
            (action === "rerun"
              ? "重跑失败，请稍后重试。"
              : "确认失败，请稍后重试。"),
        );
        return;
      }
      const body = (await response.json()) as
        | TaskView
        | { task?: TaskView; created?: number; skipped?: number };
      const updated =
        "task" in body && body.task ? body.task : (body as TaskView);
      setSelected((current) =>
        current && current.id === updated.id ? updated : current,
      );
      setMessage(
        action === "rerun"
          ? "已按当前数据重算预览，请查看新的失败解释。"
          : "已确认排课任务并写入草稿课次。",
      );
      await load();
      onChanged?.();
    } catch {
      setError("网络中断，任务状态未确认，请刷新后核对。");
    } finally {
      setBusy(false);
    }
  }

  const reasons = selected?.summary?.reasons ?? [];

  return (
    <Drawer title="最近排课任务" open size="large" onClose={onClose}>
      {!schoolId ? (
        <Alert
          type="info"
          showIcon
          title="先选择学校"
          description="排课任务按学校隔离，请在上方切换学校后再查看。"
        />
      ) : null}
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {message ? <Alert title={message} type="success" showIcon /> : null}
      <Space wrap style={{ marginBottom: 12 }}>
        <Select
          allowClear
          placeholder="全部状态"
          style={{ width: 140 }}
          value={status}
          onChange={(value) => setStatus(value)}
          options={Object.entries(STATUS_LABEL).map(([value, label]) => ({
            value,
            label,
          }))}
        />
        <Button
          onClick={() => void load()}
          loading={loading}
          disabled={!schoolId}
        >
          刷新
        </Button>
      </Space>
      <Table
        rowKey="id"
        size="small"
        loading={loading}
        dataSource={tasks}
        pagination={false}
        locale={{ emptyText: "还没有保存过排课任务" }}
        columns={[
          {
            title: "创建时间",
            dataIndex: "createdAt",
            render: (value?: string | null) =>
              value ? value.replace("T", " ").slice(0, 19) : "—",
          },
          {
            title: "类型",
            dataIndex: "kind",
            render: (value: string) => KIND_LABEL[value] ?? value,
          },
          {
            title: "状态",
            dataIndex: "status",
            render: (value: string) => (
              <Tag color={STATUS_COLOR[value] ?? "default"}>
                {STATUS_LABEL[value] ?? value}
              </Tag>
            ),
          },
          {
            title: "可排/候选",
            render: (_: unknown, task: TaskView) =>
              (task.summary?.available ?? 0) +
              " / " +
              (task.summary?.total ?? 0),
          },
          {
            title: "操作",
            render: (_: unknown, task: TaskView) => (
              <Space size="small">
                <Button size="small" onClick={() => setSelected(task)}>
                  详情
                </Button>
                <Button
                  size="small"
                  disabled={busy}
                  onClick={() => void act(task, "rerun")}
                >
                  重跑
                </Button>
                <Popconfirm
                  title="按保存的规则生成草稿课次？"
                  description="只写入可排时段，冲突时段仍会被跳过。"
                  okText="确认"
                  cancelText="取消"
                  disabled={busy || task.status !== "PREVIEW"}
                  onConfirm={() => void act(task, "confirm")}
                >
                  <Button
                    size="small"
                    type="primary"
                    disabled={busy || task.status !== "PREVIEW"}
                  >
                    确认
                  </Button>
                </Popconfirm>
              </Space>
            ),
          },
        ]}
      />
      {selected ? (
        <Card
          size="small"
          title="任务详情"
          style={{ marginTop: 12 }}
          extra={
            <Button size="small" onClick={() => setSelected(null)}>
              收起
            </Button>
          }
        >
          <Space wrap>
            <Tag color={STATUS_COLOR[selected.status] ?? "default"}>
              {STATUS_LABEL[selected.status] ?? selected.status}
            </Tag>
            <Typography.Text type="secondary">
              任务 {selected.id}
            </Typography.Text>
            {selected.rerunOf ? (
              <Typography.Text type="secondary">
                重跑自 {selected.rerunOf}
              </Typography.Text>
            ) : null}
          </Space>
          <Typography.Text
            type="secondary"
            style={{ display: "block", marginTop: 8 }}
          >
            候选 {selected.summary?.total ?? 0} 个时段，可排
            {selected.summary?.available ?? 0} 个，跳过
            {selected.summary?.unavailable ?? 0} 个
          </Typography.Text>
          {selected.summary?.error ? (
            <Alert
              type="error"
              showIcon
              style={{ marginTop: 8 }}
              title="整单未能生成预览"
              description={
                (REASON_LABEL[selected.summary.error] ??
                  selected.summary.error) + "；请先补齐班级状态或资源后再重跑。"
              }
            />
          ) : null}
          <Table
            rowKey={(row) => row.reason + row.severity}
            size="small"
            style={{ marginTop: 8 }}
            pagination={false}
            dataSource={reasons}
            locale={{ emptyText: "没有冲突，全部时段可排" }}
            columns={[
              {
                title: "原因",
                dataIndex: "reason",
                render: (value: string) => REASON_LABEL[value] ?? value,
              },
              {
                title: "级别",
                dataIndex: "severity",
                render: (value: string) => (
                  <Tag color={value === "WARN" ? "orange" : "red"}>
                    {SEVERITY_LABEL[value] ?? value}
                  </Tag>
                ),
              },
              { title: "时段数", dataIndex: "count" },
              { title: "建议", dataIndex: "advice" },
            ]}
          />
        </Card>
      ) : null}
    </Drawer>
  );
}
