import { useRef, useState } from "react";
import { Alert, Form, Input, Modal, Select } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";

type Values = {
  itemId: string;
  amount: string;
  additionalConsume?: string;
  reason?: string;
  approvalId?: string;
};

export function ServiceFeeRefundDialog({
  enrollmentId,
  items,
  onCancel,
  onSaved,
  onUnauthorized,
}: {
  enrollmentId: string;
  items: components["schemas"]["ServiceFeeItemView"][];
  onCancel: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<Values>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<{ key: string; id: string } | null>(null);

  async function submit(values: Values) {
    setBusy(true);
    setError("");
    const key = JSON.stringify(values);
    if (pending.current?.key !== key)
      pending.current = { key, id: newRequestId() };
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/funds/enrollments/{id}/refund-service-fee", {
          params: { path: { id: enrollmentId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            itemId: values.itemId,
            amount: values.amount.trim(),
            additionalConsume: values.additionalConsume?.trim() || undefined,
            reason: values.reason?.trim() || undefined,
            approvalId: values.approvalId?.trim() || undefined,
            requestId: pending.current.id,
          },
        }),
        "服务费退费失败，请核对可退余额及审批状态。",
      );
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="按项目退服务费"
      open
      onCancel={onCancel}
      onOk={() => form.submit()}
      okText="确认退费"
      confirmLoading={busy}
      closable={!busy}
      mask={{ closable: !busy }}
      cancelButtonProps={{ disabled: busy }}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Form
        form={form}
        layout="vertical"
        disabled={busy}
        onFinish={submit}
        initialValues={{
          itemId:
            items.length === 1 && items[0].refundPolicy !== "EXTERNAL"
              ? items[0].id
              : undefined,
        }}
      >
        <Form.Item
          name="itemId"
          label="原服务费项目"
          rules={[{ required: true }]}
        >
          <Select
            options={items.map((item) => ({
              value: item.id,
              label: `${item.name} · 可退 ${item.refundable} 元`,
              disabled:
                item.refundPolicy === "EXTERNAL" ||
                Number(item.refundable) <= 0,
            }))}
          />
        </Form.Item>
        <Form.Item
          name="amount"
          label="退费金额（元）"
          rules={[{ required: true, pattern: /^\d{1,12}(\.\d{1,2})?$/ }]}
        >
          <Input inputMode="decimal" />
        </Form.Item>
        <Form.Item
          name="additionalConsume"
          label="已审批的附带实际消费（元）"
          rules={[{ pattern: /^\d{1,12}(\.\d{1,2})?$/ }]}
        >
          <Input inputMode="decimal" placeholder="无附带消费可留空" />
        </Form.Item>
        <Form.Item name="reason" label="原因">
          <Input maxLength={200} />
        </Form.Item>
        <Form.Item
          name="approvalId"
          label="已批准的审批单编号"
          rules={[
            { required: true, whitespace: true, message: "项目退费须逐笔审批" },
          ]}
        >
          <Input />
        </Form.Item>
      </Form>
    </Modal>
  );
}
