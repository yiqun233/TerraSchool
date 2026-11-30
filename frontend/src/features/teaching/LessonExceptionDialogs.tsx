import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import type { components } from "../../shared/generated/api";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";
import type { LessonView } from "./teachingTypes";

type Effect = components["schemas"]["LessonExceptionEffect"];
type Outcome = components["schemas"]["LessonExceptionOutcome"];
type Policy = components["schemas"]["LessonExceptionPolicy"];
type Preview = components["schemas"]["LessonCancellationPreview"];
type Cause = NonNullable<
  components["schemas"]["ConfirmLessonCancellation"]["cause"]
>;
type Kind = "GROUP" | "ONE_ON_ONE";

const causes: Record<Cause, string> = {
  SCHOOL: "校方取消",
  TEACHER: "教师取消",
  LEARNER: "学员取消",
};
const events: Record<NonNullable<Outcome["event"]>, string> = {
  SCHOOL_CANCEL: causes.SCHOOL,
  TEACHER_CANCEL: causes.TEACHER,
  LEARNER_TIMELY: "学员提前取消",
  LEARNER_LATE: "学员临时取消",
  ABSENT: "缺勤",
  LEAVE: "请假",
};

export function LessonExceptionEffects({
  revision,
  effects,
  emptyText = "当前课次没有受影响的学员。",
}: {
  revision?: number;
  effects?: Effect[];
  emptyText?: string;
}) {
  return (
    <Space orientation="vertical" style={{ width: "100%" }}>
      <Typography.Text type="secondary">
        {revision
          ? `预约时规则 · 第 ${revision} 版`
          : "预约时规则 · 系统基础规则"}
      </Typography.Text>
      <Table<Effect>
        rowKey={(item) => item.enrollmentId!}
        dataSource={effects ?? []}
        pagination={false}
        size="small"
        locale={{ emptyText }}
        columns={[
          { title: "学员", dataIndex: "studentName" },
          {
            title: "情形",
            render: (_, item) => item.event && events[item.event],
          },
          { title: "扣课时", dataIndex: "chargeHours" },
          {
            title: "补课资格",
            render: (_, item) => (item.makeupAllowed ? "可补课" : "无"),
          },
        ]}
      />
    </Space>
  );
}

export function LessonExceptionPolicyDialog({
  schoolId,
  onClose,
  onUnauthorized,
}: {
  schoolId: string;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const [kind, setKind] = useState<Kind>("GROUP");
  const [draft, setDraft] = useState<Policy>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const policy = useQuery({
    queryKey: ["lesson-exception-policy", schoolId, kind],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET(
          "/api/teaching/schools/{schoolId}/exception-policy/{classKind}",
          { params: { path: { schoolId, classKind: kind } }, signal },
        ),
        "无法读取取消与补课规则。",
      ),
  });
  const current = draft ?? policy.data;

  async function publish() {
    if (!current) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.PUT(
          "/api/teaching/schools/{schoolId}/exception-policy/{classKind}",
          {
            params: { path: { schoolId, classKind: kind } },
            headers: { [token.headerName!]: token.token! },
            body: {
              expectedRevision: current.revision,
              noticeMinutes: current.noticeMinutes,
              outcomes: current.outcomes,
            },
          },
        ),
        "发布失败，请核对扣课比例与提前通知时限。",
      );
      await policy.refetch();
      onClose();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  function update(outcome: Outcome) {
    if (!current) return;
    setDraft({
      ...current,
      outcomes: current.outcomes?.map((item) =>
        item.event === outcome.event ? outcome : item,
      ),
    });
  }

  return (
    <Modal
      open
      title="取消与补课规则"
      onCancel={onClose}
      onOk={() => void publish()}
      okText="发布新版本"
      cancelText="返回"
      okButtonProps={{ disabled: !draft || !current?.canEdit || busy }}
      confirmLoading={busy}
    >
      <Space orientation="vertical" style={{ width: "100%" }}>
        {error || policy.error ? (
          <Alert type="error" title={error || policy.error?.message} />
        ) : null}
        <Select<Kind>
          aria-label="规则适用班型"
          value={kind}
          disabled={busy}
          options={[
            { value: "GROUP", label: "班课" },
            { value: "ONE_ON_ONE", label: "一对一" },
          ]}
          onChange={(value) => {
            setKind(value);
            setDraft(undefined);
            setError("");
          }}
        />
        <Typography.Text type="secondary">
          {policy.isLoading
            ? "正在读取规则…"
            : current?.revision
              ? `当前第 ${current.revision} 版`
              : "当前使用系统基础规则"}
          。发布后适用于此后首次发布的课次。
        </Typography.Text>
        {current && kind === "ONE_ON_ONE" ? (
          <Space>
            <Typography.Text>提前取消至少提前</Typography.Text>
            <InputNumber
              aria-label="提前通知分钟数"
              min={0}
              max={2147483647}
              precision={0}
              value={current.noticeMinutes}
              disabled={!current.canEdit || busy}
              onChange={(value) =>
                setDraft({ ...current, noticeMinutes: value ?? 0 })
              }
            />
            <Typography.Text>分钟</Typography.Text>
          </Space>
        ) : null}
        <Table<Outcome>
          rowKey={(outcome) => outcome.event!}
          size="small"
          pagination={false}
          dataSource={
            current?.outcomes?.filter(
              (outcome) =>
                kind === "ONE_ON_ONE" || !outcome.event?.startsWith("LEARNER_"),
            ) ?? []
          }
          columns={[
            {
              title: "情形",
              render: (_, item) => item.event && events[item.event],
            },
            {
              title: "扣课比例（%）",
              render: (_, item) => (
                <InputNumber
                  min={0}
                  max={100}
                  precision={0}
                  value={item.chargePercent}
                  disabled={!current?.canEdit || busy}
                  aria-label={`${events[item.event!]}扣课比例`}
                  onChange={(value) =>
                    update({ ...item, chargePercent: value ?? 0 })
                  }
                />
              ),
            },
            {
              title: "允许补课",
              render: (_, item) => (
                <Checkbox
                  checked={item.makeupAllowed}
                  disabled={!current?.canEdit || busy}
                  aria-label={`${events[item.event!]}允许补课`}
                  onChange={(event) =>
                    update({ ...item, makeupAllowed: event.target.checked })
                  }
                />
              ),
            },
          ]}
        />
      </Space>
    </Modal>
  );
}

export function LessonCancellationDialog({
  lesson,
  oneOnOne,
  onClose,
  onChanged,
  onUnauthorized,
}: {
  lesson: LessonView;
  oneOnOne: boolean;
  onClose: () => void;
  onChanged: () => void;
  onUnauthorized: () => void;
}) {
  const id = lesson.id!;
  const cancelled = lesson.status === "CANCELLED";
  const [cause, setCause] = useState<Cause>("SCHOOL");
  const [reason, setReason] = useState("");
  const [plan, setPlan] = useState<Preview>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const request = useRef<string | null>(null);
  const detail = useQuery({
    queryKey: ["lesson-cancellation", id, lesson.version],
    enabled: cancelled,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/lessons/{id}/cancellation", {
          params: { path: { id } },
          signal,
        }),
        "无法查看取消记录。",
      ),
  });

  async function preview() {
    setBusy(true);
    setError("");
    try {
      setPlan(
        checked(
          await api.GET("/api/teaching/lessons/{id}/cancellation/preview", {
            params: { path: { id }, query: { cause } },
          }),
          "无法预览取消影响，请核对课次状态与操作权限。",
        ),
      );
      request.current = null;
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function cancelLesson() {
    if (!plan) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await api.POST("/api/teaching/lessons/{id}/cancellation", {
        params: { path: { id } },
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId: (request.current ??= newRequestId()),
          cause,
          reason: reason.trim(),
          previewToken: plan.previewToken,
          expectedVersion: plan.lessonVersion,
        },
      });
      if (result.response.status === 409) setPlan(undefined);
      checked(result, "取消未完成，请核对课次状态或重试。");
      onChanged();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={cancelled ? "课次取消详情" : `取消课次 · ${lesson.lessonDate}`}
      onCancel={onClose}
      footer={
        cancelled ? null : (
          <Space>
            <Button onClick={onClose} disabled={busy}>
              返回
            </Button>
            <Button onClick={() => void preview()} loading={busy}>
              预览影响
            </Button>
            <Button
              type="primary"
              danger
              disabled={!plan || !reason.trim() || busy}
              onClick={() => void cancelLesson()}
            >
              确认取消
            </Button>
          </Space>
        )
      }
    >
      <Space orientation="vertical" style={{ width: "100%" }}>
        {error || detail.error ? (
          <Alert type="error" title={error || detail.error?.message} />
        ) : null}
        {cancelled ? (
          detail.data ? (
            <>
              <Typography.Text strong>
                {detail.data.cause && causes[detail.data.cause]}
              </Typography.Text>
              <Typography.Paragraph>{detail.data.reason}</Typography.Paragraph>
              {detail.data.settlementPending ? (
                <Alert type="info" title="待财务确认扣课" />
              ) : null}
              <LessonExceptionEffects
                revision={detail.data.ruleRevision}
                effects={detail.data.effects}
              />
            </>
          ) : detail.isLoading ? (
            <Typography.Text>正在读取取消记录…</Typography.Text>
          ) : null
        ) : (
          <>
            <Select<Cause>
              aria-label="取消方"
              value={cause}
              disabled={busy}
              options={(oneOnOne
                ? ["SCHOOL", "TEACHER", "LEARNER"]
                : ["SCHOOL", "TEACHER"]
              ).map((value) => ({
                value: value as Cause,
                label: causes[value as Cause],
              }))}
              onChange={(value) => {
                setCause(value);
                setPlan(undefined);
                setError("");
              }}
            />
            <Input.TextArea
              aria-label="取消原因"
              placeholder="请输入取消原因"
              maxLength={200}
              disabled={busy}
              value={reason}
              onChange={(event) => {
                setReason(event.target.value);
                request.current = null;
              }}
            />
            {plan ? (
              <LessonExceptionEffects
                revision={plan.ruleRevision}
                effects={plan.effects}
              />
            ) : null}
          </>
        )}
      </Space>
    </Modal>
  );
}
