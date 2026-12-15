import {
  AccessDenied,
  QueryContent,
  SimplePager,
  StateBlock,
} from "../../shared/ui/Page";
import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Input, Modal, Select, Space, Typography } from "antd";
import { csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { digestText } from "../../shared/digest";

type Followup = {
  id: string;
  content: string;
  contactOutcome: "CONTACTED" | "NO_ANSWER" | "NOTE_ONLY";
  durationSeconds: number | null;
  occurredOn: string;
  nextContactOn: string | null;
};
function durationText(seconds: number) {
  const minutes = Math.floor(seconds / 60);
  return minutes > 0
    ? `通话 ${minutes} 分 ${seconds % 60} 秒`
    : `通话 ${seconds} 秒`;
}
type Pending = { requestId: string; fingerprint: string };
function readPending(key: string): Pending | null {
  try {
    const value: unknown = JSON.parse(localStorage.getItem(key) ?? "null");
    if (
      value &&
      typeof value === "object" &&
      "requestId" in value &&
      "fingerprint" in value &&
      typeof value.requestId === "string" &&
      typeof value.fingerprint === "string"
    )
      return { requestId: value.requestId, fingerprint: value.fingerprint };
  } catch {
    /* 写入时仍会检查存储是否可用 */
  }
  return null;
}
async function digest(requestId: string, values: string[]) {
  return digestText(JSON.stringify([requestId, ...values]));
}
/** 服务端返回 UTC 时刻；输入框按机构时区（Asia/Shanghai）展示。 */
function toLocalInput(value: string | null | undefined) {
  if (!value) return "";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return "";
  const parts = new Intl.DateTimeFormat("zh-CN", {
    timeZone: "Asia/Shanghai",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hourCycle: "h23",
  }).formatToParts(date);
  const pick = (type: string) =>
    parts.find((part) => part.type === type)?.value ?? "";
  return `${pick("year")}-${pick("month")}-${pick("day")}T${pick("hour")}:${pick("minute")}`;
}
type FollowupPlan = { nextFollowupAt: string | null; overdue: boolean };
export function CustomerFollowups({
  customerId,
  accountKey,
  canEdit,
  onClose,
  onUnauthorized,
}: {
  customerId: string;
  accountKey: string;
  canEdit: boolean;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const key = `teraschool.customer-followup.${accountKey}.${customerId}`;
  const [pending, setPending] = useState(() => readPending(key));
  const [content, setContent] = useState("");
  const [contactOutcome, setContactOutcome] = useState("NOTE_ONLY");
  const [durationSeconds, setDurationSeconds] = useState("");
  const [occurredOn, setOccurredOn] = useState("");
  const [nextFollowupAt, setNextFollowupAt] = useState("");
  const [planEdited, setPlanEdited] = useState(false);
  const [page, setPage] = useState(0);
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const guard = useRef(false);
  const client = useQueryClient();
  const endpoint = `/api/admissions/customers/${encodeURIComponent(customerId)}/followups`;
  const rows = useQuery({
    queryKey: ["customer-followups", accountKey, customerId, page],
    queryFn: async ({ signal }) => {
      const response = await fetch(`${endpoint}?page=${page}&size=20`, {
        credentials: "same-origin",
        cache: "no-store",
        signal,
      });
      if (response.status === 401) onUnauthorized();
      if (response.status === 403)
        throw new AccessDenied("当前账号无权查看跟进记录");
      if (!response.ok) throw new Error("无法读取跟进记录，请核对权限后重试。");
      return (await response.json()) as { items: Followup[]; hasMore: boolean };
    },
  });
  const plan = useQuery({
    queryKey: ["customer-followup-plan", accountKey, customerId],
    async queryFn({ signal }) {
      const response = await fetch(
        `/api/admissions/customers/${encodeURIComponent(customerId)}/followup-plan`,
        { credentials: "same-origin", cache: "no-store", signal },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok)
        throw new Error("无法读取下次跟进计划，请重试后再保存。");
      return (await response.json()) as FollowupPlan;
    },
  });
  // 表单预填当前计划；用户手动改过之后不再用服务端值覆盖。
  useEffect(() => {
    if (!planEdited) setNextFollowupAt(toLocalInput(plan.data?.nextFollowupAt));
  }, [plan.data, planEdited]);
  async function submit() {
    if (guard.current || !canEdit || !rows.isSuccess || !plan.isSuccess) return;
    const clean = content.trim();
    if (!clean || !occurredOn) {
      setNotice("请填写跟进内容和发生日期。");
      return;
    }
    if (contactOutcome === "CONTACTED" && !/^\d{1,5}$/.test(durationSeconds)) {
      setNotice("已接通必须填写通话时长（秒，0 到 86399）。");
      return;
    }
    const duration =
      contactOutcome === "CONTACTED" ? Number(durationSeconds) : null;
    if (duration !== null && (duration < 0 || duration > 86399)) {
      setNotice("通话时长须在 0 到 86399 秒之间。");
      return;
    }
    guard.current = true;
    setBusy(true);
    setNotice("");
    let sent = false;
    try {
      const requestId = pending?.requestId ?? newRequestId();
      // 回访提醒沿用日期口径：计划时间的日期部分即下次联系日期。
      const nextContactOn = nextFollowupAt ? nextFollowupAt.slice(0, 10) : "";
      const fingerprint = await digest(requestId, [
        customerId,
        clean,
        contactOutcome,
        occurredOn,
        nextContactOn,
        duration === null ? "" : String(duration),
        nextFollowupAt,
      ]);
      if (pending && fingerprint !== pending.fingerprint) {
        setNotice("输入与待确认请求不一致，请重新填写原内容及日期。");
        return;
      }
      const token = await csrf();
      const next = { requestId, fingerprint };
      localStorage.setItem(key, JSON.stringify(next));
      setPending(next);
      sent = true;
      const response = await fetch(endpoint, {
        method: "POST",
        credentials: "same-origin",
        cache: "no-store",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify({
          requestId,
          content: clean,
          contactOutcome,
          durationSeconds: duration,
          occurredOn,
          nextContactOn: nextContactOn || null,
          nextFollowupAt: nextFollowupAt || null,
        }),
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        if (!pending && response.status < 500) {
          localStorage.removeItem(key);
          setPending(null);
          setNotice("提交被拒绝，请核对输入与权限。");
        } else setNotice("结果尚未确认，请保留原内容并稍后重试。");
        return;
      }
      localStorage.removeItem(key);
      setPending(null);
      setContent("");
      setContactOutcome("NOTE_ONLY");
      setDurationSeconds("");
      setOccurredOn("");
      setPlanEdited(false);
      setPage(0);
      setNotice("跟进记录已保存。");
      await client.invalidateQueries({
        queryKey: ["customer-followups", accountKey, customerId],
      });
      await client.invalidateQueries({
        queryKey: ["customer-followup-plan", accountKey, customerId],
      });
      await client.invalidateQueries({
        queryKey: ["customer-followup-plans"],
      });
    } catch {
      setNotice(
        sent
          ? "结果尚未确认，请保留原内容并稍后重试。"
          : "无法准备安全请求，请检查浏览器和网络。",
      );
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  return (
    <Modal
      title="客户跟进记录"
      open
      mask={{ closable: !canEdit && !busy }}
      keyboard={!busy}
      closable={!busy}
      onCancel={onClose}
      footer={
        <Button disabled={busy} onClick={onClose}>
          关闭
        </Button>
      }
    >
      <Typography.Paragraph>
        仅创建人可查看。下次联系日期会进入本人客户的待回访提醒；最新一条跟进用于更新或清除旧提醒。请勿在多个标签页同时提交相同记录。
      </Typography.Paragraph>

      {pending ? (
        <Alert
          type="warning"
          title="有待确认请求；请重新填写原内容和日期后重试。"
          showIcon
        />
      ) : null}
      {notice ? <Alert type="info" title={notice} showIcon /> : null}
      {canEdit ? (
        <Space orientation="vertical" style={{ width: "100%", marginTop: 12 }}>
          {plan.error && (
            <Alert
              type="error"
              title="无法读取下次跟进计划"
              action={<Button onClick={() => void plan.refetch()}>重试</Button>}
            />
          )}
          <label>
            跟进结果{" "}
            <Select
              disabled={busy}
              aria-label="跟进结果"
              style={{ width: "100%" }}
              value={contactOutcome}
              onChange={setContactOutcome}
              options={[
                { value: "CONTACTED", label: "已联系并记录明确结果" },
                { value: "NO_ANSWER", label: "未接通" },
                { value: "NOTE_ONLY", label: "仅备注" },
              ]}
            />
          </label>
          <Typography.Text type="secondary">
            只有“已联系并记录明确结果”会重置自动回收计时；未接通和仅备注不会。
          </Typography.Text>
          {contactOutcome === "CONTACTED" ? (
            <label>
              通话时长（秒）{" "}
              <Input
                disabled={busy}
                aria-label="通话时长"
                inputMode="numeric"
                value={durationSeconds}
                onChange={(event) =>
                  setDurationSeconds(event.target.value.replace(/[^0-9]/g, ""))
                }
              />
            </label>
          ) : null}
          <label>
            跟进内容（必填）
            <Input.TextArea
              rows={3}
              showCount
              aria-required="true"
              disabled={busy}
              aria-label="跟进内容"
              placeholder="跟进内容"
              maxLength={1000}
              value={content}
              onChange={(event) => setContent(event.target.value)}
            />
          </label>
          <label>
            发生日期{" "}
            <Input
              disabled={busy}
              aria-label="跟进发生日期"
              type="date"
              value={occurredOn}
              onChange={(event) => setOccurredOn(event.target.value)}
            />
          </label>
          <label>
            下次跟进时间（可选）{" "}
            <Input
              disabled={busy}
              aria-label="下次跟进时间"
              type="datetime-local"
              value={nextFollowupAt}
              onChange={(event) => {
                setNextFollowupAt(event.target.value);
                setPlanEdited(true);
              }}
            />
          </label>
          <Typography.Text type="secondary">
            计划时间会进入「待跟进」列表的逾期/今天/未来分组；清空后保存即取消计划。
          </Typography.Text>
          {plan.data?.nextFollowupAt ? (
            <Typography.Text type={plan.data.overdue ? "danger" : "secondary"}>
              当前计划：
              {toLocalInput(plan.data.nextFollowupAt).replace("T", " ")}
              {plan.data.overdue ? "（已逾期）" : ""}
            </Typography.Text>
          ) : null}
          <Button
            type="primary"
            loading={busy}
            disabled={!rows.isSuccess || !plan.isSuccess}
            onClick={() => void submit()}
          >
            {pending ? "重试保存" : "保存跟进"}
          </Button>
        </Space>
      ) : null}
      <QueryContent
        embedded
        loading={rows.isPending}
        error={rows.error}
        onRetry={() => void rows.refetch()}
      >
        {rows.data?.items.length === 0 && <StateBlock title="暂无跟进记录" />}
        {rows.data?.items.map((row) => (
          <div
            key={row.id}
            style={{
              borderTop: "1px solid var(--ts-line)",
              marginTop: 12,
              paddingTop: 12,
            }}
          >
            <Typography.Text strong>{row.occurredOn}</Typography.Text>
            <Typography.Paragraph style={{ whiteSpace: "pre-wrap" }}>
              {row.contactOutcome === "CONTACTED"
                ? "已联系并记录明确结果"
                : row.contactOutcome === "NO_ANSWER"
                  ? "未接通"
                  : "仅备注"}
              {row.contactOutcome === "CONTACTED" &&
              row.durationSeconds !== null ? (
                <Typography.Text type="secondary">
                  {" "}
                  {durationText(row.durationSeconds)}
                </Typography.Text>
              ) : null}
              <br />
              {row.content}
            </Typography.Paragraph>
            {row.nextContactOn ? (
              <Typography.Text>下次联系：{row.nextContactOn}</Typography.Text>
            ) : null}
          </div>
        ))}
        {(page > 0 || rows.data?.hasMore) && (
          <Space wrap style={{ marginTop: 12 }}>
            <SimplePager
              page={page}
              disabled={busy || rows.isFetching}
              hasMore={!!rows.data?.hasMore}
              onPrev={() => setPage(page - 1)}
              onNext={() => setPage(page + 1)}
            />
          </Space>
        )}
      </QueryContent>
    </Modal>
  );
}
