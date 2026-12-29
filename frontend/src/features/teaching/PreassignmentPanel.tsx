import { toLocalInput } from "../../shared/businessTime";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { api, csrf, SessionExpired } from "../../shared/http";
import { businessError } from "../shared/commercial";
import { newRequestId } from "../../shared/ids";
import { LoadingBlock } from "../../shared/ui/Page";
import type { components } from "../../shared/generated/api";

type PreassignmentView = components["schemas"]["PreassignmentView"];
type ClassView = components["schemas"]["ClassView"];

const STATUS_LABEL: Record<string, string> = {
  PENDING: "待审核",
  CONFIRMED: "已入班",
  CANCELED: "已撤销",
};

/**
 * 报名详情的预进班卡片：先登记待审核的预进班，可撤销；确认时在同一次请求里正式入班。
 *
 * 预进班只登记意向，不占名额；容量与付款门槛在确认入班时由服务端统一校验。
 */
export function PreassignmentPanel({
  enrollmentId,
  schoolId,
  canMaintain,
  onUnauthorized,
}: {
  enrollmentId: string;
  schoolId: string;
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [classId, setClassId] = useState<string>();
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const list = useQuery({
    queryKey: ["preassignments", enrollmentId],
    queryFn: async ({ signal }): Promise<PreassignmentView[]> => {
      const { data, response } = await api.GET("/api/teaching/preassignments", {
        params: { query: { enrollmentId, page: 0, size: 20 }, signal },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取预进班记录");
      return data.items ?? [];
    },
  });

  const classes = useQuery({
    queryKey: ["teaching-classes-for-preassignment", schoolId],
    enabled: canMaintain && !!schoolId,
    queryFn: async ({ signal }): Promise<ClassView[]> => {
      const { data, response } = await api.GET("/api/teaching/classes", {
        params: { query: { schoolId }, signal },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取班级列表");
      return data;
    },
  });

  const after = () => {
    setError("");
    void list.refetch();
    void queryClient.invalidateQueries({
      queryKey: ["enrollment", enrollmentId],
    });
  };

  const register = async () => {
    if (!classId) {
      setError("请选择目标班级");
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      const { response, error: problem } = await api.POST(
        "/api/teaching/preassignments",
        {
          headers,
          body: {
            requestId: newRequestId(),
            enrollmentId,
            classId,
            note: note.trim() === "" ? undefined : note.trim(),
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok)
        throw new Error(businessError(problem, "预进班登记未完成"));
      setClassId(undefined);
      setNote("");
      after();
    } catch (failure) {
      if (failure instanceof SessionExpired) return onUnauthorized();
      setError(failure instanceof Error ? failure.message : "预进班登记未完成");
    } finally {
      setBusy(false);
    }
  };

  const act = async (row: PreassignmentView, action: "cancel" | "confirm") => {
    setBusy(true);
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      const { response, error: problem } =
        action === "cancel"
          ? await api.POST("/api/teaching/preassignments/{id}/cancel", {
              headers,
              params: { path: { id: row.id! } },
              body: { requestId: newRequestId(), expectedVersion: row.version },
            })
          : await api.POST("/api/teaching/preassignments/{id}/confirm", {
              headers,
              params: { path: { id: row.id! } },
              body: { requestId: newRequestId(), expectedVersion: row.version },
            });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok)
        throw new Error(
          businessError(
            problem,
            action === "cancel" ? "撤销预进班未完成" : "确认预进班未完成",
          ),
        );
      after();
    } catch (failure) {
      if (failure instanceof SessionExpired) return onUnauthorized();
      setError(failure instanceof Error ? failure.message : "预进班操作未完成");
    } finally {
      setBusy(false);
    }
  };

  const columns: ColumnsType<PreassignmentView> = [
    { title: "目标班级", dataIndex: "className" },
    {
      title: "状态",
      dataIndex: "status",
      render: (value: string) => (
        <Tag
          color={
            value === "PENDING"
              ? "blue"
              : value === "CONFIRMED"
                ? "green"
                : "default"
          }
        >
          {STATUS_LABEL[value] ?? value}
        </Tag>
      ),
    },
    {
      title: "备注",
      dataIndex: "note",
      render: (value?: string) => value || "—",
    },
    {
      title: "登记时间",
      dataIndex: "createdAt",
      render: (value: string) => toLocalInput(value).replace("T", " "),
    },
    {
      title: "操作",
      render: (_: unknown, row) =>
        canMaintain && row.status === "PENDING" ? (
          <Space>
            <Button
              size="small"
              disabled={busy}
              onClick={() => void act(row, "confirm")}
            >
              确认入班
            </Button>
            <Button
              size="small"
              danger
              disabled={busy}
              onClick={() => void act(row, "cancel")}
            >
              撤销
            </Button>
          </Space>
        ) : null,
    },
  ];

  return (
    <Space orientation="vertical" size={12} style={{ width: "100%" }}>
      {canMaintain ? (
        <Space.Compact style={{ width: "100%" }}>
          <Select
            aria-label="预进班目标班级"
            style={{ minWidth: 240 }}
            value={classId}
            placeholder="选择目标班级"
            loading={classes.isPending}
            options={(classes.data ?? [])
              .filter(
                (item) => item.status === "ACTIVE" || item.status === "STARTED",
              )
              .map((item) => ({ value: item.id!, label: item.name ?? "" }))}
            onChange={(value) => setClassId(value)}
          />
          <Input
            aria-label="预进班备注"
            placeholder="备注（可选，最多 200 字）"
            maxLength={200}
            value={note}
            onChange={(event) => setNote(event.target.value)}
          />
          <Button type="primary" loading={busy} onClick={() => void register()}>
            登记预进班
          </Button>
        </Space.Compact>
      ) : (
        <Typography.Text type="secondary">
          当前账号没有预进班维护权限，只能查看已有的预进班登记。
        </Typography.Text>
      )}
      {list.isPending ? (
        <LoadingBlock>正在读取预进班记录…</LoadingBlock>
      ) : (
        <Table
          rowKey={(row) => row.id!}
          size="small"
          pagination={false}
          dataSource={list.data ?? []}
          columns={columns}
          locale={{ emptyText: "该报名还没有预进班登记" }}
        />
      )}
      {list.error ? (
        <Alert type="error" showIcon message={list.error.message} />
      ) : null}
      {error ? <Alert type="error" showIcon message={error} /> : null}
    </Space>
  );
}
