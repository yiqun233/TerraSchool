import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Input,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, saveBlob } from "../../shared/http";
import { checked, errorMessage } from "../shared/commercial";
import type { components } from "../../shared/generated/api";

type Journal = components["schemas"]["LessonSwapJournal"];
type Row = NonNullable<Journal["swaps"]>[number];

function isoDay(offsetDays: number) {
  const date = new Date();
  date.setDate(date.getDate() + offsetDays);
  return date.toISOString().slice(0, 10);
}

/** 换课记录：换出/换入课次、时间、操作人，可按日期区间导出 CSV。 */
export function LessonSwapPanel({
  schoolId,
  onUnauthorized,
}: {
  schoolId: string;
  onUnauthorized: () => void;
}) {
  const [from, setFrom] = useState(() => isoDay(-30));
  const [to, setTo] = useState(() => isoDay(0));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const journal = useQuery({
    queryKey: ["lesson-swaps", schoolId, from, to],
    enabled: Boolean(schoolId && from && to),
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/lesson-swaps", {
          params: { query: { schoolId, from, to } },
          signal,
        }),
        "无法读取换课记录。",
      ),
  });
  async function exportCsv() {
    if (!schoolId || !from || !to) return;
    setBusy(true);
    setError("");
    try {
      const response = await fetch(
        `/api/teaching/lesson-swaps/export?schoolId=${encodeURIComponent(schoolId)}&from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`,
        { credentials: "same-origin" },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok)
        throw new Error("导出换课记录失败，请检查权限与日期范围。");
      saveBlob(await response.blob(), `换课记录-${from}_${to}.csv`);
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }
  return (
    <Card title="换课记录" size="small" style={{ marginBottom: 12 }}>
      <Space wrap style={{ marginBottom: 12 }}>
        <Input
          aria-label="换课记录开始日期"
          type="date"
          value={from}
          onChange={(event) => setFrom(event.target.value)}
          style={{ width: 170 }}
        />
        <Input
          aria-label="换课记录结束日期"
          type="date"
          value={to}
          onChange={(event) => setTo(event.target.value)}
          style={{ width: 170 }}
        />
        <Button
          onClick={() => void journal.refetch()}
          loading={journal.isFetching}
        >
          刷新换课记录
        </Button>
        <Button
          onClick={() => void exportCsv()}
          loading={busy}
          disabled={!schoolId || !from || !to}
        >
          导出换课记录
        </Button>
        <Typography.Text type="secondary">
          按换出课次日期筛选，区间最多 366 天。
          {journal.data?.overCapacityAllowed ? " 当前账号可执行超额换入。" : ""}
        </Typography.Text>
      </Space>
      {error || journal.error ? (
        <Alert type="error" title={error || journal.error?.message} showIcon />
      ) : null}
      <Table
        rowKey="id"
        size="small"
        scroll={{ x: 1080 }}
        loading={journal.isFetching}
        dataSource={journal.data?.swaps ?? []}
        pagination={{ pageSize: 50, showSizeChanger: false }}
        locale={{ emptyText: "该日期区间没有换课记录" }}
        columns={[
          { title: "学员", dataIndex: "studentName" },
          {
            title: "换出课次",
            render: (_: unknown, row: Row) =>
              `${row.sourceClassName} · ${row.sourceLessonDate} ${row.sourceStartsAt} · ${row.sourceHours}h`,
          },
          {
            title: "换入课次",
            render: (_: unknown, row: Row) =>
              `${row.targetClassName} · ${row.targetLessonDate} ${row.targetStartsAt} · ${row.targetHours}h`,
          },
          {
            title: "课时差",
            dataIndex: "hoursDelta",
            render: (value: number) => `${value > 0 ? "+" : ""}${value}`,
          },
          {
            title: "差额",
            dataIndex: "amountDelta",
            render: (value: number) => Number(value ?? 0).toFixed(2),
          },
          {
            title: "超额换入",
            dataIndex: "overCapacity",
            render: (value: boolean) =>
              value ? <Tag color="orange">超额</Tag> : <Tag>常规</Tag>,
          },
          { title: "操作人", dataIndex: "operatorLogin" },
          {
            title: "操作时间",
            dataIndex: "operatedAt",
            render: (value: string) => new Date(value).toLocaleString(),
          },
          { title: "原因", dataIndex: "reason" },
        ]}
      />
    </Card>
  );
}
