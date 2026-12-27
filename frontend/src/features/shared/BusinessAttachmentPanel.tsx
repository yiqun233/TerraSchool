import { useCallback, useEffect, useRef, useState } from "react";
import { Alert, Button, Modal, Space, Table, Tag, Typography } from "antd";
import { csrf, SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

type AttachmentKind =
  | "CONTRACT"
  | "RECEIPT"
  | "CASH_REFUND"
  | "SERVICE_FEE_REFUND"
  | "PERSONNEL";
type Attachment = {
  id: string;
  slotId: string;
  version: number;
  name: string;
  contentType: string;
  size: number;
  status: "ACTIVE" | "SUPERSEDED" | "REMOVED";
  createdAt: string;
};
type UploadTask = {
  id: string;
  file: File;
  slotId?: string;
  expectedVersion?: number;
  state: "待上传" | "上传中" | "已完成" | "失败";
  error?: string;
};
type Problem = { detail?: string; code?: string };

const statusColor: Record<Attachment["status"], string> = {
  ACTIVE: "green",
  SUPERSEDED: "blue",
  REMOVED: "default",
};
const statusText: Record<Attachment["status"], string> = {
  ACTIVE: "当前版本",
  SUPERSEDED: "历史版本",
  REMOVED: "已移除",
};

/** 业务附件统一入口。上传逐项保留请求号，网络中断后可用同一文件安全重试。 */
export function BusinessAttachmentButton({
  kind,
  ownerId,
  onUnauthorized,
  buttonLabel,
  canDownload = true,
  title: titleOverride,
}: {
  kind: AttachmentKind;
  ownerId: string;
  onUnauthorized?: () => void;
  buttonLabel?: string;
  canDownload?: boolean;
  title?: string;
}) {
  const [open, setOpen] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [attachments, setAttachments] = useState<Attachment[]>([]);
  const [queue, setQueue] = useState<UploadTask[]>([]);
  const addInput = useRef<HTMLInputElement>(null);
  const replaceInput = useRef<HTMLInputElement>(null);
  const replaceTarget = useRef<Attachment | undefined>(undefined);
  const endpoint = `/api/business-attachments/${kind}/${encodeURIComponent(ownerId)}`;

  const failIfUnauthorized = useCallback(
    (response: Response) => {
      if (response.status === 401) {
        if (onUnauthorized) onUnauthorized();
        else setError("登录已失效，请刷新页面后重新登录。");
        throw new SessionExpired("登录已失效，请重新登录");
      }
    },
    [onUnauthorized],
  );

  const load = useCallback(async () => {
    setLoading(true);
    setError("");
    try {
      const response = await fetch(endpoint, { credentials: "same-origin" });
      failIfUnauthorized(response);
      const body = (await response.json().catch(() => null)) as
        | Attachment[]
        | Problem
        | null;
      if (!response.ok || !Array.isArray(body))
        throw new Error(
          (body as Problem | null)?.detail ?? "无法读取附件，请确认查看权限。",
        );
      setAttachments(body);
    } catch (failure) {
      if (!(failure instanceof SessionExpired))
        setError(failure instanceof Error ? failure.message : "无法读取附件");
    } finally {
      setLoading(false);
    }
  }, [endpoint, failIfUnauthorized]);

  useEffect(() => {
    if (open) void load();
  }, [open, load]);

  function addFiles(files: FileList | null, replacement?: Attachment) {
    if (!files?.length) return;
    const selected = Array.from(files);
    const accepted: UploadTask[] = [];
    for (const file of selected) {
      if (file.size < 1 || file.size > 5 * 1024 * 1024) {
        setError(`${file.name} 大小必须为 1 字节至 5 MB。`);
        continue;
      }
      accepted.push({
        id: newRequestId(),
        file,
        slotId: replacement?.slotId,
        expectedVersion: replacement?.version,
        state: "待上传",
      });
    }
    if (accepted.length) setQueue((current) => [...current, ...accepted]);
  }

  async function upload(task: UploadTask) {
    setQueue((current) =>
      current.map((item) =>
        item.id === task.id
          ? { ...item, state: "上传中", error: undefined }
          : item,
      ),
    );
    const form = new FormData();
    form.set("requestId", task.id);
    if (task.slotId) form.set("slotId", task.slotId);
    if (task.expectedVersion != null)
      form.set("expectedVersion", String(task.expectedVersion));
    form.set("file", task.file);
    try {
      const token = await csrf();
      const response = await fetch(endpoint, {
        method: "POST",
        credentials: "same-origin",
        headers: { [token.headerName!]: token.token! },
        body: form,
      });
      failIfUnauthorized(response);
      const body = (await response.json().catch(() => null)) as
        | Attachment
        | Problem
        | null;
      if (!response.ok || !body || !("id" in body))
        throw new Error(
          (body as Problem | null)?.detail ?? "上传失败，请重试。",
        );
      setQueue((current) =>
        current.map((item) =>
          item.id === task.id
            ? { ...item, state: "已完成", error: undefined }
            : item,
        ),
      );
      await load();
    } catch (failure) {
      if (failure instanceof SessionExpired) return;
      const message =
        failure instanceof Error ? failure.message : "上传失败，请重试。";
      setQueue((current) =>
        current.map((item) =>
          item.id === task.id
            ? { ...item, state: "失败", error: message }
            : item,
        ),
      );
    }
  }

  async function remove(attachment: Attachment) {
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(
        `${endpoint}/${encodeURIComponent(attachment.id)}/remove`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({ expectedVersion: attachment.version }),
        },
      );
      failIfUnauthorized(response);
      if (!response.ok) {
        const body = (await response
          .json()
          .catch(() => null)) as Problem | null;
        throw new Error(body?.detail ?? "移除附件失败。");
      }
      await load();
    } catch (failure) {
      if (!(failure instanceof SessionExpired))
        setError(failure instanceof Error ? failure.message : "移除附件失败。");
    }
  }

  const title =
    titleOverride ??
    (kind === "CONTRACT"
      ? "合同附件"
      : kind === "RECEIPT"
        ? "收款附件"
        : kind === "CASH_REFUND"
          ? "退款附件"
          : kind === "PERSONNEL"
            ? "人事档案附件"
            : "服务费退费附件");

  return (
    <>
      <Button size="small" onClick={() => setOpen(true)}>
        {buttonLabel ?? "附件"}
      </Button>
      <Modal
        title={title}
        open={open}
        onCancel={() => setOpen(false)}
        footer={null}
        width={820}
        destroyOnHidden
      >
        {error ? (
          <Alert
            type="error"
            title={error}
            showIcon
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Space wrap>
          <Button onClick={() => addInput.current?.click()}>
            添加多个文件
          </Button>
          <Button
            type="primary"
            disabled={
              !queue.some(
                (item) => item.state === "待上传" || item.state === "失败",
              )
            }
            onClick={async () => {
              const pending = queue.filter(
                (item) => item.state === "待上传" || item.state === "失败",
              );
              for (const task of pending) await upload(task);
            }}
          >
            逐项上传 / 重试
          </Button>
          <Button onClick={() => void load()} loading={loading}>
            刷新
          </Button>
          <Typography.Text type="secondary">
            单文件最大 5 MB。替换会保留历史版本，失败项可用原文件重试。
          </Typography.Text>
        </Space>
        <input
          ref={addInput}
          hidden
          type="file"
          multiple
          onChange={(event) => {
            addFiles(event.currentTarget.files);
            event.currentTarget.value = "";
          }}
        />
        <input
          ref={replaceInput}
          hidden
          type="file"
          onChange={(event) => {
            addFiles(event.currentTarget.files, replaceTarget.current);
            replaceTarget.current = undefined;
            event.currentTarget.value = "";
          }}
        />
        {queue.length ? (
          <Table<UploadTask>
            style={{ marginTop: 12 }}
            size="small"
            rowKey="id"
            pagination={false}
            dataSource={queue}
            columns={[
              { title: "待传文件", dataIndex: ["file", "name"] },
              {
                title: "结果",
                render: (_: unknown, task: UploadTask) => (
                  <Space>
                    <Tag
                      color={
                        task.state === "失败"
                          ? "red"
                          : task.state === "已完成"
                            ? "green"
                            : "default"
                      }
                    >
                      {task.state}
                    </Tag>
                    {task.error ? (
                      <Typography.Text type="danger">
                        {task.error}
                      </Typography.Text>
                    ) : null}
                  </Space>
                ),
              },
            ]}
          />
        ) : null}
        <Table<Attachment>
          style={{ marginTop: 12 }}
          size="small"
          rowKey="id"
          loading={loading}
          pagination={{ pageSize: 8, hideOnSinglePage: true }}
          dataSource={attachments}
          locale={{ emptyText: "暂时没有附件" }}
          columns={[
            {
              title: "文件",
              render: (_: unknown, attachment: Attachment) => (
                <Space orientation="vertical" size={0}>
                  <Typography.Text>{attachment.name}</Typography.Text>
                  <Typography.Text type="secondary">
                    {attachment.contentType} ·{" "}
                    {(attachment.size / 1024).toFixed(0)} KB · v
                    {attachment.version}
                  </Typography.Text>
                </Space>
              ),
            },
            {
              title: "状态",
              dataIndex: "status",
              render: (status: Attachment["status"]) => (
                <Tag color={statusColor[status]}>{statusText[status]}</Tag>
              ),
            },
            {
              title: "操作",
              render: (_: unknown, attachment: Attachment) => (
                <Space wrap>
                  {attachment.status !== "REMOVED" && canDownload ? (
                    <Button
                      size="small"
                      type="link"
                      href={`${endpoint}/${encodeURIComponent(attachment.id)}`}
                      target="_blank"
                      rel="noreferrer"
                    >
                      预览 / 下载
                    </Button>
                  ) : attachment.status !== "REMOVED" ? (
                    <span>无预览及下载权限</span>
                  ) : null}
                  {attachment.status === "ACTIVE" ? (
                    <>
                      <Button
                        size="small"
                        onClick={() => {
                          replaceTarget.current = attachment;
                          replaceInput.current?.click();
                        }}
                      >
                        替换
                      </Button>
                      <Button
                        size="small"
                        danger
                        onClick={() => void remove(attachment)}
                      >
                        移除
                      </Button>
                    </>
                  ) : null}
                </Space>
              ),
            },
          ]}
        />
      </Modal>
    </>
  );
}
