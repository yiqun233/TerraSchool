import { useCallback, useEffect, useId, useRef, useState } from "react";
import { Alert, Button, Input, Modal, Space, Table, Typography } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";

type Employee = components["schemas"]["ResourceView"];
type PreviewRequest =
  components["schemas"]["EmployeeStatusBatchPreviewRequest"];
type Preview = components["schemas"]["EmployeeStatusBatchPreview"];
type ApplyRequest = components["schemas"]["EmployeeStatusBatchRequest"];
type Result = components["schemas"]["EmployeeStatusBatchResult"];
type PreviewItem = components["schemas"]["EmployeeStatusBatchPreviewItem"];
type ResultItem = components["schemas"]["EmployeeStatusBatchItem"];

function todayLocalDate() {
  const now = new Date();
  const year = now.getFullYear();
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const day = String(now.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

function errorCode(value: unknown) {
  return (value as { code?: string } | undefined)?.code;
}

function explainCode(code?: string) {
  switch (code) {
    case "EMPLOYEE_DEACTIVATION_BLOCKED":
      return "先处理关联账号、教师或名下招生客户，再重试。";
    case "VERSION_CONFLICT":
      return "员工资料已变化，请刷新列表并重新选择。";
    case "ALREADY_IN_TARGET_STATUS":
      return "员工已经处于目标状态。";
    case "EMPLOYMENT_DATE_INVALID":
      return "生效日期与该员工最近的任职日期不符。";
    case "ACCESS_DENIED":
      return "员工或学校已超出当前维护范围。";
    case "IDEMPOTENCY_MISMATCH":
      return "原请求参数不一致，请关闭后重新选择员工。";
    default:
      return code ?? "本项未执行，请核对当前员工资料后重试。";
  }
}

function blockersText(
  blockers: components["schemas"]["EmployeeOffboardingBlocker"][] | undefined,
) {
  return (blockers ?? [])
    .map((blocker) => {
      const module =
        blocker.module === "ACCOUNT"
          ? "账号"
          : blocker.module === "TEACHER"
            ? "教师"
            : blocker.module === "ADMISSIONS"
              ? "招生"
              : (blocker.module ?? "相关模块");
      const summary = blocker.summary ?? blocker.code ?? "需先处理";
      const count =
        blocker.count && blocker.count > 1 ? `（${blocker.count}项）` : "";
      const direction = blocker.direction ? `；处理：${blocker.direction}` : "";
      return `${module}：${summary}${count}${direction}`;
    })
    .join("；");
}

/** 批量启停逐人复核；离职门禁失败不会阻止其他员工，原请求可安全续办。 */
export function EmployeeStatusBatchDialog({
  open,
  employees,
  onClose,
  onSaved,
}: {
  open: boolean;
  employees: Employee[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [scopeEmployees, setScopeEmployees] = useState<Employee[]>(employees);
  const [effectiveDate, setEffectiveDate] = useState(todayLocalDate);
  const [previewing, setPreviewing] = useState(false);
  const [saving, setSaving] = useState(false);
  const [locked, setLocked] = useState(false);
  const [error, setError] = useState("");
  const [preview, setPreview] = useState<Preview | null>(null);
  const [result, setResult] = useState<Result | null>(null);
  const requestId = useRef(newRequestId());
  const frozenPreview = useRef<PreviewRequest | null>(null);
  const payload = useRef<ApplyRequest | null>(null);
  const session = useRef(0);
  const titleId = useId();
  const schoolId = scopeEmployees[0]?.schoolId;
  const sameSchool =
    !!schoolId && scopeEmployees.every((row) => row.schoolId === schoolId);
  const targetActive =
    scopeEmployees.length > 0 && scopeEmployees.every((row) => row.active)
      ? false
      : scopeEmployees.length > 0 &&
          scopeEmployees.every((row) => row.active === false)
        ? true
        : undefined;
  const stopping = targetActive === false;
  const dateLabel = stopping ? "统一离职日期" : "统一复聘日期";
  const eligibleCount = preview?.eligible ?? 0;
  const failed = result?.items?.filter((item) => !item.ok) ?? [];
  const completed = result?.items?.filter((item) => item.ok) ?? [];

  useEffect(() => {
    session.current += 1;
    if (!open) return;
    setScopeEmployees(employees);
    setEffectiveDate(todayLocalDate());
    setPreviewing(false);
    setSaving(false);
    setLocked(false);
    setError("");
    setPreview(null);
    setResult(null);
    requestId.current = newRequestId();
    frozenPreview.current = null;
    payload.current = null;
    return () => {
      session.current += 1;
    };
  }, [employees, open]);

  const bindTitle = useCallback(
    (node: HTMLDivElement | null) => {
      if (!node) return;
      const title = node.querySelector<HTMLElement>(".ant-modal-title");
      if (!title) return;
      title.id = titleId;
      node.setAttribute("aria-labelledby", titleId);
    },
    [titleId],
  );

  function buildPreviewRequest(): PreviewRequest | null {
    if (!sameSchool || !schoolId || targetActive === undefined) {
      setError("请选择同一所学校且状态相同的员工。启用与停用需要分开操作。");
      return null;
    }
    if (!effectiveDate) {
      setError("请选择统一生效日期。");
      return null;
    }
    if (scopeEmployees.length > 100) {
      setError("每批最多选择100名员工。");
      return null;
    }
    return {
      schoolId,
      employees: scopeEmployees.map((row) => ({
        employeeId: row.id!,
        expectedVersion: row.version ?? 0,
      })),
      targetActive,
      effectiveDate,
      expectedCount: scopeEmployees.length,
    };
  }

  async function runPreview() {
    if (previewing || saving || locked) return;
    const frozen = buildPreviewRequest();
    if (!frozen) return;
    const sessionAtStart = session.current;
    setPreviewing(true);
    setError("");
    setPreview(null);
    setResult(null);
    frozenPreview.current = null;
    payload.current = null;
    try {
      const token = await csrf();
      if (sessionAtStart !== session.current) return;
      const { data, error, response } = await api.POST(
        "/api/organization/resources/EMPLOYEE/batch-status/preview",
        { headers: { [token.headerName!]: token.token! }, body: frozen },
      );
      if (sessionAtStart !== session.current) return;
      if (!response.ok || !data) {
        const code = errorCode(error);
        setError(
          response.status === 403 || code === "ACCESS_DENIED"
            ? "维护权限已变化，刷新列表后重新选择员工。"
            : "无法预览这批员工，请刷新后重试。",
        );
        return;
      }
      setPreview(data);
      frozenPreview.current = frozen;
    } catch {
      if (sessionAtStart === session.current)
        setError("暂时无法连接服务，请重试预览。");
    } finally {
      if (sessionAtStart === session.current) setPreviewing(false);
    }
  }

  async function submit(frozen: ApplyRequest) {
    if (saving) return;
    const sessionAtStart = session.current;
    setSaving(true);
    setError("");
    try {
      const token = await csrf();
      if (sessionAtStart !== session.current) return;
      const { data, error, response } = await api.POST(
        "/api/organization/resources/EMPLOYEE/batch-status",
        { headers: { [token.headerName!]: token.token! }, body: frozen },
      );
      if (sessionAtStart !== session.current) return;
      if (!response.ok || !data) {
        const code = errorCode(error);
        if (response.status >= 500 || response.status === 408) {
          setLocked(true);
          setError("提交结果尚未确认，可原样重试同一请求以核对逐项结果。");
        } else {
          setLocked(false);
          payload.current = null;
          requestId.current = newRequestId();
          frozenPreview.current = null;
          setPreview(null);
          setError(
            response.status === 403 || code === "ACCESS_DENIED"
              ? "维护权限已变化；本次未执行，请刷新后重新选择。"
              : explainCode(code),
          );
        }
        return;
      }
      setResult(data);
      setLocked(false);
      if ((data.succeeded ?? 0) > 0) onSaved();
    } catch {
      if (sessionAtStart === session.current) {
        setLocked(true);
        setError("提交结果尚未确认，可原样重试同一请求以核对逐项结果。");
      }
    } finally {
      if (sessionAtStart === session.current) setSaving(false);
    }
  }

  function confirm() {
    if (saving || previewing) return;
    if (locked || result) {
      if (payload.current) void submit(payload.current);
      else setError("没有可重放的原请求，请关闭后重新选择员工。");
      return;
    }
    const request = frozenPreview.current;
    if (!request || !preview || eligibleCount === 0) return;
    const frozen: ApplyRequest = { requestId: requestId.current, ...request };
    payload.current = frozen;
    void submit(frozen);
  }

  function close() {
    if (saving || locked) return;
    session.current += 1;
    onClose();
  }

  function employeeName(id?: string) {
    return scopeEmployees.find((row) => row.id === id)?.name ?? "员工";
  }

  function previewStatus(item: PreviewItem) {
    return item.eligible ? "可执行" : explainCode(item.code);
  }

  function resultStatus(item: ResultItem) {
    return item.ok
      ? item.active
        ? "已启用"
        : "已停用"
      : explainCode(item.code);
  }

  const previewColumns = [
    { title: "员工", dataIndex: "employeeId", render: employeeName },
    {
      title: "检查结果",
      render: (_: unknown, item: PreviewItem) => (
        <>
          <Typography.Text>{previewStatus(item)}</Typography.Text>
          {item.blockers?.length ? (
            <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
              {blockersText(item.blockers)}
            </Typography.Paragraph>
          ) : null}
        </>
      ),
    },
  ];
  const resultColumns = [
    { title: "员工", dataIndex: "employeeId", render: employeeName },
    {
      title: "结果",
      render: (_: unknown, item: ResultItem) => (
        <>
          <Typography.Text>{resultStatus(item)}</Typography.Text>
          {item.blockers?.length ? (
            <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
              {blockersText(item.blockers)}
            </Typography.Paragraph>
          ) : null}
        </>
      ),
    },
  ];

  return (
    <Modal
      panelRef={bindTitle}
      title={`批量${stopping ? "停用" : "启用"} ${scopeEmployees.length} 名员工`}
      open={open}
      onCancel={close}
      closable={!saving && !locked}
      keyboard={!saving && !locked}
      mask={{ closable: !saving && !locked }}
      width={760}
      destroyOnHidden
      footer={
        result ? (
          <>
            {(failed.length > 0 || locked) && payload.current ? (
              <Button type="primary" loading={saving} onClick={confirm}>
                重试相同请求（只续办失败项）
              </Button>
            ) : null}
            <Button onClick={close} disabled={saving || locked}>
              关闭
            </Button>
          </>
        ) : (
          <>
            <Button onClick={close} disabled={saving || locked}>
              取消
            </Button>
            {!preview ? (
              <Button
                type="primary"
                loading={previewing}
                disabled={
                  previewing ||
                  !sameSchool ||
                  targetActive === undefined ||
                  !effectiveDate
                }
                onClick={() => void runPreview()}
              >
                预览影响
              </Button>
            ) : (
              <Space>
                <Button
                  loading={previewing}
                  disabled={previewing || saving || locked}
                  onClick={() => void runPreview()}
                >
                  重新检查
                </Button>
                <Button
                  type="primary"
                  loading={saving}
                  disabled={saving || eligibleCount === 0}
                  onClick={confirm}
                >
                  {locked
                    ? "重试相同请求"
                    : `${stopping ? "停用" : "启用"}可执行的 ${eligibleCount} 名员工`}
                </Button>
              </Space>
            )}
          </>
        )
      }
    >
      {!sameSchool || targetActive === undefined ? (
        <Alert
          type="error"
          showIcon
          title="请选择同一所学校且状态相同的员工；启用与停用需要分开操作。"
        />
      ) : null}
      {error ? (
        <Alert type={locked ? "warning" : "error"} showIcon title={error} />
      ) : null}
      {!result ? (
        <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
          <Typography.Text>
            共选择 {scopeEmployees.length} 名员工，{dateLabel}
          </Typography.Text>
          <Input
            aria-label={dateLabel}
            type="date"
            value={effectiveDate}
            disabled={previewing || saving || locked}
            onChange={(event) => {
              setEffectiveDate(event.target.value);
              setPreview(null);
              frozenPreview.current = null;
              setError("");
            }}
          />
          {stopping ? (
            <Alert
              type="info"
              showIcon
              title="停用前会逐人检查启用账号、启用教师和名下有效招生客户。存在阻断的员工会保留启用状态，其余可执行员工仍可继续。"
            />
          ) : (
            <Alert
              type="info"
              showIcon
              title="复聘日期须晚于上次离职日期。复聘只启用员工，不会自动恢复登录账号、教师状态或权限。"
            />
          )}
          {preview ? (
            <>
              <Alert
                type={preview.blocked ? "warning" : "success"}
                showIcon
                title={`检查 ${preview.scopeCount ?? scopeEmployees.length} 人：${preview.eligible ?? 0} 人可执行，${preview.blocked ?? 0} 人需先处理。`}
                description={
                  preview.blocked
                    ? "确认后只执行可执行项；阻断项不变更，可处理后用同一请求续办。"
                    : undefined
                }
              />
              <Table<PreviewItem>
                size="small"
                rowKey="employeeId"
                pagination={false}
                dataSource={preview.items ?? []}
                columns={previewColumns}
              />
            </>
          ) : null}
        </Space>
      ) : (
        <>
          <Alert
            type={failed.length ? "warning" : "success"}
            showIcon
            title={`批量结果：成功 ${completed.length} 人，失败 ${failed.length} 人。`}
            description={
              failed.length
                ? "成功项不会重复变更。处理失败项后点击“重试相同请求”，服务端只续办未成功项。"
                : "所选员工状态已更新。"
            }
          />
          <Table<ResultItem>
            size="small"
            rowKey="employeeId"
            pagination={false}
            dataSource={result.items ?? []}
            columns={resultColumns}
            style={{ marginTop: 16 }}
          />
        </>
      )}
    </Modal>
  );
}
