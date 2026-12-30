import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Descriptions,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { api, csrfHeaders } from "../../shared/http";
import { LoadingBlock, StateBlock } from "../../shared/ui/Page";
import { businessError } from "../shared/commercial";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";

type ClassView = components["schemas"]["ClassView"];
type ClassMergePreview = components["schemas"]["ClassMergePreview"];
type MergeLesson = components["schemas"]["MergeLessonView"];
type ClassMergeResult = components["schemas"]["ClassMergeResult"];

const MERGEABLE = new Set(["ACTIVE", "STARTED"]);

/** 阻断原因的中文说明：预览与提交都按同一组动作码返回。 */
const BLOCKER_TEXT: Record<string, string> = {
  CLASS_MERGE_SAME_CLASS: "源班与目标班不能是同一个班。",
  CLASS_MERGE_SCHOOL_MISMATCH: "源班与目标班须属于同一所学校。",
  CLASS_MERGE_SOURCE_STATUS: "源班已结班或已取消，不能作为合并来源。",
  CLASS_MERGE_TARGET_STATUS:
    "目标班须处于进行中或已开课状态，已结班/已取消的班不能接收合并。",
  CLASS_MERGE_STUDENT_DUPLICATE:
    "源班有学员已在目标班，请先处理重复学员再合并。",
  CLASS_MERGE_CAPACITY: "目标班剩余容量不足以接收源班全部学员。",
};

/** 整班合并：先预览人数/容量/课次与阻断原因，确认后一次提交。 */
export function ClassMergeDialog({
  sourceClass,
  classes,
  onClose,
  onMerged,
  onUnauthorized,
}: {
  sourceClass: ClassView;
  classes: ClassView[];
  onClose: () => void;
  onMerged: (result: ClassMergeResult) => void;
  onUnauthorized: () => void;
}) {
  const [targetId, setTargetId] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState<ClassMergeResult>();
  // 同一次合并只用一个请求号：重复点击、网络重试都回放首次结果。
  const requestId = useRef(newRequestId());

  const targets = classes.filter(
    (item) => item.id !== sourceClass.id && MERGEABLE.has(item.status ?? ""),
  );

  const preview = useQuery({
    queryKey: ["class-merge-preview", sourceClass.id, targetId],
    enabled: !!targetId,
    queryFn: async ({ signal }): Promise<ClassMergePreview> => {
      const { data, response } = await api.GET(
        "/api/teaching/classes/{id}/merge-preview",
        {
          params: {
            path: { id: sourceClass.id! },
            query: { targetClassId: targetId! },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取合并预览");
      return data;
    },
  });

  const blocked = (preview.data?.blockers ?? []).length > 0;

  const merge = async () => {
    if (!targetId) return;
    setBusy(true);
    setError("");
    try {
      const {
        data,
        response,
        error: problem,
      } = await api.POST("/api/teaching/classes/{id}/merge", {
        params: { path: { id: sourceClass.id! } },
        headers: await csrfHeaders(),
        body: { requestId: requestId.current, targetClassId: targetId },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error(
          businessError(problem, "整班合并未完成，请核对预览后重试"),
        );
      setResult(data);
      onMerged(data);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "整班合并未完成");
    } finally {
      setBusy(false);
    }
  };

  const lessonColumns: ColumnsType<MergeLesson> = [
    { title: "日期", dataIndex: "lessonDate" },
    {
      title: "时间",
      dataIndex: "startsAt",
      render: (value: string, row) => `${value}-${row.endsAt}`,
    },
    { title: "教师", dataIndex: "teacherName" },
    { title: "主题", dataIndex: "topic" },
    {
      title: "状态",
      dataIndex: "status",
      render: (value: string) => (
        <Tag>{value === "DRAFT" ? "草稿" : "已发布"}</Tag>
      ),
    },
  ];

  return (
    <Modal
      open
      width={880}
      title={`整班合并：${sourceClass.name ?? "源班"}`}
      onCancel={onClose}
      footer={
        <Space>
          <Button onClick={onClose}>取消</Button>
          <Button
            type="primary"
            danger
            disabled={!preview.data || blocked || !!result}
            loading={busy}
            onClick={() => void merge()}
          >
            确认合并
          </Button>
        </Space>
      }
    >
      <Space direction="vertical" size={16} style={{ width: "100%" }}>
        <div>
          <Typography.Text type="secondary">目标班级</Typography.Text>
          <Select
            aria-label="目标班级"
            style={{ width: "100%", marginTop: 4 }}
            value={targetId}
            placeholder="选择接收学员与未来课次的目标班"
            options={targets.map((item) => ({
              value: item.id!,
              label: `${item.name}（在班 ${item.memberCount ?? 0}／名额 ${item.capacity ?? "不限"}）`,
            }))}
            onChange={(value) => {
              setResult(undefined);
              setError("");
              setTargetId(value);
            }}
          />
        </div>
        {!targetId ? (
          <Typography.Text type="secondary">
            请选择同校目标班，合并前请核对名额、学员和未来课次。
          </Typography.Text>
        ) : null}
        {preview.isPending && targetId ? (
          <LoadingBlock>正在核对目标班容量与课次…</LoadingBlock>
        ) : null}
        {preview.error ? (
          <StateBlock
            title="合并预览加载失败"
            hint={preview.error.message}
            action={
              <Button onClick={() => void preview.refetch()}>重试</Button>
            }
          />
        ) : null}
        {preview.data ? (
          <>
            <Descriptions size="small" bordered column={2}>
              <Descriptions.Item label="源班">
                {preview.data.sourceName}（在班{" "}
                {preview.data.sourceMemberCount ?? 0}）
              </Descriptions.Item>
              <Descriptions.Item label="目标班">
                {preview.data.targetName}（在班{" "}
                {preview.data.targetMemberCount ?? 0}）
              </Descriptions.Item>
              <Descriptions.Item label="目标剩余容量">
                {preview.data.targetRemainingCapacity == null
                  ? "不限"
                  : preview.data.targetRemainingCapacity}
              </Descriptions.Item>
              <Descriptions.Item label="可迁移学员">
                {preview.data.migratableMemberCount ?? 0}
              </Descriptions.Item>
              <Descriptions.Item label="未消课时合计">
                {preview.data.unconsumedHours ?? "0"}
              </Descriptions.Item>
              <Descriptions.Item label="可迁移未来课次">
                {preview.data.migratableLessonCount ?? 0}
                {preview.data.futureLessonCount != null &&
                preview.data.futureLessonCount !==
                  preview.data.migratableLessonCount
                  ? `（未来课次共 ${preview.data.futureLessonCount}）`
                  : ""}
              </Descriptions.Item>
            </Descriptions>
            {(preview.data.blockers ?? []).length > 0 ? (
              <Alert
                type="error"
                showIcon
                message="当前不能合并"
                description={
                  <ul style={{ margin: 0, paddingLeft: 20 }}>
                    {(preview.data.blockers ?? []).map((code) => (
                      <li key={code}>{BLOCKER_TEXT[code] ?? code}</li>
                    ))}
                  </ul>
                }
              />
            ) : (
              <Alert
                type="warning"
                showIcon
                message="合并后源班将结班"
                description="源班在班学员与未来未上课次会迁到目标班，历史课次留在源班；操作不可撤销，请确认预览数字。"
              />
            )}
            {(preview.data.futureLessons ?? []).length > 0 ? (
              <Table
                rowKey={(row) => row.id!}
                size="small"
                pagination={false}
                dataSource={preview.data.futureLessons}
                columns={lessonColumns}
                title={() =>
                  `未来待迁课次（最多列 20 条，共 ${preview.data.futureLessonCount ?? 0} 条）`
                }
              />
            ) : null}
          </>
        ) : null}
        {error ? <Alert type="error" showIcon message={error} /> : null}
        {result ? (
          <Alert
            type="success"
            showIcon
            message="合并完成"
            description={`已迁移学员 ${result.migratedMembers ?? 0} 人、课次 ${result.migratedLessons ?? 0} 节；源班状态 ${result.sourceStatus}。`}
          />
        ) : null}
      </Space>
    </Modal>
  );
}
