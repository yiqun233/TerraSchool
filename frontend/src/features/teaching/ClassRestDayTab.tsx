import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Popconfirm,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { businessError, checked, errorMessage } from "../shared/commercial";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";

type ClassRestDayView = components["schemas"]["ClassRestDayView"];

const WEEKDAY_LABEL = [
  "",
  "周一",
  "周二",
  "周三",
  "周四",
  "周五",
  "周六",
  "周日",
];

const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;

function weekdayName(dateText?: string) {
  if (!dateText) return "—";
  const date = new Date(`${dateText}T12:00:00`);
  if (Number.isNaN(date.getTime())) return "—";
  return WEEKDAY_LABEL[date.getDay() === 0 ? 7 : date.getDay()];
}

/**
 * 班级休息日：单班某天不排课。
 *
 * 已排课次不会随休息日自动删除，只在课表与冲突提示里标注；排课写入会被服务端拒绝。
 */
export function ClassRestDayTab({
  classId,
  canMaintain,
  onError,
  onUnauthorized,
}: {
  classId: string;
  canMaintain: boolean;
  onError: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const [restDate, setRestDate] = useState("");
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);

  const restDays = useQuery({
    queryKey: ["class-rest-days", classId],
    queryFn: async ({ signal }): Promise<ClassRestDayView[]> => {
      const result = await api.GET("/api/teaching/classes/{id}/rest-days", {
        params: { path: { id: classId } },
        signal,
      });
      return checked(result, "无法读取班级休息日");
    },
  });

  async function add() {
    if (!canMaintain || busy) return;
    if (!DATE_PATTERN.test(restDate)) {
      onError("请填写休息日期，格式 YYYY-MM-DD。");
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/teaching/classes/{id}/rest-days", {
          headers: { [token.headerName!]: token.token! },
          params: { path: { id: classId } },
          body: {
            restDate,
            note: note.trim() || undefined,
            requestId: newRequestId(),
          },
        }),
        "添加休息日失败",
      );
      setRestDate("");
      setNote("");
      onError("");
      await restDays.refetch();
    } catch (failure) {
      onError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function remove(id: string) {
    setBusy(true);
    try {
      const token = await csrf();
      const { response, error } = await api.DELETE(
        "/api/teaching/classes/{id}/rest-days/{restDayId}",
        {
          headers: { [token.headerName!]: token.token! },
          params: { path: { id: classId, restDayId: id } },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) throw new Error(businessError(error, "删除休息日失败"));
      onError("");
      await restDays.refetch();
    } catch (failure) {
      onError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  const rows = restDays.data ?? [];

  return (
    <div>
      <Alert
        type="info"
        showIcon
        title="休息日只阻断新的排课与调课"
        description="已排课次不会自动删除，只在课表与冲突提示里标注为班级休息；与学校整日停课同时命中时仍按停课处理。"
        style={{ marginBottom: 12 }}
      />
      <Space wrap style={{ marginBottom: 12 }}>
        <Input
          style={{ width: 160 }}
          value={restDate}
          onChange={(event) => setRestDate(event.target.value.trim())}
          placeholder="休息日期 YYYY-MM-DD"
          disabled={!canMaintain}
        />
        <Input
          style={{ width: 240 }}
          value={note}
          onChange={(event) => setNote(event.target.value)}
          placeholder="备注（可选，最多 200 字）"
          maxLength={200}
          disabled={!canMaintain}
        />
        <Button
          type="primary"
          loading={busy}
          disabled={!canMaintain}
          onClick={() => void add()}
        >
          添加休息日
        </Button>
        <Button
          onClick={() => void restDays.refetch()}
          loading={restDays.isFetching}
        >
          刷新
        </Button>
      </Space>
      {restDays.isError ? (
        <Alert
          type="error"
          showIcon
          title={errorMessage(restDays.error, onUnauthorized)}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Table
        size="small"
        rowKey="id"
        dataSource={rows}
        loading={restDays.isLoading}
        pagination={false}
        columns={[
          { title: "休息日期", dataIndex: "restDate", width: 130 },
          {
            title: "星期",
            width: 80,
            render: (_: unknown, row: ClassRestDayView) =>
              weekdayName(row.restDate),
          },
          {
            title: "备注",
            dataIndex: "note",
            render: (value?: string) =>
              value || <Typography.Text type="secondary">—</Typography.Text>,
          },
          {
            title: "操作",
            width: 100,
            render: (_: unknown, row: ClassRestDayView) => (
              <Popconfirm
                title="删除这一天休息日？"
                description="删除后该日期恢复可排课，已排课次不受影响。"
                onConfirm={() => void remove(row.id!)}
                okText="删除"
                cancelText="取消"
                disabled={!canMaintain || busy}
              >
                <Button size="small" danger disabled={!canMaintain || busy}>
                  删除
                </Button>
              </Popconfirm>
            ),
          },
        ]}
        locale={{ emptyText: "该班级还没有休息日" }}
      />
    </div>
  );
}
