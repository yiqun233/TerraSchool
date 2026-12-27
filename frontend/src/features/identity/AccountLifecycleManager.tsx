import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  Modal,
  Popconfirm,
  Select,
  Space,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
type View = components["schemas"]["AccountView"];
type Create = components["schemas"]["CreateAccount"];
type AccountAuthorization = components["schemas"]["AccountAuthorization"];
type AccountOption = components["schemas"]["Option"];

function configuredScope(authorization: AccountAuthorization) {
  const schools = new Map(
    (authorization.schoolLabels ?? []).map((school) => [
      school.id,
      school.name,
    ]),
  );
  const roles = new Map(
    (authorization.roleLabels ?? []).map((role) => [role.id, role.name]),
  );
  const lines = (authorization.assignments ?? []).map(
    (assignment) =>
      `角色：${roles.get(assignment.roleId) ?? "未知角色"} · 学校：${schools.get(assignment.schoolId) ?? "未知学校"}`,
  );
  for (const rule of authorization.rules ?? []) {
    lines.push(
      `直接权限：${rule.action}（${rule.effect}） · ${rule.schoolId ? (schools.get(rule.schoolId) ?? "未知学校") : "租户范围"}`,
    );
  }
  if (authorization.effective?.tenantAdmin)
    lines.unshift("租户管理员：覆盖本租户全部学校");
  return lines.length ? lines : ["未配置角色或直接权限；启用后仍无业务权限"];
}

export function AccountLifecycleManager({
  onClosed,
}: {
  onClosed: () => void;
}) {
  const [open, setOpen] = useState(false),
    [search, setSearch] = useState(""),
    [selected, setSelected] = useState<string>();
  const [batchMode, setBatchMode] = useState(false);
  const [creating, setCreating] = useState(false),
    [busy, setBusy] = useState(false),
    [notice, setNotice] = useState("");
  const list = useQuery({
    queryKey: ["lifecycle-options", search],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/accounts", {
        signal,
        params: { query: { search } },
      });
      if (!response.ok || !data) throw new Error("无法读取可管理账号");
      return data;
    },
  });
  const account = useQuery({
    queryKey: ["account-lifecycle", selected],
    enabled: open && !!selected,
    refetchOnReconnect: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/account-lifecycle/{id}",
        { signal, params: { path: { id: selected! } } },
      );
      if (!response.ok || !data || data.version == null)
        throw new Error("无法读取账号，请检查管理范围");
      return data;
    },
  });
  function close() {
    if (!busy) {
      setOpen(false);
      setSelected(undefined);
      setCreating(false);
      setBatchMode(false);
      onClosed();
    }
  }
  function saved() {
    setNotice("账号操作已完成，请重新选择账号核对当前状态。");
    setSelected(undefined);
    setCreating(false);
    setBatchMode(false);
    void list.refetch();
  }
  return (
    <>
      <Button
        onClick={() => {
          setOpen(true);
          setNotice("");
        }}
      >
        管理账号
      </Button>
      <Modal
        title="账号管理"
        open={open}
        width={720}
        onCancel={close}
        mask={{ closable: !busy }}
        closable={!busy}
        keyboard={!busy}
        footer={
          <Button disabled={busy} onClick={close}>
            关闭账号管理
          </Button>
        }
      >
        <p>
          账号与员工档案各自维护。停用、密码重置或撤销会话后，已有登录需要重新认证。
        </p>
        <Space wrap>
          <Select
            aria-label="选择管理账号"
            placeholder="按登录名搜索"
            style={{ width: 360 }}
            value={selected}
            disabled={busy}
            showSearch={{ filterOption: false, onSearch: setSearch }}
            options={
              list.error || list.isFetching
                ? []
                : (list.data ?? []).map((item) => ({
                    value: item.id!,
                    label: item.name!,
                  }))
            }
            onChange={(id) => {
              setSelected(id);
              setCreating(false);
              setNotice("");
            }}
          />
          <Button
            disabled={busy}
            onClick={() => {
              setSelected(undefined);
              setCreating(false);
              setBatchMode(true);
              setNotice("");
            }}
          >
            批量启停账号
          </Button>
          <Button
            disabled={busy}
            onClick={() => {
              setSelected(undefined);
              setCreating(true);
              setBatchMode(false);
              setNotice("");
            }}
          >
            创建账号
          </Button>
        </Space>
        {notice ? <Alert title={notice} type="success" /> : null}
        {list.error || account.error ? (
          <Alert title={(list.error || account.error)?.message} type="error" />
        ) : null}
        {account.isFetching && selected ? (
          <p role="status">正在读取账号状态…</p>
        ) : null}
        {batchMode ? (
          <AccountStatusBatchForm
            accounts={(list.data ?? []) as AccountOption[]}
            onSearch={setSearch}
            onBusy={setBusy}
            onSaved={saved}
          />
        ) : creating ? (
          <AccountCreateForm key="create" onBusy={setBusy} onSaved={saved} />
        ) : selected &&
          account.data &&
          !account.isFetching &&
          !account.error ? (
          <AccountEditForm
            key={`${selected}:${account.data.version}`}
            account={account.data}
            onBusy={setBusy}
            onSaved={saved}
          />
        ) : null}
      </Modal>
    </>
  );
}
export function AccountCreateForm({
  onBusy,
  onSaved,
}: {
  onBusy: (value: boolean) => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm<Create>();
  const [busy, setBusy] = useState(false),
    [blocked, setBlocked] = useState(false),
    [error, setError] = useState("");
  const inFlight = useRef(false);
  async function save(values: Create) {
    if (inFlight.current || blocked) return;
    inFlight.current = true;
    setBusy(true);
    onBusy(true);
    setError("");
    let sent = false;
    try {
      const token = await csrf();
      sent = true;
      const { response, error: problem } = await api.POST(
        "/api/authorization/account-lifecycle",
        { headers: { [token.headerName!]: token.token! }, body: values },
      );
      form.resetFields(["password"]);
      if (!response.ok) {
        const code = (problem as { code?: string } | undefined)?.code;
        if (response.status >= 500 || response.status === 408) {
          setBlocked(true);
          setError("创建结果尚未确认，请关闭后按登录名检索核对。");
        } else
          setError(
            code === "ACCOUNT_LOGIN_UNAVAILABLE"
              ? "该登录名不可用，请核对后使用其他登录名。"
              : "创建失败，请核对登录名和密码要求。",
          );
        return;
      }
      onSaved();
    } catch {
      form.resetFields(["password"]);
      if (sent) setBlocked(true);
      setError(
        sent
          ? "创建结果尚未确认，请关闭后按登录名检索核对。"
          : "无法获取安全令牌，请重试。",
      );
    } finally {
      inFlight.current = false;
      setBusy(false);
      onBusy(false);
    }
  }
  return (
    <Form
      form={form}
      layout="vertical"
      onFinish={save}
      disabled={busy || blocked}
    >
      <Typography.Title level={5}>创建账号</Typography.Title>
      <p>新账号默认没有业务权限，请另行配置授权。</p>
      {error ? <Alert title={error} type="error" /> : null}
      <Form.Item
        name="login"
        label="登录名"
        rules={[{ required: true, whitespace: true, message: "请输入登录名" }]}
      >
        <Input maxLength={150} autoComplete="off" />
      </Form.Item>
      <Form.Item
        name="password"
        label="初始密码"
        rules={[{ required: true, min: 12, message: "密码至少12字符" }]}
        extra="至少12字符，UTF-8不超过72字节。"
      >
        <Input.Password autoComplete="new-password" />
      </Form.Item>
      <Button type="primary" htmlType="submit" loading={busy}>
        创建账号
      </Button>
    </Form>
  );
}

export function AccountStatusBatchForm({
  accounts,
  onSearch,
  onBusy,
  onSaved,
}: {
  accounts: AccountOption[];
  onSearch: (value: string) => void;
  onBusy: (value: boolean) => void;
  onSaved: () => void;
}) {
  const [selected, setSelected] = useState<string[]>([]);
  const [preview, setPreview] =
    useState<components["schemas"]["AccountStatusPreview"]>();
  const [busy, setBusy] = useState(false),
    [blocked, setBlocked] = useState(false),
    [error, setError] = useState("");
  const inFlight = useRef(false);
  const previewAccounts = preview?.accounts?.filter(
    (item): item is { account: View; authorization: AccountAuthorization } =>
      !!item.account && !!item.authorization,
  );
  function setOperationBusy(value: boolean) {
    setBusy(value);
    onBusy(value);
  }
  async function readPreview(active: boolean) {
    if (inFlight.current || blocked || selected.length === 0) return;
    inFlight.current = true;
    setOperationBusy(true);
    setError("");
    setPreview(undefined);
    try {
      const token = await csrf();
      const result = await api.POST(
        "/api/authorization/account-lifecycle/status/preview",
        {
          headers: { [token.headerName!]: token.token! },
          body: { active, accountIds: selected },
        },
      );
      if (!result.response.ok || !result.data) {
        setError(
          result.response.status === 403
            ? "无法读取所选账号，请检查当前管理范围。"
            : "无法生成预览，请重新读取账号并重试。",
        );
        return;
      }
      setPreview(result.data);
    } catch {
      setError("无法读取预览，请检查连接后重试。");
    } finally {
      inFlight.current = false;
      setOperationBusy(false);
    }
  }
  async function commit() {
    if (inFlight.current || blocked || !preview || !previewAccounts?.length)
      return;
    inFlight.current = true;
    setOperationBusy(true);
    setError("");
    let sent = false;
    try {
      const token = await csrf();
      sent = true;
      const result = await api.POST(
        "/api/authorization/account-lifecycle/status/batch",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            active: preview.active,
            accounts: previewAccounts.map(({ account, authorization }) => ({
              accountId: account.id!,
              expectedVersion: account.version!,
              expectedAuthorizationVersion: authorization.version!,
            })),
          },
        },
      );
      if (!result.response.ok) {
        const code = (result.error as { code?: string } | undefined)?.code;
        if (result.response.status >= 500 || result.response.status === 408)
          setBlocked(true);
        setPreview(undefined);
        setError(
          code === "LAST_AUTHORIZATION_ADMINISTRATOR"
            ? "操作已整体回滚：不能移除最后一位有效权限管理员。"
            : code === "ACCOUNT_AUTHORIZATION_VERSION_CONFLICT"
              ? "授权在预览后发生变化，操作已整体回滚；请重新读取并核对。"
              : code === "ACCOUNT_VERSION_CONFLICT"
                ? "账号状态在预览后发生变化，操作已整体回滚；请重新读取。"
                : result.response.status === 403
                  ? "操作超出当前管理范围，操作已整体回滚。"
                  : result.response.status >= 500 ||
                      result.response.status === 408
                    ? "操作结果尚未确认，请关闭窗口后重新读取全部账号状态。"
                    : "批量操作未完成，操作已整体回滚；请重新读取并核对。",
        );
        return;
      }
      onSaved();
    } catch {
      if (sent) setBlocked(true);
      setPreview(undefined);
      setError(
        sent
          ? "操作结果尚未确认，请关闭窗口后重新读取全部账号状态。"
          : "无法获取安全令牌，请重试。",
      );
    } finally {
      inFlight.current = false;
      setOperationBusy(false);
    }
  }
  const canPreview = selected.length > 0 && selected.length <= 20;
  return (
    <section aria-label="批量账号启停">
      <Typography.Title level={5}>批量启停账号</Typography.Title>
      <p>最多选择20个账号。批量操作在一次事务中提交，任何冲突都会整体回滚。</p>
      {error ? <Alert title={error} type="error" /> : null}
      <Select
        aria-label="选择批量账号"
        mode="multiple"
        maxCount={20}
        placeholder="按登录名搜索并选择账号"
        style={{ width: "100%" }}
        showSearch={{ filterOption: false, onSearch }}
        options={accounts.map((item) => ({
          value: item.id!,
          label: item.name!,
        }))}
        value={selected}
        disabled={busy || blocked}
        onChange={(values) => {
          setSelected(values);
          setPreview(undefined);
          setError("");
        }}
      />
      <Space wrap style={{ marginTop: 12 }}>
        <Button
          disabled={!canPreview || busy || blocked}
          onClick={() => void readPreview(true)}
        >
          预览启用范围
        </Button>
        <Button
          disabled={!canPreview || busy || blocked}
          onClick={() => void readPreview(false)}
        >
          预览停用账号
        </Button>
      </Space>
      {busy ? <p role="status">正在校验账号和授权范围…</p> : null}
      {preview && previewAccounts?.length ? (
        <div>
          <Typography.Title level={5}>
            {preview.active ? "启用范围确认" : "停用账号确认"}
          </Typography.Title>
          <ul>
            {previewAccounts.map(({ account, authorization }) => (
              <li key={account.id}>
                <strong>{account.login}</strong>：
                {account.active ? "当前可用" : "当前已停用"}
                {preview.active ? (
                  <ul>
                    {configuredScope(authorization).map((line) => (
                      <li key={line}>{line}</li>
                    ))}
                  </ul>
                ) : null}
              </li>
            ))}
          </ul>
          <Button
            type="primary"
            disabled={busy || blocked}
            onClick={() => void commit()}
          >
            确认批量{preview.active ? "启用" : "停用"}
          </Button>
        </div>
      ) : null}
    </section>
  );
}

export function AccountEditForm({
  account,
  onBusy,
  onSaved,
}: {
  account: View;
  onBusy: (value: boolean) => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm<{ password: string }>();
  const [loginForm] = Form.useForm<{ login: string }>();
  const [busy, setBusy] = useState(false),
    [blocked, setBlocked] = useState(false),
    [error, setError] = useState("");
  const inFlight = useRef(false);
  const snapshot = useRef({
    id: account.id!,
    version: account.version!,
    active: account.active!,
  });
  const authorization = useQuery({
    queryKey: ["account-activation-preview", account.id],
    enabled: !account.active,
    refetchOnReconnect: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/accounts/{id}",
        { signal, params: { path: { id: account.id! } } },
      );
      if (!response.ok || !data || data.version == null)
        throw new Error("无法读取启用前授权范围，请检查管理范围");
      return data;
    },
  });
  async function perform(
    operation:
      | "status"
      | "reset-password"
      | "revoke-sessions"
      | "rename-login"
      | "revoke",
    value?: string,
    expectedAuthorizationVersion?: number,
  ) {
    if (inFlight.current || blocked) return;
    if (
      operation === "status" &&
      !snapshot.current.active &&
      expectedAuthorizationVersion == null
    ) {
      setError("启用前需要先读取并核对授权范围。");
      return;
    }
    inFlight.current = true;
    setBusy(true);
    onBusy(true);
    setError("");
    let sent = false;
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      const params = { path: { id: snapshot.current.id } };
      sent = true;
      const result =
        operation === "status"
          ? await api.POST("/api/authorization/account-lifecycle/{id}/status", {
              params,
              headers,
              body: {
                expectedVersion: snapshot.current.version,
                active: !snapshot.current.active,
                ...(!snapshot.current.active
                  ? { expectedAuthorizationVersion }
                  : {}),
              },
            })
          : operation === "reset-password"
            ? await api.POST(
                "/api/authorization/account-lifecycle/{id}/reset-password",
                {
                  params,
                  headers,
                  body: {
                    expectedVersion: snapshot.current.version,
                    password: value,
                  },
                },
              )
            : operation === "revoke-sessions"
              ? await api.POST(
                  "/api/authorization/account-lifecycle/{id}/revoke-sessions",
                  {
                    params,
                    headers,
                    body: { expectedVersion: snapshot.current.version },
                  },
                )
              : operation === "revoke"
                ? await api.POST(
                    "/api/authorization/account-lifecycle/{id}/revoke",
                    {
                      params,
                      headers,
                      body: { expectedVersion: snapshot.current.version },
                    },
                  )
                : await api.POST(
                    "/api/authorization/account-lifecycle/{id}/rename-login",
                    {
                      params,
                      headers,
                      body: {
                        expectedVersion: snapshot.current.version,
                        login: value,
                      },
                    },
                  );
      form.resetFields(["password"]);
      if (!result.response.ok) {
        const status = result.response.status,
          code = (result.error as { code?: string } | undefined)?.code;
        const unavailableLogin =
          operation === "rename-login" && code === "ACCOUNT_LOGIN_UNAVAILABLE";
        if (
          status === 403 ||
          (status === 409 && !unavailableLogin) ||
          status === 408 ||
          status >= 500
        )
          setBlocked(true);
        setError(
          unavailableLogin
            ? "该登录名已被当前账号、其他账号或历史登录名占用，请更换登录名。"
            : code === "LAST_AUTHORIZATION_ADMINISTRATOR"
              ? "不能停用最后一位有效权限管理员。"
              : code === "ACCOUNT_AUTHORIZATION_VERSION_CONFLICT"
                ? "授权范围已变化，请关闭后重新读取并核对。"
                : status === 409
                  ? "账号状态已变化，请关闭后重新读取。"
                  : status === 403
                    ? "无权操作该账号，请重新读取。"
                    : status === 408 || status >= 500
                      ? "操作结果尚未确认，请关闭后重新读取核对。"
                      : "操作失败，请检查密码要求。",
        );
        return;
      }
      onSaved();
    } catch {
      form.resetFields(["password"]);
      if (sent) setBlocked(true);
      setError(
        sent
          ? "操作结果尚未确认，请关闭后重新读取核对。"
          : "无法获取安全令牌，请重试。",
      );
    } finally {
      inFlight.current = false;
      setBusy(false);
      onBusy(false);
    }
  }
  return (
    <div>
      <Typography.Title level={5}>
        {account.login}（{account.active ? "可用" : "已停用"}）
      </Typography.Title>
      {error ? <Alert title={error} type="error" /> : null}
      {!account.active ? (
        <div>
          {authorization.isFetching ? (
            <p role="status">正在读取启用后的权限范围…</p>
          ) : null}
          {authorization.error ? (
            <Alert title={authorization.error.message} type="error" />
          ) : null}
          {authorization.data ? (
            <Alert
              type="info"
              title="请先核对启用后恢复的权限范围"
              description={
                <ul>
                  {configuredScope(authorization.data).map((line) => (
                    <li key={line}>{line}</li>
                  ))}
                </ul>
              }
            />
          ) : null}
        </div>
      ) : null}
      <Form
        form={loginForm}
        layout="vertical"
        initialValues={{ login: account.login }}
        onFinish={(values) => void perform("rename-login", values.login)}
        disabled={busy || blocked}
      >
        <Form.Item
          name="login"
          label="新登录名"
          rules={[
            { required: true, whitespace: true, message: "请输入新登录名" },
            { max: 150, message: "登录名最多150字符" },
          ]}
          extra="旧登录名将立即停止登录；账号被撤销后，原登录名可由新账号重新使用。"
        >
          <Input autoComplete="off" maxLength={150} />
        </Form.Item>
        <Button type="primary" htmlType="submit" loading={busy}>
          修改登录名
        </Button>
      </Form>
      <Space wrap>
        <Button
          disabled={busy || blocked || (!account.active && !authorization.data)}
          onClick={() =>
            void perform("status", undefined, authorization.data?.version)
          }
        >
          {account.active ? "停用账号" : "启用账号"}
        </Button>
        <Button
          disabled={busy || blocked}
          onClick={() => void perform("revoke-sessions")}
        >
          撤销所有登录
        </Button>
        <Popconfirm
          title={`确认撤销账号“${account.login}”？`}
          description="账号将停用并归档，登录名可重新分配。仅需临时限制登录时，请选择停用账号。"
          okText="确认撤销"
          cancelText="取消"
          okButtonProps={{
            danger: true,
            disabled: busy || blocked || !account.active,
          }}
          onConfirm={() => perform("revoke")}
        >
          <Button danger disabled={busy || blocked || !account.active}>
            撤销账号
          </Button>
        </Popconfirm>
      </Space>
      <p style={{ color: "var(--ts-muted, #666)", margin: "4px 0 0" }}>
        撤销账号会停用该账号并把登录名归档为 原名#revoked-时间戳，历史记录保留；
        被撤销的登录名随后可以由新账号重新使用。
      </p>
      <Form
        form={form}
        layout="vertical"
        onFinish={(values) => void perform("reset-password", values.password)}
        disabled={busy || blocked}
      >
        <Form.Item
          name="password"
          label="临时密码"
          rules={[{ required: true, min: 12, message: "密码至少12字符" }]}
          extra="至少12字符，UTF-8不超过72字节。管理员设置的只是临时密码，员工下次登录必须先改为自己的密码；请通过安全方式告知本人，系统不会再次显示该密码。"
        >
          <Input.Password autoComplete="new-password" />
        </Form.Item>
        <Button htmlType="submit" loading={busy}>
          重置密码并撤销登录
        </Button>
      </Form>
    </div>
  );
}
