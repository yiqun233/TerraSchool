import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Input, Modal, Select, Space, Typography } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";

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
  const request = useRef<string | null>(null);
  const options = useQuery({
    queryKey: ["guest-makeup-options", lessonId],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/lessons/{id}/guest-makeup", {
          params: { path: { id: lessonId } },
          signal,
        }),
        "无法读取借班补课选项。",
      ),
  });
  async function submit() {
    if (!member || !target || !reason.trim()) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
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
        "借班补课未安排，请核对目标课次与学员资格。",
      );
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
      title="借班补课"
      onCancel={onClose}
      cancelText="返回"
      onOk={() => void submit()}
      okText="确认安排"
      confirmLoading={busy}
      okButtonProps={{ disabled: !member || !target || !reason.trim() || busy }}
      mask={{ closable: !busy }}
    >
      <Space orientation="vertical" style={{ width: "100%" }}>
        {error || options.error ? (
          <Alert type="error" title={error || options.error?.message} />
        ) : null}
        {options.isLoading ? (
          <Typography.Text>正在读取可补课的学员及课次…</Typography.Text>
        ) : null}
        {options.isSuccess && !options.data.eligibleMembers?.length ? (
          <Alert type="info" title="原课次暂无剩余补课资格。" />
        ) : null}
        {options.isSuccess &&
        !!options.data.eligibleMembers?.length &&
        !options.data.lessons?.length ? (
          <Alert type="info" title="暂无同校、同课程的已发布班课可供选择。" />
        ) : null}
        <Select
          aria-label="借班补课学员"
          placeholder="选择补课学员"
          style={{ width: "100%" }}
          value={member}
          disabled={busy || options.isLoading}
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
          aria-label="借班补课目标课次"
          placeholder="选择另一个班的已发布课次"
          style={{ width: "100%" }}
          value={target}
          disabled={busy || options.isLoading}
          showSearch={{ optionFilterProp: "label" }}
          options={options.data?.lessons?.map((item) => ({
            value: item.lessonId,
            label: `${item.className} · ${item.lessonDate} ${item.startsAt}–${item.endsAt}`,
          }))}
          onChange={(value) => {
            setTarget(value);
            request.current = null;
          }}
        />
        <Input.TextArea
          aria-label="借班补课原因"
          placeholder="填写补课原因"
          maxLength={200}
          value={reason}
          disabled={busy}
          onChange={(event) => {
            setReason(event.target.value);
            request.current = null;
          }}
        />
      </Space>
    </Modal>
  );
}
