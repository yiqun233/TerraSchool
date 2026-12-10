import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Space,
  Switch,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

type CustomerRecyclePolicy = components["schemas"]["CustomerRecyclePolicy"];
type CustomerRecyclePreview = components["schemas"]["CustomerRecyclePreview"];
type RecyclePolicyFormValues = {
  enabled: boolean;
  inactivityDays: number;
  assignmentAgeEnabled: boolean;
  assignmentAgeDays: number;
  firstDayNoContactEnabled: boolean;
  firstDayCutoff: string;
  reminderDays: number;
  reason: string;
};

/**
 * 学校级客户自动回收规则编辑器。
 *
 * 单独成文件：它有自己的读取/保存与版本冲突处理，和工作台的客户列表状态无关；
 * 工作台按学校级回收规则管理权限显示入口。
 */
export function CustomerRecyclePolicyEditor({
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
  const [previewing, setPreviewing] = useState(false);
  const [preview, setPreview] = useState<CustomerRecyclePreview | null>(null);
  const [previewValues, setPreviewValues] =
    useState<RecyclePolicyFormValues | null>(null);
  const pending = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );
  const policy = useQuery({
    queryKey: ["customer-recycle-policy", schoolId],
    queryFn: async ({ signal }): Promise<CustomerRecyclePolicy> => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/recycle-policy",
        { params: { query: { schoolId } }, signal },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("无法读取自动回收规则。");
      return data;
    },
  });
  async function previewImpact(values: RecyclePolicyFormValues) {
    if (!policy.data || previewing || saving) return;
    setPreviewing(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/customers/recycle-policy/preview",
        {
          params: { query: { schoolId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            enabled: values.enabled,
            inactivityDays: values.inactivityDays,
            assignmentAgeEnabled: values.assignmentAgeEnabled,
            assignmentAgeDays: values.assignmentAgeDays,
            firstDayNoContactEnabled: values.firstDayNoContactEnabled,
            firstDayCutoff: values.firstDayCutoff,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录。");
      }
      if (!response.ok || !data) throw new Error("无法预览自动回收影响。");
      setPreview(data);
      setPreviewValues(values);
    } catch (reason) {
      setPreview(null);
      setPreviewValues(null);
      setError(
        reason instanceof Error ? reason.message : "无法预览自动回收影响。",
      );
    } finally {
      setPreviewing(false);
    }
  }

  async function save(values: RecyclePolicyFormValues) {
    if (!policy.data || saving) return;
    const fingerprintValue = JSON.stringify([
      schoolId,
      policy.data.version,
      values,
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
        "/api/admissions/customers/recycle-policy",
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
        throw new Error("规则已被其他人修改，请关闭后重新打开并核对。");
      if (!response.ok || !data)
        throw new Error("保存未确认，可重试相同内容。");
      pending.current = null;
      setPreview(null);
      setPreviewValues(null);
      await client.invalidateQueries({
        queryKey: ["customer-recycle-policy", schoolId],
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
      title="自动回收规则"
      open
      onCancel={onClose}
      footer={null}
      destroyOnHidden
    >
      <Alert
        type="info"
        title="新学校默认关闭自动回收。只有已联系并记录明确结果会重置未跟进计时；0 天表示关闭回收前提醒。"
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
          initialValues={policy.data}
          onValuesChange={() => {
            setPreview(null);
            setPreviewValues(null);
          }}
          onFinish={(values) => void previewImpact(values)}
        >
          <Form.Item
            name="enabled"
            label="启用自动回收"
            valuePropName="checked"
          >
            <Switch />
          </Form.Item>
          <Form.Item
            name="inactivityDays"
            label="未跟进回收天数"
            rules={[{ required: true }]}
          >
            <InputNumber min={1} max={365} />
          </Form.Item>
          <Form.Item
            name="assignmentAgeEnabled"
            label="启用负责人分派时限"
            valuePropName="checked"
          >
            <Switch />
          </Form.Item>
          <Form.Item
            name="assignmentAgeDays"
            label="负责人分派回收天数"
            rules={[{ required: true }]}
          >
            <InputNumber min={1} max={365} />
          </Form.Item>
          <Form.Item
            name="firstDayNoContactEnabled"
            label="启用首日未联系回收"
            valuePropName="checked"
          >
            <Switch />
          </Form.Item>
          <Form.Item
            name="firstDayCutoff"
            label="首日未联系截止时间"
            rules={[{ required: true }]}
          >
            <Input type="time" />
          </Form.Item>
          <Form.Item
            name="reminderDays"
            label="回收前提醒提前天数（0 表示不提醒）"
            rules={[{ required: true }]}
          >
            <InputNumber min={0} max={30} />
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
            <Button type="primary" htmlType="submit" loading={previewing}>
              预览影响
            </Button>
          </Space>
          {preview ? (
            <div style={{ marginTop: 16 }}>
              <Alert
                type={(preview.affectedCount ?? 0) > 0 ? "warning" : "success"}
                showIcon
                title={`按这组规则立即满足回收条件的客户：${preview.affectedCount ?? 0} 条`}
                description={
                  (preview.examples ?? []).length > 0 ? (
                    <ul style={{ margin: "8px 0 0", paddingLeft: 20 }}>
                      {(preview.examples ?? []).map((customer) => (
                        <li key={customer.id}>
                          {customer.name}（{customer.maskedPhone}）·{" "}
                          {customer.reason}
                        </li>
                      ))}
                    </ul>
                  ) : (
                    "目前没有立即命中的客户。"
                  )
                }
              />
              <Space style={{ marginTop: 12 }}>
                <Button
                  onClick={() => {
                    setPreview(null);
                    setPreviewValues(null);
                  }}
                >
                  返回调整
                </Button>
                <Button
                  type="primary"
                  loading={saving}
                  disabled={!previewValues}
                  onClick={() => {
                    if (previewValues) void save(previewValues);
                  }}
                >
                  确认保存规则
                </Button>
              </Space>
            </div>
          ) : null}
        </Form>
      ) : null}
    </Modal>
  );
}
