import { useState, useRef } from "react";
import { Alert, Input, Modal, Space } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

export function CustomerBasicsDialog({
  customer,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  customer: components["schemas"]["Customer"];
  onClose: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [name, setName] = useState(customer.name ?? "");
  const [phone, setPhone] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [retry, setRetry] = useState(false);
  const request = useRef<string | null>(null);
  const locked = useRef(false);
  async function save() {
    if (locked.current || !customer.id || customer.version == null) return;
    if (!name.trim() || (name.trim() === customer.name && !phone.trim())) {
      setError("请填写客户姓名并至少修改一项资料。");
      return;
    }
    locked.current = true;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const requestId = request.current ?? newRequestId();
      request.current = requestId;
      const { response, error: problem } = await api.PUT(
        "/api/admissions/customers/{id}/basics",
        {
          params: { path: { id: customer.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            expectedVersion: customer.version,
            name: name.trim(),
            phone: phone.trim() || undefined,
          },
        },
      );
      if (response.ok) {
        onSaved();
        return;
      }
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status >= 500) throw new Error();
      request.current = null;
      setRetry(false);
      const code = (problem as { code?: string } | undefined)?.code;
      setError(
        code === "DUPLICATE_PHONE"
          ? "联系电话与已有客户重复，未保存。请核对号码，不能通过修改资料办理重复登记。"
          : response.status === 409
            ? "资料或归属已变化，请关闭并刷新客户列表。"
            : response.status === 403
              ? "当前已无权修改此客户，请刷新列表。"
              : "请检查姓名、电话格式和修改内容。",
      );
    } catch {
      setRetry(true);
      setError("保存结果未确认，可原样重试或关闭后刷新核对。");
    } finally {
      locked.current = false;
      setBusy(false);
    }
  }
  return (
    <Modal
      open
      title="修改客户基础资料"
      okText={retry ? "重试保存" : "保存资料"}
      cancelText="取消"
      confirmLoading={busy}
      onCancel={() => {
        if (!busy) onClose();
      }}
      onOk={() => void save()}
    >
      <Space orientation="vertical" style={{ width: "100%" }}>
        {error ? <Alert type="error" title={error} /> : null}
        <label>
          客户姓名
          <Input
            aria-label="修改客户姓名"
            value={name}
            maxLength={50}
            disabled={busy || retry}
            onChange={(e) => setName(e.target.value)}
          />
        </label>
        <label>
          新联系电话（当前 {customer.maskedPhone}）
          <Input
            aria-label="新联系电话"
            autoComplete="off"
            placeholder="留空保留原号码"
            maxLength={30}
            value={phone}
            disabled={busy || retry}
            onChange={(e) => setPhone(e.target.value)}
          />
        </label>
      </Space>
    </Modal>
  );
}
