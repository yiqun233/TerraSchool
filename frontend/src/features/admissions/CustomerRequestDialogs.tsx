import { Alert, Input, Modal, Select, Space, Typography } from "antd";
import { useState } from "react";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

export interface RequestEmployee {
  accountId?: string;
  name?: string;
}

function errorMessage(failure: unknown) {
  if (failure instanceof Error) return failure.message;
  return "提交失败，请稍后重试。";
}

/**
 * 公海客户申请归到本人名下（旧系统「公转私」）。
 *
 * 提交后进入审批队列，不直接改归属；审批人不能是申请人本人，这是服务端的硬规则，
 * 前端照实提示，避免用户提交后才吃 403。
 */
export function TransferRequestDialog({
  customerId,
  customerName,
  applicantId,
  onClose,
  onCreated,
}: {
  customerId: string;
  customerName: string;
  applicantId: string;
  onClose: () => void;
  onCreated: () => void;
}) {
  const [reason, setReason] = useState("");
  const [until, setUntil] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  async function submit() {
    if (!reason.trim()) {
      setError("请写明申请理由。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/customers/transfer-requests",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            customerId,
            targetOwnerId: applicantId,
            reason: reason.trim(),
            requestedUntil: until || undefined,
          },
        },
      );
      if (!response.ok) {
        setError(
          response.status === 409
            ? "该客户已有待审批的公转私申请，或已归你所有。"
            : response.status === 403
              ? "没有该学校公转私申请权限。"
              : "提交失败，请稍后重试。",
        );
        return;
      }
      onCreated();
      onClose();
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={`申请公转私 · ${customerName}`}
      okText="提交申请"
      cancelText="取消"
      confirmLoading={busy}
      onOk={() => void submit()}
      onCancel={onClose}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Space direction="vertical" style={{ width: "100%" }}>
        <Typography.Text type="secondary">
          提交后由具备客户申请审核权限的同事审批（不能是本人）。有效期默认 7
          天。
        </Typography.Text>
        <Input.TextArea
          aria-label="申请理由"
          rows={3}
          maxLength={200}
          placeholder="申请理由（必填）"
          value={reason}
          onChange={(event) => setReason(event.target.value)}
        />
        <Input
          aria-label="有效期至"
          type="date"
          value={until}
          onChange={(event) => setUntil(event.target.value)}
        />
      </Space>
    </Modal>
  );
}

/** 把本人客户限时共享给同事；审批通过后对方可只读查看并添加跟进。 */
export function ShareRequestDialog({
  customerId,
  customerName,
  employees,
  onClose,
  onCreated,
}: {
  customerId: string;
  customerName: string;
  employees: RequestEmployee[];
  onClose: () => void;
  onCreated: () => void;
}) {
  const [targets, setTargets] = useState<string[]>([]);
  const [reason, setReason] = useState("");
  const [until, setUntil] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  async function submit() {
    if (targets.length === 0) {
      setError("请选择共享对象。");
      return;
    }
    if (!reason.trim()) {
      setError("请写明共享理由。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/customers/share-requests",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            customerId,
            employeeIds: targets,
            reason: reason.trim(),
            requestedUntil: until || undefined,
          },
        },
      );
      if (!response.ok) {
        setError(
          response.status === 409
            ? "该客户已有待审批的共享申请。"
            : response.status === 403
              ? "只有客户负责人或已被共享的人可以发起共享。"
              : "提交失败，请稍后重试。",
        );
        return;
      }
      onCreated();
      onClose();
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={`申请共享 · ${customerName}`}
      okText="提交申请"
      cancelText="取消"
      confirmLoading={busy}
      onOk={() => void submit()}
      onCancel={onClose}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Space direction="vertical" style={{ width: "100%" }}>
        <Select
          aria-label="共享对象"
          mode="multiple"
          style={{ width: "100%" }}
          placeholder="选择共享对象（最多 10 人）"
          maxTagCount={5}
          value={targets}
          options={employees
            .filter((employee) => employee.accountId)
            .map((employee) => ({
              value: employee.accountId!,
              label: employee.name ?? employee.accountId!,
            }))}
          onChange={(values) => setTargets(values.slice(0, 10))}
        />
        <Input.TextArea
          aria-label="共享理由"
          rows={3}
          maxLength={200}
          placeholder="共享理由（必填）"
          value={reason}
          onChange={(event) => setReason(event.target.value)}
        />
        <Input
          aria-label="共享有效期至"
          type="date"
          value={until}
          onChange={(event) => setUntil(event.target.value)}
        />
        <Typography.Text type="secondary">
          审批通过后对方在有效期内可查看并跟进该客户；负责人或审核人可随时撤销共享。
        </Typography.Text>
      </Space>
    </Modal>
  );
}
