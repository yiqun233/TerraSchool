import { useSchoolId } from "../../app/school";
import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Switch,
  Table,
  Tag,
} from "antd";
import { api, csrf } from "../../shared/http";
import { useSession } from "../../app/session";
import { newRequestId } from "../../shared/ids";
import { Page, PageHeader, Panel, StateBlock } from "../../shared/ui/Page";
import type { components } from "../../shared/generated/api";
import { businessError } from "../shared/commercial";
import styles from "./settings.module.css";

type BankAccount = components["schemas"]["BankAccount"];

interface AccountFormValues {
  accountName: string;
  bankName: string;
  branchName?: string;
  accountNumber: string;
  status: string;
  isDefault: boolean;
  reason?: string;
}

/** 只露后四位；完整账号只在维护弹窗内出现，列表不整串展示。 */
function maskedAccountNumber(number?: string | null) {
  if (!number) return "—";
  if (number.length <= 4) return number;
  return `${"*".repeat(number.length - 4)}${number.slice(-4)}`;
}

/**
 * 学校银行账号目录：只有本校账号，默认账号同校唯一。
 *
 * 维护动作走 BANK_ACCOUNT_MAINTAIN（资金配置，敏感），查看走 BANK_ACCOUNT_READ；
 * 列表本身不提供跨校入口，学校来自资金读取范围内的学校。
 */
export function BankAccountsSettings({
  onUnauthorized: onUnauthorizedProp,
}: {
  onUnauthorized?: () => void;
} = {}) {
  const { permissions, onUnauthorized: sessionUnauthorized } = useSession();
  const onUnauthorized = onUnauthorizedProp ?? sessionUnauthorized;
  const { message } = AntApp.useApp();
  const granted = (action: string) =>
    !!permissions?.grantedActions?.includes(action);
  const canRead = granted("BANK_ACCOUNT_READ");
  const canMaintain = granted("BANK_ACCOUNT_MAINTAIN");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<BankAccount>();
  const [deactivating, setDeactivating] = useState<BankAccount>();
  const [busyId, setBusyId] = useState<string>();

  const schools = useQuery({
    queryKey: ["bank-account-schools"],
    enabled: canRead && !globalSchool,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取可管理的学校范围，请确认资金读取权限");
      return data.schools ?? [];
    },
  });

  useEffect(() => {
    const first = schools.data?.[0]?.id;
    if (!schoolId && first) setSchoolId(first);
  }, [schools.data, schoolId]);

  const accounts = useQuery({
    queryKey: ["bank-accounts", schoolId],
    enabled: canRead && !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/funds/bank-accounts", {
        params: { query: { schoolId: schoolId! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取本校银行账号，请确认银行账号查看权限");
      return data;
    },
  });

  async function markDefault(account: BankAccount) {
    setBusyId(account.id);
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/funds/bank-accounts/{id}/default",
        {
          params: { path: { id: account.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: account.version },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        message.error(
          businessError(problem, "设默认失败，请刷新后核对账号状态。"),
        );
        void accounts.refetch();
        return;
      }
      message.success("已设为本校默认收款账号。");
      void accounts.refetch();
    } catch {
      message.error("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusyId(undefined);
    }
  }

  if (!canRead) {
    return (
      <Page>
        <PageHeader
          title="学校银行账号"
          description="维护本校收款用的银行账号；默认账号决定收款表单的默认选项。"
        />
        <Panel>
          <StateBlock
            title="没有查看学校银行账号的权限"
            hint="需要 BANK_ACCOUNT_READ；请联系机构管理员开通。"
          />
        </Panel>
      </Page>
    );
  }

  return (
    <Page>
      <PageHeader
        title="学校银行账号"
        description="只维护本校账号：账号同校唯一，默认账号同校唯一；停用账号会同时取消默认，已停用账号不能再用于银行收款。"
        actions={
          <div className={styles.actions}>
            {!globalSchool && (
              <Select
                aria-label="学校"
                style={{ minWidth: 180 }}
                value={schoolId}
                onChange={setSchoolId}
                loading={schools.isFetching}
                placeholder="选择学校"
                options={(schools.data ?? []).map((school) => ({
                  value: school.id!,
                  label: school.name ?? school.id!,
                }))}
              />
            )}
            <Button
              type="primary"
              disabled={!canMaintain || !schoolId || !accounts.isSuccess}
              onClick={() => setCreating(true)}
            >
              新增账号
            </Button>
          </div>
        }
      />

      {schools.error ? (
        <Alert
          type="error"
          showIcon
          title={schools.error.message}
          action={<Button onClick={() => void schools.refetch()}>重试</Button>}
        />
      ) : null}
      {accounts.error ? (
        <Alert
          type="error"
          showIcon
          title={accounts.error.message}
          action={<Button onClick={() => void accounts.refetch()}>重试</Button>}
        />
      ) : null}

      <Panel
        head={<h2 className={styles.sectionTitle}>账号列表</h2>}
        headEnd={
          canMaintain ? null : (
            <span className={styles.sectionHint}>
              当前账号只能查看；维护账号需要 BANK_ACCOUNT_MAINTAIN。
            </span>
          )
        }
      >
        {!schoolId ? (
          <StateBlock
            title="还没有可管理的学校"
            hint="资金读取范围内没有学校时不能新增银行账号；请先确认学校与资金权限。"
          />
        ) : (
          <Table
            scroll={{ x: 920 }}
            rowKey="id"
            size="small"
            loading={accounts.isFetching}
            dataSource={accounts.error ? [] : (accounts.data ?? [])}
            pagination={false}
            columns={[
              { title: "开户名", dataIndex: "accountName" },
              {
                title: "银行",
                dataIndex: "bankName",
                render: (value: string, account: BankAccount) =>
                  account.branchName
                    ? `${value}（${account.branchName}）`
                    : value,
              },
              {
                title: "账号",
                dataIndex: "accountNumber",
                render: (value: string) => maskedAccountNumber(value),
              },
              { title: "币种", dataIndex: "currency" },
              {
                title: "默认",
                dataIndex: "isDefault",
                render: (value: boolean) =>
                  value ? <Tag color="blue">默认</Tag> : "—",
              },
              {
                title: "状态",
                dataIndex: "status",
                render: (value: string) =>
                  value === "ACTIVE" ? (
                    <Tag color="green">启用</Tag>
                  ) : (
                    <Tag>停用</Tag>
                  ),
              },
              {
                title: "操作",
                key: "actions",
                render: (_: unknown, account: BankAccount) => (
                  <Space wrap>
                    <Button
                      size="small"
                      disabled={!canMaintain}
                      onClick={() => setEditing(account)}
                    >
                      编辑
                    </Button>
                    <Button
                      size="small"
                      disabled={
                        !canMaintain ||
                        account.isDefault ||
                        account.status !== "ACTIVE" ||
                        busyId === account.id
                      }
                      loading={busyId === account.id}
                      onClick={() => void markDefault(account)}
                    >
                      设为默认
                    </Button>
                    <Button
                      size="small"
                      danger
                      disabled={!canMaintain || account.status !== "ACTIVE"}
                      onClick={() => setDeactivating(account)}
                    >
                      停用
                    </Button>
                  </Space>
                ),
              },
            ]}
            locale={{
              emptyText:
                "本校还没有银行账号；新增后收款表单才能选择银行转账账号",
            }}
          />
        )}
      </Panel>

      {creating && schoolId ? (
        <AccountEditor
          schoolId={schoolId}
          onClose={() => setCreating(false)}
          onSaved={() => {
            setCreating(false);
            void accounts.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {editing ? (
        <AccountEditor
          key={editing.id}
          schoolId={editing.schoolId!}
          account={editing}
          onClose={() => setEditing(undefined)}
          onSaved={() => {
            setEditing(undefined);
            void accounts.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {deactivating ? (
        <DeactivateDialog
          account={deactivating}
          onClose={() => setDeactivating(undefined)}
          onSaved={() => {
            setDeactivating(undefined);
            void accounts.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}

function AccountEditor({
  schoolId,
  account,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  schoolId: string;
  account?: BankAccount;
  onClose: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const { message } = AntApp.useApp();
  const [form] = Form.useForm<AccountFormValues>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const request = useRef<{ fingerprint: string; requestId: string } | null>(
    null,
  );

  async function save() {
    let values: AccountFormValues;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      if (account) {
        const { error: problem, response } = await api.PUT(
          "/api/funds/bank-accounts/{id}",
          {
            params: { path: { id: account.id! } },
            headers,
            body: {
              expectedVersion: account.version,
              accountName: values.accountName.trim(),
              bankName: values.bankName.trim(),
              branchName: values.branchName?.trim() || undefined,
              accountNumber: values.accountNumber.trim(),
              status: values.status,
              isDefault: !!values.isDefault,
              reason: values.reason?.trim() || undefined,
            },
          },
        );
        if (response.status === 401) {
          onUnauthorized();
          return;
        }
        if (!response.ok) {
          setError(
            businessError(
              problem,
              response.status === 409
                ? "账号已被他人修改或账号重复，请刷新后重试。"
                : "保存失败，请核对银行账号维护权限。",
            ),
          );
          return;
        }
        message.success("银行账号已更新。");
        onSaved();
        return;
      }
      const body = {
        schoolId,
        accountName: values.accountName.trim(),
        bankName: values.bankName.trim(),
        branchName: values.branchName?.trim() || undefined,
        accountNumber: values.accountNumber.trim(),
        currency: "CNY",
        isDefault: !!values.isDefault,
      };
      const fingerprint = JSON.stringify(body);
      if (request.current?.fingerprint !== fingerprint)
        request.current = { fingerprint, requestId: newRequestId() };
      const { error: problem, response } = await api.POST(
        "/api/funds/bank-accounts",
        {
          headers,
          body: { ...body, requestId: request.current.requestId },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          businessError(
            problem,
            "新增失败，请核对银行账号维护权限与账号是否重复。",
          ),
        );
        return;
      }
      message.success("银行账号已新增。");
      onSaved();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={account ? "编辑银行账号" : "新增银行账号"}
      onCancel={busy ? undefined : onClose}
      onOk={() => void save()}
      okText="保存"
      cancelText="取消"
      confirmLoading={busy}
      mask={{ closable: !busy }}
    >
      {error ? <Alert type="error" showIcon title={error} /> : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          accountName: account?.accountName ?? "",
          bankName: account?.bankName ?? "",
          branchName: account?.branchName ?? "",
          accountNumber: account?.accountNumber ?? "",
          status: account?.status ?? "ACTIVE",
          isDefault: account?.isDefault ?? false,
          reason: "",
        }}
      >
        <Form.Item
          label="开户名"
          name="accountName"
          rules={[{ required: true, message: "请填写开户名" }]}
        >
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="银行名称"
          name="bankName"
          rules={[{ required: true, message: "请填写银行名称" }]}
        >
          <Input maxLength={100} disabled={busy} />
        </Form.Item>
        <Form.Item label="支行" name="branchName">
          <Input maxLength={120} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="账号（同校唯一）"
          name="accountNumber"
          rules={[{ required: true, message: "请填写银行账号" }]}
        >
          <Input maxLength={40} disabled={busy} />
        </Form.Item>
        {account ? (
          <Form.Item label="状态" name="status">
            <Select
              disabled={busy}
              options={[
                { value: "ACTIVE", label: "启用" },
                { value: "INACTIVE", label: "停用" },
              ]}
            />
          </Form.Item>
        ) : null}
        <Form.Item
          label="设为默认收款账号"
          name="isDefault"
          valuePropName="checked"
        >
          <Switch disabled={busy} />
        </Form.Item>
        {account ? (
          <Form.Item label="修改原因" name="reason">
            <Input
              maxLength={200}
              disabled={busy}
              placeholder="选填，写入资金审计"
            />
          </Form.Item>
        ) : null}
        <Alert
          type="info"
          showIcon
          title="币种固定为 CNY；停用账号会同时取消默认标记，正在清账的收款不受影响。"
        />
      </Form>
    </Modal>
  );
}

function DeactivateDialog({
  account,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  account: BankAccount;
  onClose: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const { message } = AntApp.useApp();
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function deactivate() {
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { error: problem, response } = await api.PUT(
        "/api/funds/bank-accounts/{id}",
        {
          params: { path: { id: account.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: account.version,
            status: "INACTIVE",
            isDefault: false,
            reason: reason.trim() || "停用银行账号",
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          businessError(
            problem,
            "停用失败，账号可能已被他人修改，请刷新后重试。",
          ),
        );
        return;
      }
      message.success("银行账号已停用。");
      onSaved();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title="停用银行账号"
      onCancel={busy ? undefined : onClose}
      onOk={() => void deactivate()}
      okText="确认停用"
      okButtonProps={{ danger: true }}
      cancelText="取消"
      confirmLoading={busy}
    >
      {error ? <Alert type="error" showIcon title={error} /> : null}
      <p>
        停用后 {account.accountName}（
        {maskedAccountNumber(account.accountNumber)}
        ）不能再用于新的银行收款或分配校验，历史收款与清账记录保留。
      </p>
      <Input.TextArea
        aria-label="停用原因"
        placeholder="停用原因（写入资金审计）"
        maxLength={200}
        value={reason}
        onChange={(event) => setReason(event.target.value)}
      />
    </Modal>
  );
}
