import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Modal, Select, Space, Switch, Typography } from "antd";
import { csrf } from "../../shared/http";

type ResourceKind = "STUDENT" | "CLASS";

interface SupervisionScope {
  resourceKind: ResourceKind;
  schoolId: string;
  readIncludeIndirect: boolean;
  maintainIncludeIndirect: boolean;
}

interface SupervisionScopePreview {
  impactToken: string;
  roleVersion: number;
  affectedAccounts: number;
  before: SupervisionScope[];
  after: SupervisionScope[];
}

interface SchoolOption {
  id: string;
  name: string;
}

interface Row extends SupervisionScope {
  key: string;
}

const KIND_LABELS: Record<ResourceKind, string> = {
  STUDENT: "学员",
  CLASS: "班级",
};

const KIND_OPTIONS = [
  { value: "STUDENT", label: "学员" },
  { value: "CLASS", label: "班级" },
];

async function readJson<T>(response: Response): Promise<T> {
  if (!response.ok) {
    const body = (await response.json().catch(() => null)) as {
      code?: string;
      detail?: string;
    } | null;
    throw new Error(
      body?.detail || body?.code || `请求失败（HTTP ${response.status}）`,
    );
  }
  return (await response.json()) as T;
}

async function readErrorCode(response: Response) {
  const body = (await response.json().catch(() => null)) as {
    code?: string;
  } | null;
  return body?.code;
}

function describe(scope: SupervisionScope, schools: Map<string, string>) {
  const school =
    schools.get(scope.schoolId) ?? `学校 ${scope.schoolId.slice(0, 8)}`;
  const kind = KIND_LABELS[scope.resourceKind] ?? scope.resourceKind;
  const indirect = (value: boolean) => (value ? "含间接下属" : "仅直接下属");
  return `${school}：${kind}查看${indirect(scope.readIncludeIndirect)}；维护${indirect(
    scope.maintainIncludeIndirect,
  )}`;
}

/**
 * 角色的「下属团队」数据范围编辑器。
 *
 * <p>不配置时沿用角色原有的学校范围；配置后该角色的学员/班级列表收窄到本人加主管链下属，
 * 是否包含间接下属由查看、维护两个开关分别控制。保存前必须先预览影响（分配的账号数）。
 */
export function RoleSupervisionScopeEditor({
  roleId,
  roleVersion,
  onSaved,
}: {
  roleId: string;
  roleVersion: number;
  onSaved: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [rows, setRows] = useState<Row[]>([]);
  const [schoolSearch, setSchoolSearch] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [preview, setPreview] = useState<SupervisionScopePreview>();
  const [notice, setNotice] = useState("");

  const scopes = useQuery({
    queryKey: ["role-supervision-scopes", roleId],
    enabled: open,
    queryFn: async ({ signal }) => {
      const response = await fetch(
        `/api/authorization/role-templates/${encodeURIComponent(roleId)}/supervision-scopes`,
        { credentials: "same-origin", signal },
      );
      return readJson<SupervisionScope[]>(response);
    },
  });
  const schools = useQuery({
    queryKey: ["authorization-schools", schoolSearch],
    enabled: open,
    queryFn: async ({ signal }) => {
      const response = await fetch(
        `/api/authorization/schools?search=${encodeURIComponent(schoolSearch)}`,
        { credentials: "same-origin", signal },
      );
      const data = await readJson<SchoolOption[]>(response);
      return data.map((item) => ({ id: item.id, name: item.name }));
    },
  });
  const configuredSchoolIds = [
    ...new Set([
      ...rows.map((row) => row.schoolId),
      ...(preview?.before ?? []).map((scope) => scope.schoolId),
    ]),
  ].filter(Boolean);
  const schoolNames = useQuery({
    queryKey: ["authorization-team-school-options", configuredSchoolIds],
    enabled: open && configuredSchoolIds.length > 0,
    queryFn: async ({ signal }) => {
      const query = configuredSchoolIds
        .map((id) => `schoolIds=${encodeURIComponent(id)}`)
        .join("&");
      const response = await fetch(
        `/api/authorization/team-school-options?${query}`,
        { credentials: "same-origin", signal },
      );
      return readJson<SchoolOption[]>(response);
    },
  });

  useEffect(() => {
    if (!scopes.data) return;
    setRows(
      scopes.data.map((scope, index) => ({
        ...scope,
        key: `${scope.resourceKind}:${scope.schoolId}:${index}`,
      })),
    );
    setPreview(undefined);
  }, [scopes.data]);

  const schoolOptions = [
    ...(schools.data ?? []),
    ...(schoolNames.data ?? []),
  ].filter(
    (option, index, all) =>
      all.findIndex((candidate) => candidate.id === option.id) === index,
  );
  const names = new Map(
    schoolOptions.map((option) => [option.id, option.name]),
  );

  function openDialog() {
    setError("");
    setNotice("");
    setPreview(undefined);
    setOpen(true);
  }

  function patch(row: Row, change: Partial<SupervisionScope>) {
    setRows((current) =>
      current.map((item) =>
        item.key === row.key ? { ...item, ...change } : item,
      ),
    );
    setPreview(undefined);
  }

  function addRow() {
    const used = new Set(rows.map((row) => row.schoolId));
    const schoolId =
      schoolOptions.find((option) => !used.has(option.id))?.id ??
      schoolOptions[0]?.id ??
      "";
    const row: Row = {
      key: `new:${Date.now()}:${rows.length}`,
      resourceKind: "STUDENT",
      schoolId,
      readIncludeIndirect: true,
      maintainIncludeIndirect: false,
    };
    setRows((current) => [...current, row]);
    setPreview(undefined);
  }

  function removeRow(row: Row) {
    setRows((current) => current.filter((item) => item.key !== row.key));
    setPreview(undefined);
  }

  function normalized(): SupervisionScope[] | null {
    if (rows.some((row) => !row.schoolId)) {
      setError("每一行都要选择学校");
      return null;
    }
    const seen = new Set<string>();
    for (const row of rows) {
      const key = `${row.resourceKind}:${row.schoolId}`;
      if (seen.has(key)) {
        setError("同一学校同一资源只能配置一行");
        return null;
      }
      seen.add(key);
    }
    return rows.map((row) => ({
      resourceKind: row.resourceKind,
      schoolId: row.schoolId,
      readIncludeIndirect: row.readIncludeIndirect,
      maintainIncludeIndirect: row.maintainIncludeIndirect,
    }));
  }

  async function previewScopes() {
    const scopesValue = normalized();
    if (!scopesValue) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/authorization/role-templates/${encodeURIComponent(roleId)}/supervision-scopes/preview`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "content-type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({
            expectedRoleVersion: roleVersion,
            scopes: scopesValue,
          }),
        },
      );
      if (!response.ok) {
        const code = await readErrorCode(response);
        setError(
          code === "ROLE_VERSION_CONFLICT"
            ? "角色定义已变化，请关闭后重新读取"
            : "范围影响预览失败，请核对学校与范围设置",
        );
        return;
      }
      setPreview((await response.json()) as SupervisionScopePreview);
    } catch {
      setError("范围影响预览失败，请检查网络后重试");
    } finally {
      setBusy(false);
    }
  }

  async function saveScopes() {
    if (!preview) return;
    const scopesValue = normalized();
    if (!scopesValue) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/authorization/role-templates/${encodeURIComponent(roleId)}/supervision-scopes/replace`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "content-type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({
            expectedRoleVersion: roleVersion,
            scopes: scopesValue,
            impactToken: preview.impactToken,
          }),
        },
      );
      if (!response.ok) {
        const code = await readErrorCode(response);
        setError(
          code === "ROLE_IMPACT_CHANGED"
            ? "角色范围或已分配账号已变化，请重新预览"
            : code === "ROLE_VERSION_CONFLICT"
              ? "角色定义已变化，请关闭后重新读取"
              : "下属团队范围保存失败，请核对委派范围后重试",
        );
        setPreview(undefined);
        return;
      }
      setOpen(false);
      setPreview(undefined);
      setNotice("已保存下属团队范围");
      onSaved();
    } catch {
      setError("下属团队范围保存失败，请检查网络后重试");
    } finally {
      setBusy(false);
    }
  }

  function close() {
    if (busy) return;
    setOpen(false);
    setPreview(undefined);
    setError("");
  }

  return (
    <>
      <Button onClick={openDialog}>配置下属团队范围</Button>
      {notice ? (
        <Typography.Text type="secondary">{notice}</Typography.Text>
      ) : null}
      <Modal
        title="下属团队数据范围"
        open={open}
        width={860}
        onCancel={close}
        mask={{ closable: false }}
        footer={[
          <Button
            key="preview"
            onClick={() => void previewScopes()}
            loading={busy}
          >
            预览影响
          </Button>,
          <Button
            key="save"
            type="primary"
            onClick={() => void saveScopes()}
            loading={busy}
            disabled={!preview}
          >
            保存范围
          </Button>,
          <Button key="cancel" onClick={close} disabled={busy}>
            取消
          </Button>,
        ]}
      >
        <Space orientation="vertical" size={12} style={{ width: "100%" }}>
          <Alert
            type="info"
            showIcon
            title="不配置时沿用角色原有的学校范围；配置后该角色的学员、班级列表收窄到本人加主管链下属。"
            description="「含间接下属」打开时包含下属的下属；关闭时只看直接下属。保存前须先预览影响，保存成功会写角色审计并让已分配账号的授权版本前进。"
          />
          {rows.length === 0 ? (
            <Typography.Text type="secondary">
              当前没有下属团队范围：沿用角色原有的学校范围。
            </Typography.Text>
          ) : null}
          {rows.map((row) => (
            <Space key={row.key} wrap align="center">
              <Select
                aria-label="资源类型"
                style={{ width: 100 }}
                value={row.resourceKind}
                options={KIND_OPTIONS}
                onChange={(value) =>
                  patch(row, { resourceKind: value as ResourceKind })
                }
              />
              <Select
                aria-label="学校"
                style={{ width: 240 }}
                showSearch
                filterOption={false}
                onSearch={setSchoolSearch}
                placeholder="选择学校"
                value={row.schoolId || undefined}
                options={schoolOptions.map((option) => ({
                  value: option.id,
                  label: option.name,
                }))}
                onChange={(value) => patch(row, { schoolId: value })}
              />
              <Space size={4}>
                <Typography.Text>查看含间接</Typography.Text>
                <Switch
                  checked={row.readIncludeIndirect}
                  onChange={(checked) =>
                    patch(row, { readIncludeIndirect: checked })
                  }
                />
              </Space>
              <Space size={4}>
                <Typography.Text>维护含间接</Typography.Text>
                <Switch
                  checked={row.maintainIncludeIndirect}
                  onChange={(checked) =>
                    patch(row, { maintainIncludeIndirect: checked })
                  }
                />
              </Space>
              <Button danger size="small" onClick={() => removeRow(row)}>
                删除
              </Button>
            </Space>
          ))}
          <Button onClick={addRow} disabled={schoolOptions.length === 0}>
            添加范围
          </Button>
          {preview ? (
            <Alert
              type="warning"
              showIcon
              title={`影响 ${preview.affectedAccounts} 个已分配账号`}
              description={
                <Space orientation="vertical" size={2}>
                  {preview.after.length === 0 ? (
                    <Typography.Text>
                      保存后清空全部下属团队范围。
                    </Typography.Text>
                  ) : (
                    preview.after.map((scope) => (
                      <Typography.Text
                        key={`${scope.resourceKind}:${scope.schoolId}`}
                      >
                        {describe(scope, names)}
                      </Typography.Text>
                    ))
                  )}
                </Space>
              }
            />
          ) : null}
          {error ? <Alert type="error" showIcon title={error} /> : null}
        </Space>
      </Modal>
    </>
  );
}
