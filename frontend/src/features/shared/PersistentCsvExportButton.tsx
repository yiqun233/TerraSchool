import { usePageActions } from "../../app/session";
import { useEffect, useRef, useState, type RefObject } from "react";
import {
  Alert,
  Button,
  Checkbox,
  Input,
  Modal,
  Radio,
  Select,
  Space,
  Typography,
} from "antd";
import { csrf, saveBlob } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { StatusTag, type StatusTone } from "../../shared/ui/Page";

type ExportType =
  | "STUDENT"
  | "ENROLLMENT"
  | "RECEIPTS"
  | "LESSONS"
  | "REPORT_DAILY"
  | "REPORT_SUMMARY"
  | "REPORT_ACADEMIC"
  | "REPORT_ATTENDANCE"
  | "REPORT_ROOM";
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
  columnCount?: number;
  snapshotAt?: string | null;
  errorCode?: string;
};
type PreferenceColumn = {
  key: string;
  visible: boolean;
  order: number;
  width: number;
};
type ExportPreference = {
  columns: PreferenceColumn[];
  sort: { field: string; direction: string };
  filters: Record<string, string>;
};
type PreferenceRole = {
  id: string;
  name: string;
  version: number;
  preferenceVersion: number;
  preference: ExportPreference | null;
};
type ExportPreferenceView = {
  viewKey: string;
  defaults: ExportPreference;
  effective: ExportPreference;
  personal: ExportPreference | null;
  personalOverride: boolean;
  personalVersion: number;
  selectedRoleId: string | null;
  assignedRoles: PreferenceRole[];
  manageableRoles: PreferenceRole[];
  canManageRoleDefaults: boolean;
};
type ExportColumn = {
  key: string;
  label: string;
  kind: "TEXT" | "NUMBER" | "DATE" | "TIME" | "DATE_TIME";
  sensitiveField: string | null;
};
type ExportSettings = {
  exportType: ExportType;
  columns: ExportColumn[];
  availableColumns: string[];
  preferences: ExportPreferenceView;
  defaultFrom: string | null;
  defaultTo: string | null;
};
type ExportPreview = {
  rowCount: number;
  columnCount: number;
  maxRows: number;
  overLimit: boolean;
};

const LABEL: Record<ExportType, string> = {
  STUDENT: "学员",
  ENROLLMENT: "报名",
  RECEIPTS: "收款",
  LESSONS: "课次",
  REPORT_DAILY: "每日运营概况",
  REPORT_SUMMARY: "经营汇总表",
  REPORT_ACADEMIC: "教务综合情况",
  REPORT_ATTENDANCE: "考勤统计",
  REPORT_ROOM: "教室每日安排",
};

function isDated(exportType: ExportType) {
  return (
    exportType === "RECEIPTS" ||
    exportType === "LESSONS" ||
    exportType.startsWith("REPORT_")
  );
}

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
  search?: string;
  status?: string;
  selectedStudentIds?: string[];
  reportParams?: string;
  disabled?: boolean;
  onUnauthorized?: () => void;
};

/** 按学校保留独立的任务视图，切换学校时清除上一个学校的状态。 */
export function PersistentCsvExportButton(props: ExportProps) {
  const requestIds = useRef(new Map<string, string>());
  return (
    <ExportDialog
      key={`${props.exportType}:${props.schoolId ?? ""}:${props.reportParams ?? ""}`}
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
  search = "",
  status = "",
  selectedStudentIds = [],
  reportParams = "",
  disabled = false,
  onUnauthorized,
  requestIds,
}: ExportProps & { requestIds: RefObject<Map<string, string>> }) {
  const actions = usePageActions();
  const canDownload =
    actions === undefined || actions.includes("EXPORT_DOWNLOAD");
  const [open, setOpen] = useState(false);
  const [historyLoaded, setHistoryLoaded] = useState(false);
  const [operation, setOperation] = useState<
    ExportFormat | "cancel" | "retry" | "download" | "save"
  >();
  const [task, setTask] = useState<ExportTask>();
  const [taskError, setTaskError] = useState("");
  const [error, setError] = useState("");
  const [settings, setSettings] = useState<ExportSettings>();
  const [draftColumns, setDraftColumns] = useState<PreferenceColumn[]>([]);
  const [selectedRoleId, setSelectedRoleId] = useState<string | null>(null);
  const [roleTargetId, setRoleTargetId] = useState<string>();
  const [dateRange, setDateRange] = useState({ from: "", to: "" });
  const [selectionMode, setSelectionMode] = useState<"FILTERED" | "SELECTED">(
    "FILTERED",
  );
  const [preview, setPreview] = useState<{
    signature: string;
    result: ExportPreview;
  }>();
  const [previewBusy, setPreviewBusy] = useState(false);

  const visibleColumns = draftColumns
    .filter(
      (column) =>
        column.visible &&
        Boolean(settings?.availableColumns.includes(column.key)),
    )
    .sort((left, right) => left.order - right.order);
  const selectedIds =
    exportType === "STUDENT" && selectionMode === "SELECTED"
      ? selectedStudentIds
      : [];
  const requestBody = {
    exportType,
    schoolId,
    from: isDated(exportType) ? dateRange.from : undefined,
    to: isDated(exportType) ? dateRange.to : undefined,
    search:
      exportType === "STUDENT" && selectionMode === "FILTERED" ? search : "",
    status:
      exportType === "STUDENT" && selectionMode === "FILTERED" ? status : "",
    studentIds: selectedIds,
    columns: visibleColumns.map((column) => column.key),
    ...(exportType.startsWith("REPORT_") ? { reportParams } : {}),
  };
  const requestSignature = JSON.stringify(requestBody);
  const previewCurrent = preview?.signature === requestSignature;

  useEffect(() => {
    if (selectionMode === "SELECTED" && selectedStudentIds.length === 0)
      setSelectionMode("FILTERED");
  }, [selectionMode, selectedStudentIds.length]);

  useEffect(() => {
    if (!open || !schoolId) return;
    const controller = new AbortController();
    setSettings(undefined);
    setPreview(undefined);
    void fetch(
      `/api/exports/columns?exportType=${encodeURIComponent(exportType)}&schoolId=${encodeURIComponent(schoolId)}`,
      { credentials: "same-origin", signal: controller.signal },
    )
      .then(async (response) => {
        if (response.status === 401) {
          onUnauthorized?.();
          throw new Error("登录已失效，请重新登录");
        }
        if (response.status === 403)
          throw new Error("当前学校未授权此类导出，请核对岗位和学校范围。");
        if (!response.ok) throw new Error("无法读取导出列和岗位模板");
        const view = (await response.json()) as ExportSettings;
        if (controller.signal.aborted) return;
        setSettings(view);
        setDateRange({
          from: from ?? view.defaultFrom ?? "",
          to: to ?? view.defaultTo ?? "",
        });
        setDraftColumns(
          view.preferences.effective.columns.map((column) => ({ ...column })),
        );
        setSelectedRoleId(view.preferences.selectedRoleId);
        setRoleTargetId(
          view.preferences.manageableRoles[0]?.id ??
            view.preferences.assignedRoles[0]?.id,
        );
      })
      .catch((cause: unknown) => {
        if (!controller.signal.aborted)
          setError(cause instanceof Error ? cause.message : "读取导出设置失败");
      });
    return () => controller.abort();
  }, [exportType, schoolId, open, from, to]);

  useEffect(() => {
    if (!open || !schoolId || historyLoaded) return;
    const controller = new AbortController();
    void fetch(
      `/api/exports?exportType=${encodeURIComponent(exportType)}&schoolId=${encodeURIComponent(schoolId)}`,
      { credentials: "same-origin", signal: controller.signal },
    )
      .then(async (response) => {
        if (response.status === 401) {
          onUnauthorized?.();
          throw new Error("登录已失效，请重新登录");
        }
        if (response.status === 403)
          throw new Error("当前学校未授权此类导出，请核对岗位和学校范围。");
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
          if (response.status === 401) {
            onUnauthorized?.();
            throw new Error("登录已失效，请重新登录");
          }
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

  function updateColumn(key: string, visible: boolean) {
    setDraftColumns((current) =>
      current.map((column) =>
        column.key === key ? { ...column, visible } : column,
      ),
    );
  }

  function moveColumn(key: string, step: -1 | 1) {
    const ordered = [...visibleColumns];
    const index = ordered.findIndex((column) => column.key === key);
    const target = index + step;
    if (index < 0 || target < 0 || target >= ordered.length) return;
    [ordered[index], ordered[target]] = [ordered[target], ordered[index]];
    const order = new Map(
      ordered.map((column, position) => [column.key, position]),
    );
    setDraftColumns((current) =>
      current.map((column) => ({
        ...column,
        order: order.get(column.key) ?? ordered.length + column.order,
      })),
    );
  }

  function chooseRole(roleId: string | null) {
    setSelectedRoleId(roleId);
    const role = settings?.preferences.assignedRoles.find(
      (item) => item.id === roleId,
    );
    const preference = role?.preference ?? settings?.preferences.defaults;
    if (preference)
      setDraftColumns(preference.columns.map((column) => ({ ...column })));
  }

  async function previewScope() {
    if (!schoolId || !settings || !visibleColumns.length || previewBusy) return;
    setPreviewBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch("/api/exports/preview", {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify(requestBody),
      });
      if (response.status === 401) {
        onUnauthorized?.();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法预览导出范围，请检查筛选和权限");
      setPreview({
        signature: requestSignature,
        result: (await response.json()) as ExportPreview,
      });
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "无法预览导出范围");
    } finally {
      setPreviewBusy(false);
    }
  }

  async function savePreference(
    path: string,
    body: object,
    method: "PUT" | "POST",
    keepDraft = false,
  ) {
    if (!settings || operation) return;
    setOperation("save");
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(path, {
        method,
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify(body),
      });
      if (response.status === 401) {
        onUnauthorized?.();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 409)
        throw new Error("导出模板已被更新，请关闭设置后重新打开。");
      if (!response.ok) throw new Error("保存导出模板失败");
      const preferences = (await response.json()) as ExportPreferenceView;
      setSettings((current) =>
        current ? { ...current, preferences } : current,
      );
      if (!keepDraft)
        setDraftColumns(
          preferences.effective.columns.map((column) => ({ ...column })),
        );
      setSelectedRoleId(preferences.selectedRoleId);
      setPreview(undefined);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "保存导出模板失败");
    } finally {
      setOperation(undefined);
    }
  }

  function savePersonalTemplate() {
    if (!settings) return;
    void savePreference(
      `/api/list-view-preferences/${encodeURIComponent(settings.preferences.viewKey)}/personal`,
      {
        expectedVersion: settings.preferences.personalVersion,
        selectedRoleId,
        preference: {
          ...settings.preferences.effective,
          columns: draftColumns,
        },
      },
      "PUT",
    );
  }

  function resetPersonalTemplate() {
    if (!settings) return;
    void savePreference(
      `/api/list-view-preferences/${encodeURIComponent(settings.preferences.viewKey)}/personal/reset`,
      { expectedVersion: settings.preferences.personalVersion, selectedRoleId },
      "POST",
    );
  }

  function saveRoleTemplate() {
    if (!settings || !roleTargetId) return;
    const role = settings.preferences.manageableRoles.find(
      (item) => item.id === roleTargetId,
    );
    if (!role) return;
    void savePreference(
      `/api/list-view-preferences/${encodeURIComponent(settings.preferences.viewKey)}/roles/${encodeURIComponent(role.id)}`,
      {
        expectedVersion: role.preferenceVersion,
        preference: {
          ...settings.preferences.effective,
          columns: draftColumns,
        },
      },
      "PUT",
      true,
    );
  }

  async function start(format: ExportFormat) {
    if (!schoolId || operation) return;
    if (!previewCurrent) {
      setError("请先预览当前导出条件和列数，再生成文件。");
      return;
    }
    setOperation(format);
    setError("");
    const requestKey = [requestSignature, format].join("\n");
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
          ...requestBody,
          requestId,
          format,
        }),
      });
      if (response.status === 401) {
        onUnauthorized?.();
        throw new Error("登录已失效，请重新登录");
      }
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
      if (response.status === 401) {
        onUnauthorized?.();
        return;
      }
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
      if (response.status === 401) {
        onUnauthorized?.();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new Error(
          "当前权限或记录范围无法覆盖原文件，请核对授权后重新生成。",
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
      <Button onClick={() => setOpen(true)} disabled={!schoolId || disabled}>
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
          {settings ? (
            <>
              <Alert
                type="info"
                showIcon
                title="导出范围与字段权限"
                description={`学校：${schoolId ?? "未选择"}${exportType === "STUDENT" ? `；搜索：${selectionMode === "FILTERED" ? search || "全部" : "不适用（按勾选名单）"}；状态：${selectionMode === "FILTERED" ? status || "全部" : "不适用（按勾选名单）"}` : ""}${isDated(exportType) ? `；日期：${dateRange.from} 至 ${dateRange.to}` : ""}。任务会保存实际行数和取数时间，下载时重新检查权限。`}
              />
              {isDated(exportType) ? (
                <Space wrap>
                  <label>
                    开始日期
                    <Input
                      aria-label="导出开始日期"
                      type="date"
                      value={dateRange.from}
                      onChange={(event) =>
                        setDateRange((current) => ({
                          ...current,
                          from: event.currentTarget.value,
                        }))
                      }
                    />
                  </label>
                  <label>
                    结束日期
                    <Input
                      aria-label="导出结束日期"
                      type="date"
                      value={dateRange.to}
                      onChange={(event) =>
                        setDateRange((current) => ({
                          ...current,
                          to: event.currentTarget.value,
                        }))
                      }
                    />
                  </label>
                </Space>
              ) : null}
              {exportType === "STUDENT" ? (
                <Radio.Group
                  aria-label="导出数据范围"
                  value={selectionMode}
                  onChange={(event) => setSelectionMode(event.target.value)}
                >
                  <Space wrap>
                    <Radio value="FILTERED">当前筛选全分页结果</Radio>
                    <Radio
                      value="SELECTED"
                      disabled={selectedStudentIds.length === 0}
                    >
                      已勾选 {selectedStudentIds.length} 名
                    </Radio>
                  </Space>
                </Radio.Group>
              ) : null}
              <div>
                <Typography.Text strong>导出列及顺序</Typography.Text>
                <Space
                  orientation="vertical"
                  size="small"
                  style={{ display: "flex", marginTop: 8 }}
                >
                  {settings.columns
                    .filter((column) =>
                      settings.availableColumns.includes(column.key),
                    )
                    .sort(
                      (left, right) =>
                        (draftColumns.find((item) => item.key === left.key)
                          ?.order ?? 0) -
                        (draftColumns.find((item) => item.key === right.key)
                          ?.order ?? 0),
                    )
                    .map((column, index, available) => {
                      const draft = draftColumns.find(
                        (item) => item.key === column.key,
                      );
                      return (
                        <Space key={column.key}>
                          <Checkbox
                            checked={draft?.visible ?? true}
                            onChange={(event) =>
                              updateColumn(column.key, event.target.checked)
                            }
                          >
                            {column.label}
                          </Checkbox>
                          <Button
                            size="small"
                            aria-label={`上移导出列${column.label}`}
                            disabled={index === 0}
                            onClick={() => moveColumn(column.key, -1)}
                          >
                            ↑
                          </Button>
                          <Button
                            size="small"
                            aria-label={`下移导出列${column.label}`}
                            disabled={index === available.length - 1}
                            onClick={() => moveColumn(column.key, 1)}
                          >
                            ↓
                          </Button>
                        </Space>
                      );
                    })}
                </Space>
              </div>
              <div>
                <Typography.Text strong>岗位默认模板</Typography.Text>
                <Select
                  aria-label="导出岗位模板来源"
                  allowClear
                  placeholder="选择岗位默认；未选择时使用系统默认"
                  style={{ width: "100%", marginTop: 6 }}
                  value={selectedRoleId ?? undefined}
                  options={settings.preferences.assignedRoles.map((role) => ({
                    value: role.id,
                    label: role.name,
                  }))}
                  onChange={(value) => chooseRole(value ?? null)}
                />
                {settings.preferences.personalOverride ? (
                  <Typography.Text type="secondary">
                    个人模板当前优先生效；恢复个人模板后会使用所选岗位默认。
                  </Typography.Text>
                ) : null}
              </div>
              <Space wrap>
                <Button
                  onClick={resetPersonalTemplate}
                  disabled={
                    !settings.preferences.personalOverride || !!operation
                  }
                >
                  恢复岗位默认
                </Button>
                <Button onClick={savePersonalTemplate} disabled={!!operation}>
                  保存个人导出模板
                </Button>
                {settings.preferences.canManageRoleDefaults ? (
                  <>
                    <Select
                      aria-label="导出模板目标岗位"
                      placeholder="选择要设置的岗位"
                      style={{ minWidth: 180 }}
                      value={roleTargetId}
                      options={settings.preferences.manageableRoles.map(
                        (role) => ({ value: role.id, label: role.name }),
                      )}
                      onChange={setRoleTargetId}
                    />
                    <Button
                      onClick={saveRoleTemplate}
                      disabled={!roleTargetId || !!operation}
                    >
                      保存岗位默认模板
                    </Button>
                  </>
                ) : null}
              </Space>
              <Space wrap>
                <Button
                  type="primary"
                  onClick={() => void previewScope()}
                  loading={previewBusy}
                  disabled={!visibleColumns.length || !!operation}
                >
                  预览范围和列数
                </Button>
                {previewCurrent && preview ? (
                  <Typography.Text role="status">
                    条件匹配 {preview.result.rowCount} 行，选择{" "}
                    {preview.result.columnCount} 列
                    {preview.result.overLimit
                      ? `；已超过 ${preview.result.maxRows} 行上限，任务不会生成部分文件`
                      : ""}
                  </Typography.Text>
                ) : null}
              </Space>
            </>
          ) : (
            !error && (
              <Typography.Text role="status">正在读取导出模板…</Typography.Text>
            )
          )}
          <Space wrap>
            {FORMATS.map((format) => (
              <Button
                key={format}
                onClick={() => void start(format)}
                disabled={actionsDisabled || !settings || !previewCurrent}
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
                  {task.columnCount ? ` · ${task.columnCount} 列` : ""}
                  {task.snapshotAt
                    ? ` · 取数 ${new Date(task.snapshotAt).toLocaleString()}`
                    : ""}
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
            {task?.status === "COMPLETED" && !canDownload ? (
              <Typography.Text type="secondary">
                文件已生成，当前学校未授予导出文件下载权限。
              </Typography.Text>
            ) : task?.status === "COMPLETED" ? (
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
          {taskError && taskError !== error ? (
            <Alert title={taskError} type="error" showIcon />
          ) : null}
          {task?.errorCode === "EXPORT_LIMIT_EXCEEDED" ? (
            <Alert
              title="结果超过 5000 行，本次没有生成部分文件。请缩小条件后重试。"
              type="error"
              showIcon
            />
          ) : null}
          {error ? <Alert title={error} type="error" showIcon /> : null}
        </Space>
      </Modal>
    </>
  );
}
