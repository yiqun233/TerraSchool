import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Input,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import type { components } from "../../shared/generated/api";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { checked, errorMessage } from "../shared/commercial";
import type { LessonView } from "./teachingTypes";

type ContentView = components["schemas"]["LessonContentView"];

/**
 * 课次课堂内容：草稿只在维护方可见，发布后学员/家长可见；每次发布留一条版本记录。
 *
 * 课次备注走课次自身的备注接口，与课堂内容互不覆盖。
 */
export function LessonContentDrawer({
  lesson,
  canMaintain,
  onClose,
  onError,
  onUnauthorized,
}: {
  lesson: LessonView;
  canMaintain: boolean;
  onClose: () => void;
  onError: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [title, setTitle] = useState<string>();
  const [body, setBody] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [preview, setPreview] = useState<ContentView | null>(null);
  const current = useQuery({
    queryKey: ["lesson-content", lesson.id],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/lessons/{id}/content", {
          params: { path: { id: lesson.id! } },
          signal,
        }),
        "无法读取课堂内容。",
      ),
  });
  const history = useQuery({
    queryKey: ["lesson-content-history", lesson.id],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/lessons/{id}/content/history", {
          params: { path: { id: lesson.id! } },
          signal,
        }),
        "无法读取课堂内容版本。",
      ),
  });
  const draft = current.data ?? null;
  const shownTitle = title ?? draft?.title ?? "";
  const shownBody = body ?? draft?.body ?? "";

  async function save() {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.PUT("/api/teaching/lessons/{id}/content", {
          params: { path: { id: lesson.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            expectedVersion: draft?.version ?? undefined,
            title: shownTitle,
            body: shownBody,
          },
        }),
        "保存课堂内容失败。",
      );
      setTitle(undefined);
      setBody(undefined);
      await queryClient.invalidateQueries({
        queryKey: ["lesson-content", lesson.id],
      });
      await queryClient.invalidateQueries({
        queryKey: ["lesson-content-history", lesson.id],
      });
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
      onError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function publish() {
    if (!draft) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/teaching/content/{versionId}/publish", {
          params: { path: { versionId: draft.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId: newRequestId(), expectedVersion: draft.version },
        }),
        "发布课堂内容失败。",
      );
      await queryClient.invalidateQueries({
        queryKey: ["lesson-content", lesson.id],
      });
      await queryClient.invalidateQueries({
        queryKey: ["lesson-content-history", lesson.id],
      });
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
      onError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Drawer
      title={`课堂内容 · ${lesson.lessonDate} ${lesson.topic ?? ""}`}
      open
      size="large"
      onClose={onClose}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Descriptions
        size="small"
        column={2}
        items={[
          {
            key: "status",
            label: "当前状态",
            children: draft
              ? draft.status === "PUBLISHED"
                ? "已发布"
                : "草稿"
              : "尚无内容",
          },
          {
            key: "version",
            label: "版本号",
            children: draft ? draft.versionNo : "—",
          },
          {
            key: "publisher",
            label: "发布人",
            children: draft?.publishedBy ?? "—",
          },
          {
            key: "publishedAt",
            label: "发布时间",
            children: draft?.publishedAt ?? "—",
          },
        ]}
      />
      {canMaintain ? (
        <Space orientation="vertical" style={{ width: "100%", marginTop: 12 }}>
          <Typography.Text>标题</Typography.Text>
          <Input
            aria-label="课堂内容标题"
            maxLength={200}
            value={shownTitle}
            onChange={(event) => setTitle(event.target.value)}
          />
          <Typography.Text>正文</Typography.Text>
          <Input.TextArea
            aria-label="课堂内容正文"
            rows={6}
            value={shownBody}
            onChange={(event) => setBody(event.target.value)}
          />
          <Space>
            <Button onClick={() => void save()} loading={busy}>
              保存草稿
            </Button>
            <Button
              type="primary"
              disabled={!draft || draft.status === "PUBLISHED"}
              onClick={() => void publish()}
              loading={busy}
            >
              发布
            </Button>
            <Typography.Text type="secondary">
              发布后学员可在本人课表查看，草稿不对学员开放。
            </Typography.Text>
          </Space>
        </Space>
      ) : (
        <Typography.Paragraph style={{ marginTop: 12 }}>
          {draft?.body ?? "该课次还没有发布的课堂内容。"}
        </Typography.Paragraph>
      )}
      <Typography.Title level={5}>版本记录</Typography.Title>
      <Table<ContentView>
        rowKey="id"
        size="small"
        loading={history.isPending}
        dataSource={history.data ?? []}
        pagination={false}
        columns={[
          {
            title: "版本",
            dataIndex: "versionNo",
            render: (value: number, row: ContentView) =>
              row.status === "DRAFT" ? <Tag>草稿</Tag> : `第 ${value} 版`,
          },
          { title: "标题", dataIndex: "title" },
          {
            title: "状态",
            dataIndex: "status",
            render: (value: string) =>
              value === "PUBLISHED"
                ? "已发布"
                : value === "DRAFT"
                  ? "草稿"
                  : value,
          },
          { title: "发布时间", dataIndex: "publishedAt" },
          {
            title: "操作",
            render: (_: unknown, row: ContentView) => (
              <Button size="small" onClick={() => setPreview(row)}>
                查看
              </Button>
            ),
          },
        ]}
        locale={{ emptyText: "还没有保存过内容" }}
      />
      <Drawer
        title={
          preview
            ? `第 ${preview.versionNo} 版 · ${preview.title ?? ""}`
            : "版本"
        }
        open={!!preview}
        onClose={() => setPreview(null)}
      >
        <Typography.Paragraph style={{ whiteSpace: "pre-wrap" }}>
          {preview?.body}
        </Typography.Paragraph>
      </Drawer>
    </Drawer>
  );
}
