import { useSchoolId } from "../../app/school";
import { useEffect, useState, useRef } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Drawer,
  Input,
  Select,
  Space,
  Switch,
  Table,
  Tag,
} from "antd";
import { api, csrf } from "../../shared/http";
import { useSession } from "../../app/session";
import { newRequestId } from "../../shared/ids";
import { Page, PageHeader, Panel, StateBlock } from "../../shared/ui/Page";
import type { components } from "../../shared/generated/api";
import { businessError } from "../shared/commercial";
import styles from "./settings.module.css";

type TypeView = components["schemas"]["TypeView"];
type SettingsView = components["schemas"]["View"];
type Candidate = components["schemas"]["Candidate"];
type Recipient = components["schemas"]["Recipient"];

const RELATED = "RELATED";
const DOMAIN_LABELS: Record<string, string> = {
  TEACHING: "教务",
  ENROLLMENT: "招生与学员",
  APPROVAL: "审批",
  FINANCE: "财务",
};

/** 相关人规则不是角色也不是账号，用固定候选值表示。 */
const RELATED_CANDIDATE: Candidate = {
  targetType: RELATED,
  name: "单据相关人（学员、家长、经办人）",
};

/**
 * 消息类型模板与接收人配置。
 *
 * 查看走 NOTIFICATION_TEMPLATE_READ，维护走 NOTIFICATION_TEMPLATE_MANAGE；
 * 模板变量只允许后端声明的白名单，未知变量由服务端拒绝。
 */
export function NotificationTemplatesSettings({
  onUnauthorized: onUnauthorizedProp,
}: {
  onUnauthorized?: () => void;
} = {}) {
  const { permissions, onUnauthorized: sessionUnauthorized } = useSession();
  const onUnauthorized = onUnauthorizedProp ?? sessionUnauthorized;
  const { message } = AntApp.useApp();
  const granted = (action: string) =>
    !!permissions?.grantedActions?.includes(action);
  const canRead = granted("NOTIFICATION_TEMPLATE_READ");
  const canManage = granted("NOTIFICATION_TEMPLATE_MANAGE");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [editing, setEditing] = useState<TypeView>();
  const [title, setTitle] = useState("");
  const [body, setBody] = useState("");
  const [saving, setSaving] = useState(false);
  const [busyKind, setBusyKind] = useState<string>();
  const [candidateSearch, setCandidateSearch] = useState("");
  const [view, setView] = useState<SettingsView>();

  const capabilities = useQuery({
    queryKey: ["notification-template-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/notifications/settings/capabilities",
        { signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取消息模板配置权限，请稍后重试");
      return data;
    },
  });

  useEffect(() => {
    const first = capabilities.data?.schools?.[0]?.id;
    if (!schoolId && first) setSchoolId(first);
  }, [capabilities.data, schoolId]);

  const types = useQuery({
    queryKey: ["notification-types", schoolId],
    enabled: !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/notifications/settings/types",
        { params: { query: { schoolId: schoolId! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取消息类型目录，请确认模板查看权限");
      return data;
    },
  });

  const candidates = useQuery({
    queryKey: [
      "notification-candidates",
      schoolId,
      editing?.kind,
      candidateSearch,
    ],
    enabled: !!schoolId && !!editing && canManage,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/notifications/settings/candidates",
        {
          params: {
            query: {
              schoolId: schoolId!,
              kind: editing!.kind!,
              search: candidateSearch,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取接收人候选，请稍后重试");
      return data;
    },
  });

  const detailRequest = useRef(0);
  const [detailError, setDetailError] = useState("");
  async function openEditor(type: TypeView) {
    const request = ++detailRequest.current;
    setDetailError("");
    setEditing(type);
    setView(undefined);
    setCandidateSearch("");
    setTitle(type.titleTemplate ?? "");
    setBody(type.bodyTemplate ?? "");
    try {
      const { data, response } = await api.GET(
        "/api/teaching/notifications/settings",
        {
          params: { query: { schoolId: schoolId!, kind: type.kind! } },
        },
      );
      if (request !== detailRequest.current) return;
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setDetailError("无法读取该校该类型的现有配置。");
        return;
      }
      setView(data);
      setTitle(data.titleTemplate ?? "");
      setBody(data.bodyTemplate ?? "");
    } catch {
      if (request !== detailRequest.current) return;
      setDetailError("网络中断，未能读取模板详情；可稍后重试。");
    }
  }

  function closeEditor() {
    if (saving) return;
    detailRequest.current++;
    setEditing(undefined);
    setView(undefined);
  }

  async function saveTemplate() {
    if (!editing || !view || saving) return;
    setSaving(true);
    try {
      const token = await csrf();
      const {
        data,
        error: problem,
        response,
      } = await api.PUT("/api/teaching/notifications/settings/template", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId: newRequestId(),
          schoolId: schoolId!,
          kind: editing.kind!,
          titleTemplate: title,
          bodyTemplate: body,
          expectedVersion: view?.version ?? editing.templateVersion ?? 0,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        message.error(
          businessError(
            problem,
            response.status === 409
              ? "模板已被他人修改，请刷新后重新编辑。"
              : "模板保存失败，请核对变量与长度限制。",
          ),
        );
        void types.refetch();
        return;
      }
      setView(data);
      message.success("消息模板已保存；之后按配置渲染并投递站内消息。");
      void types.refetch();
    } catch {
      message.error("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setSaving(false);
    }
  }

  async function toggleType(type: TypeView, active: boolean) {
    setBusyKind(type.kind);
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/teaching/notifications/settings/types",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            schoolId: schoolId!,
            kind: type.kind!,
            active,
            expectedVersion: type.version,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        message.error(
          businessError(
            problem,
            "启停失败：类型可能已被他人修改，请刷新后重试。",
          ),
        );
        void types.refetch();
        return;
      }
      message.success(active ? "已启用该消息类型。" : "已停用该消息类型。");
      void types.refetch();
    } catch {
      message.error("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusyKind(undefined);
    }
  }

  async function addRecipient(candidate: Candidate) {
    if (!editing || !view || saving) return;
    setSaving(true);
    try {
      const token = await csrf();
      const {
        data,
        error: problem,
        response,
      } = await api.POST("/api/teaching/notifications/settings/recipients", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId: newRequestId(),
          schoolId: schoolId!,
          kind: editing.kind!,
          targetType: candidate.targetType!,
          ...(candidate.targetId ? { targetId: candidate.targetId } : {}),
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        message.error(businessError(problem, "接收人添加失败，请刷新后重试。"));
        return;
      }
      setView(data);
      message.success("已添加接收人。");
      void types.refetch();
    } catch {
      message.error("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setSaving(false);
    }
  }

  async function removeRecipient(recipient: Recipient) {
    if (!editing || !view || saving) return;
    setSaving(true);
    try {
      const token = await csrf();
      const {
        data,
        error: problem,
        response,
      } = await api.DELETE(
        "/api/teaching/notifications/settings/recipients/{id}",
        {
          params: { path: { id: recipient.id! } },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        message.error(businessError(problem, "接收人移除失败，请刷新后重试。"));
        return;
      }
      setView(data);
      message.success("已移除接收人。");
      void types.refetch();
    } catch {
      message.error("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setSaving(false);
    }
  }

  if (!canRead && !canManage) {
    return (
      <Page>
        <PageHeader
          title="消息模板与接收人"
          description="配置各类站内消息的标题、正文与接收人；关闭类型后不再投递该类消息。"
        />
        <Panel>
          <StateBlock
            title="没有查看消息模板配置的权限"
            hint="需要 NOTIFICATION_TEMPLATE_READ 或 NOTIFICATION_TEMPLATE_MANAGE；请联系机构管理员开通。"
          />
        </Panel>
      </Page>
    );
  }

  const schoolOptions = capabilities.data?.schools ?? [];
  const editingView = view;
  const recipientOptions = [
    RELATED_CANDIDATE,
    ...(candidates.data ?? []).filter((item) => item.targetType !== RELATED),
  ];
  const usedKeys = new Set(
    (editingView?.additionalRecipients ?? []).map(
      (recipient) => `${recipient.targetType}:${recipient.targetId ?? RELATED}`,
    ),
  );

  return (
    <Page>
      <PageHeader
        title="消息模板与接收人"
        description="内置消息类型可启停；模板变量只允许本类型白名单（如 ${studentName}），未知变量保存会被拒绝。模板每次保存都会留审计记录。"
        actions={
          <div className={styles.actions}>
            {!globalSchool && (
              <Select
                aria-label="学校"
                style={{ minWidth: 180 }}
                value={schoolId}
                onChange={setSchoolId}
                loading={capabilities.isFetching}
                placeholder="选择学校"
                options={schoolOptions.map((school) => ({
                  value: school.id!,
                  label: school.name ?? school.id!,
                }))}
              />
            )}
          </div>
        }
      />

      {capabilities.error ? (
        <Alert
          type="error"
          showIcon
          title={capabilities.error.message}
          action={
            <Button onClick={() => void capabilities.refetch()}>重试</Button>
          }
        />
      ) : null}
      {types.error ? (
        <Alert
          type="error"
          showIcon
          title={types.error.message}
          action={<Button onClick={() => void types.refetch()}>重试</Button>}
        />
      ) : null}

      <Panel
        head={<h2 className={styles.sectionTitle}>消息类型目录</h2>}
        headEnd={
          canManage ? null : (
            <span className={styles.sectionHint}>
              当前只能查看；维护模板与接收人需要 NOTIFICATION_TEMPLATE_MANAGE。
            </span>
          )
        }
      >
        {!schoolId ? (
          <StateBlock
            title="还没有可配置的学校"
            hint="模板查看范围内没有学校时不能配置消息；请先确认学校与通知权限。"
          />
        ) : (
          <Table
            scroll={{ x: 900 }}
            rowKey="kind"
            size="small"
            loading={types.isFetching}
            dataSource={
              types.error || capabilities.error ? [] : (types.data ?? [])
            }
            pagination={false}
            columns={[
              {
                title: "类型",
                dataIndex: "label",
                render: (value: string, type: TypeView) => (
                  <Space orientation="vertical" size={0}>
                    <span>{value}</span>
                    <span className={styles.sectionHint}>{type.kind}</span>
                  </Space>
                ),
              },
              { title: "说明", dataIndex: "description" },
              {
                title: "业务域",
                dataIndex: "domain",
                render: (value: string) => (
                  <Tag>{DOMAIN_LABELS[value] ?? value}</Tag>
                ),
              },
              {
                title: "模板",
                dataIndex: "templateVersion",
                render: (value: number) =>
                  value > 0 ? `第 ${value} 版` : "默认模板",
              },
              {
                title: "额外接收人",
                dataIndex: "recipientCount",
                render: (value: number) => (value > 0 ? `${value} 个` : "—"),
              },
              {
                title: "启用",
                dataIndex: "active",
                render: (value: boolean, type: TypeView) => (
                  <Switch
                    checked={value}
                    disabled={!canManage || busyKind === type.kind}
                    loading={busyKind === type.kind}
                    onChange={(checked) => void toggleType(type, checked)}
                  />
                ),
              },
              {
                title: "操作",
                key: "actions",
                render: (_: unknown, type: TypeView) => (
                  <Button size="small" onClick={() => void openEditor(type)}>
                    {canManage ? "配置" : "查看"}
                  </Button>
                ),
              },
            ]}
          />
        )}
      </Panel>

      <Drawer
        open={!!editing}
        size={640}
        title={`配置：${editing?.label ?? ""}`}
        closable={!saving}
        onClose={closeEditor}
        destroyOnHidden
      >
        {editing && !view ? (
          detailError ? (
            <Alert
              type="error"
              title={detailError}
              action={
                <Button onClick={() => void openEditor(editing)}>重试</Button>
              }
            />
          ) : (
            <StateBlock title="正在读取模板详情" />
          )
        ) : editing ? (
          <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
            <Alert
              type="info"
              showIcon
              title="可用变量"
              description={(editing.variables ?? [])
                .map((name) => `\${${name}}`)
                .join("  ")}
            />
            <div>
              <label htmlFor="notification-title">标题模板</label>
              <Input
                id="notification-title"
                value={title}
                maxLength={120}
                showCount
                disabled={!canManage || saving}
                onChange={(event) => setTitle(event.target.value)}
              />
            </div>
            <div>
              <label htmlFor="notification-body">正文模板</label>
              <Input.TextArea
                id="notification-body"
                value={body}
                rows={6}
                maxLength={500}
                showCount
                disabled={!canManage || saving}
                onChange={(event) => setBody(event.target.value)}
              />
            </div>
            <Button
              type="primary"
              loading={saving}
              disabled={!canManage || saving}
              onClick={() => void saveTemplate()}
            >
              保存模板
            </Button>

            {candidates.error && (
              <Alert
                type="error"
                title={candidates.error.message}
                action={
                  <Button onClick={() => void candidates.refetch()}>
                    重试
                  </Button>
                }
              />
            )}
            <Panel head={<h3 className={styles.sectionTitle}>额外接收人</h3>}>
              <Space
                orientation="vertical"
                size="small"
                style={{ width: "100%" }}
              >
                {(editingView?.additionalRecipients ?? []).length === 0 ? (
                  <span className={styles.sectionHint}>
                    当前只投递到默认接收人；可额外添加角色、账号或相关人。
                  </span>
                ) : (
                  (editingView?.additionalRecipients ?? []).map((recipient) => (
                    <Space key={recipient.id} wrap>
                      <Tag>
                        {recipient.targetType === RELATED
                          ? "相关人"
                          : recipient.targetType === "ROLE"
                            ? "角色"
                            : "账号"}
                      </Tag>
                      <span>{recipient.name ?? recipient.targetId ?? "—"}</span>
                      <Button
                        size="small"
                        danger
                        disabled={!canManage || saving}
                        onClick={() => void removeRecipient(recipient)}
                      >
                        移除
                      </Button>
                    </Space>
                  ))
                )}
                <Select
                  showSearch
                  allowClear
                  disabled={!canManage || saving}
                  value={undefined}
                  placeholder="搜索并添加接收人"
                  style={{ width: "100%" }}
                  filterOption={false}
                  onSearch={setCandidateSearch}
                  onChange={(value: string) => {
                    const candidate = recipientOptions.find(
                      (item) =>
                        `${item.targetType}:${item.targetId ?? RELATED}` ===
                        value,
                    );
                    if (candidate) void addRecipient(candidate);
                  }}
                  options={recipientOptions
                    .filter(
                      (item) =>
                        !usedKeys.has(
                          `${item.targetType}:${item.targetId ?? RELATED}`,
                        ),
                    )
                    .map((item) => ({
                      value: `${item.targetType}:${item.targetId ?? RELATED}`,
                      label:
                        item.targetType === RELATED
                          ? item.name
                          : `${item.targetType === "ROLE" ? "角色" : "账号"}：${item.name}`,
                    }))}
                />
              </Space>
            </Panel>
          </Space>
        ) : null}
      </Drawer>
    </Page>
  );
}
