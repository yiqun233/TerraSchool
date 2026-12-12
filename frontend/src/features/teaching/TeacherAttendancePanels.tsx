import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Input,
  Modal,
  Select,
  Space,
  Statistic,
  Switch,
  Table,
  Tag,
  Typography,
} from "antd";
import { csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

/** 教师课次签到视图（服务端 TeacherCheckInView）。 */
interface TeacherCheckInView {
  id: string;
  lessonId: string;
  lessonDate: string;
  startsAt: string;
  endsAt: string;
  className: string;
  teacherId: string;
  teacherName: string;
  checkInAt: string;
  source: string;
  status: string;
  lateMinutes: number;
}

/** 本人某日的课次与签到状态（服务端 MyCheckInRow）。 */
interface MyCheckInRow {
  lessonId: string;
  checkInId?: string;
  className?: string;
  lessonDate?: string;
  startsAt?: string;
  endsAt?: string;
  topic?: string;
  checkInAt?: string;
  status?: string;
  lateMinutes?: number;
}

/** 员工考勤台账行（服务端 TeacherAttendanceRow）。 */
interface TeacherAttendanceRow {
  id: string;
  lessonId: string;
  className?: string;
  teacherId: string;
  teacherName: string;
  attendanceDate: string;
  startsAt?: string;
  endsAt?: string;
  result: string;
  lateMinutes?: number;
  source: string;
  checkInAt?: string;
  correctedAt?: string;
  correctionReason?: string;
  appealPending?: boolean;
  version: number;
}

interface TeacherAttendanceLedger {
  from: string;
  to: string;
  onTime: number;
  late: number;
  absent: number;
  pendingAppeals: number;
  rows: TeacherAttendanceRow[];
}

interface AttendanceAppealView {
  id: string;
  lessonId: string;
  lessonDate: string;
  className?: string;
  teacherName?: string;
  currentResult: string;
  requestedResult: string;
  reason: string;
  evidence?: string;
  status: string;
  decisionNote?: string;
  createdAt?: string;
  version: number;
}

interface DailyDigestSettingView {
  schoolId: string;
  enabled: boolean;
  digestTime: string;
  recipients: string;
  lastDigestDay?: string;
  version: number;
}

const RESULT_LABEL: Record<string, { text: string; color: string }> = {
  ON_TIME: { text: "准时", color: "green" },
  LATE: { text: "迟到", color: "orange" },
  ABSENT: { text: "未签到", color: "red" },
};

const SOURCE_LABEL: Record<string, string> = {
  AUTO: "系统生成",
  MANUAL: "教务更正",
  APPEAL: "申诉改判",
  TEACHER: "教师本人",
  ADMIN: "教务代签",
};

const APPEAL_LABEL: Record<string, { text: string; color: string }> = {
  PENDING: { text: "待处理", color: "gold" },
  APPROVED: { text: "已通过", color: "green" },
  REJECTED: { text: "已驳回", color: "default" },
};

function todayText(offsetDays = 0) {
  const date = new Date();
  date.setDate(date.getDate() + offsetDays);
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function resultTag(result: string) {
  const meta = RESULT_LABEL[result] ?? { text: result, color: "default" };
  return <Tag color={meta.color}>{meta.text}</Tag>;
}

/** 统一读 JSON 的 GET，401 交给调用方登出，其它错误抛中文提示。 */
async function readJson<T>(
  url: string,
  onUnauthorized: () => void,
): Promise<T | null> {
  const response = await fetch(url, { credentials: "same-origin" });
  if (response.status === 401) {
    onUnauthorized();
    return null;
  }
  if (response.status === 403) return null;
  if (!response.ok) throw new Error("读取失败，请核对权限后重试。");
  return (await response.json()) as T;
}

/** 教师本人签到：只看当天课次，未签到的课次可当场签到。 */
export function TeacherCheckInPanel({
  schoolId,
  onUnauthorized,
}: {
  schoolId: string;
  onUnauthorized: () => void;
}) {
  const [day, setDay] = useState(() => todayText());
  const [busyLesson, setBusyLesson] = useState<string>("");
  const [error, setError] = useState("");
  const [hint, setHint] = useState("");
  const queryClient = useQueryClient();
  const checkIns = useQuery({
    queryKey: ["teacher-check-ins", schoolId, day],
    enabled: Boolean(schoolId && day),
    queryFn: async () =>
      (await readJson<MyCheckInRow[]>(
        `/api/teaching/teacher-check-ins?schoolId=${encodeURIComponent(schoolId)}&date=${encodeURIComponent(day)}`,
        onUnauthorized,
      )) ?? [],
  });
  async function checkIn(row: MyCheckInRow) {
    if (!row.lessonId) return;
    setBusyLesson(row.lessonId);
    setError("");
    setHint("");
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/teaching/lessons/${encodeURIComponent(row.lessonId)}/check-in`,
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
      if (response.status === 403) {
        setError("签到失败：只能签本人任教的课次，且需要教师签到权限。");
        return;
      }
      if (!response.ok) {
        setError("签到失败，请刷新课次后重试。");
        return;
      }
      const view = (await response.json()) as TeacherCheckInView;
      setHint(
        view.status === "LATE"
          ? `已签到，判定迟到 ${view.lateMinutes} 分钟。`
          : "已签到，判定准时。",
      );
      await queryClient.invalidateQueries({ queryKey: ["teacher-check-ins"] });
    } catch {
      setError("签到结果未确认，请刷新后核对；重复签到不会重复记账。");
    } finally {
      setBusyLesson("");
    }
  }
  return (
    <Card title="我的签到" size="small" style={{ marginBottom: 12 }}>
      <Space wrap style={{ marginBottom: 12 }}>
        <Input
          aria-label="签到日期"
          type="date"
          value={day}
          onChange={(event) => setDay(event.target.value)}
          style={{ width: 170 }}
        />
        <Button
          onClick={() => void checkIns.refetch()}
          loading={checkIns.isFetching}
        >
          刷新课次
        </Button>
        <Typography.Text type="secondary">
          签到只记录本人任教课次；未签到不阻断上课，由考勤台账标记。
        </Typography.Text>
      </Space>
      {error ? <Alert type="error" showIcon title={error} /> : null}
      {hint ? <Alert type="success" showIcon title={hint} /> : null}
      {checkIns.error ? (
        <Alert type="error" showIcon title={checkIns.error.message} />
      ) : null}
      <Table
        rowKey="lessonId"
        size="small"
        loading={checkIns.isFetching}
        dataSource={checkIns.data ?? []}
        pagination={false}
        locale={{ emptyText: "该日期没有本人任教的课次" }}
        columns={[
          {
            title: "时间",
            render: (_, row) => `${row.startsAt ?? ""}-${row.endsAt ?? ""}`,
          },
          { title: "班级", dataIndex: "className" },
          { title: "主题", dataIndex: "topic" },
          {
            title: "签到",
            render: (_, row) =>
              row.checkInAt
                ? `${row.checkInAt}${row.status ? `（${RESULT_LABEL[row.status]?.text ?? row.status}）` : ""}`
                : "未签到",
          },
          {
            title: "操作",
            render: (_, row) =>
              row.checkInAt ? (
                <Tag color="green">已签到</Tag>
              ) : (
                <Button
                  size="small"
                  loading={busyLesson === row.lessonId}
                  onClick={() => void checkIn(row)}
                >
                  签到
                </Button>
              ),
          },
        ]}
      />
    </Card>
  );
}

/** 教师考勤台账与申诉：教务按日期区间核对结果、手工更正并处理申诉。 */
export function TeacherAttendancePanel({
  schoolId,
  canMaintain,
  onUnauthorized,
}: {
  schoolId: string;
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const [from, setFrom] = useState(() => todayText(-7));
  const [to, setTo] = useState(() => todayText());
  const [appealStatus, setAppealStatus] = useState("PENDING");
  const [correctFor, setCorrectFor] = useState<TeacherAttendanceRow | null>(
    null,
  );
  const [correctResult, setCorrectResult] = useState("ON_TIME");
  const [correctReason, setCorrectReason] = useState("");
  const [decideFor, setDecideFor] = useState<AttendanceAppealView | null>(null);
  const [decideNote, setDecideNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const queryClient = useQueryClient();
  const ledger = useQuery({
    queryKey: ["teacher-attendance", schoolId, from, to],
    enabled: Boolean(schoolId && from && to),
    queryFn: async () =>
      readJson<TeacherAttendanceLedger>(
        `/api/teaching/teacher-attendance?schoolId=${encodeURIComponent(schoolId)}&from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`,
        onUnauthorized,
      ),
  });
  const appeals = useQuery({
    queryKey: ["teacher-attendance-appeals", schoolId, appealStatus, from, to],
    enabled: Boolean(schoolId && from && to),
    queryFn: async () =>
      (await readJson<AttendanceAppealView[]>(
        `/api/teaching/teacher-attendance-appeals?schoolId=${encodeURIComponent(schoolId)}&status=${encodeURIComponent(appealStatus)}&from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`,
        onUnauthorized,
      )) ?? [],
  });
  async function post(url: string, body: unknown) {
    const token = await csrf();
    return fetch(url, {
      method: "POST",
      credentials: "same-origin",
      headers: {
        "Content-Type": "application/json",
        [token.headerName!]: token.token!,
      },
      body: JSON.stringify(body),
    });
  }
  async function submitCorrection() {
    if (!correctFor) return;
    setBusy(true);
    setError("");
    try {
      const response = await post(
        `/api/teaching/teacher-attendance/${encodeURIComponent(correctFor.id)}/correct`,
        {
          result: correctResult,
          reason: correctReason.trim(),
          expectedVersion: correctFor.version,
          requestId: newRequestId(),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        setError("台账已被他人更新，请刷新后重新核对再更正。");
        return;
      }
      if (!response.ok) {
        setError("更正失败：需要教师考勤维护权限。");
        return;
      }
      setCorrectFor(null);
      setCorrectReason("");
      await queryClient.invalidateQueries({ queryKey: ["teacher-attendance"] });
    } catch {
      setError("更正结果未确认，请刷新台账核对。");
    } finally {
      setBusy(false);
    }
  }
  async function submitDecision(
    appeal: AttendanceAppealView,
    decision: string,
  ) {
    setBusy(true);
    setError("");
    try {
      const response = await post(
        `/api/teaching/teacher-attendance-appeals/${encodeURIComponent(appeal.id)}/decide`,
        { decision, note: decideNote.trim(), requestId: newRequestId() },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        setError("该申诉已被处理或状态已变化，请刷新后核对。");
        return;
      }
      if (!response.ok) {
        setError("处理申诉失败：需要教师考勤维护权限。");
        return;
      }
      setDecideFor(null);
      setDecideNote("");
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["teacher-attendance"] }),
        queryClient.invalidateQueries({
          queryKey: ["teacher-attendance-appeals"],
        }),
      ]);
    } catch {
      setError("处理结果未确认，请刷新后核对。");
    } finally {
      setBusy(false);
    }
  }
  const summary = ledger.data;
  return (
    <Card title="教师考勤台账" size="small" style={{ marginBottom: 12 }}>
      <Space wrap style={{ marginBottom: 12 }}>
        <Input
          aria-label="考勤开始日期"
          type="date"
          value={from}
          onChange={(event) => setFrom(event.target.value)}
          style={{ width: 170 }}
        />
        <Input
          aria-label="考勤结束日期"
          type="date"
          value={to}
          onChange={(event) => setTo(event.target.value)}
          style={{ width: 170 }}
        />
        <Button
          onClick={() => void ledger.refetch()}
          loading={ledger.isFetching}
        >
          刷新台账
        </Button>
        <Typography.Text type="secondary">
          课次开始后按签到时间自动结算，未签到记为未签到。区间最多 366 天。
        </Typography.Text>
      </Space>
      {error ? <Alert type="error" showIcon title={error} /> : null}
      {ledger.error ? (
        <Alert type="error" showIcon title={ledger.error.message} />
      ) : null}
      <Space size="large" style={{ marginBottom: 12 }}>
        <Statistic title="准时" value={summary?.onTime ?? 0} />
        <Statistic title="迟到" value={summary?.late ?? 0} />
        <Statistic title="未签到" value={summary?.absent ?? 0} />
        <Statistic title="待处理申诉" value={summary?.pendingAppeals ?? 0} />
      </Space>
      <Table
        rowKey="id"
        size="small"
        loading={ledger.isFetching}
        dataSource={summary?.rows ?? []}
        pagination={{ pageSize: 50, showSizeChanger: false }}
        locale={{ emptyText: "该区间还没有结算的课次" }}
        columns={[
          { title: "日期", dataIndex: "attendanceDate" },
          {
            title: "时间",
            render: (_, row) => `${row.startsAt ?? ""}-${row.endsAt ?? ""}`,
          },
          { title: "班级", dataIndex: "className" },
          { title: "教师", dataIndex: "teacherName" },
          { title: "结果", render: (_, row) => resultTag(row.result) },
          { title: "迟到分钟", dataIndex: "lateMinutes" },
          {
            title: "来源",
            render: (_, row) => SOURCE_LABEL[row.source] ?? row.source,
          },
          { title: "签到时间", dataIndex: "checkInAt" },
          {
            title: "更正",
            render: (_, row) =>
              row.correctionReason ? (
                <Typography.Text type="secondary">
                  {row.correctionReason}
                </Typography.Text>
              ) : (
                "—"
              ),
          },
          {
            title: "操作",
            render: (_, row) => (
              <Space>
                {row.appealPending ? <Tag color="gold">申诉待处理</Tag> : null}
                {canMaintain ? (
                  <Button
                    size="small"
                    onClick={() => {
                      setCorrectResult(row.result);
                      setCorrectReason("");
                      setCorrectFor(row);
                    }}
                  >
                    更正
                  </Button>
                ) : null}
              </Space>
            ),
          },
        ]}
      />
      <Typography.Title level={5} style={{ marginTop: 16 }}>
        考勤申诉
      </Typography.Title>
      <Space wrap style={{ marginBottom: 12 }}>
        <Select
          aria-label="申诉状态"
          value={appealStatus}
          onChange={setAppealStatus}
          style={{ width: 160 }}
          options={[
            { value: "PENDING", label: "待处理" },
            { value: "APPROVED", label: "已通过" },
            { value: "REJECTED", label: "已驳回" },
          ]}
        />
        <Button
          onClick={() => void appeals.refetch()}
          loading={appeals.isFetching}
        >
          刷新申诉
        </Button>
      </Space>
      {appeals.error ? (
        <Alert type="error" showIcon title={appeals.error.message} />
      ) : null}
      <Table
        rowKey="id"
        size="small"
        loading={appeals.isFetching}
        dataSource={appeals.data ?? []}
        pagination={{ pageSize: 50, showSizeChanger: false }}
        locale={{ emptyText: "没有符合条件的申诉" }}
        columns={[
          { title: "课次日期", dataIndex: "lessonDate" },
          { title: "班级", dataIndex: "className" },
          { title: "教师", dataIndex: "teacherName" },
          {
            title: "当前结果",
            render: (_, row) => resultTag(row.currentResult),
          },
          {
            title: "申诉为",
            render: (_, row) => resultTag(row.requestedResult),
          },
          { title: "原因", dataIndex: "reason" },
          { title: "证据", dataIndex: "evidence" },
          {
            title: "状态",
            render: (_, row) => {
              const meta = APPEAL_LABEL[row.status] ?? {
                text: row.status,
                color: "default",
              };
              return <Tag color={meta.color}>{meta.text}</Tag>;
            },
          },
          {
            title: "处理",
            render: (_, row) =>
              row.status === "PENDING" && canMaintain ? (
                <Space>
                  <Button
                    size="small"
                    onClick={() => {
                      setDecideNote("");
                      setDecideFor(row);
                    }}
                  >
                    审核
                  </Button>
                </Space>
              ) : (
                (row.decisionNote ?? "—")
              ),
          },
        ]}
      />
      <Modal
        title="更正考勤结果"
        open={Boolean(correctFor)}
        onCancel={() => setCorrectFor(null)}
        onOk={() => void submitCorrection()}
        okText="确认更正"
        cancelText="取消"
        confirmLoading={busy}
        okButtonProps={{ disabled: !correctReason.trim() }}
        destroyOnHidden
      >
        <Typography.Paragraph type="secondary">
          更正会保留原值与操作人；若台账已被他人更新，需要刷新后重试。
        </Typography.Paragraph>
        <Select
          aria-label="更正后的结果"
          value={correctResult}
          onChange={setCorrectResult}
          style={{ width: "100%", marginBottom: 12 }}
          options={[
            { value: "ON_TIME", label: "准时" },
            { value: "LATE", label: "迟到" },
            { value: "ABSENT", label: "未签到" },
          ]}
        />
        <Input.TextArea
          aria-label="更正原因"
          placeholder="更正原因（必填，最多 200 字）"
          value={correctReason}
          maxLength={200}
          onChange={(event) => setCorrectReason(event.target.value)}
        />
      </Modal>
      <Modal
        title="处理考勤申诉"
        open={Boolean(decideFor)}
        onCancel={() => setDecideFor(null)}
        footer={null}
        destroyOnHidden
      >
        <Typography.Paragraph type="secondary">
          通过后台账改为申诉结果并留痕；驳回保持原值。
        </Typography.Paragraph>
        <Input.TextArea
          aria-label="处理意见"
          placeholder="处理意见（最多 200 字）"
          value={decideNote}
          maxLength={200}
          onChange={(event) => setDecideNote(event.target.value)}
          style={{ marginBottom: 12 }}
        />
        <Space>
          <Button
            type="primary"
            loading={busy}
            onClick={() =>
              decideFor && void submitDecision(decideFor, "APPROVED")
            }
          >
            通过申诉
          </Button>
          <Button
            loading={busy}
            onClick={() =>
              decideFor && void submitDecision(decideFor, "REJECTED")
            }
          >
            驳回申诉
          </Button>
        </Space>
      </Modal>
    </Card>
  );
}

/** 日课表推送设置：开关、推送时间与接收对象；可手工触发一次当日推送。 */
export function DailyDigestSettingPanel({
  schoolId,
  canMaintain,
  onUnauthorized,
}: {
  schoolId: string;
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const [enabled, setEnabled] = useState(true);
  const [digestTime, setDigestTime] = useState("20:00");
  const [recipients, setRecipients] = useState("TEACHER");
  const [loadedAt, setLoadedAt] = useState("");
  const [result, setResult] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const setting = useQuery({
    queryKey: ["daily-digest-setting", schoolId],
    enabled: Boolean(schoolId),
    queryFn: async () => {
      const view = await readJson<DailyDigestSettingView>(
        `/api/teaching/daily-digest-setting?schoolId=${encodeURIComponent(schoolId)}`,
        onUnauthorized,
      );
      if (view && view.schoolId !== loadedAt) {
        setEnabled(view.enabled);
        setDigestTime(view.digestTime);
        setRecipients(view.recipients);
        setLoadedAt(view.schoolId);
      }
      return view;
    },
  });
  async function save() {
    setBusy(true);
    setError("");
    setResult("");
    try {
      const token = await csrf();
      const response = await fetch("/api/teaching/daily-digest-setting", {
        method: "PUT",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify({
          schoolId,
          enabled,
          digestTime,
          recipients,
          requestId: newRequestId(),
        }),
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 403) {
        setError("保存失败：需要教务维护权限。");
        return;
      }
      if (!response.ok) {
        setError("保存失败：请核对推送时间格式（HH:mm）。");
        return;
      }
      setResult("已保存日课表推送设置。");
      await setting.refetch();
    } catch {
      setError("保存结果未确认，请刷新后核对。");
    } finally {
      setBusy(false);
    }
  }
  async function runNow() {
    setBusy(true);
    setError("");
    setResult("");
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/teaching/daily-digest/run?schoolId=${encodeURIComponent(schoolId)}&requestId=${encodeURIComponent(newRequestId())}`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 403) {
        setError("触发失败：需要教务维护权限。");
        return;
      }
      if (!response.ok) {
        setError("触发失败，请稍后重试。");
        return;
      }
      const view = (await response.json()) as {
        disabled?: boolean;
        lessons?: number;
        notifications?: number;
      };
      setResult(
        view.disabled
          ? "当日推送已完成或已关闭，不重复发送。"
          : `已推送 ${view.lessons ?? 0} 节课次，命中 ${view.notifications ?? 0} 位收件人。`,
      );
      await setting.refetch();
    } catch {
      setError("推送结果未确认，请稍后在通知中心核对。");
    } finally {
      setBusy(false);
    }
  }
  return (
    <Card title="日课表推送" size="small" style={{ marginBottom: 12 }}>
      <Typography.Paragraph type="secondary">
        按学校配置的时间给当日有课的教师发送站内课表；同一账号同一天只推一次。
        {setting.data?.lastDigestDay
          ? `最近推送：${setting.data.lastDigestDay}。`
          : ""}
      </Typography.Paragraph>
      {setting.error ? (
        <Alert type="error" showIcon title={setting.error.message} />
      ) : null}
      {error ? <Alert type="error" showIcon title={error} /> : null}
      {result ? <Alert type="success" showIcon title={result} /> : null}
      <Space wrap>
        <Space>
          <Typography.Text>启用推送</Typography.Text>
          <Switch
            aria-label="启用日课表推送"
            checked={enabled}
            disabled={!canMaintain}
            onChange={setEnabled}
          />
        </Space>
        <Input
          aria-label="推送时间"
          type="time"
          value={digestTime}
          disabled={!canMaintain}
          onChange={(event) => setDigestTime(event.target.value)}
          style={{ width: 140 }}
        />
        <Select
          aria-label="接收对象"
          value={recipients}
          disabled={!canMaintain}
          onChange={setRecipients}
          style={{ width: 160 }}
          options={[
            { value: "TEACHER", label: "当日有课教师" },
            { value: "ADVISOR", label: "班主任与顾问" },
            { value: "BOTH", label: "教师 + 顾问" },
          ]}
        />
        <Button
          type="primary"
          loading={busy}
          disabled={!canMaintain}
          onClick={() => void save()}
        >
          保存设置
        </Button>
        <Button
          loading={busy}
          disabled={!canMaintain}
          onClick={() => void runNow()}
        >
          立即推送一次
        </Button>
      </Space>
    </Card>
  );
}
