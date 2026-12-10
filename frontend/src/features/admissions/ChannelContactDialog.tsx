import { useState } from "react";
import { Alert, Button, Checkbox, Input, Modal, Space, Typography } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";

type Channel = components["schemas"]["Channel"];
type Contact = components["schemas"]["ChannelContact"];

export function ChannelContactDialog({
  channel,
  canEdit,
  canRead,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  channel: Channel;
  canEdit: boolean;
  canRead: boolean;
  onClose: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [revealed, setRevealed] = useState<Contact>();
  const [name, setName] = useState(channel.contactName ?? "");
  const [method, setMethod] = useState("");
  const [clearMethod, setClearMethod] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const canSave =
    canEdit &&
    (name.trim() !== (channel.contactName ?? "") ||
      !!method.trim() ||
      clearMethod);

  async function reveal() {
    if (!canRead || busy || !channel.id) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/channels/{id}/contact/reveal",
        {
          params: { path: { id: channel.id } },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (response.status === 401) onUnauthorized();
      else if (response.ok && data) setRevealed(data);
      else {
        setRevealed(undefined);
        setError("无法查看完整联系方式，请核对当前学校授权。");
      }
    } catch {
      setError("读取联系方式失败，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function save() {
    if (!canSave || busy || !channel.id) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/channels/{id}/contact",
        {
          params: { path: { id: channel.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            contactName:
              name.trim() !== (channel.contactName ?? "")
                ? name.trim()
                : undefined,
            contactMethod: clearMethod ? "" : method.trim() || undefined,
            expectedVersion: channel.version,
          },
        },
      );
      if (response.status === 401) onUnauthorized();
      else if (response.ok) onSaved();
      else
        setError(
          response.status === 409
            ? "渠道已更新，请关闭窗口，刷新后重新编辑。"
            : "保存失败，请核对本校渠道维护权限。",
        );
    } catch {
      setError("保存结果待确认，请刷新渠道后核对。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={`${channel.name ?? "渠道"}的联系人`}
      onCancel={onClose}
      closable={!busy}
      mask={{ closable: !busy }}
      footer={
        <Space>
          <Button onClick={onClose} disabled={busy}>
            关闭
          </Button>
          {canEdit ? (
            <Button
              type="primary"
              disabled={!canSave || busy}
              onClick={() => void save()}
            >
              保存联系人
            </Button>
          ) : null}
        </Space>
      }
    >
      <Space orientation="vertical" style={{ width: "100%" }}>
        {error ? <Alert type="error" title={error} /> : null}
        {canRead && !revealed ? (
          <Button loading={busy} onClick={() => void reveal()}>
            查看完整联系方式
          </Button>
        ) : null}
        {revealed && canRead ? (
          <Typography.Text>
            当前联系方式 {revealed.contactMethod || "未填写"}
          </Typography.Text>
        ) : null}
        {canEdit ? (
          <>
            <label>
              联系人姓名
              <Input
                maxLength={50}
                value={name}
                onChange={(event) => setName(event.target.value)}
                disabled={busy}
              />
            </label>
            <label>
              新联系方式
              <Input
                maxLength={50}
                placeholder="留空保留原联系方式"
                value={method}
                onChange={(event) => setMethod(event.target.value)}
                disabled={busy || clearMethod}
              />
            </label>
            <Checkbox
              checked={clearMethod}
              onChange={(event) => setClearMethod(event.target.checked)}
              disabled={busy}
            >
              清空原联系方式
            </Checkbox>
          </>
        ) : null}
      </Space>
    </Modal>
  );
}
