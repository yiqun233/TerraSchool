import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Form, InputNumber, Modal, Space } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

type CustomerConsultPolicy = components["schemas"]["CustomerConsultPolicy"];
type ConsultPolicyFormValues = { effectiveSeconds: number };

/**
 * 学校级有效咨询阈值编辑器。
 *
 * 有效咨询＝跟进结果为「已接通」且通话时长达到阈值；客户只记录首次达成时间。
 * 单独成文件：它有自己的读取/保存与版本冲突处理，与工作台的客户列表状态无关。
 */
export function CustomerConsultPolicyEditor({
  schoolId,
  onClose,
  onUnauthorized,
  onUpdated,
}: {
  schoolId: string;
  onClose: () => void;
  onUnauthorized: () => void;
  onUpdated: () => void;
}) {
  const [form] = Form.useForm();
  const client = useQueryClient();
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);
  const pending = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );
  // 基准只在首次读到策略时固定：后台重取到他人修改后的版本不会改变本次提交依据的版本与初值，
  // 否则表单显示旧值却带新版本提交，会静默覆盖别人刚改的配置。
  const base = useRef<{ version: number; effectiveSeconds: number } | null>(
    null,
  );
  const policy = useQuery({
    queryKey: ["customer-consult-policy", schoolId],
    queryFn: async ({ signal }): Promise<CustomerConsultPolicy> => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/consult-policy",
        { params: { query: { schoolId } }, signal },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("无法读取有效咨询阈值。");
      return data;
    },
  });
  if (policy.data && !base.current)
    base.current = {
      version: policy.data.version ?? 0,
      effectiveSeconds: policy.data.effectiveSeconds ?? 30,
    };
  async function save(values: ConsultPolicyFormValues) {
    if (!policy.data || !base.current || saving) return;
    const fingerprintValue = JSON.stringify([
      schoolId,
      base.current.version,
      values.effectiveSeconds,
    ]);
    if (pending.current?.fingerprint !== fingerprintValue)
      pending.current = {
        fingerprint: fingerprintValue,
        requestId: newRequestId(),
      };
    setSaving(true);
    setError("");
    try {
      // csrf() 返回的是令牌对象，不是请求头；必须按服务端下发的头名取值后再发。
      const token = await csrf();
      const { data, response } = await api.PUT(
        "/api/admissions/customers/consult-policy",
        {
          params: { query: { schoolId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: pending.current.requestId,
            expectedVersion: base.current.version,
            effectiveSeconds: values.effectiveSeconds,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录。");
      }
      if (response.status === 409)
        throw new Error("阈值已被其他人修改，请关闭后重新打开并核对。");
      if (!response.ok || !data)
        throw new Error("保存未确认，可重试相同内容。");
      pending.current = null;
      await client.invalidateQueries({
        queryKey: ["customer-consult-policy", schoolId],
      });
      onUpdated();
    } catch (reason) {
      setError(
        reason instanceof Error
          ? reason.message
          : "保存未确认，可重试相同内容。",
      );
    } finally {
      setSaving(false);
    }
  }
  return (
    <Modal
      title="有效咨询阈值"
      open
      onCancel={onClose}
      footer={null}
      destroyOnHidden
    >
      <Alert
        type="info"
        title="跟进结果选「已联系并记录明确结果」并填写通话时长，达到本阈值才计为一次有效咨询；客户只保留首次达成时间。"
        showIcon
        style={{ marginBottom: 16 }}
      />
      {policy.error ? (
        <Alert type="error" title={policy.error.message} showIcon />
      ) : null}
      {error ? <Alert type="error" title={error} showIcon /> : null}
      {policy.data ? (
        <Form
          form={form}
          layout="vertical"
          initialValues={{
            effectiveSeconds:
              base.current?.effectiveSeconds ?? policy.data.effectiveSeconds,
          }}
          onFinish={(values) => void save(values)}
        >
          <Form.Item
            name="effectiveSeconds"
            label="有效咨询最短通话时长（秒）"
            rules={[{ required: true }]}
          >
            <InputNumber min={5} max={3600} />
          </Form.Item>
          <Space>
            <Button onClick={onClose}>取消</Button>
            <Button type="primary" htmlType="submit" loading={saving}>
              保存
            </Button>
          </Space>
        </Form>
      ) : null}
    </Modal>
  );
}
