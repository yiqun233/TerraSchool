import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Descriptions,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import type { components } from "../../shared/generated/api";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";

type Change = components["schemas"]["PreviewLessonCorrection"];
type Impact = components["schemas"]["LessonCorrectionPreview"];
type Entry = components["schemas"]["LessonCorrectionEntry"];
type Pending = components["schemas"]["PendingLessonCorrection"];
type Review = components["schemas"]["ReviewLessonCorrection"]["action"];

const attendance: Record<string, string> = {
  PRESENT: "出勤",
  LATE: "迟到",
  PARTIAL: "部分缺勤",
  ABSENT: "缺勤",
  LEAVE: "请假",
  CANCELLED: "已取消",
};

const decisions: Record<string, string> = {
  PENDING: "待复核",
  APPLIED: "已入账",
  REJECTED: "已退回",
};

function statusText(status?: string, minutes?: number) {
  if (!status) return "—";
  return status === "PARTIAL"
    ? `部分缺勤（实到 ${minutes} 分钟）`
    : attendance[status];
}

function CorrectionImpact({ impact }: { impact: Impact }) {
  return (
    <Space orientation="vertical" style={{ width: "100%" }}>
      {impact.periodLocked ? (
        <Alert
          type="warning"
          title={`${impact.period} 已锁月，按原流程解锁后才能入账`}
        />
      ) : null}
      {impact.pricingSource === "CURRENT_ENROLLMENT" ? (
        <Alert
          type="warning"
          title="这条历史考勤没有原计价快照，本次按当前报名依据预览，复核时请核对。"
        />
      ) : null}
      <Descriptions
        size="small"
        bordered
        column={2}
        items={[
          {
            key: "status",
            label: "考勤",
            children: `${statusText(impact.beforeStatus, impact.beforeMinutes)} → ${statusText(impact.afterStatus, impact.afterMinutes)}`,
          },
          { key: "period", label: "入账期间", children: impact.period },
          {
            key: "hours",
            label: "扣课时",
            children: `${impact.beforeHours} → ${impact.afterHours}（差额 ${impact.hoursDelta}）`,
          },
          {
            key: "amount",
            label: "消费金额",
            children: `${impact.beforeAmount} → ${impact.afterAmount}（差额 ${impact.amountDelta} 元）`,
          },
          {
            key: "makeup",
            label: "补课资格",
            children: `${impact.beforeMakeup ? "可补课" : "无"} → ${impact.afterMakeup ? "可补课" : "无"}`,
          },
          {
            key: "rule",
            label: "预约时规则",
            children: impact.ruleRevision
              ? `第 ${impact.ruleRevision} 版`
              : "系统基础规则",
          },
        ]}
      />
    </Space>
  );
}

export function LessonCorrectionDialog({
  lessonId,
  date,
  onClose,
  onChanged,
  onUnauthorized,
}: {
  lessonId: string;
  date?: string;
  onClose: () => void;
  onChanged: () => void;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [member, setMember] = useState<string>();
  const [status, setStatus] = useState<string>();
  const [minutes, setMinutes] = useState<number>();
  const [reason, setReason] = useState("");
  const [reviewReason, setReviewReason] = useState("");
  const [historyId, setHistoryId] = useState<string>();
  const [plan, setPlan] = useState<{ impact: Impact; change: Change }>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const request = useRef<string | null>(null);
  const context = useQuery({
    queryKey: ["lesson-corrections", lessonId],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/lessons/{id}/corrections", {
          params: { path: { id: lessonId } },
          signal,
        }),
        "无法读取课次更正记录。",
      ),
  });
  const data = context.data;
  const history = data?.history ?? [];
  const reviewing = historyId
    ? history.find((entry) => entry.id === historyId)
    : history.find((entry) => entry.canReview);
  const hasPending = history.some((entry) => entry.status === "PENDING");
  const currentStatus = data?.cancelled ? "CANCELLED" : status;
  const change = {
    enrollmentId: member,
    expectedVersion: data?.lessonVersion,
    status: currentStatus,
    attendedMinutes: currentStatus === "PARTIAL" ? minutes : undefined,
  };

  function clearPreview() {
    setError("");
    setPlan(undefined);
    request.current = null;
  }

  async function act(action: "preview" | "request" | Review) {
    if (!action) return;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      const path = { id: lessonId };
      if (action === "preview") {
        setPlan(undefined);
        const impact = checked(
          await api.POST("/api/teaching/lessons/{id}/corrections/preview", {
            params: { path },
            body: change,
            headers,
          }),
          "无法预览更正，请核对考勤和剩余课时。",
        );
        request.current = null;
        setPlan({ impact, change });
        return;
      }
      let entry: Entry;
      if (action === "request" && plan) {
        entry = checked(
          await api.POST("/api/teaching/lessons/{id}/corrections", {
            params: { path },
            headers,
            body: {
              requestId: (request.current ??= newRequestId()),
              change: plan.change,
              previewToken: plan.impact.previewToken,
              reason: reason.trim(),
            },
          }),
          "更正申请未提交，请核对课次状态后重试。",
        );
        setReason("");
        clearPreview();
        setNotice("更正申请已提交，等待财务复核。");
      } else if (action !== "request" && reviewing?.id) {
        entry = checked(
          await api.POST(
            "/api/teaching/lessons/{id}/corrections/{correctionId}/review",
            {
              params: { path: { ...path, correctionId: reviewing.id } },
              headers,
              body: { action, reason: reviewReason.trim() },
            },
          ),
          "复核未完成，请核对课次及期间状态。",
        );
        setReviewReason("");
        setNotice(
          action === "APPROVE" ? "复核完成，差额已入账。" : "申请已退回。",
        );
      } else {
        return;
      }
      setHistoryId(entry.id);
      await Promise.all([
        queryClient.invalidateQueries({
          queryKey: ["lesson-corrections", lessonId],
        }),
        queryClient.invalidateQueries({
          queryKey: ["lesson-corrections-pending"],
        }),
      ]);
      onChanged();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  const showRequest =
    data?.canRequest && !hasPending && Boolean(data.members?.length);
  return (
    <Modal
      open
      width={760}
      title={date ? `课次更正 · ${date}` : "课次更正"}
      onCancel={onClose}
      footer={
        <Button onClick={onClose} disabled={busy}>
          返回
        </Button>
      }
      mask={{ closable: !busy }}
    >
      <Space orientation="vertical" style={{ width: "100%" }} size="middle">
        {context.isLoading ? (
          <Typography.Text>正在读取考勤和更正记录…</Typography.Text>
        ) : null}
        {error || context.error ? (
          <Alert type="error" title={error || context.error?.message} />
        ) : null}
        {notice ? <Alert type="success" title={notice} /> : null}
        {showRequest ? (
          <>
            <Typography.Text strong>
              {data?.cancelled ? "申请冲回学员取消扣课" : "申请更正考勤"}
            </Typography.Text>
            <Space wrap>
              <Select
                aria-label="选择更正学员"
                placeholder="选择学员"
                style={{ minWidth: 200 }}
                value={member}
                disabled={busy}
                options={data?.members?.map((item) => ({
                  value: item.enrollmentId,
                  label: `${item.studentName} · ${statusText(item.status, item.attendedMinutes)}`,
                }))}
                onChange={(value) => {
                  setMember(value);
                  clearPreview();
                }}
              />
              {!data?.cancelled ? (
                <Select
                  aria-label="更正后的考勤"
                  value={status}
                  placeholder="更正后的考勤"
                  style={{ minWidth: 150 }}
                  disabled={busy}
                  options={Object.entries(attendance)
                    .filter(([value]) => value !== "CANCELLED")
                    .map(([value, label]) => ({ value, label }))}
                  onChange={(value) => {
                    setStatus(value);
                    setMinutes(undefined);
                    clearPreview();
                  }}
                />
              ) : null}
              {currentStatus === "PARTIAL" ? (
                <InputNumber
                  aria-label="更正后的实到分钟"
                  placeholder="实到分钟"
                  value={minutes}
                  min={1}
                  precision={0}
                  disabled={busy}
                  onChange={(value) => {
                    setMinutes(value ?? undefined);
                    clearPreview();
                  }}
                />
              ) : null}
            </Space>
            <Input.TextArea
              aria-label="更正原因"
              placeholder="填写更正原因"
              maxLength={200}
              value={reason}
              disabled={busy}
              onChange={(event) => {
                setReason(event.target.value);
                request.current = null;
              }}
            />
            {plan ? <CorrectionImpact impact={plan.impact} /> : null}
            <Space>
              <Button
                onClick={() => void act("preview")}
                loading={busy}
                disabled={
                  !member ||
                  !currentStatus ||
                  (currentStatus === "PARTIAL" && !minutes)
                }
              >
                预览更正
              </Button>
              <Button
                type="primary"
                onClick={() => void act("request")}
                disabled={!plan || !reason.trim() || busy}
              >
                提交财务复核
              </Button>
            </Space>
          </>
        ) : hasPending && data?.canRequest ? (
          <Typography.Text>本课次已有待复核申请。</Typography.Text>
        ) : null}
        {data ? (
          <Table<Entry>
            rowKey={(item) => item.id!}
            size="small"
            dataSource={history}
            pagination={false}
            locale={{ emptyText: "暂无更正记录" }}
            columns={[
              { title: "学员", dataIndex: "studentName" },
              {
                title: "申请时间",
                dataIndex: "submittedAt",
                render: (value: string) =>
                  new Date(value).toLocaleString("zh-CN", { hour12: false }),
              },
              {
                title: "状态",
                render: (_, item) => <Tag>{decisions[item.status ?? ""]}</Tag>,
              },
              { title: "申请原因", dataIndex: "requestReason" },
              {
                title: "操作",
                render: (_, item) => (
                  <Button
                    type="link"
                    onClick={() => {
                      setHistoryId(item.id);
                      setReviewReason("");
                    }}
                  >
                    {item.canReview ? "打开复核" : "查看明细"}
                  </Button>
                ),
              },
            ]}
          />
        ) : null}
        {reviewing?.impact ? (
          <>
            <Typography.Text strong>
              {reviewing.studentName} · {decisions[reviewing.status ?? ""]}
            </Typography.Text>
            <CorrectionImpact impact={reviewing.impact} />
            {reviewing.reviewReason ? (
              <Typography.Text>
                复核意见 {reviewing.reviewReason}
              </Typography.Text>
            ) : null}
            {reviewing.canReview ? (
              <>
                <Input.TextArea
                  aria-label="复核意见"
                  placeholder="填写复核意见"
                  maxLength={200}
                  value={reviewReason}
                  disabled={busy}
                  onChange={(event) => setReviewReason(event.target.value)}
                />
                <Space>
                  <Button
                    danger
                    onClick={() => void act("REJECT")}
                    disabled={busy || !reviewReason.trim()}
                  >
                    退回申请
                  </Button>
                  <Button
                    type="primary"
                    onClick={() => void act("APPROVE")}
                    disabled={
                      busy ||
                      !reviewReason.trim() ||
                      reviewing.impact.periodLocked
                    }
                  >
                    复核并入账
                  </Button>
                </Space>
              </>
            ) : null}
          </>
        ) : null}
      </Space>
    </Modal>
  );
}

export function LessonCorrectionQueue({
  schoolId,
  onOpen,
  onClose,
}: {
  schoolId: string;
  onOpen: (item: Pending) => void;
  onClose: () => void;
}) {
  const queue = useQuery({
    queryKey: ["lesson-corrections-pending", schoolId],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/schools/{schoolId}/corrections/pending", {
          params: { path: { schoolId } },
          signal,
        }),
        "无法读取待复核课次。",
      ),
  });
  return (
    <Modal
      open
      width={840}
      title="待复核的课次更正"
      onCancel={onClose}
      footer={<Button onClick={onClose}>返回</Button>}
    >
      {queue.error ? (
        <Alert type="error" title={queue.error.message} />
      ) : (
        <Table<Pending>
          rowKey={(item) => item.id!}
          size="small"
          loading={queue.isLoading}
          dataSource={queue.data ?? []}
          locale={{ emptyText: "暂无需要财务复核的课次更正" }}
          columns={[
            {
              title: "课次",
              render: (_, item) =>
                `${item.className} · ${item.lessonDate} ${item.startsAt}`,
            },
            { title: "学员", dataIndex: "studentName" },
            { title: "课时差额", dataIndex: "hoursDelta", align: "right" },
            { title: "金额差额", dataIndex: "amountDelta", align: "right" },
            {
              title: "期间",
              render: (_, item) =>
                item.periodLocked ? `${item.period} 已锁月` : item.period,
            },
            {
              title: "操作",
              render: (_, item) => (
                <Button type="link" onClick={() => onOpen(item)}>
                  打开复核
                </Button>
              ),
            },
          ]}
        />
      )}
    </Modal>
  );
}
