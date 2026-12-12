import { useCallback, useEffect, useState } from "react";
import {
  Alert,
  Button,
  InputNumber,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

/** 后端 SchedulingTaskHttp 的教室视图；新端点未进生成契约，这里就地定义。 */
interface RoomOption {
  id: string;
  name: string;
  code?: string | null;
  campusName?: string | null;
  capacity?: number | null;
  priority: number;
}

/**
 * 教室优先序：小值优先，自动排课时先试优先级高的教室。
 *
 * 只提交改动过的行，避免把整张表当成一次批量覆盖。
 */
export function RoomPriorityTab({
  schoolId,
  canMaintain,
  onError,
  onMessage,
}: {
  schoolId: string;
  canMaintain: boolean;
  onError: (message: string) => void;
  onMessage: (message: string) => void;
}) {
  const [rooms, setRooms] = useState<RoomOption[]>([]);
  const [draft, setDraft] = useState<Record<string, number>>({});
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const response = await fetch(
        "/api/teaching/rooms?schoolId=" + encodeURIComponent(schoolId),
        { credentials: "same-origin" },
      );
      if (!response.ok) {
        onError("无法读取教室列表，请核对权限后重试。");
        return;
      }
      const data = (await response.json()) as RoomOption[];
      setRooms(data ?? []);
      setDraft({});
    } catch {
      onError("网络中断，无法读取教室列表。");
    } finally {
      setLoading(false);
    }
  }, [onError, schoolId]);

  useEffect(() => {
    void load();
  }, [load]);

  const changed = rooms.filter(
    (room) => draft[room.id] !== undefined && draft[room.id] !== room.priority,
  );

  async function save() {
    if (changed.length === 0) {
      onMessage("没有需要保存的优先级改动。");
      return;
    }
    setSaving(true);
    try {
      const token = await csrf();
      const response = await fetch("/api/teaching/rooms/priority", {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify({
          requestId: newRequestId(),
          schoolId,
          items: changed.map((room) => ({
            roomId: room.id,
            priority: draft[room.id],
          })),
        }),
      });
      if (response.status === 403) {
        onError("当前账号没有维护教室优先序的权限。");
        return;
      }
      if (!response.ok) {
        onError("保存教室优先序失败，请稍后重试。");
        return;
      }
      onMessage("已保存 " + changed.length + " 间教室的优先级。");
      await load();
    } catch {
      onError("网络中断，教室优先序未确认，请刷新后核对。");
    } finally {
      setSaving(false);
    }
  }

  return (
    <div style={{ marginTop: 12 }}>
      {!canMaintain ? (
        <Alert
          type="info"
          showIcon
          title="当前账号只能查看教室优先序"
          description="修改优先级需要教务维护权限。"
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Space style={{ marginBottom: 12 }} wrap>
        <Button onClick={() => void load()} loading={loading}>
          刷新
        </Button>
        <Button
          type="primary"
          onClick={() => void save()}
          loading={saving}
          disabled={!canMaintain || saving || changed.length === 0}
        >
          保存优先级
        </Button>
        <Typography.Text type="secondary">
          数值越小越优先（1-9999，默认 100）；自动排课时按优先级、名称依次尝试。
        </Typography.Text>
      </Space>
      <Table
        rowKey="id"
        size="small"
        loading={loading}
        dataSource={rooms}
        pagination={false}
        locale={{ emptyText: "本校区还没有启用中的教室" }}
        columns={[
          { title: "教室", dataIndex: "name" },
          {
            title: "校区",
            dataIndex: "campusName",
            render: (value?: string | null) => value ?? "未归属校区",
          },
          {
            title: "容量",
            dataIndex: "capacity",
            render: (value?: number | null) =>
              value == null ? <Tag color="orange">容量未维护</Tag> : value,
          },
          {
            title: "优先级",
            render: (_: unknown, room: RoomOption) => (
              <InputNumber
                min={1}
                max={9999}
                precision={0}
                style={{ width: 110 }}
                disabled={!canMaintain}
                value={draft[room.id] ?? room.priority}
                onChange={(value) =>
                  setDraft((current) => ({
                    ...current,
                    [room.id]:
                      typeof value === "number" ? value : room.priority,
                  }))
                }
              />
            ),
          },
        ]}
      />
    </div>
  );
}
