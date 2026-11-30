import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Descriptions,
  Modal,
  Space,
  Tag,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { checked, errorMessage } from "../shared/commercial";

const statuses: Record<string, string> = {
  CONFIRMED: "已实收",
  PAID: "已退款",
  VOIDED: "已作废",
  PARTIALLY_REFUNDED: "部分退款",
  REFUNDED: "已全额退款",
  PREPARED: "待付款",
  CANCELLED: "已取消",
};

export function FormalReceiptDialog({
  id,
  refund = false,
  onClose,
  onUnauthorized,
}: {
  id: string;
  refund?: boolean;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const route = refund
    ? "/api/funds/refunds/{id}/document"
    : "/api/funds/receipts/{id}/document";
  const path = `/api/funds/${refund ? "refunds" : "receipts"}/${encodeURIComponent(id)}/document/pdf`;
  const query = useQuery({
    queryKey: ["formal-document", refund, id],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET(route, { params: { path: { id } }, signal }),
        "无法读取正式凭证",
      ),
  });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function mutate(review: boolean) {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const options = {
        params: { path: { id } },
        headers: { [token.headerName!]: token.token! },
      };
      const result = review
        ? await api.POST("/api/funds/receipts/{id}/document/review", options)
        : await api.POST(route, options);
      checked(result, review ? "审核失败" : "开具正式凭证失败");
      await query.refetch();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  const doc = query.data;
  return (
    <Modal
      title={refund ? "退款凭证" : "正式收据"}
      open
      onCancel={onClose}
      footer={null}
    >
      {error || query.error ? (
        <Alert type="error" title={error || query.error?.message} />
      ) : null}
      {query.isPending ? (
        <Typography.Text>正在读取凭证…</Typography.Text>
      ) : null}
      {doc ? (
        <>
          <Descriptions column={1} size="small">
            <Descriptions.Item label="编号">
              {doc.number ?? "尚未开具"}
            </Descriptions.Item>
            <Descriptions.Item label="业务状态">
              <Tag color={doc.status === "VOIDED" ? "red" : undefined}>
                {statuses[doc.status ?? ""] ?? doc.status}
              </Tag>
            </Descriptions.Item>
            {doc.requiresReview ? (
              <Descriptions.Item label="财务审核">
                {doc.reviewed ? "已审核" : "待审核"}
              </Descriptions.Item>
            ) : null}
            {doc.voidReason ? (
              <Descriptions.Item label="作废原因">
                {doc.voidReason}
              </Descriptions.Item>
            ) : null}
            {Number(doc.refundedAmount) > 0 ? (
              <Descriptions.Item label="已退款金额">
                {doc.refundedAmount} 元
              </Descriptions.Item>
            ) : null}
            {doc.sourceNumber ? (
              <Descriptions.Item label="原收据编号">
                {doc.sourceNumber}
              </Descriptions.Item>
            ) : null}
          </Descriptions>
          <Space wrap>
            {doc.canReview ? (
              <Button loading={busy} onClick={() => void mutate(true)}>
                审核已实收款
              </Button>
            ) : null}
            {doc.canIssue ? (
              <Button
                type="primary"
                loading={busy}
                onClick={() => void mutate(false)}
              >
                开具{refund ? "凭证" : "收据"}
              </Button>
            ) : null}
            {doc.number ? (
              <>
                {doc.status !== "VOIDED" ? (
                  <Button href={path} target="_blank" rel="noreferrer">
                    预览和重印
                  </Button>
                ) : null}
                <Button href={`${path}?download=true`}>
                  {doc.status === "VOIDED" ? "下载作废前原件" : "下载 PDF 原件"}
                </Button>
              </>
            ) : null}
          </Space>
        </>
      ) : null}
    </Modal>
  );
}
