import { useRef, useState } from "react";
import { STATUS_LABEL } from "../enrollment/enrollmentShared";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Radio,
  Select,
  Space,
  Switch,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { businessError } from "../shared/commercial";
import type { components } from "../../shared/generated/api";
import { useSchoolDictionaryLabels } from "../shared/schoolDictionaryLabels";
import type { LessonView, ClassMemberView, Curriculum } from "./teachingTypes";
import { newRequestId } from "../../shared/ids";
import { LessonExceptionEffects } from "./LessonExceptionDialogs";

/**
 * 教务工作台的弹窗与面板：发布/关闭课次、调课、换课、补课、考勤、名额、建班、对账。
 *
 * 单独成文件是因为它们共享同一个“草稿 → 提交 → 版本冲突重载”的交互模式，
 * 与工作台的列表/筛选状态无关；放在一起会让 2600 行的页面文件继续膨胀。
 */

/** 考勤来源：DEVICE 仅预留，设备签到接口尚未接入。 */
const ATTENDANCE_SOURCE: Record<string, string> = {
  ADMIN: "管理员登记",
  MANUAL: "手工录入",
  DEVICE: "设备签到",
};

function lessonDurationMinutes(lesson: LessonView) {
  const minutes = (value: string | null | undefined) => {
    const [hours, remainder] = (value ?? "").slice(0, 5).split(":").map(Number);
    return hours * 60 + remainder;
  };
  return minutes(lesson.endsAt) - minutes(lesson.startsAt);
}

export function PublishLessonButton({
  lesson,
  onDone,
  onError,
}: {
  lesson: LessonView;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);

  async function publish() {
    setBusy(true);
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/teaching/lessons/{id}/publish",
        {
          params: { path: { id: lesson.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: lesson.version },
        },
      );
      if (response.status === 409) {
        onError(businessError(problem, "课次状态已变化，请刷新后再发布。"));
        onDone();
        return;
      }
      if (!response.ok) {
        onError("发布失败，请核对教务维护权限。");
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Button size="small" disabled={busy} onClick={() => void publish()}>
      发布
    </Button>
  );
}

export function CloseLessonButton({
  lesson,
  onDone,
  onError,
}: {
  lesson: LessonView;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);

  async function close() {
    setBusy(true);
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/teaching/lessons/{id}/close",
        {
          params: { path: { id: lesson.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: lesson.version },
        },
      );
      if (response.status === 409) {
        onError(businessError(problem, "课次状态已变化，请刷新后再关闭。"));
        onDone();
        return;
      }
      if (!response.ok) {
        onError("关闭失败，请核对课次关闭权限。");
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Popconfirm
      title={
        lesson.cancellationSettlementPending
          ? "确认取消扣课？"
          : "确认关闭并固化课消？"
      }
      description={
        <div style={{ maxWidth: 300 }}>
          {lesson.lessonDate} · {lesson.topic ?? "当前课次"}
          <br />
          授课 {lesson.hours ?? "—"} 课时，考勤 {lesson.attendanceCount ?? "—"}{" "}
          人。请核对考勤和扣课规则，提交后将记入学员消费。
        </div>
      }
      okText="确认固化"
      cancelText="返回核对"
      disabled={busy}
      onConfirm={close}
    >
      <Button size="small" danger disabled={busy}>
        {lesson.cancellationSettlementPending ? "确认取消扣课" : "关闭课次"}
      </Button>
    </Popconfirm>
  );
}

export function RescheduleLessonModal({
  lesson,
  onCancel,
  onDone,
  onError,
}: {
  lesson: LessonView;
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [conflict, setConflict] = useState("");
  const [busy, setBusy] = useState(false);
  const [lessonDate, setLessonDate] = useState(lesson.lessonDate ?? "");
  const [startsAt, setStartsAt] = useState((lesson.startsAt ?? "").slice(0, 5));
  const [endsAt, setEndsAt] = useState((lesson.endsAt ?? "").slice(0, 5));
  const [reason, setReason] = useState("");
  const requestRef = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );

  async function submit() {
    const fingerprint = JSON.stringify([
      lesson.version,
      lessonDate,
      startsAt,
      endsAt,
      reason.trim(),
    ]);
    if (!requestRef.current || requestRef.current.fingerprint !== fingerprint)
      requestRef.current = { fingerprint, requestId: newRequestId() };
    setConflict("");
    setBusy(true);
    try {
      const token = await csrf();
      const { response, error: problem } = await api.POST(
        "/api/teaching/lessons/{id}/reschedule",
        {
          params: { path: { id: lesson.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: requestRef.current.requestId,
            expectedVersion: lesson.version,
            lessonDate,
            startsAt,
            endsAt,
            reason: reason.trim(),
          },
        },
      );
      if (response.status === 409) {
        const code = (problem as { code?: string } | undefined)?.code;
        if (
          code &&
          [
            "SCHOOL_CLOSED",
            "CLASS_REST_DAY_CONFLICT",
            "TEACHER_UNAVAILABLE",
            "TEACHER_CLASH",
            "ROOM_CLASH",
            "ROOM_BOOKED",
            "ROOM_UNAVAILABLE",
            "TEACHER_MIN_GAP",
            "STUDENT_CLASH",
          ].includes(code)
        ) {
          setConflict(businessError(problem, "请选择其他上课时段。"));
          return;
        }
        onError("课次或资源状态已变化，请刷新后核对调课结果。");
        onDone();
        return;
      }
      if (!response.ok) {
        onError("调课失败，请核对权限、时间和冲突提示。");
        return;
      }
      onDone();
    } catch {
      onError("调课结果未确认；保持本次内容重试可安全防重。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="调整已发布课次"
      open
      okText="保存调课"
      cancelText="取消"
      confirmLoading={busy}
      onOk={() => void submit()}
      onCancel={onCancel}
    >
      {conflict && <Alert type="error" title={conflict} />}
      <Typography.Paragraph type="secondary">
        仅支持尚未登记考勤或消费的课次；原时间与新时间会留存审计记录。
      </Typography.Paragraph>
      <Space orientation="vertical" style={{ width: "100%" }}>
        <label>
          上课日期
          <Input
            aria-label="调课日期"
            type="date"
            value={lessonDate}
            onChange={(event) => setLessonDate(event.target.value)}
          />
        </label>
        <label>
          开始时间
          <Input
            aria-label="调课开始时间"
            type="time"
            value={startsAt}
            onChange={(event) => setStartsAt(event.target.value)}
          />
        </label>
        <label>
          结束时间
          <Input
            aria-label="调课结束时间"
            type="time"
            value={endsAt}
            onChange={(event) => setEndsAt(event.target.value)}
          />
        </label>
        <label>
          调课原因
          <Input.TextArea
            aria-label="调课原因"
            maxLength={200}
            value={reason}
            onChange={(event) => setReason(event.target.value)}
          />
        </label>
      </Space>
    </Modal>
  );
}

export function SwapLessonModal({
  lesson,
  candidates,
  onCancel,
  onDone,
  onError,
}: {
  lesson: LessonView;
  candidates: LessonView[];
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [otherId, setOtherId] = useState<string>();
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const requestRef = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );

  async function submit() {
    const other = candidates.find((item) => item.id === otherId);
    if (!other) {
      onError("请选择同班的另一节已发布课次。");
      return;
    }
    const fingerprint = JSON.stringify([
      lesson.id,
      lesson.version,
      other.id,
      other.version,
      reason.trim(),
    ]);
    if (!requestRef.current || requestRef.current.fingerprint !== fingerprint)
      requestRef.current = { fingerprint, requestId: newRequestId() };
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/teaching/lessons/{id}/swap", {
        params: { path: { id: lesson.id! } },
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId: requestRef.current.requestId,
          otherLessonId: other.id!,
          expectedVersion: lesson.version,
          expectedOtherVersion: other.version,
          reason: reason.trim(),
        },
      });
      if (response.status === 409) {
        onError("课次或资源状态已变化，请刷新后核对换课结果。");
        onDone();
        return;
      }
      if (!response.ok) {
        onError("换课失败，请核对同班范围、考勤状态和时间冲突。");
        return;
      }
      onDone();
    } catch {
      onError("换课结果未确认；保持本次内容重试可安全防重。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="交换课次时段"
      open
      okText="确认换课"
      cancelText="取消"
      confirmLoading={busy}
      onOk={() => void submit()}
      onCancel={onCancel}
    >
      <Typography.Paragraph type="secondary">
        只允许同班、尚未登记考勤或消费的已发布课次；交换日期与时间，保留各自教师、教室和课题。
      </Typography.Paragraph>
      <Space orientation="vertical" style={{ width: "100%" }}>
        <label>
          交换对象
          <Select
            aria-label="换课对象"
            style={{ width: "100%" }}
            value={otherId}
            onChange={setOtherId}
            options={candidates.map((item) => ({
              value: item.id!,
              label: `${item.lessonDate} ${item.startsAt}–${item.endsAt} ${item.topic ?? ""}`,
            }))}
          />
        </label>
        <label>
          换课原因
          <Input.TextArea
            aria-label="换课原因"
            maxLength={200}
            value={reason}
            onChange={(event) => setReason(event.target.value)}
          />
        </label>
      </Space>
    </Modal>
  );
}

export function MakeupLessonModal({
  lesson,
  onCancel,
  onDone,
  onError,
}: {
  lesson: LessonView;
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [conflict, setConflict] = useState("");
  const nextDate = new Date(`${lesson.lessonDate}T00:00:00`);
  nextDate.setDate(nextDate.getDate() + 1);
  const [lessonDate, setLessonDate] = useState(
    `${nextDate.getFullYear()}-${String(nextDate.getMonth() + 1).padStart(2, "0")}-${String(nextDate.getDate()).padStart(2, "0")}`,
  );
  const [startsAt, setStartsAt] = useState((lesson.startsAt ?? "").slice(0, 5));
  const [endsAt, setEndsAt] = useState((lesson.endsAt ?? "").slice(0, 5));
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const requestRef = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );

  async function submit() {
    const fingerprint = JSON.stringify([
      lesson.id,
      lessonDate,
      startsAt,
      endsAt,
      reason.trim(),
    ]);
    if (!requestRef.current || requestRef.current.fingerprint !== fingerprint)
      requestRef.current = { fingerprint, requestId: newRequestId() };
    setConflict("");
    setBusy(true);
    try {
      const token = await csrf();
      const { response, error: problem } = await api.POST(
        "/api/teaching/lessons/{id}/makeups",
        {
          params: { path: { id: lesson.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: requestRef.current.requestId,
            lessonDate,
            startsAt,
            endsAt,
            reason: reason.trim(),
          },
        },
      );
      if (response.status === 409) {
        const code = (problem as { code?: string } | undefined)?.code;
        if (
          code !== "MAKEUP_REQUIRES_ABSENCE" &&
          code !== "CLASS_NOT_ACTIVE" &&
          code !== "LESSON_NOT_CLOSED"
        ) {
          setConflict(
            businessError(
              problem,
              "补课时段或资源冲突，请核对日期、教师及教室后重试。",
            ),
          );
          return;
        }
        onError(
          businessError(
            problem,
            "原课次或班级状态已变化，请刷新后核对补课结果。",
          ),
        );
        onDone();
        return;
      }
      if (!response.ok) {
        onError("补课安排失败，请核对原课次缺勤、班级状态和资源冲突。");
        return;
      }
      onDone();
    } catch {
      onError("补课结果未确认；保持本次内容重试可安全防重。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="为缺勤课次安排补课"
      open
      okText="创建补课草稿"
      cancelText="取消"
      confirmLoading={busy}
      onOk={() => void submit()}
      onCancel={onCancel}
    >
      {conflict && <Alert type="error" title={conflict} />}
      <Typography.Paragraph type="secondary">
        仅限原课仍有补课资格的学员。新课次沿用班级、教师、教室和课时；后续正常发布、登记全班考勤并按实际出勤固化消费。
      </Typography.Paragraph>
      <Space orientation="vertical" style={{ width: "100%" }}>
        <label>
          补课日期
          <Input
            aria-label="补课日期"
            type="date"
            value={lessonDate}
            onChange={(event) => setLessonDate(event.target.value)}
          />
        </label>
        <label>
          开始时间
          <Input
            aria-label="补课开始时间"
            type="time"
            value={startsAt}
            onChange={(event) => setStartsAt(event.target.value)}
          />
        </label>
        <label>
          结束时间
          <Input
            aria-label="补课结束时间"
            type="time"
            value={endsAt}
            onChange={(event) => setEndsAt(event.target.value)}
          />
        </label>
        <label>
          补课原因
          <Input.TextArea
            aria-label="补课原因"
            maxLength={200}
            value={reason}
            onChange={(event) => setReason(event.target.value)}
          />
        </label>
      </Space>
    </Modal>
  );
}

/** 考勤确认：必须覆盖全部在班报名，提交后课次进入已确认。 */
export function AttendanceModal({
  lesson,
  schoolId = "",
  members,
  records = [],
  draftOnly = false,
  onCancel,
  onDone,
  onError,
}: {
  lesson: LessonView;
  schoolId?: string;
  members: ClassMemberView[];
  records?: components["schemas"]["AttendanceView"][];
  draftOnly?: boolean;
  onCancel: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const [actualMemo, setActualMemo] = useState("");
  const attendanceReasons = useSchoolDictionaryLabels(
    schoolId,
    "ATTENDANCE_REASON",
    [],
  );
  const [busy, setBusy] = useState(false);
  const [exceptionPreview, setExceptionPreview] =
    useState<components["schemas"]["LessonAttendancePreview"]>();
  const [previewError, setPreviewError] = useState("");
  const draftRequest = useRef<string | null>(null);
  // 已有登记保持原来源（例如手工录入的补录），首次登记默认管理员登记。
  const [source, setSource] = useState(
    () => records.find((row) => row.source === "MANUAL")?.source ?? "ADMIN",
  );
  const [statuses, setStatuses] = useState<Record<string, string>>(() =>
    Object.fromEntries(
      members
        .map((item) => {
          const existing = records.find(
            (row) => row.enrollmentId === item.enrollmentId,
          );
          const outsideMakeup =
            lesson.makeupSourceLessonId &&
            !(lesson.makeupEnrollmentIds ?? []).includes(item.enrollmentId!);
          if (draftOnly && !existing?.status) return [];
          return [
            item.enrollmentId!,
            existing?.status ?? (outsideMakeup ? "ABSENT" : "PRESENT"),
          ];
        })
        .filter((entry) => entry.length === 2),
    ),
  );
  const [attendedMinutes, setAttendedMinutes] = useState<
    Record<string, number>
  >(() =>
    Object.fromEntries(
      records.flatMap((row) =>
        row.enrollmentId && row.attendedMinutes != null
          ? [[row.enrollmentId, row.attendedMinutes]]
          : [],
      ),
    ),
  );
  const [reasonCodes, setReasonCodes] = useState<Record<string, string>>(() =>
    Object.fromEntries(
      records.flatMap((row) =>
        row.enrollmentId && row.reasonCode
          ? [[row.enrollmentId, row.reasonCode]]
          : [],
      ),
    ),
  );

  async function submit() {
    const duration = lessonDurationMinutes(lesson);
    if (
      members.some((member) => {
        const id = member.enrollmentId!;
        return (
          statuses[id] === "PARTIAL" &&
          (!attendedMinutes[id] ||
            attendedMinutes[id] <= 0 ||
            attendedMinutes[id] >= duration)
        );
      })
    ) {
      onError("部分缺勤请填写大于 0 且少于课次时长的实际出勤分钟。");
      return;
    }
    setBusy(true);
    setPreviewError("");
    try {
      const token = await csrf();
      const request = {
        params: { path: { id: lesson.id! } },
        headers: { [token.headerName!]: token.token! },
      };
      const attendance = members.flatMap((item) => {
        const status = statuses[item.enrollmentId!];
        if (draftOnly && !status) return [];
        return [
          {
            enrollmentId: item.enrollmentId,
            status: status ?? "PRESENT",
            source,
            ...((status === "ABSENT" || status === "LEAVE") &&
            reasonCodes[item.enrollmentId!]
              ? { reasonCode: reasonCodes[item.enrollmentId!] }
              : {}),
            ...(status === "PARTIAL"
              ? { attendedMinutes: attendedMinutes[item.enrollmentId!] }
              : {}),
          },
        ];
      });
      if (
        !draftOnly &&
        !lesson.makeupSourceLessonId &&
        !exceptionPreview &&
        attendance.some(
          ({ status }) => status === "ABSENT" || status === "LEAVE",
        )
      ) {
        const result = await api.POST(
          "/api/teaching/lessons/{id}/attendance/preview",
          {
            ...request,
            body: {
              expectedVersion: lesson.version,
              records: attendance,
              actualMemo: actualMemo.trim() || undefined,
            },
          },
        );
        if (!result.response.ok || !result.data) {
          setPreviewError(
            businessError(result.error, "无法预览考勤影响，请刷新后重试。"),
          );
          return;
        }
        setExceptionPreview(result.data);
        return;
      }
      const { error: problem, response } = draftOnly
        ? await api.POST("/api/teaching/lessons/{id}/attendance-draft", {
            ...request,
            body: {
              requestId: (draftRequest.current ??= newRequestId()),
              records: attendance,
            },
          })
        : await api.POST("/api/teaching/lessons/{id}/attendance", {
            ...request,
            body: {
              expectedVersion: lesson.version,
              records: attendance,
              actualMemo: actualMemo.trim() || undefined,
            },
          });
      if (response.status === 409) {
        onError(
          businessError(problem, "课次状态或名单已变化，请刷新后重新登记。"),
        );
        return;
      }
      if (!response.ok) {
        onError(
          draftOnly
            ? "考勤保存失败，请核对登记权限。"
            : "考勤确认失败，请核对授课确认权限。",
        );
        return;
      }
      onDone();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`${draftOnly ? "登记考勤" : "考勤确认"} · ${lesson.lessonDate}`}
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {lesson.memo ? (
        <Typography.Paragraph>计划备注 · {lesson.memo}</Typography.Paragraph>
      ) : null}
      {!draftOnly ? (
        <label>
          实际备注
          <Input.TextArea
            aria-label="实际备注"
            maxLength={200}
            value={actualMemo}
            onChange={(e) => setActualMemo(e.target.value)}
          />
        </label>
      ) : null}
      {lesson.makeupSourceLessonId ? (
        <Typography.Paragraph type="secondary">
          补课默认勾选原课次有补课资格的学员，结算时扣除原课次已收取的课时。
        </Typography.Paragraph>
      ) : null}
      {lesson.makeupGuests?.length ? (
        <Typography.Paragraph type="secondary">
          名单包含本节借班补课学员，实到后按原课已扣的课时抵扣。
        </Typography.Paragraph>
      ) : null}
      <Space wrap style={{ marginBottom: 8 }}>
        <Typography.Text type="secondary">
          应登记 {members.length} 人 · 考勤来源
        </Typography.Text>
        <Select
          aria-label="考勤来源"
          value={source}
          disabled={busy}
          style={{ width: 200 }}
          onChange={(value: string) => {
            setExceptionPreview(undefined);
            setSource(value);
          }}
          options={[
            { value: "ADMIN", label: "管理员登记" },
            { value: "MANUAL", label: "手工录入" },
            { value: "DEVICE", label: "设备签到（未接入）", disabled: true },
          ]}
        />
      </Space>
      <Table
        rowKey="enrollmentId"
        size="small"
        dataSource={members}
        pagination={false}
        columns={[
          { title: "学员", dataIndex: "studentName" },
          {
            title: "出勤",
            key: "status",
            render: (_: unknown, member: ClassMemberView) => {
              const id = member.enrollmentId!;
              const ineligible =
                !!lesson.makeupSourceLessonId &&
                !(lesson.makeupEnrollmentIds ?? []).includes(id);
              return (
                <Space orientation="vertical" size={4}>
                  <Radio.Group
                    aria-label={`出勤-${member.studentName}`}
                    value={statuses[id]}
                    disabled={busy}
                    onChange={(event) => {
                      setExceptionPreview(undefined);
                      setStatuses((current) => ({
                        ...current,
                        [id]: event.target.value,
                      }));
                      if (
                        event.target.value !== "ABSENT" &&
                        event.target.value !== "LEAVE"
                      ) {
                        setReasonCodes((current) => {
                          const next = { ...current };
                          delete next[id];
                          return next;
                        });
                      }
                    }}
                    options={[
                      { value: "PRESENT", label: "出勤", disabled: ineligible },
                      { value: "LATE", label: "迟到", disabled: ineligible },
                      {
                        value: "PARTIAL",
                        label: "部分缺勤",
                        disabled: ineligible,
                      },
                      { value: "ABSENT", label: "缺勤" },
                      { value: "LEAVE", label: "请假" },
                    ]}
                  />
                  {statuses[id] === "PARTIAL" ? (
                    <Space>
                      <InputNumber
                        aria-label={`实际出勤分钟-${member.studentName}`}
                        min={1}
                        max={Math.max(1, lessonDurationMinutes(lesson) - 1)}
                        precision={0}
                        value={attendedMinutes[id]}
                        disabled={busy}
                        onChange={(value) => {
                          setExceptionPreview(undefined);
                          setAttendedMinutes((current) => ({
                            ...current,
                            [id]: typeof value === "number" ? value : 0,
                          }));
                        }}
                      />
                      <Typography.Text>分钟</Typography.Text>
                    </Space>
                  ) : null}
                  {(statuses[id] === "ABSENT" || statuses[id] === "LEAVE") &&
                  attendanceReasons.options.length ? (
                    <Select
                      aria-label={`原因-${member.studentName}`}
                      allowClear
                      placeholder="选择原因（可选）"
                      options={attendanceReasons.options}
                      value={reasonCodes[id]}
                      disabled={busy}
                      onChange={(value: string | undefined) => {
                        setExceptionPreview(undefined);
                        setReasonCodes((current) => {
                          const next = { ...current };
                          if (value) next[id] = value;
                          else delete next[id];
                          return next;
                        });
                      }}
                    />
                  ) : null}
                </Space>
              );
            },
          },
          {
            title: "来源/操作人",
            key: "attendanceSource",
            render: (_: unknown, member: ClassMemberView) => {
              const row = records.find(
                (item) => item.enrollmentId === member.enrollmentId,
              );
              if (!row?.source) return "—";
              const label = ATTENDANCE_SOURCE[row.source] ?? row.source;
              return row.recordedByLogin
                ? `${label} · ${row.recordedByLogin}`
                : label;
            },
          },
        ]}
        locale={{ emptyText: "该班级没有在班报名" }}
      />
      {previewError ? <Alert type="error" title={previewError} /> : null}
      {exceptionPreview ? (
        <LessonExceptionEffects
          revision={exceptionPreview.ruleRevision}
          effects={exceptionPreview.effects}
        />
      ) : null}
      <Button
        type="primary"
        style={{ marginTop: 12 }}
        onClick={() => void submit()}
        loading={busy}
        disabled={
          busy ||
          members.length === 0 ||
          (draftOnly && Object.keys(statuses).length === 0)
        }
      >
        {draftOnly
          ? "保存考勤"
          : exceptionPreview ||
              !Object.values(statuses).some(
                (status) => status === "ABSENT" || status === "LEAVE",
              ) ||
              lesson.makeupSourceLessonId
            ? "确认考勤"
            : "预览考勤影响"}
      </Button>
    </Modal>
  );
}

export function ClassCapacityEditor({
  classView,
  onCancel,
  onUpdated,
  onUnauthorized,
}: {
  classView: components["schemas"]["ClassView"];
  onCancel: () => void;
  onUpdated: () => void;
  onUnauthorized: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();
  const pendingRequest = useRef<{
    fingerprint: string;
    requestId: string;
  } | null>(null);

  async function save() {
    const values = await form.validateFields();
    const capacity = values.capacity ?? null;
    const reason = String(values.reason ?? "").trim();
    const fingerprint = `${classView.id}|${classView.version}|${capacity ?? "UNLIMITED"}|${reason}`;
    if (pendingRequest.current?.fingerprint !== fingerprint) {
      pendingRequest.current = { fingerprint, requestId: newRequestId() };
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/teaching/classes/{id}/capacity",
        {
          params: { path: { id: classView.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: pendingRequest.current.requestId,
            expectedVersion: classView.version ?? 0,
            capacity,
            reason,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          response.status === 409
            ? "班级状态或版本已变化，或名额低于当前在班人数；刷新后核对。"
            : "调整名额失败，请核对教务维护权限和填写内容。",
        );
        return;
      }
      onUpdated();
    } catch {
      setError("调整结果暂未确认；保持相同内容重试可安全防重。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`调整班级名额 · ${classView.name ?? ""}`}
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{ capacity: classView.capacity ?? undefined }}
      >
        <Form.Item
          label="名额上限"
          name="capacity"
          extra={`当前在班 ${classView.memberCount ?? 0} 人；留空表示不限。新上限不能低于当前在班人数。`}
          rules={[
            {
              validator: async (_, value?: number) => {
                if (
                  value == null ||
                  (Number.isInteger(value) &&
                    value >= (classView.memberCount ?? 0) &&
                    value <= 100000)
                )
                  return;
                throw new Error(
                  `名额须为 ${classView.memberCount ?? 0}–100000 的整数`,
                );
              },
            },
          ]}
        >
          <InputNumber
            min={classView.memberCount ?? 0}
            max={100000}
            precision={0}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item
          label="调整原因"
          name="reason"
          rules={[
            { required: true, whitespace: true, message: "请填写调整原因" },
          ]}
        >
          <Input maxLength={200} disabled={busy} />
        </Form.Item>
      </Form>
      <Space>
        <Button onClick={onCancel} disabled={busy}>
          取消
        </Button>
        <Button type="primary" onClick={() => void save()} loading={busy}>
          保存名额
        </Button>
      </Space>
    </Modal>
  );
}

function ClassPlanFields({ busy }: { busy: boolean }) {
  return (
    <Space wrap>
      <Form.Item label="计划开始日期" name="beginsOn">
        <Input type="date" disabled={busy} />
      </Form.Item>
      <Form.Item label="计划结束日期" name="endsOn">
        <Input type="date" disabled={busy} />
      </Form.Item>
    </Space>
  );
}

function planDateError(
  values: { beginsOn?: string; endsOn?: string },
  classType?: string,
) {
  const { beginsOn, endsOn } = values;
  if (classType !== "ONE_ON_ONE" && Boolean(beginsOn) !== Boolean(endsOn))
    return "请一并填写多人班的计划开始和结束日期。";
  if (beginsOn && endsOn && endsOn < beginsOn)
    return "计划结束日期不能早于开始日期。";
  return "";
}

export function ClassPlanEditor({
  classView,
  onCancel,
  onUpdated,
  onUnauthorized,
}: {
  classView: components["schemas"]["ClassView"];
  onCancel: () => void;
  onUpdated: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<{ beginsOn?: string; endsOn?: string }>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const request = useRef<{
    beginsOn: string | null;
    endsOn: string | null;
    id: string;
  } | null>(null);

  async function save() {
    const values = form.getFieldsValue();
    const invalid = planDateError(values, classView.classType);
    if (invalid) {
      setError(invalid);
      return;
    }
    const beginsOn = values.beginsOn || null;
    const endsOn = values.endsOn || null;
    if (
      !request.current ||
      request.current.beginsOn !== beginsOn ||
      request.current.endsOn !== endsOn
    ) {
      request.current = { beginsOn, endsOn, id: newRequestId() };
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response, error: problem } = await api.POST(
        "/api/teaching/classes/{id}/plan-dates",
        {
          params: { path: { id: classView.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: request.current.id,
            expectedVersion: classView.version,
            beginsOn: beginsOn ?? undefined,
            endsOn: endsOn ?? undefined,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          businessError(
            problem,
            "保存班级计划日期失败，请核对班级状态和权限。",
          ),
        );
        return;
      }
      onUpdated();
    } catch {
      setError("保存结果待确认，可以使用相同日期重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={`${classView.name}的计划日期`}
      okText="保存计划日期"
      confirmLoading={busy}
      onOk={() => void save()}
      onCancel={onCancel}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          beginsOn: classView.beginsOn ?? "",
          endsOn: classView.endsOn ?? "",
        }}
      >
        <ClassPlanFields busy={busy} />
      </Form>
    </Modal>
  );
}

export function ClassCreator({
  schoolId,
  curricula,
  onCancel,
  onCreated,
}: {
  schoolId: string;
  curricula: Curriculum[];
  onCancel: () => void;
  onCreated: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [campusId, setCampusId] = useState<string>();
  const [form] = Form.useForm();

  const campuses = useQuery({
    queryKey: ["teaching-campuses", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/campuses",
        { params: { path: { schoolId } }, signal },
      );
      if (!response.ok || !data) return [];
      return data;
    },
  });

  async function save() {
    const values = await form.validateFields();
    const invalid = planDateError(values, values.classType);
    if (invalid) {
      setError(invalid);
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/teaching/classes", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId: newRequestId(),
          schoolId,
          curriculumId: values.curriculumId,
          name: values.name,
          classType: values.classType ?? "NORMAL",
          groupTraining: values.groupTraining ?? false,
          capacity: values.capacity ?? null,
          campusId: campusId ?? undefined,
          beginsOn: values.beginsOn || undefined,
          endsOn: values.endsOn || undefined,
        },
      });
      if (!response.ok) {
        setError(
          response.status === 409
            ? "该学校已有同名班级。"
            : "班级创建失败，请核对课程归属。",
        );
        return;
      }
      onCreated();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="新建班级"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form form={form} layout="vertical">
        <Form.Item
          label="班级名称"
          name="name"
          rules={[
            { required: true, whitespace: true, message: "请输入班级名称" },
          ]}
        >
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="所属校区"
          extra="留空表示校区待定；报名进班时要求与班级校区一致。"
        >
          <Select
            allowClear
            value={campusId}
            onChange={(value) => setCampusId(value)}
            placeholder="未指定校区"
            options={(campuses.data ?? []).map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item
          label="团培班"
          name="groupTraining"
          valuePropName="checked"
          initialValue={false}
          extra="沿用旧项目的班级属性；报名、课时和账户仍按个人分别记账。"
        >
          <Switch disabled={busy} />
        </Form.Item>
        <Form.Item
          label="班型"
          name="classType"
          initialValue="NORMAL"
          extra="结算模式 0（自动）时：VIP/一对一走平均价格，大班与普通班走课程匹配；一对一/一对四/一对八会带出默认名额。"
        >
          <Select
            disabled={busy}
            options={[
              { value: "VIP", label: "VIP" },
              { value: "LARGE", label: "大班" },
              { value: "NORMAL", label: "普通班" },
              { value: "ONE_ON_ONE", label: "一对一（容量 1）" },
              { value: "ONE_TO_FOUR", label: "一对四（容量 4）" },
              { value: "ONE_TO_EIGHT", label: "一对八（容量 8）" },
            ]}
          />
        </Form.Item>
        <ClassPlanFields busy={busy} />
        <Form.Item
          label="名额上限"
          name="capacity"
          extra="留空表示不限；已满班级拒绝新增学员，当前不提供候补。"
          rules={[
            {
              validator: async (_, value?: number) => {
                if (
                  value == null ||
                  (Number.isInteger(value) && value >= 0 && value <= 100000)
                )
                  return;
                throw new Error("名额上限须为 0–100000 的整数");
              },
            },
          ]}
        >
          <InputNumber min={0} max={100000} precision={0} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="课程"
          name="curriculumId"
          rules={[{ required: true, message: "请选择课程" }]}
        >
          <Select
            options={curricula.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            disabled={busy}
            notFoundContent="该学校还没有课程"
          />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          创建班级
        </Button>
      </Form>
    </Modal>
  );
}

export function LessonCreator({
  classId,
  onCancel,
  onCreated,
}: {
  classId: string;
  onCancel: () => void;
  onCreated: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [form] = Form.useForm();

  const day = Form.useWatch("lessonDate", form) as string | undefined;
  const startsAt = Form.useWatch("startsAt", form) as string | undefined;
  const endsAt = Form.useWatch("endsAt", form) as string | undefined;
  const time = /^([01]\d|2[0-3]):[0-5]\d$/;
  const valid = !!(
    day &&
    /^\d{4}-\d{2}-\d{2}$/.test(day) &&
    startsAt &&
    endsAt &&
    time.test(startsAt) &&
    time.test(endsAt) &&
    startsAt < endsAt
  );
  const resources = useQuery({
    queryKey: ["lesson-resources", classId, day, startsAt, endsAt],
    enabled: valid,
    retry: false,
    queryFn: async ({ signal }) => {
      const params = {
        path: { id: classId },
        query: { day: day!, startsAt: startsAt!, endsAt: endsAt! },
      };
      const [teachers, rooms] = await Promise.all([
        api.GET("/api/teaching/classes/{id}/teacher-options", {
          params,
          signal,
        }),
        api.GET("/api/teaching/classes/{id}/room-options", { params, signal }),
      ]);
      if (!teachers.data || !rooms.data) throw new Error("读取排课资源失败");
      return { teachers: teachers.data, rooms: rooms.data };
    },
  });

  async function save() {
    const values = await form.validateFields();
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/teaching/lessons",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            classId,
            lessonDate: values.lessonDate,
            startsAt: values.startsAt,
            endsAt: values.endsAt,
            teacherId: values.teacherId,
            roomId: values.roomId,
            topic: values.topic || undefined,
            hours: values.hours == null ? undefined : String(values.hours),
          },
        },
      );
      if (!response.ok) {
        setError(
          businessError(problem, "课次创建失败，请核对日期、时间与课时。"),
        );
        return;
      }
      onCreated();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="新建课次"
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form
        form={form}
        layout="vertical"
        onValuesChange={(changed) => {
          if (
            ["lessonDate", "startsAt", "endsAt"].some((key) => key in changed)
          )
            form.setFieldsValue({ teacherId: undefined, roomId: undefined });
        }}
      >
        <Form.Item
          label="上课日期"
          name="lessonDate"
          rules={[{ required: true, message: "请输入日期" }]}
        >
          <Input placeholder="YYYY-MM-DD" maxLength={10} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="开始时间"
          name="startsAt"
          rules={[{ required: true, message: "请输入开始时间" }]}
        >
          <Input placeholder="09:00" maxLength={5} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="结束时间"
          name="endsAt"
          rules={[{ required: true, message: "请输入结束时间" }]}
        >
          <Input placeholder="10:00" maxLength={5} disabled={busy} />
        </Form.Item>
        {resources.isError && (
          <Alert
            type="warning"
            title="教师和教室加载失败，请核对日期、时间和权限，或稍后重试。"
          />
        )}
        <Form.Item
          label="教师"
          name="teacherId"
          extra="留空表示未排教师，课次不会出现在教师本人课表。"
        >
          <Select
            allowClear
            showSearch
            optionFilterProp="label"
            disabled={busy || !valid}
            loading={resources.isFetching}
            placeholder={valid ? "选择授课教师" : "请先填写日期和起止时间"}
            options={resources.data?.teachers.map((item) => ({
              value: item.id,
              disabled: !item.available,
              label: [item.name, item.reason].filter(Boolean).join(" · "),
            }))}
          />
        </Form.Item>
        <Form.Item label="教室" name="roomId">
          <Select
            allowClear
            showSearch
            optionFilterProp="label"
            disabled={busy || !valid}
            loading={resources.isFetching}
            placeholder={valid ? "选择教室" : "请先填写日期和起止时间"}
            options={resources.data?.rooms.map((item) => ({
              value: item.id,
              disabled: !item.available,
              label: [
                item.name,
                item.campusName,
                item.capacity && item.capacity + " 座",
                item.reason,
              ]
                .filter(Boolean)
                .join(" · "),
            }))}
          />
        </Form.Item>
        <Form.Item label="课题" name="topic">
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="授课课时"
          name="hours"
          extra="留空按学校设定的每课时分钟数自动折算"
        >
          <InputNumber
            min={0.01}
            max={99}
            step={0.5}
            precision={2}
            style={{ width: "100%" }}
            placeholder="自动"
            disabled={busy}
          />
        </Form.Item>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={busy}
          disabled={busy}
        >
          保存草稿
        </Button>
      </Form>
    </Modal>
  );
}

/** 单条报名的课时对账：购买、已消耗、剩余。 */
export function ReconciliationDrawer({
  id,
  onClose,
}: {
  id: string;
  onClose: () => void;
}) {
  const reconciliation = useQuery({
    queryKey: ["reconciliation", id],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/enrollments/{id}/reconciliation",
        {
          params: { path: { id } },
          signal,
        },
      );
      if (!response.ok || !data) throw new Error("无法读取课时对账");
      return data;
    },
  });

  return (
    <Drawer title="课时对账" open size="large" onClose={onClose}>
      {reconciliation.error ? (
        <Alert title={reconciliation.error.message} type="error" />
      ) : null}
      {reconciliation.data ? (
        <>
          <Descriptions column={2} size="small" bordered>
            <Descriptions.Item label="报名状态">
              {STATUS_LABEL[reconciliation.data.status ?? ""] ??
                reconciliation.data.status ??
                "—"}
            </Descriptions.Item>
            <Descriptions.Item label="结算模式">
              {[
                "自动",
                "平均价格",
                "课程匹配",
                "完全匹配",
                "平均价格·退课时后实际费用",
                "完全匹配·退课时后实际费用",
              ][Number(reconciliation.data.settlementMode ?? -1)] ?? "—"}
            </Descriptions.Item>
            <Descriptions.Item label="购买课时">
              {reconciliation.data.hours}
            </Descriptions.Item>
            <Descriptions.Item label="已消耗课时">
              {reconciliation.data.consumedHours}
            </Descriptions.Item>
            <Descriptions.Item label="剩余课时">
              {reconciliation.data.remainingHours}
            </Descriptions.Item>
            <Descriptions.Item label="已消耗金额">
              {reconciliation.data.consumedAmount}
            </Descriptions.Item>
          </Descriptions>
          <Table
            rowKey="id"
            size="small"
            style={{ marginTop: 12 }}
            dataSource={reconciliation.data.consumptions ?? []}
            pagination={false}
            columns={[
              { title: "课次日期", dataIndex: "lessonDate" },
              {
                title: "记录",
                dataIndex: "source",
                render: (source: string) =>
                  source === "CORRECTION"
                    ? "课次更正"
                    : source === "OPENING"
                      ? "期初消费"
                      : "原消费",
              },
              { title: "课时", dataIndex: "hours" },
              { title: "金额", dataIndex: "amount" },
              { title: "计价金额快照", dataIndex: "priceSnapshot" },
            ]}
            locale={{ emptyText: "还没有消费记录" }}
          />
        </>
      ) : null}
    </Drawer>
  );
}
