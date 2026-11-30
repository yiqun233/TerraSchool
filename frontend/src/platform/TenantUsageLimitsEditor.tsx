import { useState } from "react";
import { Alert, Form, InputNumber, Modal } from "antd";
import {
  SessionExpired,
  updateTenantUsageLimits,
  type TenantDetail,
  type TenantUsageLimits,
} from "./api";

export function usageNotice(value?: number, threshold?: number | null) {
  if (value == null || threshold == null || value < threshold) return undefined;
  return value > threshold ? "超过阈值" : "达到阈值";
}

export default function TenantUsageLimitsEditor({
  tenant,
  onClose,
  onSaved,
  onSessionLost,
}: {
  tenant: TenantDetail;
  onClose: () => void;
  onSaved: (limits: TenantUsageLimits) => void;
  onSessionLost: () => void;
}) {
  const limits = tenant.usageLimits ?? {
    schoolThreshold: null,
    accountThreshold: null,
    version: 0,
  };
  const [form] =
    Form.useForm<
      Pick<TenantUsageLimits, "schoolThreshold" | "accountThreshold">
    >();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  async function save() {
    const values = await form.validateFields().catch(() => null);
    if (!values || busy) return;
    setBusy(true);
    setError("");
    try {
      const result = await updateTenantUsageLimits(tenant.id, {
        schoolThreshold: values.schoolThreshold ?? null,
        accountThreshold: values.accountThreshold ?? null,
        expectedVersion: limits.version,
      });
      onSaved(result);
    } catch (failure) {
      if (failure instanceof SessionExpired) onSessionLost();
      else
        setError(
          failure instanceof Error ? failure.message : "保存失败，请重试",
        );
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={`${tenant.name}的用量阈值`}
      okText="保存阈值"
      onOk={() => void save()}
      onCancel={onClose}
      closable={!busy}
      mask={{ closable: !busy }}
      confirmLoading={busy}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Form form={form} layout="vertical" initialValues={limits}>
        <Form.Item
          name="schoolThreshold"
          label="学校数阈值"
          extra={`当前 ${tenant.schools} 所 · 留空暂停提示`}
        >
          <InputNumber min={1} max={2147483647} precision={0} disabled={busy} />
        </Form.Item>
        <Form.Item
          name="accountThreshold"
          label="账号数阈值"
          extra={`当前 ${tenant.accounts} 个 · 留空暂停提示`}
        >
          <InputNumber min={1} max={2147483647} precision={0} disabled={busy} />
        </Form.Item>
      </Form>
    </Modal>
  );
}
