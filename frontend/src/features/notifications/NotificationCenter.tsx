import { useEffect, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Badge,
  Button,
  Drawer,
  Input,
  List,
  Modal,
  Select,
  Space,
  Tag,
  Typography,
} from "antd";
import { useNavigate } from "react-router-dom";
import { api, csrf } from "../../shared/http";
import type { CurrentPermissions } from "../../app/session";

const NOTIFICATION_TYPES = [
  {
    kind: "LESSON_RESCHEDULED",
    title: "课次调课",
    action: "ORGANIZATION_MAINTAIN",
  },
  {
    kind: "LESSON_CANCELLED",
    title: "课次取消",
    action: "ORGANIZATION_MAINTAIN",
  },
  {
    kind: "TEACHER_REASSIGNED",
    title: "教师改派",
    action: "ORGANIZATION_MAINTAIN",
  },
  {
    kind: "LESSON_MAKEUP_BOOKED",
    title: "借班补课",
    action: "ORGANIZATION_MAINTAIN",
  },
  {
    kind: "LESSON_MAKEUP_PUBLISHED",
    title: "补课发布",
    action: "ORGANIZATION_MAINTAIN",
  },
  {
    kind: "APPROVAL_REQUESTED",
    title: "审批待办",
    action: "ORGANIZATION_MAINTAIN",
  },
  {
    kind: "APPROVAL_STAGE_REASSIGNED",
    title: "审批转交",
    action: "ORGANIZATION_MAINTAIN",
  },
  {
    kind: "APPROVAL_UPDATED",
    title: "审批进度",
    action: "ORGANIZATION_MAINTAIN",
  },
  {
    kind: "CUSTOMER_FOLLOWUP_DUE",
    title: "客户回访",
    action: "ORGANIZATION_MAINTAIN",
  },
];

async function csrfHeaders() {
  const token = await csrf();
  return { [token.headerName!]: token.token! };
}

function NotificationSettingsEditor({
  open,
  onClose,
  permissions,
}: {
  open: boolean;
  onClose: () => void;
  permissions: CurrentPermissions | null;
}) {
  const client = useQueryClient();
  const availableTypes = useMemo(
    () =>
      NOTIFICATION_TYPES.filter((item) =>
        permissions?.grantedActions?.includes(item.action),
      ),
    [permissions],
  );
  const [kind, setKind] = useState(availableTypes[0]?.kind ?? "");
  const [schoolId, setSchoolId] = useState<string>();
  const [titleTemplate, setTitleTemplate] = useState("");
  const [bodyTemplate, setBodyTemplate] = useState("");
  const [search, setSearch] = useState("");
  const [candidate, setCandidate] = useState<string>();
  const [error, setError] = useState("");

  useEffect(() => {
    if (!availableTypes.some((item) => item.kind === kind))
      setKind(availableTypes[0]?.kind ?? "");
  }, [availableTypes, kind]);

  const schools = useQuery({
    queryKey: ["notification-settings-schools", kind],
    enabled: open && Boolean(kind),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/notifications/settings/schools",
        { params: { query: { kind } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取可配置学校");
      return data;
    },
  });

  useEffect(() => {
    if (!schoolId && schools.data?.[0]?.id) setSchoolId(schools.data[0].id);
    if (schoolId && !schools.data?.some((item) => item.id === schoolId))
      setSchoolId(schools.data?.[0]?.id);
  }, [schoolId, schools.data]);

  const settings = useQuery({
    queryKey: ["notification-settings", schoolId, kind],
    enabled: open && Boolean(schoolId && kind),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/notifications/settings",
        { params: { query: { schoolId: schoolId!, kind } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取消息配置");
      return data;
    },
  });

  useEffect(() => {
    if (settings.data) {
      setTitleTemplate(settings.data.titleTemplate ?? "");
      setBodyTemplate(settings.data.bodyTemplate ?? "");
    }
  }, [settings.data]);

  const candidates = useQuery({
    queryKey: ["notification-candidates", schoolId, kind, search],
    enabled: open && Boolean(schoolId && kind && search.length >= 2),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/notifications/settings/candidates",
        { params: { query: { schoolId: schoolId!, kind, search } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法检索岗位和账号");
      return data;
    },
  });

  const saveTemplate = async () => {
    if (!schoolId || !settings.data) return;
    setError("");
    try {
      const { response } = await api.PUT(
        "/api/teaching/notifications/settings/template",
        {
          body: {
            schoolId,
            kind,
            titleTemplate,
            bodyTemplate,
            expectedVersion: settings.data.version,
          },
          headers: await csrfHeaders(),
        },
      );
      if (!response.ok) throw new Error("无法保存消息模板");
      await client.invalidateQueries({ queryKey: ["notification-settings"] });
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "无法保存消息模板");
    }
  };

  const addRecipient = async () => {
    if (!schoolId || !candidate) return;
    const [targetType, targetId] = candidate.split(":");
    setError("");
    try {
      const { response } = await api.POST(
        "/api/teaching/notifications/settings/recipients",
        {
          body: { schoolId, kind, targetType, targetId },
          headers: await csrfHeaders(),
        },
      );
      if (!response.ok) throw new Error("无法添加接收人");
      setCandidate(undefined);
      await client.invalidateQueries({
        queryKey: ["notification-settings", schoolId, kind],
      });
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "无法添加接收人");
    }
  };

  const removeRecipient = async (id: string) => {
    setError("");
    try {
      const { response } = await api.DELETE(
        "/api/teaching/notifications/settings/recipients/{id}",
        { params: { path: { id } }, headers: await csrfHeaders() },
      );
      if (!response.ok) throw new Error("无法移除接收人");
      await client.invalidateQueries({
        queryKey: ["notification-settings", schoolId, kind],
      });
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "无法移除接收人");
    }
  };

  const selectedType = availableTypes.find((item) => item.kind === kind);
  return (
    <Modal
      open={open}
      title="消息类型、模板与接收人"
      onCancel={onClose}
      footer={null}
      width={640}
      destroyOnHidden
    >
      {!selectedType ? (
        <Typography.Text type="secondary">
          当前账号没有消息配置权限。
        </Typography.Text>
      ) : (
        <Space direction="vertical" size="middle" style={{ width: "100%" }}>
          {error ? <Alert type="error" title={error} /> : null}
          {schools.error ? (
            <Alert type="error" title={schools.error.message} />
          ) : null}
          <Space wrap style={{ width: "100%" }}>
            <Select
              aria-label="消息类型"
              value={kind}
              options={availableTypes.map((item) => ({
                value: item.kind,
                label: item.title,
              }))}
              onChange={(value) => {
                setKind(value);
                setSchoolId(undefined);
              }}
              style={{ minWidth: 180 }}
            />
            <Select
              aria-label="配置学校"
              value={schoolId}
              options={(schools.data ?? []).map((item) => ({
                value: item.id!,
                label: item.name,
              }))}
              onChange={setSchoolId}
              loading={schools.isLoading}
              placeholder="选择学校"
              style={{ minWidth: 180 }}
            />
          </Space>
          {settings.error ? (
            <Alert type="error" title={settings.error.message} />
          ) : null}
          {settings.data ? (
            <>
              <Typography.Text type="secondary">
                可用变量：
                {(settings.data.variables ?? [])
                  .map((variable) => `{{${variable}}}`)
                  .join(" ")}
              </Typography.Text>
              <Input
                aria-label="消息标题模板"
                value={titleTemplate}
                onChange={(event) => setTitleTemplate(event.target.value)}
                maxLength={120}
              />
              <Input.TextArea
                aria-label="消息正文模板"
                value={bodyTemplate}
                onChange={(event) => setBodyTemplate(event.target.value)}
                maxLength={500}
                autoSize={{ minRows: 2, maxRows: 5 }}
              />
              <Button type="primary" onClick={() => void saveTemplate()}>
                保存模板
              </Button>
              <Space.Compact style={{ width: "100%" }}>
                <Input.Search
                  aria-label="检索岗位或账号"
                  placeholder="输入岗位名称或账号，至少 2 个字符"
                  onSearch={setSearch}
                  allowClear
                />
                <Select
                  aria-label="附加接收人"
                  value={candidate}
                  options={(candidates.data ?? []).map((item) => ({
                    value: item.targetType + ":" + item.targetId,
                    label:
                      (item.targetType === "ROLE" ? "岗位 · " : "账号 · ") +
                      item.name,
                  }))}
                  onChange={setCandidate}
                  loading={candidates.isLoading}
                  style={{ minWidth: 220 }}
                  placeholder="选择附加接收人"
                />
                <Button
                  disabled={!candidate}
                  onClick={() => void addRecipient()}
                >
                  添加
                </Button>
              </Space.Compact>
              <List
                size="small"
                header="附加接收人"
                dataSource={settings.data.additionalRecipients ?? []}
                locale={{ emptyText: "未配置附加接收人" }}
                renderItem={(item) => (
                  <List.Item
                    actions={[
                      <Button
                        key={item.id}
                        type="link"
                        danger
                        onClick={() => item.id && void removeRecipient(item.id)}
                      >
                        移除
                      </Button>,
                    ]}
                  >
                    <Space>
                      <Tag>{item.targetType === "ROLE" ? "岗位" : "账号"}</Tag>
                      {item.name}
                    </Space>
                  </List.Item>
                )}
              />
            </>
          ) : null}
        </Space>
      )}
    </Modal>
  );
}

export function NotificationCenter({
  permissions,
}: {
  permissions: CurrentPermissions | null;
}) {
  const navigate = useNavigate();
  const client = useQueryClient();
  const [open, setOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [error, setError] = useState("");
  const hasSettingsAccess = NOTIFICATION_TYPES.some((item) =>
    permissions?.grantedActions?.includes(item.action),
  );
  const list = useQuery({
    queryKey: ["business-notifications"],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/notifications", {
        params: { query: { unreadOnly: false } },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取业务通知");
      return data;
    },
  });
  const rows = list.data ?? [];
  const unread = rows.filter((item) => !item.read).length;

  const openBusinessItem = async (item: (typeof rows)[number]) => {
    setError("");
    if (!item.id) return;
    if (!item.read) {
      try {
        const { response } = await api.POST(
          "/api/teaching/notifications/{id}/read",
          { params: { path: { id: item.id } }, headers: await csrfHeaders() },
        );
        if (!response.ok) throw new Error("无法标记通知为已读");
        await client.invalidateQueries({
          queryKey: ["business-notifications"],
        });
      } catch {
        setError("无法标记通知为已读，请刷新后重试。");
        return;
      }
    }
    setOpen(false);
    if (item.businessUrl) navigate(item.businessUrl);
  };

  return (
    <>
      <Badge count={unread} size="small">
        <Button type="text" size="small" onClick={() => setOpen(true)}>
          通知
        </Button>
      </Badge>
      <Drawer
        open={open}
        onClose={() => setOpen(false)}
        title="业务通知"
        width={440}
        destroyOnHidden
        extra={
          hasSettingsAccess ? (
            <Button size="small" onClick={() => setSettingsOpen(true)}>
              消息设置
            </Button>
          ) : null
        }
      >
        {error || list.error ? (
          <Alert type="error" title={error || list.error?.message} />
        ) : null}
        {list.isLoading ? (
          <Typography.Text type="secondary">正在读取通知…</Typography.Text>
        ) : rows.length === 0 ? (
          <Typography.Text type="secondary">暂无通知</Typography.Text>
        ) : (
          <List
            dataSource={rows}
            renderItem={(item) => (
              <List.Item
                style={{ cursor: item.businessUrl ? "pointer" : "default" }}
                onClick={() => void openBusinessItem(item)}
              >
                <List.Item.Meta
                  title={
                    <Space wrap>
                      <Typography.Text strong={!item.read}>
                        {item.title}
                      </Typography.Text>
                      {!item.read ? <Tag color="red">未读</Tag> : null}
                      {item.todoStatus === "OPEN" ? (
                        <Tag color="blue">待处理</Tag>
                      ) : null}
                    </Space>
                  }
                  description={
                    <>
                      {item.body}
                      <br />
                      <Typography.Text type="secondary">
                        {item.createdAt}
                      </Typography.Text>
                    </>
                  }
                />
              </List.Item>
            )}
          />
        )}
      </Drawer>
      <NotificationSettingsEditor
        open={settingsOpen}
        onClose={() => setSettingsOpen(false)}
        permissions={permissions}
      />
    </>
  );
}
