import { useState, useRef } from "react";
import {
  Alert,
  Button,
  Descriptions,
  Input,
  Modal,
  Radio,
  Space,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";
import { REVIEW_LABEL } from "./reviewLabels";
type StudentSummary = components["schemas"]["StudentSummary"];
/**
 * 学员档案审核：通过后才能报名；驳回必须写原因；退回待审只在没有报名事实时可用。
 * 结果不确定（5xx/网络）时保留同一个 requestId 重试，换内容会被服务端拒绝。
 */
export function StudentReviewDialog({
  student,
  onClose,
  onReviewed,
  onUnauthorized,
}: {
  student: StudentSummary;
  onClose: () => void;
  onReviewed: () => void;
  onUnauthorized: () => void;
}) {
  const [decision, setDecision] = useState<"APPROVE" | "REJECT" | "RESET">(
    "APPROVE",
  );
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [uncertain, setUncertain] = useState(false);
  const pending = useRef<string | null>(null);

  async function submit() {
    if (busy) return;
    const trimmed = reason.trim();
    if (decision === "REJECT" && !trimmed) {
      setError("驳回必须填写原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const requestId = pending.current ?? newRequestId();
      pending.current = requestId;
      const { response } = await api.POST("/api/archive/students/{id}/review", {
        params: { path: { id: student.id! } },
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId,
          decision,
          reason: trimmed || undefined,
          expectedVersion: student.reviewVersion ?? 0,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        pending.current = null;
        setUncertain(false);
        setError(
          "审核未保存：档案已被他人修改，或该学员已有报名事实、不能退回待审。",
        );
        return;
      }
      if (!response.ok) {
        if (response.status < 500) pending.current = null;
        setUncertain(response.status >= 500);
        setError(
          response.status >= 500
            ? "结果尚未确认，请使用相同内容重试。"
            : "审核失败，请核对权限与审核状态。",
        );
        return;
      }
      pending.current = null;
      onReviewed();
    } catch {
      setUncertain(!!pending.current);
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title="学员档案审核"
      onCancel={onClose}
      closable={!busy}
      mask={{ closable: false }}
      keyboard={!busy}
      footer={
        <Space>
          <Button onClick={onClose} disabled={busy}>
            取消
          </Button>
          <Button type="primary" loading={busy} onClick={() => void submit()}>
            {uncertain ? "重试审核" : "提交审核"}
          </Button>
        </Space>
      }
    >
      <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
        {error ? <Alert title={error} type="error" showIcon /> : null}
        <Descriptions column={1} size="small">
          <Descriptions.Item label="学员">
            {student.name}（{student.studentNo}）
          </Descriptions.Item>
          <Descriptions.Item label="当前审核状态">
            {REVIEW_LABEL[student.reviewStatus ?? ""] ??
              student.reviewStatus ??
              "—"}
          </Descriptions.Item>
        </Descriptions>
        <div>
          <Typography.Text strong>审核结论</Typography.Text>
          <Radio.Group
            disabled={busy || uncertain}
            style={{
              display: "flex",
              flexWrap: "wrap",
              rowGap: 8,
              marginTop: 8,
            }}
            value={decision}
            onChange={(event) => {
              setError("");
              setDecision(event.target.value);
            }}
          >
            <Radio value="APPROVE">通过（可报名）</Radio>
            <Radio value="REJECT">驳回（需原因）</Radio>
            <Radio value="RESET">退回待审（须无报名）</Radio>
          </Radio.Group>
        </div>
        <div>
          <Typography.Text strong>审核意见</Typography.Text>
          <Input.TextArea
            aria-label="审核意见"
            aria-required={decision === "REJECT"}
            disabled={busy || uncertain}
            style={{ marginTop: 8 }}
            rows={3}
            maxLength={500}
            showCount
            value={reason}
            placeholder={
              decision === "REJECT" ? "驳回原因（必填）" : "可选备注"
            }
            onChange={(event) => {
              setError("");
              setReason(event.target.value);
            }}
          />
        </div>
        <Typography.Text type="secondary">
          审核通过后学员才能创建报名；退回待审只允许在没有任何报名记录时操作。
        </Typography.Text>
      </Space>
    </Modal>
  );
}
