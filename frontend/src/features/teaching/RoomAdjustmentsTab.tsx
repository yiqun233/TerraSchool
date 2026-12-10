import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";

type AdjustmentView = components["schemas"]["AdjustmentView"];
type AdjustmentPage = components["schemas"]["AdjustmentPage"];
type AdjustmentStatus = "OPEN" | "RESOLVED";

const PAGE_SIZE = 20;

const REASON_LABEL: Record<string, string> = {
  ROOM_INACTIVE: "教室已停用",
  ROOM_OUTSIDE_EFFECTIVE_PERIOD: "课次在教室有效期外",
  ROOM_UNAVAILABLE: "教室临时不可用",
  ROOM_CAPACITY_REDUCED: "教室容量低于在班人数",
};

const SOURCE_LABEL: Record<string, string> = {
  ROOM_LIFECYCLE: "教室启停/有效期",
  ROOM_CAPACITY: "教室容量",
  RESOURCE_BLOCK: "教室预订",
};

const LESSON_STATUS_LABEL: Record<string, string> = {
  DRAFT: "草稿",
  PUBLISHED: "已发布",
  CONFIRMED: "已确认",
  CLOSED: "已关课",
};

const ADJUSTMENT_STATUS_LABEL: Record<string, string> = {
  OPEN: "待处理",
  RESOLVED: "已解除",
};

function labelOf(labels: Record<string, string>, value?: string) {
  return value ? (labels[value] ?? value) : "—";
}

/**
 * 教室相关待调整课次：默认只看 OPEN，可切换到 RESOLVED 历史。
 *
 * 查询受 TeachingWorkspace 的 TEACHING_READ 与学校范围保护；处理动作只在当前学校可维护时显示，
 * 服务端仍会按 expectedVersion 和学校范围复核。
 */
export function RoomAdjustmentsTab({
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
  const [status, setStatus] = useState<AdjustmentStatus>("OPEN");
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<AdjustmentView | null>(null);
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [resolveError, setResolveError] = useState("");

  useEffect(() => {
    if (canMaintain) return;
    setSelected(null);
    setNote("");
    setResolveError("");
  }, [canMaintain]);

  useEffect(() => {
    // 学校切换后回到默认 OPEN 第一页，避免沿用上一所学校的筛选和分页。
    setStatus("OPEN");
    setPage(0);
    setSelected(null);
    setNote("");
    setResolveError("");
  }, [schoolId]);

  const adjustments = useQuery({
    queryKey: ["room-adjustments", schoolId, status, page],
    queryFn: async ({ signal }): Promise<AdjustmentPage> => {
      const { data, response } = await api.GET(
        "/api/teaching/room-adjustments",
        {
          params: { query: { schoolId, status, page, size: PAGE_SIZE } },
          signal,
        },
      );
      if (!response.ok || !data) throw new Error("无法读取待调整课次");
      return data;
    },
  });

  const currentPage = adjustments.data?.page ?? page;
  const pageSize = adjustments.data?.size ?? PAGE_SIZE;
  const total = adjustments.data?.total ?? 0;
  const hasNext = (currentPage + 1) * pageSize < total;

  function changeStatus(next: string) {
    setStatus(next === "RESOLVED" ? "RESOLVED" : "OPEN");
    setPage(0);
  }

  function openResolve(adjustment: AdjustmentView) {
    setSelected(adjustment);
    setNote("");
    setResolveError("");
  }

  async function submitResolve() {
    if (!canMaintain) {
      setResolveError("当前账号没有该学校的课次维护权限。");
      return;
    }
    if (!selected || !selected.id || selected.version == null) {
      setResolveError("记录版本缺失，请刷新后重试。");
      return;
    }
    setBusy(true);
    setResolveError("");
    try {
      const token = await csrf();
      const {
        data,
        response,
        error: problem,
      } = await api.POST("/api/teaching/room-adjustments/{id}/resolve", {
        params: { path: { id: selected.id } },
        headers: { [token.headerName!]: token.token! },
        body: {
          expectedVersion: selected.version,
          note: note.trim() || undefined,
        },
      });
      if (!response.ok || !data) {
        const code = (problem as { code?: string } | undefined)?.code;
        if (response.status === 403) {
          setResolveError("当前账号没有该学校的课次维护权限。");
        } else if (code === "VERSION_CONFLICT" || response.status === 409) {
          setResolveError("记录已被他人处理或变更，请刷新后再试。");
          await adjustments.refetch();
        } else {
          setResolveError("处理失败：请核对权限或稍后重试。");
        }
        return;
      }
      onMessage("已解除待调整记录，历史仍可按已解除状态查询");
      setSelected(null);
      setNote("");
      await adjustments.refetch();
    } catch {
      const message = "无法获取安全令牌或网络中断，请刷新后核对处理状态。";
      setResolveError(message);
      onError(message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <Space wrap style={{ marginBottom: 12 }}>
        <Typography.Text>状态</Typography.Text>
        <Select
          aria-label="待调整状态"
          style={{ width: 170 }}
          value={status}
          onChange={changeStatus}
          options={[
            { value: "OPEN", label: "待处理（OPEN）" },
            { value: "RESOLVED", label: "已解除历史（RESOLVED）" },
          ]}
        />
        <Typography.Text type="secondary">
          解除只关闭待调整关联，不改写课次本体或历史。
        </Typography.Text>
      </Space>
      {adjustments.isError ? (
        <Alert
          type="error"
          title="无法读取待调整课次"
          description="可能是权限范围或网络问题；已保留当前入口，请重试。"
          showIcon
          action={
            <Button size="small" onClick={() => void adjustments.refetch()}>
              重试
            </Button>
          }
        />
      ) : (
        <Table
          rowKey={(adjustment) => adjustment.id ?? ""}
          size="small"
          loading={adjustments.isFetching}
          dataSource={adjustments.data?.items ?? []}
          pagination={false}
          scroll={{ x: 1100 }}
          columns={[
            {
              title: "课次日期/时段",
              key: "lessonTime",
              render: (_: unknown, adjustment: AdjustmentView) =>
                `${adjustment.lessonDate ?? "—"} ${adjustment.startsAt ?? ""}-${adjustment.endsAt ?? ""}`,
            },
            {
              title: "班级",
              dataIndex: "className",
              render: (value?: string) => value ?? "—",
            },
            {
              title: "教室",
              dataIndex: "roomName",
              render: (value?: string) => value ?? "—",
            },
            {
              title: "原因",
              dataIndex: "reason",
              render: (value?: string) => labelOf(REASON_LABEL, value),
            },
            {
              title: "来源",
              dataIndex: "source",
              render: (value?: string) => labelOf(SOURCE_LABEL, value),
            },
            {
              title: "说明",
              dataIndex: "detail",
              render: (value?: string) => value ?? "—",
            },
            {
              title: "课次状态",
              dataIndex: "lessonStatus",
              render: (value?: string) => labelOf(LESSON_STATUS_LABEL, value),
            },
            {
              title: "调整状态",
              dataIndex: "status",
              render: (value?: string) => (
                <Tag color={value === "RESOLVED" ? "default" : "orange"}>
                  {labelOf(ADJUSTMENT_STATUS_LABEL, value)}
                </Tag>
              ),
            },
            {
              title: "处理信息",
              key: "resolution",
              render: (_: unknown, adjustment: AdjustmentView) =>
                adjustment.status === "RESOLVED"
                  ? [adjustment.resolvedAt, adjustment.resolveNote]
                      .filter(Boolean)
                      .join(" · ") || "已解除"
                  : "—",
            },
            {
              title: "操作",
              key: "actions",
              width: 90,
              render: (_: unknown, adjustment: AdjustmentView) =>
                canMaintain && adjustment.status === "OPEN" ? (
                  <Button
                    size="small"
                    disabled={adjustment.version == null}
                    onClick={() => openResolve(adjustment)}
                  >
                    处理
                  </Button>
                ) : null,
            },
          ]}
          locale={{
            emptyText:
              status === "RESOLVED"
                ? "暂无已解除的待调整记录"
                : "暂无待调整课次",
          }}
        />
      )}
      {!adjustments.isError && !adjustments.isPending ? (
        <Space wrap style={{ marginTop: 12 }}>
          <Typography.Text type="secondary">
            第 {currentPage + 1} 页 · 每页 {pageSize} 条 · 共 {total} 条
          </Typography.Text>
          <Button
            size="small"
            disabled={adjustments.isFetching || currentPage <= 0}
            onClick={() => setPage(Math.max(0, currentPage - 1))}
          >
            上一页
          </Button>
          <Button
            size="small"
            disabled={adjustments.isFetching || !hasNext}
            onClick={() => setPage(currentPage + 1)}
          >
            下一页
          </Button>
        </Space>
      ) : null}
      <Modal
        title="处理待调整课次"
        open={Boolean(selected) && canMaintain}
        okText="确认解除"
        cancelText="返回"
        confirmLoading={busy}
        mask={{ closable: !busy }}
        onOk={() => void submitResolve()}
        onCancel={() => {
          if (busy) return;
          setSelected(null);
          setNote("");
          setResolveError("");
        }}
      >
        {selected ? (
          <>
            <Typography.Paragraph>
              {selected.lessonDate} {selected.startsAt}-{selected.endsAt} ·{" "}
              {selected.className} · {selected.roomName}
            </Typography.Paragraph>
            <Typography.Paragraph type="secondary">
              {labelOf(REASON_LABEL, selected.reason)} ·{" "}
              {labelOf(SOURCE_LABEL, selected.source)}
              {selected.detail ? ` · ${selected.detail}` : ""}
            </Typography.Paragraph>
          </>
        ) : null}
        {resolveError ? (
          <Alert
            type="error"
            title={resolveError}
            showIcon
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Input
          aria-label="处理说明"
          maxLength={200}
          value={note}
          placeholder="可选处理说明，最多 200 字"
          onChange={(event) => setNote(event.target.value)}
        />
      </Modal>
    </>
  );
}
