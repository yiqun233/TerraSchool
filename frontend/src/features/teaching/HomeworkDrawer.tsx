import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Drawer,
  Input,
  InputNumber,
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

type HomeworkView = components["schemas"]["HomeworkView"];
type SubmissionView = components["schemas"]["SubmissionView"];

const SUBMISSION_STATUS: Record<string, string> = {
  SUBMITTED: "待批改",
  GRADED: "已批改",
  RETURNED: "已退回",
};

/**
 * 课次/班级作业：布置 → 学员提交 → 教师批改或退回重交。
 *
 * 逾期提交只打「逾期」标记，不阻断；同一作业每名学员只保留一条提交，退回后在原记录上重交。
 * 学员提交入口在学员门户，教务这里负责布置与批改。
 */
export function HomeworkDrawer({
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
  const [title, setTitle] = useState("");
  const [requirement, setRequirement] = useState("");
  const [dueAt, setDueAt] = useState("");
  const [selected, setSelected] = useState<HomeworkView | null>(null);
  const [target, setTarget] = useState<SubmissionView | null>(null);
  const [score, setScore] = useState<number | null>(null);
  const [comment, setComment] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const homeworks = useQuery({
    queryKey: ["homeworks", lesson.classId],
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/homeworks", {
          params: { query: { classId: lesson.classId! } },
          signal,
        }),
        "无法读取作业列表。",
      ),
  });
  const submissions = useQuery({
    queryKey: ["homework-submissions", selected?.id],
    enabled: !!selected,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/teaching/homeworks/{id}/submissions", {
          params: { path: { id: selected!.id! } },
          signal,
        }),
        "无法读取提交记录。",
      ),
  });

  async function createHomework() {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/teaching/homeworks", {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            classId: lesson.classId!,
            lessonId: lesson.id,
            title,
            requirement,
            dueAt: dueAt || undefined,
          },
        }),
        "布置作业失败。",
      );
      setTitle("");
      setRequirement("");
      setDueAt("");
      await queryClient.invalidateQueries({
        queryKey: ["homeworks", lesson.classId],
      });
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
      onError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function review(returnSubmission: boolean) {
    if (!selected || !target) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const body = {
        requestId: newRequestId(),
        expectedVersion: target.version,
        score: returnSubmission ? undefined : (score ?? undefined),
        comment: comment || undefined,
      };
      if (returnSubmission) {
        checked(
          await api.POST("/api/teaching/submissions/{id}/return", {
            params: { path: { id: target.id! } },
            headers: { [token.headerName!]: token.token! },
            body,
          }),
          "退回作业失败。",
        );
      } else {
        checked(
          await api.POST("/api/teaching/submissions/{id}/grade", {
            params: { path: { id: target.id! } },
            headers: { [token.headerName!]: token.token! },
            body,
          }),
          "批改作业失败。",
        );
      }
      setScore(null);
      setComment("");
      setTarget(null);
      await queryClient.invalidateQueries({
        queryKey: ["homework-submissions", selected.id],
      });
      await queryClient.invalidateQueries({
        queryKey: ["homeworks", lesson.classId],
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
      title={`作业 · ${lesson.lessonDate} ${lesson.topic ?? ""}`}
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
            布置作业
          </Typography.Title>
          <Input
            aria-label="作业标题"
            placeholder="标题"
            maxLength={100}
            value={title}
            onChange={(event) => setTitle(event.target.value)}
          />
          <Input.TextArea
            aria-label="作业要求"
            placeholder="要求"
            rows={3}
            value={requirement}
            onChange={(event) => setRequirement(event.target.value)}
          />
          <Space>
            <Input
              aria-label="作业截止时间"
              type="datetime-local"
              value={dueAt}
              onChange={(event) => setDueAt(event.target.value)}
              style={{ width: 220 }}
            />
            <Button
              type="primary"
              loading={busy}
              disabled={!title.trim() || !requirement.trim()}
              onClick={() => void createHomework()}
            >
              布置
            </Button>
            <Typography.Text type="secondary">
              截止时间可留空；逾期提交照常接收，只标「逾期」。
            </Typography.Text>
          </Space>
        </Space>
      ) : null}
      <Table<HomeworkView>
        rowKey="id"
        size="small"
        loading={homeworks.isPending}
        dataSource={homeworks.data ?? []}
        pagination={false}
        locale={{ emptyText: "本班还没有作业" }}
        columns={[
          { title: "标题", dataIndex: "title" },
          {
            title: "截止",
            dataIndex: "dueAt",
            render: (value: string) => value ?? "不限",
          },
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
          { title: "提交数", dataIndex: "submissions" },
          {
            title: "操作",
            render: (_: unknown, row: HomeworkView) => (
              <Button size="small" onClick={() => setSelected(row)}>
                查看提交
              </Button>
            ),
          },
        ]}
      />
      {selected ? (
        <>
          <Typography.Title level={5} style={{ marginTop: 16 }}>
            {`提交记录 · ${selected.title ?? ""}`}
          </Typography.Title>
          <Table<SubmissionView>
            rowKey="id"
            size="small"
            loading={submissions.isPending}
            dataSource={submissions.data ?? []}
            pagination={false}
            locale={{ emptyText: "还没有学员提交" }}
            columns={[
              { title: "学员", dataIndex: "studentName" },
              { title: "内容", dataIndex: "content" },
              { title: "提交时间", dataIndex: "submittedAt" },
              {
                title: "状态",
                dataIndex: "status",
                render: (value: string) => SUBMISSION_STATUS[value] ?? value,
              },
              {
                title: "逾期",
                dataIndex: "late",
                render: (value: boolean) =>
                  value ? <Tag color="orange">逾期</Tag> : "—",
              },
              { title: "评分", dataIndex: "score" },
              { title: "评语", dataIndex: "comment" },
              {
                title: "操作",
                render: (_: unknown, row: SubmissionView) =>
                  canMaintain && row.status === "SUBMITTED" ? (
                    <Button size="small" onClick={() => setTarget(row)}>
                      批改
                    </Button>
                  ) : null,
              },
            ]}
          />
          {target ? (
            <Space
              orientation="vertical"
              style={{ width: "100%", marginTop: 12 }}
            >
              <Typography.Text>{`批改 ${target.studentName ?? ""}`}</Typography.Text>
              <Space wrap>
                <InputNumber
                  aria-label="评分"
                  min={0}
                  max={100}
                  value={score}
                  onChange={(value) => setScore(value)}
                  placeholder="评分"
                />
                <Input
                  aria-label="评语"
                  placeholder="评语（退回时必填）"
                  maxLength={500}
                  value={comment}
                  onChange={(event) => setComment(event.target.value)}
                  style={{ width: 320 }}
                />
                <Button
                  type="primary"
                  loading={busy}
                  disabled={score === null}
                  onClick={() => void review(false)}
                >
                  批改
                </Button>
                <Button
                  danger
                  loading={busy}
                  disabled={!comment.trim()}
                  onClick={() => void review(true)}
                >
                  退回重交
                </Button>
                <Button
                  onClick={() => {
                    setTarget(null);
                    setScore(null);
                    setComment("");
                  }}
                >
                  取消
                </Button>
              </Space>
            </Space>
          ) : null}
        </>
      ) : null}
    </Drawer>
  );
}
