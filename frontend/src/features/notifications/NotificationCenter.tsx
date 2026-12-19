import styles from "./NotificationCenter.module.css";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Badge, Button, Drawer, Space, Tag, Typography } from "antd";
import { useNavigate } from "react-router-dom";
import { api, csrf } from "../../shared/http";
import type { CurrentPermissions } from "../../app/session";

async function csrfHeaders() {
  const token = await csrf();
  return { [token.headerName!]: token.token! };
}

export function NotificationCenter({
  permissions,
}: {
  permissions: CurrentPermissions | null;
}) {
  const navigate = useNavigate();
  const client = useQueryClient();
  const [open, setOpen] = useState(false);
  const [error, setError] = useState("");
  const hasSettingsAccess =
    permissions?.grantedActions?.includes("NOTIFICATION_TEMPLATE_READ") ||
    permissions?.grantedActions?.includes("NOTIFICATION_TEMPLATE_MANAGE");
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
        size={440}
        destroyOnHidden
        extra={
          hasSettingsAccess ? (
            <Button
              size="small"
              onClick={() => {
                setOpen(false);
                navigate("/settings/notification-templates");
              }}
            >
              消息设置
            </Button>
          ) : null
        }
      >
        {error || list.error ? (
          <Alert
            type="error"
            title={error || list.error?.message}
            action={
              list.error ? (
                <Button onClick={() => void list.refetch()}>重试</Button>
              ) : undefined
            }
          />
        ) : null}
        {list.error ? null : list.isLoading ? (
          <Typography.Text type="secondary">正在读取通知…</Typography.Text>
        ) : rows.length === 0 ? (
          <Typography.Text type="secondary">暂无通知</Typography.Text>
        ) : (
          <ul className={styles.items}>
            {rows.map((item) => (
              <li key={item.id}>
                <button
                  type="button"
                  disabled={!item.id}
                  onClick={() => void openBusinessItem(item)}
                >
                  <Space wrap>
                    <Typography.Text strong={!item.read}>
                      {item.title}
                    </Typography.Text>
                    {!item.read && <Tag color="red">未读</Tag>}
                    {item.todoStatus === "OPEN" && (
                      <Tag color="blue">待处理</Tag>
                    )}
                  </Space>
                  <span>{item.body}</span>
                  <Typography.Text type="secondary">
                    {item.createdAt}
                  </Typography.Text>
                </button>
              </li>
            ))}
          </ul>
        )}
      </Drawer>
    </>
  );
}
