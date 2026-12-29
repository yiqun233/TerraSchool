import { QueryContent } from "../../shared/ui/Page";
import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Form, Input, Modal, Select, Table } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { errorMessage } from "../shared/commercial";
import { StatusTag } from "../../shared/ui/Page";
import type { EnrollmentView } from "./enrollmentShared";
import {
  SUSPENSION_REASON_LABEL,
  SUSPENSION_STATUS_LABEL,
  applySuspension,
  cancelSuspension,
  listSuspensions,
  requestSuspension,
  resumeSuspension,
  type SuspensionView,
} from "./suspensionApi";

const DAY = /^\d{4}-\d{2}-\d{2}$/;

function today() {
  const now = new Date();
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const day = String(now.getDate()).padStart(2, "0");
  return `${now.getFullYear()}-${month}-${day}`;
}

function tone(status: string | undefined) {
  if (status === "ACTIVE") return "warn" as const;
  if (status === "RESUMED") return "ok" as const;
  if (status === "PENDING") return "info" as const;
  return "neutral" as const;
}

type RequestValues = {
  suspendFrom: string;
  plannedResumeOn: string;
  reasonKind: string;
  reason: string;
};

/**
 * 学员阶段停课（EX09-01）：先登记停课窗口，审批通过后应用生效并顺延有效期。
 *
 * 生效期间该报名后续课次冻结出勤与课消，课时不扣；提前复课按实际停课天数收缩顺延。
 */
export function EnrollmentSuspensionDialog({
  enrollment,
  onCancel,
  onSaved,
  onUnauthorized,
}: {
  enrollment: EnrollmentView;
  onCancel: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<RequestValues>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [applying, setApplying] = useState<SuspensionView>();
  const [resuming, setResuming] = useState<SuspensionView>();
  const [canceling, setCanceling] = useState<SuspensionView>();
  const pending = useRef<{ key: string; id: string } | null>(null);
  const suspensions = useQuery({
    queryKey: ["enrollment-suspensions", enrollment.id],
    enabled: !!enrollment.id,
    queryFn: () => listSuspensions(enrollment.id!),
  });
  const rows = suspensions.data ?? [];

  const approvalKeys = useRef(new Map<string, string>());
  const [submitted, setSubmitted] = useState<Record<string, string>>({});
  async function submitApproval(row: SuspensionView) {
    if (
      busy ||
      !row.id ||
      !enrollment.id ||
      !row.suspendFrom ||
      !row.plannedResumeOn
    )
      return;
    const id = row.id;
    const requestId = approvalKeys.current.get(id) ?? newRequestId();
    approvalKeys.current.set(id, requestId);
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST("/api/approval/requests", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId,
          enrollmentId: enrollment.id,
          action: "ENROLLMENT_SUSPEND",
          amount: "0.00",
          requestedFrom: row.suspendFrom,
          requestedUntil: row.plannedResumeOn,
          reason: (row.reason || "停课申请").slice(0, 200),
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data?.id) {
        setError(
          "未能确认停课审批。请在审批中心核对已有申请、学校停课策略与办理权限。",
        );
        return;
      }
      setSubmitted((prev) => ({ ...prev, [id]: data.id! }));
      setNotice("停课审批已提交，审批通过后请使用该编号应用停课。");
    } catch {
      setError(
        "提交结果未知，请先查审批中心。保留本窗口重试会沿用原请求编号。",
      );
    } finally {
      setBusy(false);
    }
  }

  async function submit(values: RequestValues) {
    if (!enrollment.id || busy) return;
    setBusy(true);
    setError("");
    setNotice("");
    const key = JSON.stringify(values);
    let requestId = pending.current?.key === key ? pending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pending.current = { key, id: requestId };
    }
    try {
      const view = await requestSuspension(enrollment.id, {
        requestId,
        suspendFrom: values.suspendFrom.trim(),
        plannedResumeOn: values.plannedResumeOn.trim(),
        reasonKind: values.reasonKind,
        reason: values.reason.trim(),
      });
      setNotice(
        `已登记停课申请：${view.suspendFrom ?? "—"} 至 ${view.plannedResumeOn ?? "—"}，预计顺延 ${view.extensionDays ?? 0} 天；请在记录中提交审批，获批后点“应用停课”生效。`,
      );
      form.resetFields();
      await suspensions.refetch();
      onSaved();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`停课登记 ${enrollment.enrollmentNo ?? ""}`}
      open
      onCancel={onCancel}
      onOk={() => form.submit()}
      okText="提交停课申请"
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
      width={880}
    >
      {error ? <Alert type="error" title={error} /> : null}
      {notice ? <Alert type="success" title={notice} /> : null}
      <Alert
        type="info"
        title="停课按报名维度登记：申请只登记窗口，审批通过后才冻结后续课次出勤与课消，并把报名有效期按停课天数顺延。停课期间课时数量保留、不扣减。"
      />
      <Form form={form} layout="vertical" disabled={busy} onFinish={submit}>
        <Form.Item
          label="停课开始日"
          name="suspendFrom"
          initialValue={today()}
          rules={[
            { required: true, message: "请填写停课开始日" },
            { pattern: DAY, message: "请按 YYYY-MM-DD 填写" },
          ]}
        >
          <Input placeholder="YYYY-MM-DD" />
        </Form.Item>
        <Form.Item
          label="计划复课日（停课截止，不含当天）"
          name="plannedResumeOn"
          rules={[
            { required: true, message: "请填写计划复课日" },
            { pattern: DAY, message: "请按 YYYY-MM-DD 填写" },
          ]}
        >
          <Input placeholder="YYYY-MM-DD" />
        </Form.Item>
        <Form.Item
          label="停课原因类型"
          name="reasonKind"
          initialValue="ILLNESS"
          rules={[{ required: true, message: "请选择停课原因类型" }]}
        >
          <Select
            options={Object.entries(SUSPENSION_REASON_LABEL).map(
              ([value, label]) => ({ value, label }),
            )}
          />
        </Form.Item>
        <Form.Item
          label="停课原因"
          name="reason"
          rules={[{ required: true, message: "请填写停课原因" }]}
        >
          <Input
            maxLength={200}
            placeholder="如：住院治疗，医生建议休学两个月"
          />
        </Form.Item>
      </Form>
      <QueryContent
        embedded
        loading={suspensions.isPending}
        error={suspensions.error}
        onRetry={() => void suspensions.refetch()}
      >
        {" "}
        <Table
          scroll={{ x: 640 }}
          rowKey={(row) => row.id ?? ""}
          size="small"
          loading={suspensions.isPending}
          dataSource={rows}
          pagination={false}
          locale={{ emptyText: "该报名还没有停课记录" }}
          columns={[
            {
              title: "停课区间",
              dataIndex: "suspendFrom",
              render: (_: unknown, row) =>
                `${row.suspendFrom ?? "—"} → ${row.resumedOn ?? row.plannedResumeOn ?? "—"}`,
            },
            {
              title: "原因",
              dataIndex: "reasonKind",
              render: (value: string, row) =>
                `${SUSPENSION_REASON_LABEL[value] ?? value}${row.reason ? `：${row.reason}` : ""}`,
            },
            {
              title: "顺延",
              dataIndex: "extensionDays",
              render: (value: number | null | undefined, row) =>
                value == null
                  ? "—"
                  : `${value} 天（${row.validUntilBefore ?? "—"} → ${row.validUntilAfter ?? "—"}）`,
            },
            {
              title: "状态",
              dataIndex: "status",
              render: (value: string) => (
                <StatusTag tone={tone(value)}>
                  {SUSPENSION_STATUS_LABEL[value] ?? value}
                </StatusTag>
              ),
            },
            {
              title: "操作",
              key: "actions",
              render: (_: unknown, row: SuspensionView) =>
                row.status === "PENDING" ? (
                  <span className="ts-actions">
                    {submitted[row.id!] ? (
                      <span>审批编号 {submitted[row.id!]}</span>
                    ) : (
                      <Button
                        size="small"
                        disabled={busy}
                        onClick={() => void submitApproval(row)}
                      >
                        提交审批
                      </Button>
                    )}
                    <Button
                      size="small"
                      disabled={busy}
                      onClick={() => setApplying(row)}
                    >
                      应用停课
                    </Button>
                    <Button size="small" onClick={() => setCanceling(row)}>
                      撤销申请
                    </Button>
                  </span>
                ) : row.status === "ACTIVE" ? (
                  <Button size="small" onClick={() => setResuming(row)}>
                    提前复课
                  </Button>
                ) : null,
            },
          ]}
        />
      </QueryContent>
      {applying ? (
        <SimpleActionModal
          title="应用停课"
          hint={`停课 ${applying.suspendFrom ?? "—"} 至 ${applying.plannedResumeOn ?? "—"}，需填写已通过的 ENROLLMENT_SUSPEND 审批单编号。`}
          label="停课审批单编号"
          okText="应用停课"
          onCancel={() => setApplying(undefined)}
          onUnauthorized={onUnauthorized}
          onSubmit={(value, requestId) =>
            applySuspension(applying.id!, { requestId, approvalId: value })
          }
          onDone={async (view) => {
            setApplying(undefined);
            setNotice(
              `停课已生效：有效期 ${view.validUntilBefore ?? "—"} → ${view.validUntilAfter ?? "—"}，顺延 ${view.extensionDays ?? 0} 天。`,
            );
            await suspensions.refetch();
            onSaved();
          }}
        />
      ) : null}
      {resuming ? (
        <SimpleActionModal
          title="提前复课"
          hint={`复课日期须晚于 ${resuming.suspendFrom ?? "—"} 且不晚于计划复课日 ${resuming.plannedResumeOn ?? "—"}；按实际停课天数收缩顺延。`}
          label="实际复课日"
          placeholder="YYYY-MM-DD"
          pattern={DAY}
          okText="确认复课"
          onCancel={() => setResuming(undefined)}
          onUnauthorized={onUnauthorized}
          onSubmit={(value, requestId) =>
            resumeSuspension(resuming.id!, { requestId, resumedOn: value })
          }
          onDone={async (view) => {
            setResuming(undefined);
            setNotice(
              `已提前复课：${view.resumedOn ?? "—"} 起恢复出勤与课消，有效期调整为 ${view.validUntilAfter ?? "—"}。`,
            );
            await suspensions.refetch();
            onSaved();
          }}
        />
      ) : null}
      {canceling ? (
        <SimpleActionModal
          title="撤销停课申请"
          hint="撤销只对尚未生效的停课申请有效，撤销后报名保持原状。"
          label="撤销原因"
          okText="撤销申请"
          onCancel={() => setCanceling(undefined)}
          onUnauthorized={onUnauthorized}
          onSubmit={(value, requestId) =>
            cancelSuspension(canceling.id!, { requestId, reason: value })
          }
          onDone={async () => {
            setCanceling(undefined);
            setNotice("停课申请已撤销。");
            await suspensions.refetch();
            onSaved();
          }}
        />
      ) : null}
    </Modal>
  );
}

/** 停课的三类动作都是单字段提交，共用同一个幂等弹窗。 */
function SimpleActionModal({
  title,
  hint,
  label,
  placeholder,
  pattern,
  okText,
  onCancel,
  onSubmit,
  onDone,
  onUnauthorized,
}: {
  title: string;
  hint: string;
  label: string;
  placeholder?: string;
  pattern?: RegExp;
  okText: string;
  onCancel: () => void;
  onSubmit: (value: string, requestId: string) => Promise<SuspensionView>;
  onDone: (view: SuspensionView) => Promise<void> | void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm<{ value: string }>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<{ key: string; id: string } | null>(null);

  async function submit(values: { value: string }) {
    if (busy) return;
    setBusy(true);
    setError("");
    const key = values.value.trim();
    let requestId = pending.current?.key === key ? pending.current.id : "";
    if (!requestId) {
      requestId = newRequestId();
      pending.current = { key, id: requestId };
    }
    try {
      const view = await onSubmit(key, requestId);
      form.resetFields();
      await onDone(view);
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={title}
      open
      onCancel={onCancel}
      onOk={() => form.submit()}
      okText={okText}
      confirmLoading={busy}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      cancelButtonProps={{ disabled: busy }}
    >
      {error ? <Alert type="error" title={error} /> : null}
      <Alert type="info" title={hint} />
      <Form form={form} layout="vertical" disabled={busy} onFinish={submit}>
        <Form.Item
          label={label}
          name="value"
          rules={[
            { required: true, message: `请填写${label}` },
            ...(pattern ? [{ pattern, message: "请按 YYYY-MM-DD 填写" }] : []),
          ]}
        >
          <Input placeholder={placeholder ?? label} />
        </Form.Item>
      </Form>
    </Modal>
  );
}
