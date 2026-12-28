import { useEffect, useState } from "react";
import { PrivateValue } from "./PrivateValue";
import {
  Alert,
  Button,
  Checkbox,
  Descriptions,
  Form,
  Input,
  Modal,
  Popconfirm,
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
  RELATION_LABELS,
  bindGuardian,
  createGuardian,
  loadStudentPortal,
  openStudentAccount,
  resetStudentAccountPassword,
  unbindGuardian,
  unbindStudentAccount,
  type GuardianLinkView,
} from "./studentPortalClient";

/**
 * 学员档案详情里的「账号与家长」区块（I01-02）。
 *
 * <p>学员账号由顾问/管理员代开，首次登录强制改密；解绑等于停用关联并把账号停用，账号与
 * 历史都保留。家长的账号与监护关系也在这里维护。接口要求 STUDENT_ACCOUNT_MAINTAIN，
 * 只读用户看到的是权限说明而不是空表格。
 */
export function StudentPortalPanel({
  studentId,
  schoolId,
  onUnauthorized,
}: {
  studentId: string;
  schoolId?: string | null;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [accountOpen, setAccountOpen] = useState(false);
  const [resetOpen, setResetOpen] = useState(false);
  const [guardianOpen, setGuardianOpen] = useState(false);
  const [accountForm] = Form.useForm();
  const [resetForm] = Form.useForm();
  const [guardianForm] = Form.useForm();
  const portal = useQuery({
    queryKey: ["student-portal", studentId],
    queryFn: () => loadStudentPortal(studentId),
    enabled: Boolean(studentId),
    retry: false,
  });

  useEffect(() => {
    if (portal.error instanceof SessionExpired) onUnauthorized();
  }, [portal.error, onUnauthorized]);

  async function run(action: () => Promise<unknown>, done: () => void) {
    setBusy(true);
    setMessage("");
    try {
      await action();
      done();
      await queryClient.invalidateQueries({
        queryKey: ["student-portal", studentId],
      });
    } catch (error) {
      if (error instanceof SessionExpired) {
        onUnauthorized();
        return;
      }
      setMessage(
        error instanceof ArchivePortalProblem || error instanceof Error
          ? error.message
          : "操作没有完成，请稍后重试。",
      );
    } finally {
      setBusy(false);
    }
  }

  if (portal.isPending) {
    return (
      <Typography.Text type="secondary">
        正在读取账号与家长信息…
      </Typography.Text>
    );
  }
  if (portal.error) {
    const forbidden =
      portal.error instanceof ArchivePortalProblem &&
      portal.error.status === 403;
    return (
      <Alert
        type={forbidden ? "info" : "error"}
        showIcon
        title={
          forbidden
            ? "需要「学员账号维护」权限才能查看和维护门户账号与家长关系。"
            : "账号与家长信息读取失败，请稍后重试。"
        }
      />
    );
  }

  const view = portal.data!;
  const account = view.account;
  return (
    <>
      <Typography.Title level={5} style={{ marginTop: 16 }}>
        账号与家长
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
      {account ? (
        <>
          <Descriptions size="small" column={2} bordered>
            <Descriptions.Item label="学员登录名">
              {account.login}
            </Descriptions.Item>
            <Descriptions.Item label="账号状态">
              {account.status === "ACTIVE" && account.accountActive ? (
                <Tag color="blue">使用中</Tag>
              ) : (
                <Tag>已解绑</Tag>
              )}
            </Descriptions.Item>
            <Descriptions.Item label="账号版本">
              {account.accountVersion}
            </Descriptions.Item>
            <Descriptions.Item label="绑定时间">
              {account.boundAt}
            </Descriptions.Item>
          </Descriptions>
          <Space style={{ marginTop: 12 }}>
            <Button
              disabled={busy || account.status !== "ACTIVE"}
              onClick={() => {
                resetForm.resetFields();
                setResetOpen(true);
              }}
            >
              重置密码
            </Button>
            <Popconfirm
              title="解绑后该登录名将不能登录，历史记录保留"
              okText="解绑"
              cancelText="取消"
              disabled={busy || account.status !== "ACTIVE"}
              onConfirm={() =>
                void run(
                  () => unbindStudentAccount(studentId),
                  () => undefined,
                )
              }
            >
              <Button danger disabled={busy || account.status !== "ACTIVE"}>
                解绑账号
              </Button>
            </Popconfirm>
          </Space>
        </>
      ) : (
        <Space>
          <Button
            type="primary"
            disabled={busy}
            onClick={() => {
              accountForm.resetFields();
              setAccountOpen(true);
            }}
          >
            开通学员账号
          </Button>
          <Typography.Text type="secondary">
            首次登录需修改密码，之后只能查看本人课表与消息
          </Typography.Text>
        </Space>
      )}
      <Typography.Title level={5} style={{ marginTop: 16 }}>
        家长与监护关系
      </Typography.Title>
      <Table
        rowKey="bindingId"
        size="small"
        pagination={false}
        dataSource={view.guardians}
        locale={{ emptyText: "尚未绑定家长" }}
        columns={[
          { title: "姓名", dataIndex: "name" },
          {
            title: "关系",
            dataIndex: "relation",
            render: (relation: string) => RELATION_LABELS[relation] ?? relation,
          },
          {
            title: "电话",
            dataIndex: "phone",
            render: (value: string | undefined, guardian: GuardianLinkView) => (
              <PrivateValue
                studentId={studentId}
                bindingId={guardian.bindingId}
                fieldKey="CONTACT_PHONE"
                label="家长电话"
                value={value}
              />
            ),
          },
          {
            title: "邮箱",
            dataIndex: "email",
            render: (value: string | undefined, guardian: GuardianLinkView) => (
              <PrivateValue
                studentId={studentId}
                bindingId={guardian.bindingId}
                fieldKey="STUDENT_EMAIL"
                label="家长邮箱"
                value={value}
              />
            ),
          },
          {
            title: "主联系人",
            dataIndex: "primary",
            render: (primary: boolean) => (primary ? "是" : "—"),
          },
          {
            title: "家长登录名",
            dataIndex: "accountLogin",
            render: (v: string | null) => v ?? "—",
          },
          {
            title: "操作",
            render: (_: unknown, item: GuardianLinkView) => (
              <Popconfirm
                title="解除后该家长将看不到此学员"
                okText="解除"
                cancelText="取消"
                disabled={busy}
                onConfirm={() =>
                  void run(
                    () => unbindGuardian(item.bindingId, newRequestId()),
                    () => undefined,
                  )
                }
              >
                <Button size="small" disabled={busy}>
                  解除绑定
                </Button>
              </Popconfirm>
            ),
          },
        ]}
      />
      <Space style={{ marginTop: 12 }}>
        <Button
          disabled={busy || !schoolId}
          title={schoolId ? undefined : "学员档案缺少所属学校，无法新增家长"}
          onClick={() => {
            guardianForm.resetFields();
            setGuardianOpen(true);
          }}
        >
          新增家长
        </Button>
      </Space>
      <Modal
        open={accountOpen}
        title="开通学员账号"
        okText="开通"
        cancelText="取消"
        confirmLoading={busy}
        onCancel={() => setAccountOpen(false)}
        onOk={() => {
          void accountForm.validateFields().then((values) => {
            void run(
              () =>
                openStudentAccount(studentId, {
                  login: String(values.login).trim(),
                  password: String(values.password),
                  requestId: newRequestId(),
                }),
              () => setAccountOpen(false),
            );
          });
        }}
      >
        <Form form={accountForm} layout="vertical">
          <Form.Item
            label="登录名"
            name="login"
            rules={[{ required: true, message: "请输入登录名" }]}
          >
            <Input maxLength={150} placeholder="建议用学员号或学号加后缀" />
          </Form.Item>
          <Form.Item
            label="初始密码"
            name="password"
            rules={[
              { required: true, message: "请输入初始密码" },
              { min: 12, message: "密码至少 12 位" },
            ]}
          >
            <Input.Password placeholder="至少 12 位，首次登录会要求修改" />
          </Form.Item>
        </Form>
      </Modal>
      <Modal
        open={resetOpen}
        title="重置学员密码"
        okText="重置"
        cancelText="取消"
        confirmLoading={busy}
        onCancel={() => setResetOpen(false)}
        onOk={() => {
          void resetForm.validateFields().then((values) => {
            void run(
              () =>
                resetStudentAccountPassword(studentId, {
                  expectedVersion: account?.accountVersion ?? 0,
                  password: String(values.password),
                  requestId: newRequestId(),
                }),
              () => setResetOpen(false),
            );
          });
        }}
      >
        <Form form={resetForm} layout="vertical">
          <Form.Item
            label="新密码"
            name="password"
            rules={[
              { required: true, message: "请输入新密码" },
              { min: 12, message: "密码至少 12 位" },
            ]}
          >
            <Input.Password placeholder="至少 12 位，学员下次登录会要求修改" />
          </Form.Item>
        </Form>
      </Modal>
      <Modal
        open={guardianOpen}
        title="新增家长并绑定"
        okText="保存"
        cancelText="取消"
        confirmLoading={busy}
        onCancel={() => setGuardianOpen(false)}
        onOk={() => {
          void guardianForm.validateFields().then((values) => {
            void run(
              async () => {
                const guardian = await createGuardian({
                  schoolId: schoolId!,
                  name: String(values.name).trim(),
                  relation: String(values.relation),
                  phone: String(values.phone).trim(),
                  email: values.email ? String(values.email).trim() : undefined,
                  login: values.login ? String(values.login).trim() : undefined,
                  password: values.password
                    ? String(values.password)
                    : undefined,
                  requestId: newRequestId(),
                });
                await bindGuardian(guardian.guardianId, {
                  studentId,
                  primary: Boolean(values.primary),
                  requestId: newRequestId(),
                });
              },
              () => setGuardianOpen(false),
            );
          });
        }}
      >
        <Form form={guardianForm} layout="vertical">
          <Form.Item
            label="家长姓名"
            name="name"
            rules={[{ required: true, message: "请输入家长姓名" }]}
          >
            <Input maxLength={50} />
          </Form.Item>
          <Form.Item
            label="关系"
            name="relation"
            initialValue="GUARDIAN"
            rules={[{ required: true, message: "请选择关系" }]}
          >
            <Select
              options={Object.entries(RELATION_LABELS).map(
                ([value, label]) => ({
                  value,
                  label,
                }),
              )}
            />
          </Form.Item>
          <Form.Item
            label="联系电话"
            name="phone"
            rules={[{ required: true, message: "请输入联系电话" }]}
          >
            <Input maxLength={30} />
          </Form.Item>
          <Form.Item label="邮箱" name="email">
            <Input maxLength={100} />
          </Form.Item>
          <Form.Item label="家长登录名（可选）" name="login">
            <Input
              maxLength={150}
              placeholder="填写后可开通家长门户，需同时填初始密码"
            />
          </Form.Item>
          <Form.Item label="家长初始密码（可选）" name="password">
            <Input.Password placeholder="至少 12 位" />
          </Form.Item>
          <Form.Item
            label="设为主要联系人"
            name="primary"
            valuePropName="checked"
          >
            <Checkbox>同时作为该学员的主联系人</Checkbox>
          </Form.Item>
        </Form>
      </Modal>
    </>
  );
}
