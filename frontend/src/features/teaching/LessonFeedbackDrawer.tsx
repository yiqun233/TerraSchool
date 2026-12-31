import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  Drawer,
  Input,
  Select,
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

type FeedbackView = components["schemas"]["FeedbackView"];

const KIND: Record<string, string> = {
  LESSON: "授课反馈",
  CLOSING: "结课反馈",
};
const VISIBILITY: Record<string, string> = {
  CLASS: "按分班范围",
  SCHOOL: "全校教务",
};

/**
 * 课次反馈：授课反馈按课次登记，结课反馈可按课次或按班级登记；模板内置，登记即生效。
 *
 * 可见范围只有两档；顾问凭 FEEDBACK_READ 按分班范围查阅，不做多级审核。
 */
export function LessonFeedbackDrawer({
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
  const [kind, setKind] = useState("LESSON");
  const [template, setTemplate] = useState<string>("STANDARD");
  const [content, setContent] = useState("");
  const [visibility, setVisibility] = useState("CLASS");
  const [linkLesson, setLinkLesson] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const templates = useQuery({
    queryKey: ["feedback-templates"],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/feedback-templates", { signal }),
        "无法读取反馈模板。",
      ),
  });
  const feedbacks = useQuery({
    queryKey: ["lesson-feedbacks", lesson.classId],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/lesson-feedbacks", {
          params: { query: { classId: lesson.classId! } },
          signal,
        }),
        "无法读取反馈。",
      ),
  });
  const options = (templates.data ?? [])
    .filter((item) => item.kind === kind)
    .map((item) => ({
      value: item.code!,
      label: item.label ?? item.code!,
    }));

  async function submit() {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/teaching/lesson-feedbacks", {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            classId: lesson.classId!,
            lessonId: linkLesson ? lesson.id : undefined,
            teacherId: undefined,
            kind,
            template,
            content,
            visibility,
          },
        }),
        "登记反馈失败。",
      );
      setContent("");
      await queryClient.invalidateQueries({
        queryKey: ["lesson-feedbacks", lesson.classId],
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
      title={`反馈 · ${lesson.lessonDate} ${lesson.topic ?? ""}`}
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
      {canMaintain ? (
        <Space
          orientation="vertical"
          style={{ width: "100%", marginBottom: 16 }}
        >
          <Typography.Title level={5} style={{ margin: 0 }}>
            登记反馈
          </Typography.Title>
          <Space wrap>
            <Select
              aria-label="反馈类型"
              value={kind}
              onChange={(value) => {
                setKind(value);
                setTemplate("STANDARD");
              }}
              options={Object.entries(KIND).map(([value, label]) => ({
                value,
                label,
              }))}
              style={{ width: 160 }}
            />
            <Select
              aria-label="反馈模板"
              value={template}
              onChange={setTemplate}
              options={
                options.length
                  ? options
                  : [{ value: "STANDARD", label: "课堂表现" }]
              }
              style={{ width: 180 }}
            />
            <Select
              aria-label="可见范围"
              value={visibility}
              onChange={setVisibility}
              options={Object.entries(VISIBILITY).map(([value, label]) => ({
                value,
                label,
              }))}
              style={{ width: 180 }}
            />
            <Checkbox
              checked={linkLesson}
              disabled={kind === "LESSON"}
              onChange={(event) => setLinkLesson(event.target.checked)}
            >
              关联本课次
            </Checkbox>
          </Space>
          <Input.TextArea
            aria-label="反馈内容"
            rows={4}
            maxLength={4000}
            placeholder="反馈内容"
            value={content}
            onChange={(event) => setContent(event.target.value)}
          />
          <Space>
            <Button
              type="primary"
              loading={busy}
              disabled={!content.trim()}
              onClick={() => void submit()}
            >
              登记
            </Button>
            <Typography.Text type="secondary">
              授课反馈按课次只能记一次；结课反馈可只按班级登记。
            </Typography.Text>
          </Space>
        </Space>
      ) : null}
      <Table<FeedbackView>
        rowKey="id"
        size="small"
        loading={feedbacks.isPending}
        dataSource={feedbacks.data ?? []}
        pagination={false}
        locale={{ emptyText: "本班还没有反馈" }}
        columns={[
          {
            title: "类型",
            dataIndex: "kind",
            render: (value: string) => <Tag>{KIND[value] ?? value}</Tag>,
          },
          {
            title: "模板",
            dataIndex: "template",
            render: (value: string, row: FeedbackView) =>
              templates.data?.find(
                (t) => t.kind === row.kind && t.code === value,
              )?.label ?? value,
          },
          { title: "内容", dataIndex: "content" },
          {
            title: "课次",
            dataIndex: "lessonDate",
            render: (value: string) => value ?? "按班级",
          },
          {
            title: "教师",
            dataIndex: "teacherName",
            render: (value: string) => value ?? "—",
          },
          {
            title: "可见范围",
            dataIndex: "visibility",
            render: (value: string) => VISIBILITY[value] ?? value,
          },
          { title: "登记时间", dataIndex: "createdAt" },
        ]}
      />
    </Drawer>
  );
}
