import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

type CustomerClaimPolicy = components["schemas"]["CustomerClaimPolicy"];

export function CustomerClaimPolicyEditor({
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
  const policy = useQuery({
    queryKey: ["customer-claim-policy", schoolId],
    queryFn: async ({ signal }): Promise<CustomerClaimPolicy> => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/claim-policy",
        { params: { query: { schoolId } }, signal },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("无法读取公海认领规则。");
      return data;
    },
  });

  async function save(values: {
    mode: "DIRECT" | "APPROVAL";
    eligibleRoleIds: string[];
    maxOwned: number;
    dailyClaimLimit: number;
    reason: string;
  }) {
    if (!policy.data || saving) return;
    const fingerprint = JSON.stringify([schoolId, policy.data.version, values]);
    if (pending.current?.fingerprint !== fingerprint)
      pending.current = { fingerprint, requestId: newRequestId() };
    setSaving(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.PUT(
        "/api/admissions/customers/claim-policy",
        {
          params: { query: { schoolId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: pending.current.requestId,
            expectedVersion: policy.data.version,
            ...values,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录。");
      }
      if (response.status === 409)
        throw new Error("规则已被其他人修改，请关闭后重新核对。");
      if (!response.ok || !data)
        throw new Error("保存未确认，可使用相同内容重试。");
      pending.current = null;
      await client.invalidateQueries({
        queryKey: ["customer-claim-policy", schoolId],
      });
      onUpdated();
    } catch (reason) {
      setError(
        reason instanceof Error
          ? reason.message
          : "保存未确认，可使用相同内容重试。",
      );
    } finally {
      setSaving(false);
    }
  }

  return (
    <Modal
      title="公海认领规则"
      open
      onCancel={onClose}
      footer={null}
      destroyOnHidden
    >
      <Alert
        type="info"
        showIcon
        title="空岗位范围表示沿用已有公海认领权限；持有量和每日限额填 0 表示不限制。审批申请不能由申请人本人处理。"
        style={{ marginBottom: 16 }}
      />
      {policy.error ? (
        <Alert type="error" title={policy.error.message} />
      ) : null}
      {error ? <Alert type="error" title={error} showIcon /> : null}
      {policy.data ? (
        <Form
          form={form}
          layout="vertical"
          initialValues={{
            mode: policy.data.mode,
            eligibleRoleIds: policy.data.eligibleRoleIds ?? [],
            maxOwned: policy.data.maxOwned,
            dailyClaimLimit: policy.data.dailyClaimLimit,
          }}
          onFinish={(values) => void save(values)}
        >
          <Form.Item name="mode" label="认领方式" rules={[{ required: true }]}>
            <Select
              options={[
                { value: "DIRECT", label: "直接认领" },
                { value: "APPROVAL", label: "主管审批后认领" },
              ]}
            />
          </Form.Item>
          <Form.Item name="eligibleRoleIds" label="允许认领的岗位">
            <Select
              mode="multiple"
              allowClear
              optionFilterProp="label"
              options={(policy.data.availableRoles ?? []).map((role) => ({
                value: role.id,
                label: role.name,
              }))}
            />
          </Form.Item>
          <Form.Item
            name="maxOwned"
            label="每人最多持有客户数"
            rules={[{ required: true }]}
          >
            <InputNumber min={0} max={10000} style={{ width: "100%" }} />
          </Form.Item>
          <Form.Item
            name="dailyClaimLimit"
            label="每人每日认领数上限"
            rules={[{ required: true }]}
          >
            <InputNumber min={0} max={10000} style={{ width: "100%" }} />
          </Form.Item>
          <Form.Item
            name="reason"
            label="修改原因"
            rules={[{ required: true, max: 40 }]}
          >
            <Input maxLength={40} />
          </Form.Item>
          <Space>
            <Button onClick={onClose}>取消</Button>
            <Button type="primary" htmlType="submit" loading={saving}>
              保存规则
            </Button>
          </Space>
        </Form>
      ) : null}
    </Modal>
  );
}
