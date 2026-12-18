import { useSchoolId } from "../../app/school";
import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Checkbox,
  Modal,
  Select,
  Space,
  Switch,
  Table,
  Tag,
  Typography,
} from "antd";
import { csrf } from "../../shared/http";
import { useSession } from "../../app/session";
import { newRequestId } from "../../shared/ids";
import { Page, PageHeader, Panel, StateBlock } from "../../shared/ui/Page";
import {
  DEFAULT_CHOICE,
  MODULE_OPTIONS,
  problemText,
  requestJson,
  type DisplayChoice,
  type DisplayOptionsView,
  type RoleOption,
  type RoleOverride,
  type SchoolOption,
} from "./settingsApi";
import styles from "./settings.module.css";

const SOURCE_LABEL: Record<string, string> = {
  DEFAULT: "系统默认",
  SCHOOL: "学校级设置",
  ROLE: "角色覆盖",
};

function summary(choice: DisplayChoice) {
  return [
    choice.studentNoAuto ? "自动编号" : "手填编号",
    choice.crossCampusEnrollment ? "允许跨校区" : "禁止跨校区",
    choice.guardianPhoneVisible ? "手机号完整" : "手机号脱敏",
    `工作台模块 ${choice.workbenchModules.length}/${MODULE_OPTIONS.length}`,
    choice.mobileEntryEnabled ? "移动端入口开" : "移动端入口关",
  ].join("；");
}

function ChoiceEditor({
  value,
  onChange,
  disabled,
}: {
  value: DisplayChoice;
  onChange: (next: DisplayChoice) => void;
  disabled: boolean;
}) {
  const patch = (next: Partial<DisplayChoice>) =>
    onChange({ ...value, ...next });
  return (
    <Space orientation="vertical" size={12} style={{ width: "100%" }}>
      <Space>
        <Switch
          checked={value.studentNoAuto}
          disabled={disabled}
          onChange={(checked) => patch({ studentNoAuto: checked })}
        />
        <Typography.Text>学员编号自动生成</Typography.Text>
        <Typography.Text type="secondary">
          关闭后建档必须手填学员编号，且同校不可重复
        </Typography.Text>
      </Space>
      <Space>
        <Switch
          checked={value.crossCampusEnrollment}
          disabled={disabled}
          onChange={(checked) => patch({ crossCampusEnrollment: checked })}
        />
        <Typography.Text>允许跨校区报名</Typography.Text>
        <Typography.Text type="secondary">
          关闭后报名校区必须与学员归属校区一致
        </Typography.Text>
      </Space>
      <Space>
        <Switch
          checked={value.guardianPhoneVisible}
          disabled={disabled}
          onChange={(checked) => patch({ guardianPhoneVisible: checked })}
        />
        <Typography.Text>家长手机号完整显示</Typography.Text>
        <Typography.Text type="secondary">
          关闭后在字段权限之后继续脱敏为 138****1111
        </Typography.Text>
      </Space>
      <Space>
        <Switch
          checked={value.mobileEntryEnabled}
          disabled={disabled}
          onChange={(checked) => patch({ mobileEntryEnabled: checked })}
        />
        <Typography.Text>移动端入口</Typography.Text>
        <Typography.Text type="secondary">
          关闭后工作台不再展示移动端入口
        </Typography.Text>
      </Space>
      <div>
        <Typography.Text>工作台首页模块显隐</Typography.Text>
        <div style={{ marginTop: 8 }}>
          <Checkbox.Group
            disabled={disabled}
            value={value.workbenchModules}
            options={MODULE_OPTIONS}
            onChange={(checked) =>
              patch({ workbenchModules: checked.map(String) })
            }
          />
        </div>
        <Typography.Text type="secondary" style={{ fontSize: 12.5 }}>
          取消勾选即在该岗位的工作台隐藏对应分区；全部不勾选按全部显示处理。
        </Typography.Text>
      </div>
    </Space>
  );
}

/**
 * 管理员级界面显示与业务选项：学校级默认值 + 角色级覆盖，角色覆盖优先。
 *
 * <p>保存走 request_id 幂等与 expectedVersion 版本校验；并发修改返回 409 后自动刷新。
 */
export function DisplayOptionsSettings({
  onUnauthorized: onUnauthorizedProp,
}: {
  onUnauthorized?: () => void;
} = {}) {
  const { permissions, onUnauthorized: sessionUnauthorized } = useSession();
  const onUnauthorized = onUnauthorizedProp ?? sessionUnauthorized;
  const { message } = AntApp.useApp();
  const granted = (action: string) =>
    !!permissions?.grantedActions?.includes(action);
  const canRead = granted("SETTING_READ");
  const canMaintain = granted("SETTING_MAINTAIN");

  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [draft, setDraft] = useState<DisplayChoice>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [editingRole, setEditingRole] = useState<RoleOption>();
  const [editingOverride, setEditingOverride] = useState<RoleOverride>();
  const request = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );

  const schools = useQuery({
    queryKey: ["display-option-schools"],
    enabled: canRead && !globalSchool,
    queryFn: async ({ signal }) => {
      const result = await requestJson<SchoolOption[]>(
        "/api/settings/display-options/schools",
        { signal },
      );
      if (result.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!result.ok || !result.data)
        throw new Error("无法读取可设置的学校，请确认设置查看权限");
      return result.data;
    },
  });

  useEffect(() => {
    const first = schools.data?.[0]?.id;
    if (!schoolId && first) setSchoolId(first);
  }, [schools.data, schoolId]);

  const view = useQuery({
    queryKey: ["display-options", schoolId],
    enabled: canRead && !!schoolId,
    queryFn: async ({ signal }) => {
      const result = await requestJson<DisplayOptionsView>(
        `/api/settings/display-options?schoolId=${encodeURIComponent(schoolId!)}`,
        { signal },
      );
      if (result.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!result.ok || !result.data)
        throw new Error("无法读取本校界面与业务选项");
      return result.data;
    },
  });

  useEffect(() => {
    if (!view.data) return;
    setDraft(view.data.school ?? DEFAULT_CHOICE);
  }, [view.data]);

  async function saveSchool() {
    if (!schoolId || !draft || !view.data) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const body = {
        schoolId,
        expectedVersion: view.data.schoolVersion,
        choice: draft,
      };
      const fingerprint = JSON.stringify(body);
      if (request.current?.fingerprint !== fingerprint)
        request.current = { fingerprint, requestId: newRequestId() };
      const result = await requestJson<DisplayOptionsView>(
        "/api/settings/display-options",
        {
          method: "PUT",
          headers: { [token.headerName!]: token.token! },
          body: JSON.stringify({
            ...body,
            requestId: request.current.requestId,
          }),
        },
      );
      if (result.status === 401) {
        onUnauthorized();
        return;
      }
      if (!result.ok) {
        setError(problemText(result, "保存失败，请核对设置维护权限。"));
        if (result.status === 409) void view.refetch();
        return;
      }
      request.current = null;
      message.success("学校级界面与业务选项已保存。");
      void view.refetch();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function saveRole(choice: DisplayChoice) {
    if (!schoolId || !editingRole || !view.data) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await requestJson<DisplayOptionsView>(
        `/api/settings/display-options/roles/${encodeURIComponent(editingRole.id)}`,
        {
          method: "PUT",
          headers: { [token.headerName!]: token.token! },
          body: JSON.stringify({
            schoolId,
            roleId: editingRole.id,
            requestId: newRequestId(),
            expectedVersion: editingOverride?.version ?? null,
            choice,
          }),
        },
      );
      if (result.status === 401) {
        onUnauthorized();
        return;
      }
      if (!result.ok) {
        setError(problemText(result, "保存角色覆盖失败，请核对设置维护权限。"));
        if (result.status === 409) void view.refetch();
        return;
      }
      message.success(`已保存 ${editingRole.name} 的角色覆盖。`);
      setEditingRole(undefined);
      setEditingOverride(undefined);
      void view.refetch();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function resetRole(override: RoleOverride) {
    if (!schoolId) return;
    setBusy(true);
    try {
      const token = await csrf();
      const result = await requestJson<DisplayOptionsView>(
        `/api/settings/display-options/roles/${encodeURIComponent(override.roleId)}?schoolId=${encodeURIComponent(schoolId)}`,
        { method: "DELETE", headers: { [token.headerName!]: token.token! } },
      );
      if (result.status === 401) {
        onUnauthorized();
        return;
      }
      if (!result.ok) {
        message.error(problemText(result, "重置角色覆盖失败，请重试。"));
        return;
      }
      message.success(`已重置 ${override.roleName}，回到学校级设置。`);
      void view.refetch();
    } catch {
      message.error("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  if (!canRead) {
    return (
      <Page>
        <PageHeader
          title="界面与业务选项"
          description="统一管理本校的编号、跨校区、手机号展示与工作台模块。"
        />
        <Panel>
          <StateBlock
            title="没有查看界面设置的权限"
            hint="需要 SETTING_READ；请联系机构管理员开通。"
          />
        </Panel>
      </Page>
    );
  }

  const effective = view.error ? undefined : view.data?.effective;
  const overrides = view.error ? [] : (view.data?.overrides ?? []);
  const availableRoles = (view.data?.roles ?? []).filter(
    (role) => !overrides.some((item) => item.roleId === role.id),
  );

  return (
    <Page>
      <PageHeader
        title="界面与业务选项"
        description="按学校保存、可按角色覆盖；角色覆盖优先于学校级设置，保存带版本校验。"
        actions={
          !globalSchool && (
            <Select
              aria-label="学校"
              style={{ minWidth: 200 }}
              value={schoolId}
              onChange={setSchoolId}
              loading={schools.isFetching}
              placeholder="选择学校"
              options={(schools.data ?? []).map((school) => ({
                value: school.id,
                label: school.name,
              }))}
            />
          )
        }
      />

      {schools.error ? (
        <Alert
          type="error"
          showIcon
          title={schools.error.message}
          action={<Button onClick={() => void schools.refetch()}>重试</Button>}
        />
      ) : null}
      {view.error ? (
        <Alert
          type="error"
          showIcon
          title={view.error.message}
          action={<Button onClick={() => void view.refetch()}>重试</Button>}
        />
      ) : null}
      {error ? <Alert type="error" showIcon title={error} /> : null}

      {effective ? (
        <Alert
          type="info"
          showIcon
          title={`当前对该账号生效：${SOURCE_LABEL[view.data?.effectiveSource ?? "DEFAULT"] ?? view.data?.effectiveSource}`}
          description={summary(effective)}
        />
      ) : null}

      <Panel
        ariaLabel="学校级设置"
        head={<h2 className={styles.sectionTitle}>学校级默认选项</h2>}
        headEnd={
          canMaintain ? (
            <Button
              type="primary"
              loading={busy}
              disabled={!view.isSuccess || view.isFetching || !draft}
              onClick={() => void saveSchool()}
            >
              保存学校级设置
            </Button>
          ) : (
            <span className={styles.sectionHint}>
              当前账号只能查看；维护需要 SETTING_MAINTAIN。
            </span>
          )
        }
      >
        {!schoolId ? (
          <StateBlock
            title="还没有可设置的学校"
            hint="设置维护范围内没有学校时不能保存；请先确认学校与设置权限。"
          />
        ) : view.error ? (
          <StateBlock title="学校设置暂不可用" />
        ) : !view.data || !draft ? (
          <StateBlock title="正在读取本校设置" hint="请稍候…" />
        ) : (
          <>
            <ChoiceEditor
              value={draft}
              onChange={setDraft}
              disabled={!canMaintain || busy}
            />
            <Typography.Text type="secondary" style={{ fontSize: 12.5 }}>
              学校级版本：{view.data.schoolVersion ?? "未设置"}
              ；保存后立即影响本账号与未覆盖角色的岗位。
            </Typography.Text>
          </>
        )}
      </Panel>

      <Panel
        ariaLabel="角色覆盖"
        head={<h2 className={styles.sectionTitle}>角色级覆盖</h2>}
        headEnd={
          <Select
            aria-label="新增角色覆盖"
            style={{ minWidth: 220 }}
            value={undefined}
            disabled={
              !canMaintain || !view.isSuccess || availableRoles.length === 0
            }
            placeholder="选择角色新增覆盖"
            options={availableRoles.map((role) => ({
              value: role.id,
              label: role.name,
            }))}
            onChange={(roleId) => {
              const role = availableRoles.find((item) => item.id === roleId);
              if (!role) return;
              setEditingOverride(undefined);
              setEditingRole(role);
            }}
          />
        }
      >
        <Table
          scroll={{ x: 760 }}
          rowKey="roleId"
          size="small"
          pagination={false}
          dataSource={overrides}
          columns={[
            { title: "角色", dataIndex: "roleName" },
            {
              title: "覆盖设置",
              key: "choice",
              render: (_: unknown, item: RoleOverride) => (
                <Typography.Text type="secondary">
                  {summary(item.choice)}
                </Typography.Text>
              ),
            },
            {
              title: "版本",
              dataIndex: "version",
              width: 80,
              render: (value: number) => <Tag>v{value}</Tag>,
            },
            {
              title: "操作",
              key: "actions",
              width: 160,
              render: (_: unknown, item: RoleOverride) => {
                const role = (view.data?.roles ?? []).find(
                  (candidate) => candidate.id === item.roleId,
                );
                return (
                  <Space wrap>
                    <Button
                      size="small"
                      disabled={!canMaintain || !role}
                      onClick={() => {
                        if (!role) return;
                        setEditingOverride(item);
                        setEditingRole(role);
                      }}
                    >
                      编辑
                    </Button>
                    <Button
                      size="small"
                      danger
                      disabled={!canMaintain || busy}
                      onClick={() => void resetRole(item)}
                    >
                      重置
                    </Button>
                  </Space>
                );
              },
            },
          ]}
          locale={{ emptyText: "本校还没有角色覆盖；未覆盖角色沿用学校级设置" }}
        />
      </Panel>

      {editingRole ? (
        <RoleOverrideEditor
          key={editingRole.id}
          role={editingRole}
          existing={editingOverride}
          fallback={view.data?.school ?? DEFAULT_CHOICE}
          busy={busy}
          error={error}
          onCancel={() => {
            setEditingRole(undefined);
            setEditingOverride(undefined);
            setError("");
          }}
          onSave={(choice) => void saveRole(choice)}
        />
      ) : null}
    </Page>
  );
}

function RoleOverrideEditor({
  role,
  existing,
  fallback,
  busy,
  error,
  onCancel,
  onSave,
}: {
  role: RoleOption;
  existing?: RoleOverride;
  fallback: DisplayChoice;
  busy: boolean;
  error: string;
  onCancel: () => void;
  onSave: (choice: DisplayChoice) => void;
}) {
  const [choice, setChoice] = useState<DisplayChoice>(
    existing?.choice ?? fallback,
  );
  return (
    <Modal
      open
      title={`角色覆盖 · ${role.name}`}
      onCancel={busy ? undefined : onCancel}
      onOk={() => onSave(choice)}
      okText="保存覆盖"
      cancelText="取消"
      confirmLoading={busy}
      mask={{ closable: !busy }}
      width={640}
    >
      {error ? <Alert type="error" showIcon title={error} /> : null}
      <Alert
        type="info"
        showIcon
        title="角色覆盖优先于学校级设置"
        description="同一角色命中多条时按最严格口径合并：开关取与、模块取交集。"
        style={{ marginBottom: 12 }}
      />
      <ChoiceEditor value={choice} onChange={setChoice} disabled={busy} />
    </Modal>
  );
}
