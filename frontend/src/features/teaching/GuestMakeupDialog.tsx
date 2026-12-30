import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Input, Modal, Select, Space, Typography } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";

type Reservation = {
  hoursDelta?: number;
  amountDelta?: number;
  overCapacity?: boolean;
};

function lessonLabel(item: {
  className?: string;
  lessonDate?: string;
  startsAt?: string;
  endsAt?: string;
  hours?: number;
  capacity?: number | null;
  rosterSize?: number | null;
}) {
  const head = `${item.className ?? ""} · ${item.lessonDate ?? ""} ${item.startsAt ?? ""}–${item.endsAt ?? ""} · ${item.hours ?? 0}h`;
  if (item.capacity == null) return head;
  const size = `${item.rosterSize ?? 0}/${item.capacity}人`;
  return (item.rosterSize ?? 0) >= item.capacity
    ? `${head} · ${size}（满员）`
    : `${head} · ${size}`;
}

export function GuestMakeupDialog({
  lessonId,
  onClose,
  onChanged,
  onUnauthorized,
}: {
  lessonId: string;
  onClose: () => void;
  onChanged: () => void;
  onUnauthorized: () => void;
}) {
  const [member, setMember] = useState<string>();
  const [target, setTarget] = useState<string>();
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState<Reservation | null>(null);
  const request = useRef<string | null>(null);
  const options = useQuery({
    queryKey: ["guest-makeup-options", lessonId],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/lessons/{id}/guest-makeup", {
          params: { path: { id: lessonId } },
          signal,
        }),
        "无法读取换课选项。",
      ),
  });
  const allowed = options.data?.overCapacityAllowed === true;
  const chosen = options.data?.lessons?.find(
    (item) => item.lessonId === target,
  );
  const full =
    chosen?.capacity != null && (chosen.rosterSize ?? 0) >= chosen.capacity;
  const hours = Number(result?.hoursDelta ?? 0);
  const amount = Number(result?.amountDelta ?? 0);
  const hoursText = `${hours > 0 ? "+" : ""}${hours}`;
  const amountText =
    amount === 0
      ? "无需补收"
      : `${amount > 0 ? "补收" : "退差"} ${Math.abs(amount).toFixed(2)} 元`;
  async function submit() {
    if (!member || !target || !reason.trim()) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      setResult(
        checked(
          await api.POST("/api/teaching/lessons/{id}/guest-makeup", {
            params: { path: { id: lessonId } },
            headers: { [token.headerName!]: token.token! },
            body: {
              requestId: (request.current ??= newRequestId()),
              enrollmentId: member,
              targetLessonId: target,
              reason: reason.trim(),
            },
          }),
          "换课未安排，请核对目标课次与学员资格。",
        ),
      );
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }
  return (
    <Modal
      open
      title="换课"
      onCancel={result ? onChanged : onClose}
      cancelButtonProps={{ disabled: busy, hidden: !!result }}
      closable={!busy}
      keyboard={!busy}
      okText={result ? "完成" : "确认换课"}
      onOk={() => {
        if (result) {
          onChanged();
          return;
        }
        void submit();
      }}
      confirmLoading={busy}
      okButtonProps={{
        disabled: result
          ? false
          : !member || !target || !reason.trim() || busy || (full && !allowed),
      }}
      mask={{ closable: !busy }}
    >
      <Space orientation="vertical" style={{ width: "100%" }}>
        {error || options.error ? (
          <Alert type="error" title={error || options.error?.message} />
        ) : null}
        {result ? (
          <Alert
            type="success"
            title={`换课已安排：课时差 ${hoursText} 小时，${amountText}${result.overCapacity ? "（超额换入）" : ""}`}
            description={
              amount === 0
                ? "本次无金额差额，未生成差额台账或审批。"
                : "差额已登记为待复核台账，财务审批通过后才进入补收或退差。"
            }
          />
        ) : null}
        {options.isLoading ? (
          <Typography.Text>正在读取可换课的学员及课次…</Typography.Text>
        ) : null}
        {options.isSuccess && !options.data.eligibleMembers?.length ? (
          <Alert type="info" title="原课次暂无剩余换课资格。" />
        ) : null}
        {options.isSuccess &&
        !!options.data.eligibleMembers?.length &&
        !options.data.lessons?.length ? (
          <Alert type="info" title="暂无同校、同课程的已发布班课可供选择。" />
        ) : null}
        {!result && full && !allowed ? (
          <Alert
            type="warning"
            title="目标课次已满员，当前账号没有满员换入例外权限。"
          />
        ) : null}
        {!result && full && allowed ? (
          <Alert
            type="warning"
            title="目标课次已满员，本次为超额换入，将记录原因与操作人审计。"
          />
        ) : null}
        <Select
          aria-label="换课学员"
          placeholder="选择换课学员"
          style={{ width: "100%" }}
          value={member}
          disabled={busy || !!result || options.isLoading}
          options={options.data?.eligibleMembers?.map((item) => ({
            value: item.enrollmentId,
            label: item.studentName,
          }))}
          onChange={(value) => {
            setMember(value);
            request.current = null;
          }}
        />
        <Select
          aria-label="换课目标课次"
          placeholder="选择换入的已发布课次"
          style={{ width: "100%" }}
          value={target}
          disabled={busy || !!result || options.isLoading}
          showSearch={{ optionFilterProp: "label" }}
          options={options.data?.lessons?.map((item) => ({
            value: item.lessonId,
            label: lessonLabel(item),
          }))}
          onChange={(value) => {
            setTarget(value);
            request.current = null;
          }}
        />
        <Input.TextArea
          aria-label="换课原因"
          placeholder="填写换课原因（必填，最多 200 字）"
          maxLength={200}
          value={reason}
          disabled={busy || !!result}
          onChange={(event) => {
            setReason(event.target.value);
            request.current = null;
          }}
        />
      </Space>
    </Modal>
  );
}
