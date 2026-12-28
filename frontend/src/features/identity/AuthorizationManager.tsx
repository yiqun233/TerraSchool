import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Collapse,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import {
  actionOptionGroups,
  permissionCatalogQuery,
} from "../../shared/permissions";
import type { components } from "../../shared/generated/api";

type Account = components["schemas"]["AccountAuthorization"];
type Replacement = components["schemas"]["Replacement"];
type Option = components["schemas"]["Option"];
type RoleOption = components["schemas"]["RoleOption"];
const effects = [
  { value: "ALLOW", label: "允许" },
  { value: "DENY", label: "拒绝" },
];
const functional = "FUNCTION";
function localDeadline(value: string) {
  const date = new Date(value);
  return new Date(date.getTime() - date.getTimezoneOffset() * 60000)
    .toISOString()
    .slice(0, 19);
}
function options(...lists: (Option[] | undefined)[]) {
  const merged = new Map<string, string>();
  for (const list of lists)
    for (const item of list ?? [])
      if (item.id && item.name) merged.set(item.id, item.name);
  return [...merged].map(([value, label]) => ({ value, label }));
}
function roleOptions(...lists: (RoleOption[] | undefined)[]) {
  const merged = new Map<
    string,
    { value: string; label: string; version: number }
  >();
  for (const list of lists)
    for (const item of list ?? [])
      if (item.id && item.name && item.version != null)
        merged.set(item.id, {
          value: item.id,
          label: item.name,
          version: item.version,
        });
  return [...merged.values()];
}

/** 独立管理窗口；选择账号后才加载规则，服务端负责真正的委派和最后管理员判断。 */
const studentFieldOptions = [
  { value: "STUDENT_PHONE", label: "学员电话" },
  { value: "CONTACT_PHONE", label: "联系人及家长电话" },
  { value: "STUDENT_EMAIL", label: "学员及家长邮箱" },
  { value: "STUDENT_BIRTHDAY", label: "完整生日" },
  { value: "STUDENT_CERT", label: "证件号" },
];

export function AuthorizationManager({
  onChanged,
  fieldAdminId,
}: {
  onChanged: () => void;
  fieldAdminId?: string;
}) {
  const [open, setOpen] = useState(false);
  const [accountId, setAccountId] = useState<string>();
  const [accountSearch, setAccountSearch] = useState("");
  const [schoolSearch, setSchoolSearch] = useState("");
  const [roleSearch, setRoleSearch] = useState("");
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const accounts = useQuery({
    queryKey: ["authorization-accounts", accountSearch],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/accounts", {
        signal,
        params: { query: { search: accountSearch } },
      });
      if (!response.ok || !data)
        throw new Error("无法读取可管理账号，请检查当前权限");
      return data;
    },
  });
  const schools = useQuery({
    queryKey: ["authorization-schools", schoolSearch],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/schools", {
        signal,
        params: { query: { search: schoolSearch } },
      });
      if (!response.ok || !data) throw new Error("无法读取可管理学校");
      return data;
    },
  });
  const roles = useQuery({
    queryKey: ["authorization-roles", roleSearch],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/roles", {
        signal,
        params: { query: { search: roleSearch } },
      });
      if (!response.ok || !data) throw new Error("无法读取可分配角色");
      return data;
    },
  });
  // 动作选项由服务端目录提供，避免前端清单与后端校验脱节。
  const catalog = useQuery({ ...permissionCatalogQuery(), enabled: open });
  const account = useQuery({
    queryKey: ["account-authorization", accountId],
    enabled: open && !!accountId,
    refetchOnReconnect: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/accounts/{id}",
        { signal, params: { path: { id: accountId! } } },
      );
      if (!response.ok || !data || data.version == null)
        throw new Error("无法读取该账号授权，请检查管理范围");
      return data;
    },
  });
  const queryError =
    accounts.error ||
    schools.error ||
    roles.error ||
    account.error ||
    catalog.error;
  const close = () => {
    if (!busy) {
      setOpen(false);
      setAccountId(undefined);
      // 每次关闭都重读本人权限及业务缓存，覆盖已提交但响应丢失的情形。
      onChanged();
    }
  };
  return (
    <>
      <Button
        onClick={() => {
          setNotice("");
          setOpen(true);
        }}
      >
        管理账号授权
      </Button>
      <Modal
        title="账号授权管理"
        width={980}
        open={open}
        onCancel={close}
        mask={{ closable: !busy }}
        closable={!busy}
        keyboard={!busy}
        footer={
          <Button disabled={busy} onClick={close}>
            关闭管理
          </Button>
        }
      >
        <p>
          修改整套直接权限和学校角色分配。拒绝优先；功能级允许不授予任何学校范围。至少保留一位覆盖全部学校的有效权限管理员。
        </p>
        {notice ? <Alert title={notice} type="success" /> : null}
        <Select
          aria-label="选择账号"
          placeholder="检索并选择可管理账号"
          style={{ width: "100%" }}
          showSearch={{ filterOption: false, onSearch: setAccountSearch }}
          options={
            accounts.error || accounts.isFetching ? [] : options(accounts.data)
          }
          value={accountId}
          onChange={(value) => {
            setNotice("");
            setAccountId(value);
          }}
          disabled={busy}
        />
        {queryError ? <Alert title={queryError.message} type="error" /> : null}
        {account.isFetching && accountId ? (
          <p role="status">正在读取账号授权…</p>
        ) : null}
        {accountId && account.data && !account.isFetching && !account.error ? (
          <AuthorizationForm
            canEditFields={!!fieldAdminId && fieldAdminId !== accountId}
            key={`${accountId}:${account.data.version}`}
            account={account.data}
            actions={actionOptionGroups(catalog.data ?? [])}
            schools={options(account.data.schoolLabels, schools.data)}
            roles={roleOptions(account.data.roleLabels, roles.data)}
            onSchoolSearch={setSchoolSearch}
            onRoleSearch={setRoleSearch}
            onBusy={setBusy}
            onSaved={() => {
              setNotice("授权已保存。请重新选择账号核对最新结果。");
              setAccountId(undefined);
            }}
          />
        ) : null}
      </Modal>
    </>
  );
}

export function AuthorizationForm({
  canEditFields = false,
  account,
  actions,
  schools,
  roles,
  onSchoolSearch,
  onRoleSearch,
  onBusy,
  onSaved,
}: {
  canEditFields?: boolean;
  account: Account;
  /** 由服务端动作目录生成的分组选项；不在这里再维护一份动作清单。 */
  actions: ReturnType<typeof actionOptionGroups>;
  schools: { value: string; label: string }[];
  roles: { value: string; label: string; version: number }[];
  onSchoolSearch: (value: string) => void;
  onRoleSearch: (value: string) => void;
  onBusy: (value: boolean) => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm<Replacement>();
  const [busy, setBusy] = useState(false);
  const [blocked, setBlocked] = useState(false);
  const [error, setError] = useState("");
  const [preview, setPreview] = useState<
    components["schemas"]["AuthorizationImpactPreview"] | undefined
  >();
  const [draftRevision, setDraftRevision] = useState(0);
  const [previewRevision, setPreviewRevision] = useState<number>();
  const inFlight = useRef(false);
  // 版本固定为打开编辑时读取的值，查询刷新不能暗中替换expectedVersion。
  const snapshot = useRef({
    id: account.accountId!,
    version: account.version!,
  });
  function setWorking(value: boolean) {
    setBusy(value);
    onBusy(value);
  }
  async function previewDraft() {
    if (inFlight.current || blocked) return;
    inFlight.current = true;
    let values: Replacement;
    try {
      values = await form.validateFields();
    } catch {
      setError("请先补齐每条权限规则的操作、范围和效果");
      inFlight.current = false;
      return;
    }
    setWorking(true);
    setError("");
    setPreview(undefined);
    setPreviewRevision(undefined);
    let sent = false;
    try {
      const token = await csrf();
      sent = true;
      const { data, response } = await api.POST(
        "/api/authorization/accounts/{id}/preview",
        {
          params: { path: { id: snapshot.current.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: snapshot.current.version,
            rules: (values.rules ?? []).map((rule) => ({
              ...rule,
              schoolId:
                rule.schoolId === functional ? undefined : rule.schoolId,
            })),
            assignments: values.assignments ?? [],
            ...(canEditFields
              ? { studentFields: values.studentFields ?? [] }
              : {}),
          },
        },
      );
      if (!response.ok || !data) {
        if (response.status === 409 || response.status === 403)
          setBlocked(true);
        setError(
          response.status === 409
            ? "授权或角色定义已变化，请关闭后重新读取"
            : response.status === 403
              ? "当前没有管理权限或草稿超出委派范围，请重新读取"
              : "无法预览保存结果，请检查规则后重试",
        );
        return;
      }
      setPreview(data);
      setPreviewRevision(draftRevision);
    } catch {
      setError(
        sent
          ? "预览请求未完成，请重试；本次没有提交授权修改"
          : "无法获取安全令牌，请重试",
      );
    } finally {
      inFlight.current = false;
      setWorking(false);
    }
  }
  async function save(values: Replacement) {
    if (inFlight.current || blocked) return;
    if (!preview || previewRevision !== draftRevision) {
      setError("请先预览当前草稿的最终权限，再保存");
      return;
    }
    inFlight.current = true;
    setWorking(true);
    setError("");
    let sent = false;
    try {
      const token = await csrf();
      sent = true;
      const { response, error: problem } = await api.POST(
        "/api/authorization/accounts/{id}/replace",
        {
          params: { path: { id: snapshot.current.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: snapshot.current.version,
            rules: (values.rules ?? []).map((rule) => ({
              ...rule,
              schoolId:
                rule.schoolId === functional ? undefined : rule.schoolId,
            })),
            assignments: values.assignments ?? [],
            ...(canEditFields
              ? { studentFields: values.studentFields ?? [] }
              : {}),
          },
        },
      );
      if (!response.ok) {
        const code = (problem as { code?: string } | undefined)?.code;
        const trace = response.headers?.get("X-Trace-Id");
        const reference =
          trace && /^[0-9a-f-]{36}$/i.test(trace)
            ? `（追踪编号：${trace}）`
            : "";
        const message =
          code === "LAST_AUTHORIZATION_ADMINISTRATOR"
            ? "不能移除最后一位有效权限管理员"
            : response.status === 409
              ? "授权已变化，请关闭后重新读取，再决定修改"
              : response.status === 403
                ? "当前没有管理权限或已超出委派范围，请重新读取"
                : response.status >= 500 || response.status === 408
                  ? "保存结果尚未确认，请关闭后重新读取核对"
                  : "保存失败，请核对规则后重试";
        if (
          response.status >= 500 ||
          response.status === 408 ||
          response.status === 409 ||
          response.status === 403
        )
          setBlocked(true);
        setError(message + reference);
        return;
      }
      onSaved();
    } catch {
      if (sent) setBlocked(true);
      setError(
        sent
          ? "保存结果尚未确认，请关闭后重新读取核对，勿直接重复提交"
          : "无法获取安全令牌，请重试",
      );
    } finally {
      inFlight.current = false;
      setWorking(false);
    }
  }
  return (
    <Form
      form={form}
      layout="vertical"
      initialValues={{
        rules: (account.rules ?? []).map((rule) => ({
          ...rule,
          schoolId: rule.schoolId ?? functional,
        })),
        assignments: account.assignments ?? [],
        studentFields: account.studentFields ?? [],
      }}
      onValuesChange={() => {
        setDraftRevision((revision) => revision + 1);
        setPreview(undefined);
        setPreviewRevision(undefined);
        setError("");
      }}
      onFinish={save}
      disabled={busy || blocked}
    >
      <Typography.Title level={5}>
        {account.login}
        {account.active ? "" : "（停用账号）"}
      </Typography.Title>
      <p>
        当前有效：可查看{account.effective?.readableSchoolIds?.length ?? 0}
        所，可维护{account.effective?.maintainableSchoolIds?.length ?? 0}
        所，可管理授权{account.effective?.manageableSchoolIds?.length ?? 0}
        所。下方为待保存规则。
      </p>
      {account.effective?.tenantAdmin ? (
        <Alert
          type="info"
          showIcon
          title="这是租户最高管理员账号。普通权限规则不能收窄其机构级权限；如需限制，须通过受控的管理员身份交接处理。"
          style={{ marginBottom: 16 }}
        />
      ) : null}
      {!account.active ? (
        <Alert
          type="warning"
          showIcon
          title="账号已停用，预览仅展示恢复后配置；停用期间所有权限均不生效。"
          style={{ marginBottom: 16 }}
        />
      ) : null}
      {error ? <Alert title={error} type="error" /> : null}
      <Typography.Title level={5}>直接权限</Typography.Title>
      <Form.List name="rules">
        {(fields, { add, remove }) => (
          <>
            {fields.map((field) => (
              <Space key={field.key} wrap align="start">
                <Form.Item
                  name={[field.name, "action"]}
                  rules={[{ required: true, message: "请选择操作" }]}
                >
                  <Select
                    aria-label="权限操作"
                    style={{ width: 150 }}
                    options={actions}
                  />
                </Form.Item>
                <Form.Item
                  name={[field.name, "schoolId"]}
                  rules={[{ required: true, message: "请选择范围" }]}
                >
                  <Select
                    aria-label="权限学校"
                    style={{ width: 250 }}
                    showSearch={{
                      filterOption: false,
                      onSearch: onSchoolSearch,
                    }}
                    options={[
                      { value: functional, label: "仅功能级（不含学校范围）" },
                      ...schools,
                    ]}
                  />
                </Form.Item>
                <Form.Item
                  name={[field.name, "effect"]}
                  rules={[{ required: true, message: "请选择效果" }]}
                >
                  <Select
                    aria-label="允许或拒绝"
                    style={{ width: 100 }}
                    options={effects}
                  />
                </Form.Item>
                <Form.Item
                  name={[field.name, "expiresAt"]}
                  label="支援截止"
                  getValueProps={(value?: string) => ({
                    value: value ? localDeadline(value) : "",
                  })}
                  normalize={(value: string) =>
                    value ? new Date(value).toISOString() : undefined
                  }
                >
                  <Input type="datetime-local" step={1} aria-label="支援截止" />
                </Form.Item>
                <Form.Item name={[field.name, "reason"]}>
                  <Input
                    aria-label="授权原因"
                    placeholder="临时支援须填原因"
                    maxLength={200}
                  />
                </Form.Item>
                <Button onClick={() => remove(field.name)}>移除规则</Button>
              </Space>
            ))}
            <Button
              onClick={() =>
                add({
                  action: "ORGANIZATION_READ",
                  schoolId: functional,
                  effect: "ALLOW",
                })
              }
            >
              添加直接权限
            </Button>
          </>
        )}
      </Form.List>
      <Typography.Title level={5}>学员档案字段例外</Typography.Title>
      <p>
        只对所选学校内可访问的学员生效。显式拒绝优先，移除例外后恢复原权限。不会授予学校范围或导出、打印权限。
      </p>
      {!canEditFields && <p>仅机构管理员可修改其他账号的字段例外。</p>}
      <Form.List name="studentFields">
        {(fields, { add, remove }) => (
          <>
            {fields.map((field) => (
              <Space wrap key={field.key} align="start">
                <Form.Item
                  name={[field.name, "schoolId"]}
                  rules={[{ required: true, message: "请选择学校" }]}
                >
                  <Select
                    aria-label="字段学校"
                    placeholder="选择学校"
                    style={{ width: 220 }}
                    options={schools}
                    disabled={!canEditFields}
                    showSearch={{
                      filterOption: false,
                      onSearch: onSchoolSearch,
                    }}
                  />
                </Form.Item>
                <Form.Item
                  name={[field.name, "fieldKey"]}
                  rules={[{ required: true, message: "请选择字段" }]}
                >
                  <Select
                    aria-label="档案字段"
                    placeholder="选择字段"
                    style={{ width: 180 }}
                    options={studentFieldOptions}
                    disabled={!canEditFields}
                  />
                </Form.Item>
                <Form.Item
                  name={[field.name, "effect"]}
                  rules={[{ required: true, message: "请选择效果" }]}
                >
                  <Select
                    aria-label="字段效果"
                    style={{ width: 108 }}
                    options={effects}
                    disabled={!canEditFields}
                  />
                </Form.Item>
                {canEditFields && (
                  <Button onClick={() => remove(field.name)}>
                    移除字段例外
                  </Button>
                )}
              </Space>
            ))}
            {canEditFields && (
              <Button
                disabled={fields.length >= 200}
                onClick={() => add({ effect: "DENY" })}
              >
                添加字段例外
              </Button>
            )}
          </>
        )}
      </Form.List>
      <Typography.Title level={5}>学校角色分配</Typography.Title>
      <Form.List name="assignments">
        {(fields, { add, remove }) => (
          <>
            {fields.map((field) => (
              <Space key={field.key} wrap align="start">
                <Form.Item
                  name={[field.name, "roleId"]}
                  rules={[{ required: true, message: "请选择角色" }]}
                >
                  <Select
                    aria-label="分配角色"
                    onChange={(value) =>
                      form.setFieldValue(
                        ["assignments", field.name, "expectedRoleVersion"],
                        roles.find((role) => role.value === value)?.version,
                      )
                    }
                    style={{ width: 250 }}
                    showSearch={{ filterOption: false, onSearch: onRoleSearch }}
                    options={roles}
                  />
                </Form.Item>
                <Form.Item
                  name={[field.name, "expectedRoleVersion"]}
                  hidden
                  rules={[
                    { required: true, message: "请重新选择当前版本的角色" },
                  ]}
                >
                  <Input type="hidden" />
                </Form.Item>
                <Form.Item
                  name={[field.name, "schoolId"]}
                  rules={[{ required: true, message: "请选择学校" }]}
                >
                  <Select
                    aria-label="角色学校"
                    style={{ width: 250 }}
                    showSearch={{
                      filterOption: false,
                      onSearch: onSchoolSearch,
                    }}
                    options={schools}
                  />
                </Form.Item>
                <Button onClick={() => remove(field.name)}>移除分配</Button>
              </Space>
            ))}
            <Button onClick={() => add({})}>添加学校角色</Button>
          </>
        )}
      </Form.List>
      {preview && canEditFields && (
        <Alert
          type="warning"
          showIcon
          title="保存后的字段例外"
          description={
            (
              form.getFieldValue(
                "studentFields",
              ) as Replacement["studentFields"]
            )
              ?.map((rule) =>
                [
                  schools.find((x) => x.value === rule.schoolId)?.label ??
                    rule.schoolId,
                  studentFieldOptions.find((x) => x.value === rule.fieldKey)
                    ?.label,
                  rule.effect === "DENY" ? "拒绝" : "允许",
                ].join(" · "),
              )
              .join("，") || "无例外，沿用原有动作及学校范围。"
          }
        />
      )}
      {preview ? (
        <section aria-label="保存后权限预览" style={{ marginTop: 24 }}>
          <Typography.Title level={5}>保存后有效权限与来源</Typography.Title>
          <p role="status">
            账号 {account.login} · 生效{" "}
            {preview.actions?.filter((action) => action.granted).length ?? 0} /{" "}
            {preview.actions?.length ?? 0}{" "}
            项。请核对学校范围及拒绝规则后再保存。
          </p>
          <Collapse
            items={[
              ...new Set(
                preview.actions?.map((action) => action.group ?? "其他"),
              ),
            ].map((group) => ({
              key: group,
              label: group,
              children: (
                <Space orientation="vertical" style={{ width: "100%" }}>
                  {(preview.actions ?? [])
                    .filter((action) => (action.group ?? "其他") === group)
                    .map((action) => (
                      <div key={action.action}>
                        <Typography.Text strong>{action.label}</Typography.Text>
                        {action.tenantAdminOverride ? (
                          <Typography.Text type="secondary">
                            {" "}
                            · 租户管理员覆盖
                          </Typography.Text>
                        ) : null}
                        <div>
                          最终效果：
                          {!action.granted
                            ? "未授予"
                            : action.scope === "TENANT"
                              ? "机构级有效（不按学校区分）"
                              : action.schools?.length
                                ? action.schools
                                    .map((school) => school.name)
                                    .join("、")
                                : "动作已开通，但没有学校数据范围"}
                        </div>
                        {action.sources?.length ? (
                          <ul>
                            {action.sources.map((source, index) => (
                              <li
                                key={`${source.type}-${source.roleId}-${source.effect}-${index}`}
                              >
                                {source.type === "ROLE"
                                  ? `角色「${source.name}」`
                                  : "账号直接权限"}
                                {source.functionalOnly
                                  ? "（仅功能级）"
                                  : source.schools?.length
                                    ? `（${source.schools.map((school) => school.name).join("、")}）`
                                    : "（未指定学校）"}
                                {source.effect === "DENY" ? "：拒绝" : "：允许"}
                              </li>
                            ))}
                          </ul>
                        ) : (
                          <Typography.Text type="secondary">
                            尚无直接规则或角色授权来源
                          </Typography.Text>
                        )}
                      </div>
                    ))}
                </Space>
              ),
            }))}
          />
        </section>
      ) : null}
      <Form.Item style={{ marginTop: 24 }}>
        <Space wrap>
          <Button onClick={previewDraft} loading={busy} disabled={blocked}>
            预览保存后权限
          </Button>
          <Button
            type="primary"
            htmlType="submit"
            loading={busy}
            disabled={blocked || !preview || previewRevision !== draftRevision}
          >
            保存整套授权
          </Button>
        </Space>
      </Form.Item>
    </Form>
  );
}
