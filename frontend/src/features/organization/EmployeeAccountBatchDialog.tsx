import { useEffect, useMemo, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";

type Employee = components["schemas"]["ResourceView"];
type Role = components["schemas"]["RoleOption"];
type Account = components["schemas"]["AccountAuthorization"];
type Draft = {
  employeeId: string;
  name: string;
  schoolId: string;
  schoolName: string;
  employeeVersion: number;
  requestId: string;
  login: string;
  password: string;
  roleId?: string;
  roleName?: string;
  roleVersion?: number;
  accountId?: string;
  status: string;
  error?: string;
  uncertain: boolean;
  done: boolean;
};

function errorCode(value: unknown) {
  return (value as { code?: string } | undefined)?.code;
}

function updateRow(rows: Draft[], id: string, change: Partial<Draft>) {
  return rows.map((row) =>
    row.employeeId === id ? { ...row, ...change } : row,
  );
}

function passwordBytes(password: string) {
  return new TextEncoder().encode(password).length;
}

/** 批量开户逐人复用员工原子开户与账号授权接口，失败项保留原请求号以便续办。 */
export function EmployeeAccountBatchDialog({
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
  const [rows, setRows] = useState<Draft[]>([]);
  const [roleSearch, setRoleSearch] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [previewRevision, setPreviewRevision] = useState<number>();
  const [previewRoleVersions, setPreviewRoleVersions] = useState<
    Record<string, number>
  >({});
  const [revision, setRevision] = useState(0);
  const [previewing, setPreviewing] = useState(false);
  const initializedSelection = useRef("");
  const running = useRef(false);
  const selectionKey = useMemo(
    () => employees.map((employee) => employee.id).join("|"),
    [employees],
  );
  const roles = useQuery({
    queryKey: ["employee-account-batch-roles", roleSearch],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/roles", {
        signal,
        params: { query: { search: roleSearch || undefined } },
      });
      if (!response.ok || !data) throw new Error("无法读取可分配角色");
      return data;
    },
  });

  useEffect(() => {
    if (!open) {
      if (!employees.length) {
        initializedSelection.current = "";
        setRows([]);
      }
      return;
    }
    if (initializedSelection.current === selectionKey) return;
    initializedSelection.current = selectionKey;
    setRows(
      employees.map((employee) => ({
        employeeId: employee.id!,
        name: employee.name ?? "员工",
        schoolId: employee.schoolId!,
        schoolName: employee.schoolName ?? "所属学校",
        employeeVersion: employee.version ?? 0,
        requestId: newRequestId(),
        login: employee.jobNumber || employee.code || "",
        password: "",
        status: "待预览",
        uncertain: false,
        done: false,
      })),
    );
    setRevision(0);
    setPreviewRevision(undefined);
    setPreviewRoleVersions({});
    setError("");
    setNotice("");
  }, [employees, open, selectionKey]);

  function edit(id: string, change: Partial<Draft>) {
    setRows((current) =>
      current.map((row) =>
        row.employeeId === id
          ? {
              ...row,
              ...change,
              status: row.done ? row.status : "待预览",
              error: undefined,
            }
          : row,
      ),
    );
    setRevision((current) => current + 1);
    setPreviewRevision(undefined);
    setPreviewRoleVersions({});
    setError("");
  }

  async function previewDraft() {
    if (previewing || busy || !rows.length || rows.length > 20) return;
    setPreviewing(true);
    setError("");
    setNotice("");
    try {
      const seenLogins = new Set<string>();
      for (const row of rows) {
        const login = row.login.trim();
        if (
          !login ||
          login.length > 150 ||
          [...login].some((character) => {
            const code = character.codePointAt(0)!;
            return code < 32 || code === 127;
          })
        )
          throw new Error(
            `${row.name}：登录名不能为空、不能超过150字符，也不能包含控制字符`,
          );
        if (seenLogins.has(login))
          throw new Error(`批次内登录名重复：${login}`);
        seenLogins.add(login);
        if (
          !row.accountId &&
          (passwordBytes(row.password) < 12 || passwordBytes(row.password) > 72)
        )
          throw new Error(
            `${row.name}：初始密码需为至少12个字符且UTF-8不超过72字节`,
          );
        if (!row.roleId || !row.roleName)
          throw new Error(`${row.name}：请选择当前可用的学校角色`);
        if (!row.schoolId || row.employeeVersion < 0)
          throw new Error(`${row.name}：缺少学校或员工版本，请刷新列表`);
      }

      const roleVersions = new Map<string, number>();
      const uniqueRoles = new Map<string, Draft>();
      for (const row of rows) uniqueRoles.set(row.roleId!, row);
      await Promise.all(
        [...uniqueRoles.values()].map(async (row) => {
          const { data, response } = await api.GET("/api/authorization/roles", {
            params: { query: { search: row.roleName } },
          });
          const role = data?.find((item) => item.id === row.roleId);
          if (!response.ok || !role || role.version == null)
            throw new Error(`${row.name}：角色已停用或不可分配，请重新选择`);
          roleVersions.set(role.id!, role.version);
        }),
      );

      const checked = await Promise.all(
        rows.map(async (row) => {
          const { data, response } = await api.GET(
            "/api/organization/employees/{id}/account-link",
            { params: { path: { id: row.employeeId } } },
          );
          if (!response.ok || !data)
            throw new Error(`${row.name}：无法核对当前账号绑定和员工版本`);
          if (row.accountId) {
            if (data.accountId !== row.accountId)
              throw new Error(`${row.name}：账号绑定已变化，请关闭并重新读取`);
          } else if (!row.uncertain && data.accountId) {
            throw new Error(
              `${row.name}：已关联账号 ${data.accountLogin ?? ""}，请先核对详情`,
            );
          } else if (!row.uncertain && data.version !== row.employeeVersion) {
            throw new Error(
              `${row.name}：员工资料已变化，请刷新列表后重新选择`,
            );
          }
          return row.employeeId;
        }),
      );
      if (checked.length !== rows.length)
        throw new Error("员工预览不完整，请重试");
      setPreviewRoleVersions(Object.fromEntries(roleVersions));
      setPreviewRevision(revision);
      setNotice(
        "预览已核对当前员工绑定。开始后服务端仍会逐人复查员工、学校、登录名和角色版本；成功项不重复开户，失败项保留原请求号续办。",
      );
    } catch (failure) {
      setPreviewRevision(undefined);
      setError(
        failure instanceof Error ? failure.message : "预览失败，请核对后重试",
      );
    } finally {
      setPreviewing(false);
    }
  }

  async function assignRole(
    row: Draft,
    accountId: string,
    expectedRoleVersion: number,
  ) {
    const current = await api.GET("/api/authorization/accounts/{id}", {
      params: { path: { id: accountId } },
    });
    if (!current.response.ok || !current.data)
      throw new Error("账号已创建，但无法读取授权，请重新读取后续办");
    const account = current.data as Account;
    const exists = (account.assignments ?? []).some(
      (assignment) =>
        assignment.roleId === row.roleId &&
        assignment.schoolId === row.schoolId,
    );
    if (exists) return;

    const token = await csrf();
    const replacement = await api.POST(
      "/api/authorization/accounts/{id}/replace",
      {
        params: { path: { id: accountId } },
        headers: { [token.headerName!]: token.token! },
        body: {
          expectedVersion: account.version!,
          rules: account.rules ?? [],
          assignments: [
            ...(account.assignments ?? []),
            {
              roleId: row.roleId!,
              schoolId: row.schoolId,
              expectedRoleVersion,
            },
          ],
        },
      },
    );
    if (!replacement.response.ok) {
      const code = errorCode(replacement.error);
      if (
        replacement.response.status === 409 ||
        code === "ROLE_VERSION_CONFLICT"
      )
        throw new Error(
          "账号已开户，但授权或角色版本已变化；请刷新角色并重新预览",
        );
      if (replacement.response.status === 403)
        throw new Error("账号已开户，但当前没有该账号或学校的授权管理范围");
      throw new Error("账号已开户，但角色分配未确认；请重新预览后续办");
    }
  }

  async function submitBatch() {
    if (running.current || busy || previewRevision !== revision) return;
    running.current = true;
    setBusy(true);
    setError("");
    setNotice("");
    let accountChanged = false;
    let allDone = true;
    try {
      for (const row of rows) {
        if (row.done) continue;
        setRows((current) =>
          updateRow(current, row.employeeId, {
            status: row.accountId ? "正在续办角色分配" : "正在创建并绑定账号",
            error: undefined,
          }),
        );
        let accountId = row.accountId;
        if (!accountId) {
          let sent = false;
          try {
            const token = await csrf();
            sent = true;
            const onboarded = await api.POST(
              "/api/organization/employees/{id}/account-onboarding",
              {
                params: { path: { id: row.employeeId } },
                headers: { [token.headerName!]: token.token! },
                body: {
                  requestId: row.requestId,
                  login: row.login.trim(),
                  password: row.password,
                },
              },
            );
            if (!onboarded.response.ok || !onboarded.data?.accountId) {
              const code = errorCode(onboarded.error);
              const message =
                code === "ACCOUNT_LOGIN_UNAVAILABLE"
                  ? "登录名已被占用"
                  : code === "ACCOUNT_PASSWORD_WEAK"
                    ? "初始密码不符合要求"
                    : code === "EMPLOYEE_ACCOUNT_ALREADY_LINKED"
                      ? "员工已被其他开户请求绑定，请核对详情"
                      : onboarded.response.status === 403
                        ? "当前没有该员工或学校的开户权限"
                        : "开户失败，请核对状态后重试";
              const uncertain =
                (onboarded.response.ok && !onboarded.data?.accountId) ||
                onboarded.response.status === 408 ||
                onboarded.response.status >= 500;
              setRows((current) =>
                updateRow(current, row.employeeId, {
                  status: "开户未完成",
                  error: message,
                  uncertain,
                }),
              );
              allDone = false;
              continue;
            }
            accountId = onboarded.data.accountId;
            accountChanged = true;
            setRows((current) =>
              updateRow(current, row.employeeId, {
                accountId,
                uncertain: false,
                status: "账号已创建，正在分配学校角色",
              }),
            );
          } catch {
            setRows((current) =>
              updateRow(current, row.employeeId, {
                uncertain: sent,
                status: sent
                  ? "开户结果未确认，可用原请求号重试"
                  : "无法获取安全令牌，可重试",
                error: sent
                  ? "连接结果未知；没有切换请求号，也没有重复创建"
                  : "开户请求尚未发送",
              }),
            );
            allDone = false;
            continue;
          }
        }
        try {
          const expectedRoleVersion = previewRoleVersions[row.roleId ?? ""];
          if (expectedRoleVersion == null)
            throw new Error("预览角色版本已失效，请重新预览");
          await assignRole(row, accountId, expectedRoleVersion);
          setRows((current) =>
            updateRow(current, row.employeeId, {
              accountId,
              status: "开户并分配角色完成",
              error: undefined,
              uncertain: false,
              done: true,
            }),
          );
          accountChanged = true;
        } catch (failure) {
          setRows((current) =>
            updateRow(current, row.employeeId, {
              accountId,
              status: "账号已创建，角色待续办",
              error:
                failure instanceof Error ? failure.message : "角色分配失败",
            }),
          );
          allDone = false;
        }
      }
      setNotice(
        !allDone
          ? "本批已处理；未完成项保留在表中，可修正后重新预览并续办。"
          : "本批员工开户与角色分配已完成。初始密码仅在当前窗口可见，首次登录必须修改。",
      );
      if (accountChanged) onSaved();
      setPreviewRevision(undefined);
    } finally {
      running.current = false;
      setBusy(false);
    }
  }

  function closeDialog() {
    setRows((current) =>
      current.map((row) => ({
        ...row,
        // 结果未知且还没有账号 ID 时保留原凭据供同请求号续办，其余已确认凭据立即清除。
        password: row.uncertain && !row.accountId ? row.password : "",
      })),
    );
    setPreviewRevision(undefined);
    setError("");
    setNotice("");
    onClose();
  }

  const columns = [
    {
      title: "员工 / 学校",
      width: 210,
      render: (_: unknown, row: Draft) => (
        <>
          <div>{row.name}</div>
          <Typography.Text type="secondary">{row.schoolName}</Typography.Text>
        </>
      ),
    },
    {
      title: "登录名",
      width: 190,
      render: (_: unknown, row: Draft) => (
        <Input
          aria-label={`${row.name}登录名`}
          value={row.login}
          maxLength={150}
          disabled={
            busy || previewing || row.done || row.uncertain || !!row.accountId
          }
          onChange={(event) =>
            edit(row.employeeId, { login: event.target.value })
          }
        />
      ),
    },
    {
      title: "初始密码",
      width: 220,
      render: (_: unknown, row: Draft) => (
        <Input.Password
          aria-label={`${row.name}初始密码`}
          value={row.password}
          maxLength={128}
          autoComplete="new-password"
          disabled={busy || previewing || row.done || !!row.accountId}
          onChange={(event) =>
            edit(row.employeeId, { password: event.target.value })
          }
        />
      ),
    },
    {
      title: "学校角色",
      width: 210,
      render: (_: unknown, row: Draft) => (
        <Select
          aria-label={`${row.name}学校角色`}
          style={{ width: "100%" }}
          value={row.roleId}
          disabled={busy || previewing || row.done}
          showSearch={{ filterOption: false, onSearch: setRoleSearch }}
          options={[
            ...(roles.data ?? []).map((role: Role) => ({
              value: role.id!,
              label: role.name!,
            })),
            ...(row.roleId &&
            row.roleName &&
            !roles.data?.some((role) => role.id === row.roleId)
              ? [{ value: row.roleId, label: row.roleName }]
              : []),
          ]}
          onChange={(value) => {
            const role = roles.data?.find((item) => item.id === value);
            edit(row.employeeId, {
              roleId: value,
              roleName: role?.name,
              roleVersion: role?.version,
            });
          }}
        />
      ),
    },
    {
      title: "处理状态",
      width: 240,
      render: (_: unknown, row: Draft) => (
        <>
          <div>{row.status}</div>
          {row.error ? (
            <Typography.Text type="danger">{row.error}</Typography.Text>
          ) : null}
          {row.done && row.password ? (
            <Typography.Text type="secondary">
              初始密码：{row.password}
            </Typography.Text>
          ) : null}
        </>
      ),
    },
  ];

  return (
    <Modal
      title={`批量开户（${rows.length || employees.length} 名员工）`}
      open={open}
      width={1120}
      onCancel={() => !busy && !previewing && closeDialog()}
      closable={!busy && !previewing}
      mask={{ closable: !busy && !previewing }}
      keyboard={!busy && !previewing}
      footer={
        <Space>
          <Button onClick={closeDialog} disabled={busy || previewing}>
            关闭
          </Button>
          <Button
            onClick={() => void previewDraft()}
            loading={previewing}
            disabled={busy || !rows.length}
          >
            预览开户清单
          </Button>
          <Button
            type="primary"
            onClick={() => void submitBatch()}
            loading={busy}
            disabled={busy || previewing || previewRevision !== revision}
          >
            开始批量开户
          </Button>
        </Space>
      }
    >
      <Alert
        type="info"
        showIcon
        title="每名员工分别设置登录名、初始密码和其归属学校的角色。开户与绑定逐人执行；部分失败保留成功项并允许续办。"
        description="初始密码仅暂存在当前页面内存，确认开户后关闭窗口会清除。开户结果未知的员工请保留页面，用原请求号续办。请通过受控渠道交付；员工首次登录必须修改密码。"
        style={{ marginBottom: 16 }}
      />
      {roles.error ? (
        <Alert type="error" title={(roles.error as Error).message} />
      ) : null}
      {error ? (
        <Alert type="error" title={error} style={{ marginBottom: 12 }} />
      ) : null}
      {notice ? (
        <Alert type="success" title={notice} style={{ marginBottom: 12 }} />
      ) : null}
      <Table<Draft>
        rowKey="employeeId"
        size="small"
        pagination={false}
        scroll={{ x: 1070, y: 420 }}
        dataSource={rows}
        columns={columns}
      />
      {rows.length > 20 ? (
        <Alert type="warning" title="每批最多选择20名员工，请缩小选择范围。" />
      ) : null}
    </Modal>
  );
}
