import { toLocalInput } from "../../shared/businessTime";
import { QueryContent } from "../../shared/ui/Page";
import { useSchoolId } from "../../app/school";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Button,
  Descriptions,
  Drawer,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Select,
  Space,
  Statistic,
  Table,
  Tag,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { useState } from "react";
import { useSession } from "../../app/session";
import { newRequestId } from "../../shared/ids";
import { Panel } from "../../shared/ui/Page";
import {
  EXAM_RESULT_STATUSES,
  EXAM_STATUS_LABELS,
  PARTICIPANT_STATUS_LABELS,
  createExam,
  getExam,
  listExams,
  publishExam,
  publishExamResults,
  recordExamResult,
  updateExam,
  type ExamParticipantView,
  type ExamView,
} from "./serviceRecordsClient";
import {
  ClassSelect,
  PanelError,
  SchoolSelect,
  StudentMultiSelect,
  dateTimeText,
  errorText,
  useUnauthorizedEffect,
  type PanelProps,
} from "./ServiceRecordForms";

interface ExamFormValues {
  name: string;
  subject: string;
  fullScore: number;
  passScore: number;
  examAt: string;
  classIds?: string[];
  studentIds?: string[];
}

interface ResultFormValues {
  status: string;
  score?: number;
  comment?: string;
}

export function ExamPanel({
  onUnauthorized,
  fixedSchoolId,
  fixedStudentId,
  fixedClassId,
  compact,
}: PanelProps) {
  const permissions = useSession().permissions;
  const canMaintain = !!permissions?.grantedActions?.includes("EXAM_MAINTAIN");
  const canPublish = !!permissions?.grantedActions?.includes(
    "EXAM_RESULT_PUBLISH",
  );
  const queryClient = useQueryClient();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId(fixedSchoolId);
  const [statusFilter, setStatusFilter] = useState<string | undefined>();
  const [page, setPage] = useState(0);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [editorOpen, setEditorOpen] = useState(false);
  const [editing, setEditing] = useState<ExamView | undefined>();
  const [detailId, setDetailId] = useState<string | undefined>();
  const [resultTarget, setResultTarget] = useState<
    ExamParticipantView | undefined
  >();
  const [form] = Form.useForm<ExamFormValues>();
  const [resultForm] = Form.useForm<ResultFormValues>();
  const resultStatus = Form.useWatch("status", resultForm);

  const list = useQuery({
    queryKey: ["service-exams", schoolId, statusFilter, page],
    retry: false,
    queryFn: () =>
      listExams({ schoolId, status: statusFilter, page, size: 20 }),
  });
  useUnauthorizedEffect(list.error, onUnauthorized);

  const detail = useQuery({
    queryKey: ["service-exam-detail", detailId],
    enabled: !!detailId,
    retry: false,
    queryFn: () => getExam(detailId ?? ""),
  });

  function openCreate() {
    setEditing(undefined);
    form.resetFields();
    form.setFieldsValue({
      fullScore: 100,
      passScore: 60,
      classIds: fixedClassId ? [fixedClassId] : undefined,
      studentIds: fixedStudentId ? [fixedStudentId] : undefined,
    });
    setMessage("");
    setEditorOpen(true);
  }

  function openEdit(row: ExamView) {
    setEditing(row);
    form.resetFields();
    form.setFieldsValue({
      name: row.name,
      subject: row.subject,
      fullScore: row.fullScore,
      passScore: row.passScore,
      examAt: row.examAt ? toLocalInput(row.examAt) : "",
      classIds: row.classIds,
      studentIds: undefined,
    });
    setMessage("");
    setEditorOpen(true);
  }

  async function save() {
    const values = await form.validateFields().catch(() => undefined);
    if (!values) return;
    if (!schoolId) {
      setMessage("请先选择学校");
      return;
    }
    if (!(values.classIds?.length || values.studentIds?.length)) {
      setMessage("至少选择参与班级或学员");
      return;
    }
    setBusy(true);
    setMessage("");
    try {
      const body = {
        name: values.name.trim(),
        subject: values.subject.trim(),
        fullScore: Number(values.fullScore),
        passScore: Number(values.passScore),
        examAt: values.examAt,
        classIds: values.classIds ?? [],
        studentIds: values.studentIds ?? [],
      };
      if (editing) {
        await updateExam(editing.id, {
          expectedVersion: editing.version,
          ...body,
        });
      } else {
        await createExam({ requestId: newRequestId(), schoolId, ...body });
      }
      setEditorOpen(false);
      await queryClient.invalidateQueries({ queryKey: ["service-exams"] });
    } catch (error) {
      setMessage(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  async function publish(row: ExamView) {
    setMessage("");
    try {
      await publishExam(row.id, row.version);
      await queryClient.invalidateQueries({ queryKey: ["service-exams"] });
      await queryClient.invalidateQueries({
        queryKey: ["service-exam-detail"],
      });
    } catch (error) {
      setMessage(errorText(error));
    }
  }

  async function publishResults(row: ExamView) {
    setMessage("");
    try {
      await publishExamResults(row.id, row.version);
      await queryClient.invalidateQueries({
        queryKey: ["service-exam-detail", row.id],
      });
    } catch (error) {
      setMessage(errorText(error));
    }
  }

  function openResult(participant: ExamParticipantView) {
    setResultTarget(participant);
    resultForm.resetFields();
    resultForm.setFieldsValue({
      status:
        participant.status === "PENDING" ? "RECORDED" : participant.status,
      score: participant.score ?? undefined,
      comment: participant.comment ?? undefined,
    });
    setMessage("");
  }

  async function saveResult() {
    if (!detailId || !resultTarget) return;
    const values = await resultForm.validateFields().catch(() => undefined);
    if (!values) return;
    if (values.status === "RECORDED" && values.score === undefined) {
      setMessage("录入成绩必须填写得分");
      return;
    }
    setBusy(true);
    setMessage("");
    try {
      await recordExamResult(detailId, {
        requestId: newRequestId(),
        studentId: resultTarget.studentId,
        status: values.status,
        score: values.status === "RECORDED" ? Number(values.score) : undefined,
        comment: values.comment?.trim() || undefined,
        expectedVersion: resultTarget.version,
      });
      setResultTarget(undefined);
      await queryClient.invalidateQueries({
        queryKey: ["service-exam-detail", detailId],
      });
      await queryClient.invalidateQueries({ queryKey: ["service-exams"] });
    } catch (error) {
      setMessage(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  const columns: ColumnsType<ExamView> = [
    { title: "考试名称", dataIndex: "name", ellipsis: true },
    { title: "科目", dataIndex: "subject", width: 100 },
    {
      title: "考试时间",
      dataIndex: "examAt",
      width: 150,
      render: dateTimeText,
    },
    { title: "满分", dataIndex: "fullScore", width: 80 },
    { title: "及格线", dataIndex: "passScore", width: 80 },
    {
      title: "状态",
      dataIndex: "status",
      width: 110,
      render: (value: string) => (
        <Tag color={value === "PUBLISHED" ? "green" : "default"}>
          {EXAM_STATUS_LABELS[value] ?? value}
        </Tag>
      ),
    },
    {
      title: "成绩发布",
      dataIndex: "resultsPublishedAt",
      width: 120,
      render: (value: string | null) => (value ? "已发布" : "未发布"),
    },
    {
      title: "操作",
      key: "actions",
      width: 230,
      render: (_, row) => (
        <Space size={4} wrap>
          <Button type="link" size="small" onClick={() => setDetailId(row.id)}>
            查看成绩
          </Button>
          {canMaintain && row.status === "DRAFT" ? (
            <Button type="link" size="small" onClick={() => openEdit(row)}>
              编辑
            </Button>
          ) : null}
          {canMaintain && row.status === "DRAFT" ? (
            <Popconfirm
              title="发布后名单冻结，确认发布考试？"
              onConfirm={() => publish(row)}
            >
              <Button type="link" size="small">
                发布
              </Button>
            </Popconfirm>
          ) : null}
        </Space>
      ),
    },
  ];

  const [reportId, setReportId] = useState<string>();
  const report =
    detail.data?.exam.resultsPublishedAt &&
    !detail.isError &&
    detail.data.exam.id === detailId
      ? detail.data.participants.find((row) => row.studentId === reportId)
      : undefined;
  const participantColumns: ColumnsType<ExamParticipantView> = [
    { title: "学号", dataIndex: "studentNo", width: 110 },
    { title: "姓名", dataIndex: "studentName", width: 120 },
    {
      title: "班级",
      dataIndex: "className",
      width: 140,
      render: (value) => value ?? "—",
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 90,
      render: (value: string) => (
        <Tag
          color={
            value === "PENDING"
              ? "orange"
              : value === "ABSENT"
                ? "red"
                : "green"
          }
        >
          {PARTICIPANT_STATUS_LABELS[value] ?? value}
        </Tag>
      ),
    },
    {
      title: "得分",
      dataIndex: "score",
      width: 80,
      render: (value) => value ?? "—",
    },
    { title: "评语", dataIndex: "comment", ellipsis: true },
    ...(detail.data?.exam.resultsPublishedAt
      ? [
          {
            title: "成绩单",
            key: "report",
            width: 100,
            render: (_: unknown, row: ExamParticipantView) => (
              <Button
                type="link"
                size="small"
                onClick={() => setReportId(row.studentId)}
              >
                查看成绩单
              </Button>
            ),
          },
        ]
      : []),
    ...(canMaintain && detail.data?.exam.resultsPublishedAt == null
      ? [
          {
            title: "操作",
            key: "record",
            width: 90,
            render: (_: unknown, participant: ExamParticipantView) => (
              <Button
                type="link"
                size="small"
                onClick={() => openResult(participant)}
              >
                录入
              </Button>
            ),
          } as ColumnsType<ExamParticipantView>[number],
        ]
      : []),
  ];

  return (
    <Panel
      ariaLabel="考试与成绩"
      head={
        fixedClassId
          ? "本校考试与成绩（新建时默认选择本班）"
          : compact
            ? undefined
            : "考试与成绩"
      }
      headEnd={
        <Space wrap>
          {!fixedSchoolId
            ? !globalSchool && (
                <SchoolSelect
                  value={schoolId}
                  onChange={(value) => {
                    setSchoolId(value);
                    setPage(0);
                  }}
                />
              )
            : null}
          <Button
            type="primary"
            onClick={openCreate}
            disabled={!schoolId || !canMaintain}
          >
            新建考试
          </Button>
        </Space>
      }
      footer={
        !list.error && list.data ? (
          <Typography.Text type="secondary">
            共 {list.data.total} 场考试；成绩发布后，有查阅权限的教师可查分。
          </Typography.Text>
        ) : null
      }
    >
      <PanelError message={message} onClose={() => setMessage("")} />

      {!canMaintain ? (
        <Typography.Paragraph type="secondary">
          当前角色只能查阅已发布的成绩；如需组织考试或录分，请联系管理员开通权限。
        </Typography.Paragraph>
      ) : null}
      <Space wrap style={{ marginBottom: 12 }}>
        <Select
          aria-label="考试状态"
          allowClear
          placeholder="全部状态"
          value={statusFilter}
          onChange={(value) => {
            setStatusFilter(value);
            setPage(0);
          }}
          options={[
            { value: "DRAFT", label: "草稿" },
            { value: "PUBLISHED", label: "已发布" },
          ]}
          style={{ width: 130 }}
        />
      </Space>
      <QueryContent
        embedded
        error={list.error}
        loading={list.isLoading}
        onRetry={() => void list.refetch()}
      >
        <Table
          rowKey="id"
          size="small"
          columns={columns}
          dataSource={list.data?.items ?? []}
          scroll={{ x: 1000 }}
          locale={{ emptyText: "暂无考试" }}
          pagination={{
            current: page + 1,
            pageSize: 20,
            total: list.data?.total ?? 0,
            showSizeChanger: false,
            onChange: (next) => setPage(next - 1),
          }}
        />
      </QueryContent>

      <Modal
        title={editing ? "编辑考试" : "新建考试"}
        open={editorOpen}
        onCancel={() => setEditorOpen(false)}
        onOk={save}
        confirmLoading={busy}
        okText="保存草稿"
        destroyOnHidden
        width={680}
      >
        <Form form={form} layout="vertical">
          <Form.Item
            name="name"
            label="考试名称"
            rules={[{ required: true }, { max: 100 }]}
          >
            <Input maxLength={100} />
          </Form.Item>
          <Form.Item
            name="subject"
            label="科目"
            rules={[{ required: true }, { max: 50 }]}
          >
            <Input maxLength={50} />
          </Form.Item>
          <Space size={16} wrap>
            <Form.Item
              name="fullScore"
              label="满分"
              rules={[{ required: true }]}
            >
              <InputNumber min={0.01} precision={2} style={{ width: 140 }} />
            </Form.Item>
            <Form.Item
              name="passScore"
              label="及格线"
              rules={[{ required: true }]}
            >
              <InputNumber min={0} precision={2} style={{ width: 140 }} />
            </Form.Item>
          </Space>
          <Form.Item
            name="examAt"
            label="考试时间"
            rules={[{ required: true, message: "请选择考试时间" }]}
          >
            <Input type="datetime-local" />
          </Form.Item>
          <Form.Item name="classIds" label="参与班级（按在班学员生成名单）">
            <ClassSelect schoolId={schoolId} multiple />
          </Form.Item>
          <Form.Item name="studentIds" label="额外指定学员">
            <StudentMultiSelect schoolId={schoolId} />
          </Form.Item>
        </Form>
      </Modal>

      {report && detail.data && (
        <Modal
          title="个人成绩单"
          open
          onCancel={() => setReportId(undefined)}
          footer={<Button onClick={() => setReportId(undefined)}>关闭</Button>}
        >
          <Typography.Title level={4}>{detail.data.exam.name}</Typography.Title>
          <Descriptions bordered size="small" column={1}>
            <Descriptions.Item label="学员">
              {report.studentName}（{report.studentNo}）
            </Descriptions.Item>
            <Descriptions.Item label="班级">
              {report.className ?? "—"}
            </Descriptions.Item>
            <Descriptions.Item label="科目">
              {detail.data.exam.subject}
            </Descriptions.Item>
            <Descriptions.Item label="考试时间">
              {dateTimeText(detail.data.exam.examAt)}
            </Descriptions.Item>
            <Descriptions.Item label="成绩">
              {report.score == null
                ? PARTICIPANT_STATUS_LABELS[report.status]
                : report.score + " / " + detail.data.exam.fullScore}
            </Descriptions.Item>
            <Descriptions.Item label="及格线">
              {detail.data.exam.passScore}
            </Descriptions.Item>
            <Descriptions.Item label="评语">
              <span
                style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}
              >
                {report.comment || "—"}
              </span>
            </Descriptions.Item>
          </Descriptions>
        </Modal>
      )}
      <Drawer
        title={detail.data?.exam.name ?? "考试详情"}
        open={!!detailId}
        onClose={() => {
          setReportId(undefined);
          setDetailId(undefined);
        }}
        width={960}
        destroyOnHidden
        extra={
          detail.data?.exam ? (
            <Space>
              {canPublish &&
              detail.data.exam.status === "PUBLISHED" &&
              !detail.data.exam.resultsPublishedAt ? (
                <Popconfirm
                  title="发布后成绩对所有任课教师可查，确认发布？"
                  onConfirm={() => publishResults(detail.data!.exam)}
                >
                  <Button type="primary">发布成绩</Button>
                </Popconfirm>
              ) : null}
            </Space>
          ) : null
        }
      >
        <PanelError message={message} onClose={() => setMessage("")} />
        {detail.error ? (
          <PanelError
            message={errorText(detail.error)}
            onClose={() => undefined}
          />
        ) : null}
        {detail.data ? (
          <>
            <Descriptions size="small" column={3} style={{ marginBottom: 16 }}>
              <Descriptions.Item label="科目">
                {detail.data.exam.subject}
              </Descriptions.Item>
              <Descriptions.Item label="考试时间">
                {dateTimeText(detail.data.exam.examAt)}
              </Descriptions.Item>
              <Descriptions.Item label="状态">
                {EXAM_STATUS_LABELS[detail.data.exam.status] ??
                  detail.data.exam.status}
              </Descriptions.Item>
              <Descriptions.Item label="满分">
                {detail.data.exam.fullScore}
              </Descriptions.Item>
              <Descriptions.Item label="及格线">
                {detail.data.exam.passScore}
              </Descriptions.Item>
              <Descriptions.Item label="成绩发布">
                {detail.data.exam.resultsPublishedAt ? "已发布" : "未发布"}
              </Descriptions.Item>
            </Descriptions>
            {detail.data.stats ? (
              <Space size={24} wrap style={{ marginBottom: 16 }}>
                <Statistic
                  title="参考人数"
                  value={detail.data.stats.recorded}
                />
                <Statistic title="缺考" value={detail.data.stats.absent} />
                <Statistic title="待录入" value={detail.data.stats.pending} />
                <Statistic
                  title="平均分"
                  value={detail.data.stats.averageScore ?? "—"}
                />
                <Statistic
                  title="最高分"
                  value={detail.data.stats.highestScore ?? "—"}
                />
                <Statistic
                  title="最低分"
                  value={detail.data.stats.lowestScore ?? "—"}
                />
                <Statistic
                  title="及格率"
                  value={detail.data.stats.passRate ?? "—"}
                  suffix={detail.data.stats.passRate == null ? "" : "%"}
                />
              </Space>
            ) : (
              <Typography.Paragraph type="secondary">
                成绩尚未发布，暂不能查看名单与统计。
              </Typography.Paragraph>
            )}
            {detail.data.participants.length ? (
              <Table
                rowKey="studentId"
                size="small"
                columns={participantColumns}
                dataSource={detail.data.participants}
                pagination={false}
                scroll={{ x: 720 }}
              />
            ) : null}
          </>
        ) : null}
      </Drawer>

      <Modal
        title={
          resultTarget
            ? `录入成绩：${resultTarget.studentName}（${resultTarget.studentNo}）`
            : "录入成绩"
        }
        open={!!resultTarget}
        onCancel={() => setResultTarget(undefined)}
        onOk={saveResult}
        confirmLoading={busy}
        okText="保存成绩"
        destroyOnHidden
      >
        <Form form={resultForm} layout="vertical">
          <Form.Item name="status" label="结果" rules={[{ required: true }]}>
            <Select
              options={EXAM_RESULT_STATUSES.map((value) => ({
                value,
                label: PARTICIPANT_STATUS_LABELS[value],
              }))}
            />
          </Form.Item>
          {resultStatus === "RECORDED" ? (
            <Form.Item
              name="score"
              label={`得分（满分 ${detail.data?.exam.fullScore ?? ""}）`}
              rules={[{ required: true, message: "请填写得分" }]}
            >
              <InputNumber
                min={0}
                max={detail.data?.exam.fullScore ?? undefined}
                precision={2}
                style={{ width: "100%" }}
              />
            </Form.Item>
          ) : null}
          <Form.Item name="comment" label="评语" rules={[{ max: 500 }]}>
            <Input.TextArea rows={3} maxLength={500} showCount />
          </Form.Item>
        </Form>
      </Modal>
    </Panel>
  );
}
