import { useEffect, useState } from "react";
import {
  Alert,
  Button,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  ArchivePortalProblem,
  FOLLOWUP_KIND_LABELS,
  createStudentFollowup,
  listStudentFollowups,
} from "./studentPortalClient";

function today() {
  return new Date().toISOString().slice(0, 10);
}

/**
 * 学员档案详情里的「学习跟进」区块（I02-01）。
 *
 * <p>登记一次回访并留下下次回访日期，列表按回访日期倒序展示；门店的「到期回访」再按
 * 每位学员最后一条计划汇总。需要 STUDENT_FOLLOWUP_READ 才能看，登记另需 MAINTAIN。
 */
export function StudentFollowupPanel({
  studentId,
  canMaintain,
  onUnauthorized,
}: {
  studentId: string;
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [open, setOpen] = useState(false);
  const [form] = Form.useForm();
  const followups = useQuery({
    queryKey: ["student-followups", studentId],
    queryFn: () => listStudentFollowups(studentId),
    enabled: Boolean(studentId),
    retry: false,
  });

  useEffect(() => {
    if (followups.error instanceof SessionExpired) onUnauthorized();
  }, [followups.error, onUnauthorized]);

  async function submit() {
    const values = await form.validateFields();
    setBusy(true);
    setMessage("");
    try {
      await createStudentFollowup(studentId, {
        kind: String(values.kind),
        summary: String(values.summary).trim(),
        followedOn: String(values.followedOn),
        nextFollowUpOn: values.nextFollowUpOn
          ? String(values.nextFollowUpOn)
          : undefined,
        requestId: newRequestId(),
      });
      setOpen(false);
      await queryClient.invalidateQueries({
        queryKey: ["student-followups", studentId],
      });
    } catch (error) {
      if (error instanceof SessionExpired) {
        onUnauthorized();
        return;
      }
      setMessage(
        error instanceof ArchivePortalProblem || error instanceof Error
          ? error.message
          : "登记没有完成，请稍后重试。",
      );
    } finally {
      setBusy(false);
    }
  }

  if (followups.isPending) {
    return (
      <Typography.Text type="secondary">正在读取学习跟进…</Typography.Text>
    );
  }
  if (followups.error) {
    const forbidden =
      followups.error instanceof ArchivePortalProblem &&
      followups.error.status === 403;
    return (
      <Alert
        type={forbidden ? "info" : "error"}
        showIcon
        title={
          forbidden
            ? "需要「学习跟进查看」权限才能查看该学员的回访记录。"
            : "学习跟进读取失败，请稍后重试。"
        }
      />
    );
  }

  return (
    <>
      <Typography.Title level={5} style={{ marginTop: 16 }}>
        学习跟进
      </Typography.Title>
      {message ? (
        <Alert
          type="warning"
          showIcon
          title={message}
          style={{ marginBottom: 12 }}
          closable
          onClose={() => setMessage("")}
        />
      ) : null}
      <Table
        rowKey="id"
        size="small"
        pagination={false}
        dataSource={followups.data ?? []}
        locale={{ emptyText: "尚未登记回访" }}
        columns={[
          { title: "回访日期", dataIndex: "followedOn" },
          {
            title: "方式",
            dataIndex: "kind",
            render: (kind: string) => FOLLOWUP_KIND_LABELS[kind] ?? kind,
          },
          { title: "记录", dataIndex: "summary" },
          {
            title: "下次回访",
            dataIndex: "nextFollowUpOn",
            render: (date: string | null) =>
              date ? (
                date <= today() ? (
                  <Tag color="orange">{date} 已到期</Tag>
                ) : (
                  date
                )
              ) : (
                "—"
              ),
          },
        ]}
      />
      {canMaintain && (
        <Space style={{ marginTop: 12 }}>
          <Button
            type="primary"
            disabled={busy}
            onClick={() => {
              form.resetFields();
              form.setFieldsValue({ kind: "PHONE", followedOn: today() });
              setOpen(true);
            }}
          >
            登记回访
          </Button>
        </Space>
      )}
      <Modal
        open={open}
        title="登记学习跟进"
        okText="保存"
        cancelText="取消"
        confirmLoading={busy}
        onCancel={() => setOpen(false)}
        onOk={() => void submit()}
      >
        <Form form={form} layout="vertical">
          <Form.Item
            label="跟进方式"
            name="kind"
            rules={[{ required: true, message: "请选择跟进方式" }]}
          >
            <Select
              options={Object.entries(FOLLOWUP_KIND_LABELS).map(
                ([value, label]) => ({
                  value,
                  label,
                }),
              )}
            />
          </Form.Item>
          <Form.Item
            label="回访日期"
            name="followedOn"
            rules={[{ required: true, message: "请填写回访日期" }]}
          >
            <Input placeholder="yyyy-MM-dd" />
          </Form.Item>
          <Form.Item label="下次回访日期（可选）" name="nextFollowUpOn">
            <Input placeholder="yyyy-MM-dd，留空表示不再提醒" />
          </Form.Item>
          <Form.Item
            label="沟通记录"
            name="summary"
            rules={[{ required: true, message: "请填写沟通记录" }]}
          >
            <Input.TextArea rows={4} maxLength={400} showCount />
          </Form.Item>
        </Form>
      </Modal>
    </>
  );
}
