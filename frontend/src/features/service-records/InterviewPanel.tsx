import { toLocalInput } from "../../shared/businessTime";
import { QueryContent } from "../../shared/ui/Page";
import { useSchoolId } from "../../app/school";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Button,
  Drawer,
  Form,
  Input,
  Modal,
  Popconfirm,
  Segmented,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { useState } from "react";
import { useSession } from "../../app/session";
import { SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { Panel } from "../../shared/ui/Page";
import {
  INTERVIEW_METHODS,
  INTERVIEW_METHOD_LABELS,
  INTERVIEW_STATUS_LABELS,
  createInterview,
  interviewRevisions,
  listInterviews,
  reviseInterview,
  submitInterview,
  updateInterview,
  type InterviewRevisionView,
  type InterviewView,
} from "./serviceRecordsClient";
import {
  ClassSelect,
  PanelError,
  SchoolSelect,
  StudentSelect,
  dateTimeText,
  errorText,
  today,
  useUnauthorizedEffect,
  type PanelProps,
} from "./ServiceRecordForms";

interface InterviewFormValues {
  target: "STUDENT" | "CLASS";
  studentId?: string;
  classId?: string;
  method: string;
  topic: string;
  content: string;
  nextFollowUpAt?: string;
}

export function InterviewPanel({
  onUnauthorized,
  fixedSchoolId,
  fixedStudentId,
  fixedClassId,
  compact,
}: PanelProps) {
  const permissions = useSession().permissions;
  const canWrite = !!permissions?.grantedActions?.includes(
    "SERVICE_INTERVIEW_WRITE",
  );
  const canReview = !!permissions?.grantedActions?.includes(
    "SERVICE_INTERVIEW_REVIEW",
  );
  const queryClient = useQueryClient();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId(fixedSchoolId);
  const [studentFilter, setStudentFilter] = useState<string | undefined>(
    fixedStudentId,
  );
  const [classFilter, setClassFilter] = useState<string | undefined>();
  const [statusFilter, setStatusFilter] = useState<string | undefined>();
  const [createdBy, setCreatedBy] = useState("");
  const [range, setRange] = useState<[string, string] | undefined>();
  const [page, setPage] = useState(0);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [editorOpen, setEditorOpen] = useState(false);
  const [editing, setEditing] = useState<InterviewView | undefined>();
  const [revisal, setRevisal] = useState<InterviewView | undefined>();
  const [historyId, setHistoryId] = useState<string | undefined>();
  const [form] = Form.useForm<InterviewFormValues>();
  const [reviseForm] = Form.useForm<InterviewFormValues>();
  const target = Form.useWatch("target", form);

  const list = useQuery({
    queryKey: [
      "service-interviews",
      schoolId,
      studentFilter,
      fixedClassId ?? classFilter,
      statusFilter,
      createdBy,
      range,
      page,
    ],
    retry: false,
    queryFn: () =>
      listInterviews({
        schoolId,
        studentId: studentFilter,
        classId: fixedClassId ?? classFilter,
        status: statusFilter,
        createdBy: createdBy.trim() || undefined,
        from: range?.[0],
        to: range?.[1],
        page,
        size: 20,
      }),
  });
  useUnauthorizedEffect(list.error, onUnauthorized);

  const revisions = useQuery({
    queryKey: ["service-interview-revisions", historyId],
    enabled: !!historyId,
    retry: false,
    queryFn: () => interviewRevisions(historyId ?? ""),
  });

  function openCreate() {
    setEditing(undefined);
    form.resetFields();
    form.setFieldsValue({
      target: fixedClassId && !fixedStudentId ? "CLASS" : "STUDENT",
      classId: fixedClassId,
      studentId: fixedStudentId,
      method: "IN_PERSON",
    });
    setMessage("");
    setEditorOpen(true);
  }

  function openEdit(row: InterviewView) {
    setEditing(row);
    form.resetFields();
    form.setFieldsValue({
      target: row.targetType as "STUDENT" | "CLASS",
      studentId: row.studentId ?? undefined,
      classId: row.classId ?? undefined,
      method: row.method,
      topic: row.topic,
      content: row.content,
      nextFollowUpAt: row.nextFollowUpAt
        ? toLocalInput(row.nextFollowUpAt)
        : undefined,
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
    if (values.target === "STUDENT" && !values.studentId) {
      setMessage("请选择访谈学员");
      return;
    }
    if (values.target === "CLASS" && !values.classId) {
      setMessage("请选择访谈班级");
      return;
    }
    const nextFollowUpAt = values.nextFollowUpAt || undefined;
    setBusy(true);
    setMessage("");
    try {
      if (editing) {
        await updateInterview(editing.id, {
          expectedVersion: editing.version,
          studentId: values.target === "STUDENT" ? values.studentId : undefined,
          classId: values.target === "CLASS" ? values.classId : undefined,
          method: values.method,
          topic: values.topic.trim(),
          content: values.content.trim(),
          nextFollowUpAt,
        });
      } else {
        await createInterview({
          requestId: newRequestId(),
          schoolId,
          studentId: values.target === "STUDENT" ? values.studentId : undefined,
          classId: values.target === "CLASS" ? values.classId : undefined,
          method: values.method,
          topic: values.topic.trim(),
          content: values.content.trim(),
          nextFollowUpAt,
        });
      }
      setEditorOpen(false);
      await queryClient.invalidateQueries({ queryKey: ["service-interviews"] });
    } catch (error) {
      if (error instanceof SessionExpired) onUnauthorized();
      setMessage(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  async function submitRow(row: InterviewView) {
    setMessage("");
    try {
      await submitInterview(row.id, row.version);
      await queryClient.invalidateQueries({ queryKey: ["service-interviews"] });
    } catch (error) {
      setMessage(errorText(error));
    }
  }

  function openRevise(row: InterviewView) {
    setRevisal(row);
    reviseForm.setFieldsValue({
      target: row.targetType as "STUDENT" | "CLASS",
      topic: row.topic,
      content: row.content,
      nextFollowUpAt: row.nextFollowUpAt
        ? toLocalInput(row.nextFollowUpAt)
        : undefined,
    });
    setMessage("");
  }

  async function saveRevision() {
    if (!revisal) return;
    const values = await reviseForm.validateFields().catch(() => undefined);
    if (!values) return;
    setBusy(true);
    setMessage("");
    try {
      await reviseInterview(revisal.id, {
        expectedVersion: revisal.version,
        topic: values.topic.trim(),
        content: values.content.trim(),
        nextFollowUpAt: values.nextFollowUpAt || undefined,
      });
      setRevisal(undefined);
      await queryClient.invalidateQueries({ queryKey: ["service-interviews"] });
    } catch (error) {
      setMessage(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  const columns: ColumnsType<InterviewView> = [
    {
      title: "访谈对象",
      key: "target",
      width: 180,
      render: (_, row) =>
        row.targetType === "STUDENT"
          ? `${row.studentName ?? "—"}（${row.studentNo ?? ""}）`
          : `班级 ${row.className ?? "—"}`,
    },
    {
      title: "方式",
      dataIndex: "method",
      width: 90,
      render: (value: string) => INTERVIEW_METHOD_LABELS[value] ?? value,
    },
    { title: "主题", dataIndex: "topic", ellipsis: true },
    {
      title: "下次跟进",
      dataIndex: "nextFollowUpAt",
      width: 150,
      render: dateTimeText,
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 100,
      render: (value: string) => (
        <Tag color={value === "SUBMITTED" ? "green" : "default"}>
          {INTERVIEW_STATUS_LABELS[value] ?? value}
        </Tag>
      ),
    },
    { title: "登记人", dataIndex: "createdByName", width: 120 },
    {
      title: "登记时间",
      dataIndex: "createdAt",
      width: 150,
      render: dateTimeText,
    },
    {
      title: "操作",
      key: "actions",
      width: 210,
      render: (_, row) => (
        <Space size={4} wrap>
          {canWrite && row.status === "DRAFT" ? (
            <>
              <Button type="link" size="small" onClick={() => openEdit(row)}>
                编辑
              </Button>
              <Popconfirm
                title="提交后访谈内容冻结，只能由主管修订留痕，确认提交？"
                onConfirm={() => submitRow(row)}
              >
                <Button type="link" size="small">
                  提交
                </Button>
              </Popconfirm>
            </>
          ) : null}
          {canReview && row.status === "SUBMITTED" ? (
            <Button type="link" size="small" onClick={() => openRevise(row)}>
              修订
            </Button>
          ) : null}
          <Button type="link" size="small" onClick={() => setHistoryId(row.id)}>
            修订历史
          </Button>
        </Space>
      ),
    },
  ];

  const revisionColumns: ColumnsType<InterviewRevisionView> = [
    { title: "版本", dataIndex: "revisionNo", width: 70 },
    { title: "主题（修订后）", dataIndex: "afterTopic", ellipsis: true },
    {
      title: "内容变化",
      key: "content",
      render: (_, row) => (
        <Typography.Text type="secondary" ellipsis>
          {row.beforeContent} → {row.afterContent}
        </Typography.Text>
      ),
    },
    { title: "修订人", dataIndex: "changedByName", width: 120 },
    {
      title: "修订时间",
      dataIndex: "changedAt",
      width: 150,
      render: dateTimeText,
    },
  ];

  return (
    <Panel
      ariaLabel="访谈登记"
      head={fixedClassId ? "本班访谈" : compact ? "学员访谈" : "访谈登记"}
      headEnd={
        <Space wrap>
          {!fixedSchoolId
            ? !globalSchool && (
                <SchoolSelect
                  value={schoolId}
                  onChange={(value) => {
                    setSchoolId(value);
                    setStudentFilter(fixedStudentId);
                    setClassFilter(undefined);
                    setPage(0);
                  }}
                />
              )
            : null}
          <Button
            type="primary"
            onClick={openCreate}
            disabled={!schoolId || !canWrite}
          >
            新建访谈
          </Button>
        </Space>
      }
      footer={
        !list.error && list.data ? (
          <Typography.Text type="secondary">
            共 {list.data.total} 条访谈；草稿可改，提交后由主管修订留痕。
          </Typography.Text>
        ) : null
      }
    >
      <PanelError message={message} onClose={() => setMessage("")} />

      {!canWrite ? (
        <Typography.Paragraph type="secondary">
          当前角色只能查阅访谈；如需登记请联系管理员开通权限。
        </Typography.Paragraph>
      ) : null}
      <Space wrap style={{ marginBottom: 12 }}>
        {!fixedStudentId && !fixedClassId ? (
          <StudentSelect
            schoolId={schoolId}
            value={studentFilter}
            onChange={(value) => {
              setStudentFilter(value);
              setPage(0);
            }}
          />
        ) : null}
        {!fixedClassId && (
          <ClassSelect
            schoolId={schoolId}
            value={classFilter}
            onChange={(value) => {
              setClassFilter((value as string) || undefined);
              setPage(0);
            }}
          />
        )}
        <Select
          aria-label="访谈状态"
          allowClear
          placeholder="全部状态"
          value={statusFilter}
          onChange={(value) => {
            setStatusFilter(value);
            setPage(0);
          }}
          options={[
            { value: "DRAFT", label: "草稿" },
            { value: "SUBMITTED", label: "已提交" },
          ]}
          style={{ width: 130 }}
        />
        <Input
          aria-label="开始日期"
          type="date"
          value={range?.[0] ?? ""}
          onChange={(event) => {
            const from = event.target.value;
            setRange(from && range?.[1] ? [from, range[1]] : undefined);
            setPage(0);
          }}
          style={{ width: 150 }}
        />
        <Input
          aria-label="结束日期"
          type="date"
          value={range?.[1] ?? ""}
          onChange={(event) => {
            const to = event.target.value;
            setRange(range?.[0] && to ? [range[0], to] : undefined);
            setPage(0);
          }}
          style={{ width: 150 }}
        />
        <Input
          aria-label="登记人账号"
          allowClear
          placeholder="登记人账号 ID"
          value={createdBy}
          onChange={(event) => {
            setCreatedBy(event.target.value);
            setPage(0);
          }}
          style={{ width: 190 }}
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
          scroll={{ x: 1080 }}
          locale={{ emptyText: "暂无访谈记录" }}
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
        title={editing ? "编辑访谈草稿" : "新建访谈"}
        open={editorOpen}
        onCancel={() => setEditorOpen(false)}
        onOk={save}
        confirmLoading={busy}
        okText="保存草稿"
        destroyOnHidden
        width={640}
      >
        <Form form={form} layout="vertical">
          <Form.Item
            name="target"
            label="访谈对象类型"
            rules={[{ required: true }]}
          >
            <Segmented
              disabled={!!fixedStudentId || !!fixedClassId}
              options={[
                { value: "STUDENT", label: "学员" },
                { value: "CLASS", label: "班级" },
              ]}
            />
          </Form.Item>
          {target === "CLASS" ? (
            <Form.Item
              name="classId"
              label="访谈班级"
              rules={[{ required: true }]}
            >
              <ClassSelect disabled={!!fixedClassId} schoolId={schoolId} />
            </Form.Item>
          ) : (
            <Form.Item
              name="studentId"
              label="访谈学员"
              rules={[{ required: true }]}
            >
              <StudentSelect
                schoolId={schoolId}
                disabled={!!fixedStudentId || !!fixedClassId}
              />
            </Form.Item>
          )}
          <Form.Item
            name="method"
            label="访谈方式"
            rules={[{ required: true }]}
          >
            <Select
              options={INTERVIEW_METHODS.map((value) => ({
                value,
                label: INTERVIEW_METHOD_LABELS[value],
              }))}
            />
          </Form.Item>
          <Form.Item
            name="topic"
            label="主题"
            rules={[
              { required: true, message: "请填写访谈主题" },
              { max: 100 },
            ]}
          >
            <Input placeholder="例如：续费沟通" maxLength={100} />
          </Form.Item>
          <Form.Item
            name="content"
            label="内容"
            rules={[
              { required: true, message: "请填写访谈内容" },
              { max: 4000 },
            ]}
          >
            <Input.TextArea rows={5} maxLength={4000} showCount />
          </Form.Item>
          <Form.Item name="nextFollowUpAt" label="下次跟进时间">
            <Input type="datetime-local" />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        title="修订已提交的访谈"
        open={!!revisal}
        onCancel={() => setRevisal(undefined)}
        onOk={saveRevision}
        confirmLoading={busy}
        okText="保存修订"
        destroyOnHidden
        width={640}
      >
        <Typography.Paragraph type="secondary">
          修订会保留修订人、时间与前后内容，原记录不丢失。
        </Typography.Paragraph>
        <Form form={reviseForm} layout="vertical">
          <Form.Item
            name="topic"
            label="主题"
            rules={[{ required: true }, { max: 100 }]}
          >
            <Input maxLength={100} />
          </Form.Item>
          <Form.Item
            name="content"
            label="内容"
            rules={[{ required: true }, { max: 4000 }]}
          >
            <Input.TextArea rows={5} maxLength={4000} showCount />
          </Form.Item>
          <Form.Item name="nextFollowUpAt" label="下次跟进时间">
            <Input type="datetime-local" />
          </Form.Item>
        </Form>
      </Modal>

      <Drawer
        title="修订历史"
        open={!!historyId}
        onClose={() => setHistoryId(undefined)}
        width={760}
        destroyOnHidden
      >
        <Table
          scroll={{ x: 680 }}
          rowKey="revisionNo"
          size="small"
          loading={revisions.isPending}
          columns={revisionColumns}
          dataSource={revisions.data ?? []}
          pagination={false}
          locale={{ emptyText: "尚无修订记录" }}
        />
      </Drawer>
    </Panel>
  );
}

export function interviewToday() {
  return today();
}
