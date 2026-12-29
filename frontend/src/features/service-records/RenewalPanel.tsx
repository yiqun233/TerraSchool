import { QueryContent } from "../../shared/ui/Page";
import { useSchoolId } from "../../app/school";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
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
  FOLLOWUP_OUTCOMES,
  FOLLOWUP_OUTCOME_LABELS,
  RENEWAL_LEVEL_LABELS,
  RENEWAL_STATUS_LABELS,
  createRenewal,
  handoffRenewal,
  listRenewals,
  updateRenewal,
  type RenewalView,
} from "./serviceRecordsClient";
import {
  PanelError,
  SchoolSelect,
  StudentSelect,
  dateTimeText,
  errorText,
  today,
  useUnauthorizedEffect,
  type PanelProps,
} from "./ServiceRecordForms";

interface RenewalFormValues {
  studentId: string;
  level: string;
  intendedCourse?: string;
  expectedRenewalOn: string;
  note?: string;
}

interface HandoffFormValues {
  contactOutcome: string;
  content: string;
  occurredOn: string;
  nextContactOn?: string;
  durationSeconds?: number;
  nextFollowupAt?: string;
}

export function RenewalPanel({
  onUnauthorized,
  fixedSchoolId,
  fixedStudentId,
  compact,
}: PanelProps) {
  const permissions = useSession().permissions;
  const canWrite = !!permissions?.grantedActions?.includes(
    "RENEWAL_INTENT_WRITE",
  );
  const queryClient = useQueryClient();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId(fixedSchoolId);
  const [statusFilter, setStatusFilter] = useState<string | undefined>("OPEN");
  const [levelFilter, setLevelFilter] = useState<string | undefined>();
  const [page, setPage] = useState(0);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [editorOpen, setEditorOpen] = useState(false);
  const [editing, setEditing] = useState<RenewalView | undefined>();
  const [handoffTarget, setHandoffTarget] = useState<RenewalView | undefined>();
  const [form] = Form.useForm<RenewalFormValues>();
  const [handoffForm] = Form.useForm<HandoffFormValues>();
  const outcome = Form.useWatch("contactOutcome", handoffForm);

  const list = useQuery({
    queryKey: [
      "service-renewals",
      schoolId,
      fixedStudentId,
      statusFilter,
      levelFilter,
      page,
    ],
    retry: false,
    queryFn: () =>
      listRenewals({
        schoolId,
        studentId: fixedStudentId,
        status: statusFilter,
        level: levelFilter,
        page,
        size: 20,
      }),
  });
  useUnauthorizedEffect(list.error, onUnauthorized);

  function openCreate() {
    setEditing(undefined);
    form.resetFields();
    form.setFieldsValue({
      studentId: fixedStudentId,
      level: "MEDIUM",
      expectedRenewalOn: today(),
    });
    setMessage("");
    setEditorOpen(true);
  }

  function openEdit(row: RenewalView) {
    setEditing(row);
    form.resetFields();
    form.setFieldsValue({
      studentId: row.studentId,
      level: row.level,
      intendedCourse: row.intendedCourse || undefined,
      expectedRenewalOn: row.expectedRenewalOn,
      note: row.note ?? undefined,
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
    setBusy(true);
    setMessage("");
    try {
      if (editing) {
        await updateRenewal(editing.id, {
          expectedVersion: editing.version,
          level: values.level,
          intendedCourse: values.intendedCourse?.trim() || "",
          expectedRenewalOn: values.expectedRenewalOn,
          note: values.note?.trim() || undefined,
        });
      } else {
        await createRenewal({
          requestId: newRequestId(),
          schoolId,
          studentId: values.studentId,
          level: values.level,
          intendedCourse: values.intendedCourse?.trim() || "",
          expectedRenewalOn: values.expectedRenewalOn,
          note: values.note?.trim() || undefined,
        });
      }
      setEditorOpen(false);
      await queryClient.invalidateQueries({ queryKey: ["service-renewals"] });
    } catch (error) {
      setMessage(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  function openHandoff(row: RenewalView) {
    setHandoffTarget(row);
    handoffForm.resetFields();
    handoffForm.setFieldsValue({
      contactOutcome: "CONTACTED",
      occurredOn: today(),
      content: `续费意愿（${RENEWAL_LEVEL_LABELS[row.level] ?? row.level}）转回访跟进：${row.intendedCourse || "未指定课程"}`,
    });
    setMessage("");
  }

  async function saveHandoff() {
    if (!handoffTarget) return;
    const values = await handoffForm.validateFields().catch(() => undefined);
    if (!values) return;
    if (
      values.contactOutcome === "CONTACTED" &&
      values.durationSeconds == null
    ) {
      setMessage("已联系的回访须填写通话时长（秒）");
      return;
    }
    setBusy(true);
    setMessage("");
    try {
      await handoffRenewal(handoffTarget.id, {
        requestId: newRequestId(),
        expectedVersion: handoffTarget.version,
        content: values.content.trim(),
        occurredOn: values.occurredOn,
        nextContactOn: values.nextContactOn || undefined,
        contactOutcome: values.contactOutcome,
        durationSeconds:
          values.contactOutcome === "CONTACTED"
            ? Number(values.durationSeconds)
            : undefined,
        nextFollowupAt: values.nextFollowupAt || undefined,
      });
      setHandoffTarget(undefined);
      await queryClient.invalidateQueries({ queryKey: ["service-renewals"] });
    } catch (error) {
      setMessage(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  const columns: ColumnsType<RenewalView> = [
    {
      title: "学员",
      key: "student",
      width: 170,
      render: (_, row) => `${row.studentName}（${row.studentNo}）`,
    },
    {
      title: "意愿",
      dataIndex: "level",
      width: 80,
      render: (value: string) => (
        <Tag
          color={
            value === "STRONG"
              ? "green"
              : value === "MEDIUM"
                ? "blue"
                : "default"
          }
        >
          {RENEWAL_LEVEL_LABELS[value] ?? value}
        </Tag>
      ),
    },
    { title: "意向课程", dataIndex: "intendedCourse", ellipsis: true },
    {
      title: "预计续费",
      dataIndex: "expectedRenewalOn",
      width: 120,
      render: (value: string) => value,
    },
    { title: "备注", dataIndex: "note", ellipsis: true },
    {
      title: "状态",
      dataIndex: "status",
      width: 110,
      render: (value: string) => (
        <Tag color={value === "CONVERTED" ? "purple" : "blue"}>
          {RENEWAL_STATUS_LABELS[value] ?? value}
        </Tag>
      ),
    },
    { title: "登记人", dataIndex: "createdByName", width: 110 },
    {
      title: "操作",
      key: "actions",
      width: 200,
      render: (_, row) => (
        <Space size={4} wrap>
          {canWrite && row.status === "OPEN" ? (
            <>
              <Button type="link" size="small" onClick={() => openEdit(row)}>
                编辑
              </Button>
              <Button type="link" size="small" onClick={() => openHandoff(row)}>
                转回访
              </Button>
            </>
          ) : null}
          {row.status === "CONVERTED" ? (
            <Typography.Text type="secondary">
              已转回访 {dateTimeText(row.handoffAt)}
            </Typography.Text>
          ) : null}
        </Space>
      ),
    },
  ];

  return (
    <Panel
      ariaLabel="续费意愿"
      head={compact && !fixedStudentId ? undefined : "续费意愿"}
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
            disabled={!schoolId || !canWrite}
          >
            登记意愿
          </Button>
        </Space>
      }
      footer={
        <Typography.Text type="secondary">
          预计续费日前 7
          天会自动给学员负责人和登记人发校内消息；转回访后由招生模块继续跟进。
        </Typography.Text>
      }
    >
      <PanelError message={message} onClose={() => setMessage("")} />

      {!canWrite ? (
        <Typography.Paragraph type="secondary">
          当前角色只能查阅续费意愿；如需登记，请联系管理员开通权限。
        </Typography.Paragraph>
      ) : null}
      <Space wrap style={{ marginBottom: 12 }}>
        <Select
          aria-label="续费状态"
          allowClear
          placeholder="全部状态"
          value={statusFilter}
          onChange={(value) => {
            setStatusFilter(value);
            setPage(0);
          }}
          options={[
            { value: "OPEN", label: "跟进中" },
            { value: "CONVERTED", label: "已转回访" },
          ]}
          style={{ width: 130 }}
        />
        <Select
          aria-label="意愿等级"
          allowClear
          placeholder="全部等级"
          value={levelFilter}
          onChange={(value) => {
            setLevelFilter(value);
            setPage(0);
          }}
          options={Object.entries(RENEWAL_LEVEL_LABELS).map(
            ([value, label]) => ({
              value,
              label,
            }),
          )}
          style={{ width: 120 }}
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
          locale={{ emptyText: "暂无续费意愿" }}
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
        title={editing ? "编辑续费意愿" : "登记续费意愿"}
        open={editorOpen}
        onCancel={() => setEditorOpen(false)}
        onOk={save}
        confirmLoading={busy}
        okText="保存"
        destroyOnHidden
        width={560}
      >
        <Form form={form} layout="vertical">
          <Form.Item name="studentId" label="学员" rules={[{ required: true }]}>
            <StudentSelect
              schoolId={schoolId}
              disabled={!!editing || !!fixedStudentId}
            />
          </Form.Item>
          <Form.Item name="level" label="意愿等级" rules={[{ required: true }]}>
            <Select
              options={Object.entries(RENEWAL_LEVEL_LABELS).map(
                ([value, label]) => ({
                  value,
                  label,
                }),
              )}
            />
          </Form.Item>
          <Form.Item
            name="intendedCourse"
            label="意向课程"
            rules={[{ max: 100 }]}
          >
            <Input maxLength={100} placeholder="例如：秋季少儿编程进阶班" />
          </Form.Item>
          <Form.Item
            name="expectedRenewalOn"
            label="预计续费时间"
            rules={[{ required: true }]}
          >
            <Input type="date" />
          </Form.Item>
          <Form.Item name="note" label="备注" rules={[{ max: 1000 }]}>
            <Input.TextArea rows={3} maxLength={1000} showCount />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        title={
          handoffTarget
            ? `转招生回访：${handoffTarget.studentName}（${handoffTarget.studentNo}）`
            : "转招生回访"
        }
        open={!!handoffTarget}
        onCancel={() => setHandoffTarget(undefined)}
        onOk={saveHandoff}
        confirmLoading={busy}
        okText="转回访并留记录"
        destroyOnHidden
        width={620}
      >
        <Typography.Paragraph type="secondary">
          将在招生模块为该学员建立客户回访记录；同一请求重放返回同一条记录。
        </Typography.Paragraph>
        <Form form={handoffForm} layout="vertical">
          <PanelError message={message} onClose={() => setMessage("")} />
          <Form.Item
            name="contactOutcome"
            label="回访结果"
            rules={[{ required: true }]}
          >
            <Select
              options={FOLLOWUP_OUTCOMES.map((value) => ({
                value,
                label: FOLLOWUP_OUTCOME_LABELS[value],
              }))}
            />
          </Form.Item>
          <Form.Item
            name="content"
            label="回访内容"
            rules={[{ required: true }, { max: 1000 }]}
          >
            <Input.TextArea rows={3} maxLength={1000} showCount />
          </Form.Item>
          <Form.Item
            name="occurredOn"
            label="回访日期"
            rules={[{ required: true }]}
          >
            <Input type="date" />
          </Form.Item>
          {outcome === "CONTACTED" ? (
            <Form.Item
              name="durationSeconds"
              label="通话时长（秒）"
              rules={[{ required: true }]}
            >
              <InputNumber min={0} max={86399} style={{ width: "100%" }} />
            </Form.Item>
          ) : null}
          <Form.Item name="nextContactOn" label="下次联系日期">
            <Input type="date" />
          </Form.Item>
          <Form.Item name="nextFollowupAt" label="下次回访时间">
            <Input type="datetime-local" />
          </Form.Item>
        </Form>
      </Modal>
    </Panel>
  );
}
