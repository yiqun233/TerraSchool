import { useEffect, useRef, useState, type RefObject } from "react";
import { Alert, Button, Modal, Space, Typography } from "antd";
import { csrf, saveBlob } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { StatusTag, type StatusTone } from "../../shared/ui/Page";

type ExportType = "ENROLLMENT" | "RECEIPTS" | "LESSONS";
type ExportFormat = "CSV" | "XLSX" | "PDF";
type ExportTask = {
  id: string;
  schoolId: string;
  exportType: ExportType;
  format: ExportFormat;
  status:
    | "PENDING"
    | "RUNNING"
    | "COMPLETED"
    | "FAILED"
    | "CANCELLED"
    | "EXPIRED";
  attemptCount: number;
  rowCount?: number;
  errorCode?: string;
};

const LABEL: Record<ExportType, string> = {
  ENROLLMENT: "报名",
  RECEIPTS: "收款",
  LESSONS: "课次",
};

const FORMATS: ExportFormat[] = ["XLSX", "CSV", "PDF"];
const STATUS: Record<
  ExportTask["status"],
  { label: string; tone: StatusTone }
> = {
  PENDING: { label: "排队中", tone: "info" },
  RUNNING: { label: "生成中", tone: "info" },
  COMPLETED: { label: "已完成", tone: "ok" },
  FAILED: { label: "失败", tone: "danger" },
  CANCELLED: { label: "已取消", tone: "neutral" },
  EXPIRED: { label: "已过期", tone: "neutral" },
};

type ExportProps = {
  exportType: ExportType;
  schoolId?: string;
  from?: string;
  to?: string;
};

/** 按学校保留独立的任务视图，切换学校时清除上一个学校的状态。 */
export function PersistentCsvExportButton(props: ExportProps) {
  const requestIds = useRef(new Map<string, string>());
  return (
    <ExportDialog
      key={`${props.exportType}:${props.schoolId ?? ""}`}
      {...props}
      requestIds={requestIds}
    />
  );
}

function ExportDialog({
  exportType,
  schoolId,
  from,
  to,
  requestIds,
}: ExportProps & { requestIds: RefObject<Map<string, string>> }) {
  const [open, setOpen] = useState(false);
  const [historyLoaded, setHistoryLoaded] = useState(false);
  const [operation, setOperation] = useState<
    ExportFormat | "cancel" | "retry" | "download"
  >();
  const [task, setTask] = useState<ExportTask>();
  const [taskError, setTaskError] = useState("");
  const [error, setError] = useState("");

  useEffect(() => {
    if (!open || !schoolId || historyLoaded) return;
    const controller = new AbortController();
    void fetch(
      `/api/exports?exportType=${encodeURIComponent(exportType)}&schoolId=${encodeURIComponent(schoolId)}`,
      { credentials: "same-origin", signal: controller.signal },
    )
      .then(async (response) => {
        if (!response.ok) throw new Error("无法读取最近的导出任务");
        const tasks = (await response.json()) as ExportTask[];
        if (!controller.signal.aborted) setTask(tasks[0]);
      })
      .catch((cause: unknown) => {
        if (!controller.signal.aborted && cause instanceof Error) {
          setTaskError(cause.message);
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setHistoryLoaded(true);
      });
    return () => controller.abort();
  }, [exportType, schoolId, open, historyLoaded]);

  useEffect(() => {
    if (
      !historyLoaded ||
      taskError ||
      operation ||
      !task ||
      !["PENDING", "RUNNING"].includes(task.status)
    )
      return;
    const controller = new AbortController();
    const timer = window.setTimeout(() => {
      void fetch(`/api/exports/${encodeURIComponent(task.id)}`, {
        credentials: "same-origin",
        signal: controller.signal,
      })
        .then(async (response) => {
          if (!response.ok) throw new Error("无法读取导出任务状态");
          const latest = (await response.json()) as ExportTask;
          if (!controller.signal.aborted) setTask(latest);
        })
        .catch((cause: unknown) => {
          if (!controller.signal.aborted && cause instanceof Error) {
            setTaskError(cause.message);
          }
        });
    }, 1200);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [task, operation, taskError, historyLoaded]);

  async function start(format: ExportFormat) {
    if (!schoolId || operation) return;
    setOperation(format);
    setError("");
    const requestKey = [exportType, schoolId, from, to, format].join("\n");
    // 切换学校后重试不确定的创建结果时，仍沿用该导出条件的原请求标识。
    const requestId = requestIds.current.get(requestKey) ?? newRequestId();
    requestIds.current.set(requestKey, requestId);
    try {
      const token = await csrf();
      const response = await fetch("/api/exports", {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify({
          exportType,
          schoolId,
          requestId,
          from,
          to,
          format,
        }),
      });
      if (!response.ok) throw new Error("导出任务创建失败，请检查权限后重试");
      setTask((await response.json()) as ExportTask);
      setTaskError("");
      requestIds.current.delete(requestKey);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "导出任务创建失败");
    } finally {
      setOperation(undefined);
    }
  }

  async function taskAction(action: "cancel" | "retry") {
    if (!task || operation) return;
    setOperation(action);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/exports/${encodeURIComponent(task.id)}/${action}`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (!response.ok) throw new Error("导出任务操作失败");
      setTask((await response.json()) as ExportTask);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "导出任务操作失败");
    } finally {
      setOperation(undefined);
    }
  }

  async function download() {
    if (!task || operation) return;
    setOperation("download");
    setError("");
    try {
      const response = await fetch(
        `/api/exports/${encodeURIComponent(task.id)}/download`,
        { credentials: "same-origin" },
      );
      if (!response.ok)
        throw new Error("下载失败，可能是权限已变更或文件已过期");
      saveBlob(
        await response.blob(),
        `${exportType.toLowerCase()}-${task.id}.${task.format.toLowerCase()}`,
      );
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "下载失败");
    } finally {
      setOperation(undefined);
    }
  }

  const close = () => {
    if (!operation) setOpen(false);
  };
  const actionsDisabled = !historyLoaded || !!operation;
  return (
    <>
      <Button onClick={() => setOpen(true)} disabled={!schoolId}>
        导出{LABEL[exportType]}
      </Button>
      <Modal
        title={`导出${LABEL[exportType]}`}
        open={open}
        onCancel={close}
        closable={!operation}
        keyboard={!operation}
        mask={{ closable: !operation }}
        footer={
          <Button onClick={close} disabled={!!operation}>
            关闭
          </Button>
        }
        destroyOnHidden
      >
        <Space orientation="vertical" size="middle" style={{ display: "flex" }}>
          <Space wrap>
            {FORMATS.map((format) => (
              <Button
                key={format}
                onClick={() => void start(format)}
                disabled={actionsDisabled}
                loading={operation === format}
              >
                生成 {format}
              </Button>
            ))}
          </Space>
          <Space wrap>
            <Typography.Text type="secondary">最近任务</Typography.Text>
            <span role="status">
              {task ? (
                <StatusTag tone={STATUS[task.status].tone}>
                  {task.format} · {STATUS[task.status].label}
                  {task.rowCount == null ? "" : ` · ${task.rowCount} 行`}
                </StatusTag>
              ) : taskError ? (
                "任务状态不可用"
              ) : historyLoaded ? (
                "暂无导出任务"
              ) : (
                "正在读取…"
              )}
            </span>
            {taskError ? (
              <Button
                disabled={actionsDisabled}
                onClick={() => {
                  setTaskError("");
                  setHistoryLoaded(false);
                }}
              >
                刷新任务
              </Button>
            ) : null}
            {task?.status === "COMPLETED" ? (
              <Button
                onClick={() => void download()}
                loading={operation === "download"}
                disabled={actionsDisabled}
              >
                下载 {task.format}
              </Button>
            ) : null}
            {task?.status === "PENDING" ? (
              <Button
                onClick={() => void taskAction("cancel")}
                loading={operation === "cancel"}
                disabled={actionsDisabled}
              >
                取消任务
              </Button>
            ) : null}
            {task?.status === "FAILED" ? (
              <Button
                onClick={() => void taskAction("retry")}
                loading={operation === "retry"}
                disabled={actionsDisabled}
              >
                重试任务
              </Button>
            ) : null}
          </Space>
          {taskError ? <Alert title={taskError} type="error" showIcon /> : null}
          {error ? <Alert title={error} type="error" showIcon /> : null}
        </Space>
      </Modal>
    </>
  );
}
