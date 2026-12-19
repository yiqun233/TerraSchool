import { useEffect, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Button, Checkbox, Empty, Space, Tag, Typography } from "antd";
import { SessionExpired } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StateBlock,
} from "../../shared/ui/Page";
import {
  markPortalNotificationRead,
  portalNotifications,
} from "./portalClient";

/**
 * 站内消息入口（I13-01）。
 *
 * <p>消息按收件账号下发：学员与家长看到的只是发给自己的那几条，没有“全校广播”视图。
 * 已读是本人范围的事实，重放不会改变结果。
 */
export function PortalNotifications({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [unreadOnly, setUnreadOnly] = useState(false);
  const queryClient = useQueryClient();
  const notifications = useQuery({
    queryKey: ["portal-notifications", unreadOnly],
    queryFn: () => portalNotifications(unreadOnly),
  });
  const markRead = useMutation({
    mutationFn: markPortalNotificationRead,
    onSuccess: () =>
      queryClient.invalidateQueries({ queryKey: ["portal-notifications"] }),
  });

  const unauthorized =
    notifications.error instanceof SessionExpired ||
    markRead.error instanceof SessionExpired;
  useEffect(() => {
    if (unauthorized) onUnauthorized();
  }, [unauthorized, onUnauthorized]);

  return (
    <Page>
      <PageHeader
        title="我的消息"
        description="调课、回访与报名相关的通知都发到这里；标记已读只影响你自己的列表。"
        actions={
          <Checkbox
            checked={unreadOnly}
            onChange={(event) => setUnreadOnly(event.target.checked)}
          >
            只看未读
          </Checkbox>
        }
      />
      <Panel head={<span>{unreadOnly ? "未读消息" : "全部消息"}</span>}>
        {notifications.isPending ? (
          <LoadingBlock>正在加载消息…</LoadingBlock>
        ) : notifications.isError ? (
          <StateBlock
            title="消息没有加载出来"
            hint={
              notifications.error instanceof Error
                ? notifications.error.message
                : "请稍后重试。"
            }
          />
        ) : (notifications.data ?? []).length === 0 ? (
          <Empty
            description={unreadOnly ? "没有未读消息。" : "还没有收到消息。"}
          />
        ) : (
          <ul style={{ listStyle: "none", margin: 0, padding: 0 }}>
            {(notifications.data ?? []).map((item) => (
              <li
                key={item.id}
                style={{
                  padding: "12px 0",
                  borderBottom: "1px solid rgba(0, 0, 0, 0.06)",
                }}
              >
                <Space
                  orientation="vertical"
                  size={4}
                  style={{ width: "100%" }}
                >
                  <Space size={8} wrap>
                    <Typography.Text strong={!item.read}>
                      {item.title}
                    </Typography.Text>
                    {item.read ? (
                      <Tag>已读</Tag>
                    ) : (
                      <Tag color="processing">未读</Tag>
                    )}
                  </Space>
                  {item.body ? (
                    <Typography.Text type="secondary">
                      {item.body}
                    </Typography.Text>
                  ) : null}
                  <Space size={12} wrap>
                    <Typography.Text type="secondary">
                      {item.createdAt.slice(0, 19).replace("T", " ")}
                    </Typography.Text>
                    {!item.read ? (
                      <Button
                        size="small"
                        loading={
                          markRead.isPending && markRead.variables === item.id
                        }
                        onClick={() => markRead.mutate(item.id)}
                      >
                        标记已读
                      </Button>
                    ) : null}
                  </Space>
                </Space>
              </li>
            ))}
          </ul>
        )}
        {markRead.isError && !(markRead.error instanceof SessionExpired) ? (
          <StateBlock
            title="标记已读失败"
            hint={
              markRead.error instanceof Error
                ? markRead.error.message
                : "请稍后重试。"
            }
          />
        ) : null}
      </Panel>
    </Page>
  );
}
