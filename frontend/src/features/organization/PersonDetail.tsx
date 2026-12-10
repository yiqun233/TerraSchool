import { type ReactNode, useId, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Form, Input, Modal, Select } from "antd";
import { useNavigate } from "react-router-dom";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";
import detailStyles from "./ResourceDetails.module.css";
import styles from "./PersonDetail.module.css";
import { typeLabel } from "./personTypes";

type Resource = components["schemas"]["ResourceView"];
type Role = components["schemas"]["RoleOption"];
type Option = components["schemas"]["Option"];
type AccountLink = components["schemas"]["AccountLink"];
type AccountAuthorization = components["schemas"]["AccountAuthorization"];
type Assignment = components["schemas"]["Assignment"];

type Provision = {
  login: string;
  password: string;
  roleId: string;
  schoolId: string;
};

/** 服务端读回的事实：员工绑定是权威入口，账号授权只在已绑定时读取。 */
type ServerFacts = {
  link: AccountLink;
  authorization: AccountAuthorization | null;
  authorizationError: boolean;
};

type StepState = "done" | "current" | "pending" | "unknown" | "blocked";

type ReadResult =
  | { ok: true; facts: ServerFacts }
  | { ok: false; forbidden: boolean };

const stepLabels: Record<StepState, string> = {
  done: "已完成",
  current: "下一步",
  pending: "未开始",
  unknown: "待核对",
  blocked: "需复核",
};

const accountError: Record<string, string> = {
  ACCOUNT_LOGIN_UNAVAILABLE: "该登录名已被占用，请换一个。",
  ACCOUNT_PASSWORD_WEAK: "初始密码不满足要求（至少 12 个字符）。",
  EMPLOYEE_ACCOUNT_ALREADY_LINKED:
    "该员工已被其他管理员绑定账号，请核对后继续。",
};

function Item({ label, value }: { label: string; value?: string | null }) {
  return (
    <div className={styles.item}>
      <span className={styles.label}>{label}</span>
      <span className={styles.value}>{value?.trim() ? value : "—"}</span>
    </div>
  );
}

function Step({
  index,
  title,
  state,
  children,
}: {
  index: number;
  title: string;
  state: StepState;
  children?: ReactNode;
}) {
  const stateClass = {
    done: styles.stepDone,
    current: styles.stepCurrent,
    pending: styles.stepPending,
    unknown: styles.stepUnknown,
    blocked: styles.stepBlocked,
  }[state];
  return (
    <li
      className={`${styles.step} ${stateClass}`}
      data-state={state}
      aria-label={`${title}：${stepLabels[state]}`}
    >
      <span className={styles.stepIndex} aria-hidden="true">
        {state === "done" ? "✓" : index}
      </span>
      <div className={styles.stepBody}>
        <div className={styles.stepHead}>
          <strong>{title}</strong>
          <span className={styles.stepState}>{stepLabels[state]}</span>
        </div>
        {children ? <div className={styles.stepDetail}>{children}</div> : null}
      </div>
    </li>
  );
}

/** 人员详情：一个人一条主档，教师身份与登录账号都是其上的可选扩展。 */
export function PersonDetail({
  row,
  onSaved,
}: {
  row: Resource;
  onSaved: () => void;
}) {
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const formId = useId();
  const [form] = Form.useForm<Provision>();
  const [open, setOpen] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [notice, setNotice] = useState(""),
    [lockedMessage, setLockedMessage] = useState(""),
    [uncertain, setUncertain] = useState(false),
    // 本次明确要求授予的角色；刷新后为空时退回“至少一条学校角色”的服务端事实。
    [roleTarget, setRoleTarget] = useState<{
      roleId: string;
      schoolId: string;
    } | null>(null);
  const sending = useRef(false);
  const pendingOnboarding = useRef<{
    employeeId: string;
    login: string;
    requestId: string;
  } | null>(null);
  const id = row.id!;

  const personnel = useQuery({
    queryKey: ["person-detail", id],
    enabled: open,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/employees/{id}/personnel",
        { signal, params: { path: { id } } },
      );
      // 人事档案需要单独权限，读不到时只展示主档字段。
      return response.ok ? (data ?? null) : null;
    },
  });
  const facts = useQuery({
    queryKey: ["person-onboarding", id],
    enabled: open,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }): Promise<ServerFacts> => {
      const link = await api.GET(
        "/api/organization/employees/{id}/account-link",
        { signal, params: { path: { id } } },
      );
      if (!link.response.ok || !link.data || link.data.version == null)
        throw new Error(
          link.response.status === 403
            ? "需要员工维护及账号授权管理权限。"
            : "无法读取员工账号绑定状态，请稍后重试。",
        );
      const accountId = link.data.accountId;
      if (!accountId)
        return {
          link: link.data,
          authorization: null,
          authorizationError: false,
        };
      const authorization = await api.GET("/api/authorization/accounts/{id}", {
        signal,
        params: { path: { id: accountId } },
      });
      if (!authorization.response.ok || !authorization.data)
        return {
          link: link.data,
          authorization: null,
          authorizationError: true,
        };
      return {
        link: link.data,
        authorization: authorization.data,
        authorizationError: false,
      };
    },
  });
  const options = useQuery({
    queryKey: ["person-provision-options"],
    enabled: open,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const [schools, roles] = await Promise.all([
        api.GET("/api/authorization/schools", { signal }),
        api.GET("/api/authorization/roles", { signal }),
      ]);
      if (!schools.response.ok || !roles.response.ok)
        throw new Error("无法读取可分配学校或角色模板。");
      return {
        schools: (schools.data ?? []) as Option[],
        roles: (roles.data ?? []) as Role[],
      };
    },
  });

  /** 读取权威绑定与角色事实；返回 ok=false 时不据此继续任何写请求。 */
  async function readFacts(): Promise<ReadResult> {
    try {
      const link = await api.GET(
        "/api/organization/employees/{id}/account-link",
        { params: { path: { id } } },
      );
      if (!link.response.ok || !link.data || link.data.version == null)
        return { ok: false, forbidden: link.response.status === 403 };
      const accountId = link.data.accountId;
      if (!accountId)
        return {
          ok: true,
          facts: {
            link: link.data,
            authorization: null,
            authorizationError: false,
          },
        };
      const authorization = await api.GET("/api/authorization/accounts/{id}", {
        params: { path: { id: accountId } },
      });
      return {
        ok: true,
        facts: {
          link: link.data,
          authorization:
            authorization.response.ok && authorization.data
              ? authorization.data
              : null,
          authorizationError: !(
            authorization.response.ok && authorization.data
          ),
        },
      };
    } catch {
      return { ok: false, forbidden: false };
    }
  }

  function storeFacts(value: ServerFacts) {
    queryClient.setQueryData<ServerFacts>(["person-onboarding", id], value);
  }

  function close() {
    if (busy) return;
    setOpen(false);
    setError("");
    setNotice("");
    setLockedMessage("");
    setUncertain(false);
    setRoleTarget(null);
    // 关闭时至少清空密码；登录名/学校/角色只留在内存，便于同一会话原地续办。
    form.resetFields(["password"]);
    queryClient.removeQueries({ queryKey: ["person-detail", id], exact: true });
    queryClient.removeQueries({
      queryKey: ["person-onboarding", id],
      exact: true,
    });
    queryClient.removeQueries({
      queryKey: ["person-provision-options"],
      exact: true,
    });
  }

  /**
   * 原地续办状态机：原子创建并绑定账号 → 追加学校角色。
   * 未知响应重试时沿用同一请求号，由服务端返回已提交结果或安全续办。
   */
  async function provision(values: Provision) {
    if (!row.active) {
      setError("该员工已停用，不能开通或补配账号角色。");
      return;
    }
    if (sending.current || lockedMessage) return;
    sending.current = true;
    setBusy(true);
    setError("");
    setNotice("");
    let writeStarted = false;
    try {
      const current = await readFacts();
      if (!current.ok) {
        setError(
          current.forbidden
            ? "需要员工维护及账号授权管理权限。"
            : "无法读取员工账号状态，请稍后重试。",
        );
        return;
      }
      let server = current.facts;
      storeFacts(server);
      if (values.roleId && values.schoolId)
        setRoleTarget({ roleId: values.roleId, schoolId: values.schoolId });
      let accountId = server.link.accountId;
      let accountLogin = server.link.accountLogin;

      if (!accountId) {
        const login = (values.login ?? "").trim();
        if (!login || !values.password) {
          setError("请输入登录名和初始密码。");
          return;
        }
        let request = pendingOnboarding.current;
        if (!request || request.employeeId !== id || request.login !== login) {
          request = { employeeId: id, login, requestId: newRequestId() };
          pendingOnboarding.current = request;
        }

        const token = await csrf();
        const headers = { [token.headerName!]: token.token! };
        writeStarted = true;
        const onboarded = await api
          .POST("/api/organization/employees/{id}/account-onboarding", {
            params: { path: { id } },
            headers,
            body: {
              requestId: request.requestId,
              login,
              password: values.password,
            },
          })
          .catch(() => null);
        form.resetFields(["password"]);
        if (
          !onboarded ||
          onboarded.response.status === 408 ||
          onboarded.response.status >= 500
        ) {
          setUncertain(true);
          setError(
            "开户结果尚未确认。请核对状态；若员工仍未绑定，可重新输入密码安全续办。",
          );
          return;
        }
        if (!onboarded.response.ok || !onboarded.data?.accountId) {
          const code = (onboarded.error as { code?: string } | undefined)?.code;
          if (code === "EMPLOYEE_ACCOUNT_ALREADY_LINKED") {
            setLockedMessage(
              "该员工已被其他管理员绑定账号。请重新读取员工状态，再继续分配角色。",
            );
          } else {
            setError(
              accountError[code ?? ""] ?? "账号开通失败，请核对登录名与密码。",
            );
          }
          return;
        }

        accountId = onboarded.data.accountId;
        accountLogin = onboarded.data.accountLogin ?? login;
        const verified = await readFacts();
        if (!verified.ok) {
          setUncertain(true);
          setError(
            "开户已返回成功，但暂时无法读回绑定状态。请核对状态后再继续。",
          );
          return;
        }
        storeFacts(verified.facts);
        if (verified.facts.link.accountId !== accountId) {
          setLockedMessage(
            `员工当前绑定账号 ${verified.facts.link.accountLogin ?? "与本次开户不同"}，请管理员核对后再分配角色。`,
          );
          return;
        }
        server = verified.facts;
        pendingOnboarding.current = null;
        setUncertain(false);
        onSaved();
      }

      const account = accountId;
      const accountName = accountLogin ?? account;

      const authorization = server.authorization;
      if (!authorization) {
        setError("账号已绑定，但无法读取当前角色授权。请核对权限后重试。");
        return;
      }
      if (authorization.version == null) {
        setError("无法读取当前授权版本，请刷新后重试。");
        return;
      }
      const roleId = values.roleId;
      const schoolId = values.schoolId;
      if (!roleId || !schoolId) {
        setError("请选择角色生效学校和角色模板。");
        return;
      }
      setRoleTarget({ roleId, schoolId });
      const alreadyGranted = (authorization.assignments ?? []).some(
        (assignment) =>
          assignment.roleId === roleId && assignment.schoolId === schoolId,
      );
      if (!alreadyGranted) {
        const role = (options.data?.roles ?? []).find(
          (item) => item.id === roleId,
        );
        if (!role || role.version == null) {
          setError("无法读取所选角色的最新版本，请刷新后重试。");
          return;
        }
        const assignments = [
          ...(authorization.assignments ?? []).map((assignment) => ({
            roleId: assignment.roleId,
            schoolId: assignment.schoolId,
            expectedRoleVersion: assignment.expectedRoleVersion,
          })),
          { roleId, schoolId, expectedRoleVersion: role.version },
        ];
        const token = await csrf();
        const headers = { [token.headerName!]: token.token! };
        writeStarted = true;
        const replaced = await api
          .POST("/api/authorization/accounts/{id}/replace", {
            params: { path: { id: account } },
            headers,
            body: {
              expectedVersion: authorization.version,
              rules: authorization.rules ?? [],
              assignments,
            },
          })
          .catch(() => null);
        const verified = await readFacts();
        if (!verified.ok) {
          setUncertain(true);
          setError(
            "角色授权结果尚未确认，且暂时无法读取授权状态。请点击“核对状态”核实后再继续。",
          );
          return;
        }
        storeFacts(verified.facts);
        if (
          verified.facts.authorizationError ||
          !verified.facts.authorization
        ) {
          setUncertain(true);
          setError(
            "角色授权请求已发出，但无法读取当前授权状态。请点击“核对状态”核实后再继续。",
          );
          return;
        }
        const granted = (verified.facts.authorization.assignments ?? []).some(
          (assignment) =>
            assignment.roleId === roleId && assignment.schoolId === schoolId,
        );
        if (!granted) {
          if (
            replaced &&
            !replaced.response.ok &&
            replaced.response.status === 403
          ) {
            setError(
              "账号已绑定，但当前权限不足，无法分配角色。请由有权限的管理员在当前页补配。",
            );
          } else if (
            replaced &&
            !replaced.response.ok &&
            replaced.response.status === 409
          ) {
            await options.refetch();
            setError(
              "角色或授权版本已变化，已重新读取当前授权。请确认后再次分配；已有角色不会被覆盖。",
            );
          } else {
            setError(
              "账号已绑定，但角色尚未分配成功。已读取当前授权，请重试分配。",
            );
          }
          return;
        }
        server = verified.facts;
      }

      // 成功标记只认服务端读回的“绑定 + 所需角色”，不认单次请求返回。
      const final =
        server.link.accountId === account &&
        (server.authorization?.assignments ?? []).some(
          (assignment) =>
            assignment.roleId === roleId && assignment.schoolId === schoolId,
        );
      if (!final) {
        setUncertain(true);
        setError("开通结果尚未完全确认。请点击“核对状态”读取服务端状态。");
        return;
      }
      setNotice(
        `账号 ${accountName} 已开通，并已分配所选学校角色。当前状态以服务端读回为准。`,
      );
      onSaved();
    } catch {
      if (writeStarted) {
        setUncertain(true);
        setError(
          "开通结果尚未确认。请点击“核对状态”读取服务端状态，确认后再继续。",
        );
      } else {
        setError("无法获取安全令牌或读取状态，请重试。");
      }
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  /** 只读核对；没有绑定时，后续重试会复用原请求号。 */
  async function recheck() {
    if (sending.current) return;
    sending.current = true;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const result = await readFacts();
      if (!result.ok) {
        setError(
          result.forbidden
            ? "需要员工维护及账号授权管理权限。"
            : "仍无法读取账号状态，请稍后再试。",
        );
        return;
      }
      const server = result.facts;
      storeFacts(server);
      const linkedId = server.link.accountId;
      if (linkedId) {
        pendingOnboarding.current = null;
        setUncertain(false);
        const serverAssignments = server.authorization?.assignments ?? [];
        const granted = roleTarget
          ? serverAssignments.some(
              (assignment) =>
                assignment.roleId === roleTarget.roleId &&
                assignment.schoolId === roleTarget.schoolId,
            )
          : serverAssignments.length > 0;
        setNotice(
          granted
            ? "已核对：账号已绑定且所需学校角色已生效。"
            : "已核对：账号已绑定，可继续分配学校角色。",
        );
        return;
      }
      setUncertain(false);
      setNotice(
        pendingOnboarding.current
          ? "员工尚未绑定；重新输入相同登录名和密码会沿用原请求号安全续办。"
          : "已读取服务端最新状态。",
      );
    } catch {
      // recheck() 由 `void recheck()` 触发，必须在这里兜底，避免未处理的 Promise rejection。
      setError("仍无法确认账号状态，请稍后再试或由管理员复核。");
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  const server = facts.data;
  const link = server?.link;
  const authorization = server?.authorization ?? null;
  const bound = !!link?.accountId;
  const accountLogin = link?.accountLogin;
  const person = personnel.data?.data;
  const assignments = authorization?.assignments ?? [];
  const roleReadable = bound && !!authorization;
  const roleDone =
    roleReadable &&
    (roleTarget
      ? assignments.some(
          (assignment) =>
            assignment.roleId === roleTarget.roleId &&
            assignment.schoolId === roleTarget.schoolId,
        )
      : assignments.length > 0);

  const createState: StepState = bound
    ? "done"
    : lockedMessage
      ? "blocked"
      : uncertain || facts.error
        ? "unknown"
        : row.active
          ? "current"
          : "pending";
  const bindState: StepState = bound
    ? "done"
    : lockedMessage
      ? "blocked"
      : uncertain || facts.error
        ? "unknown"
        : "pending";
  const roleState: StepState = !bound
    ? "pending"
    : roleDone
      ? "done"
      : roleReadable
        ? uncertain
          ? "unknown"
          : "current"
        : "unknown";

  const canCreate = !bound && !!row.active;
  const canGrant = bound && roleReadable && !roleDone && row.active;
  const showForm = canCreate || canGrant;
  const primaryLabel = canCreate
    ? "创建账号并绑定"
    : canGrant
      ? "分配角色"
      : "";
  let nextStepText = "账号开通已完成；以下状态均为服务端读回结果。";
  if (lockedMessage) {
    nextStepText = "当前状态需要管理员复核；本页不会继续写入。";
  } else if (facts.error) {
    nextStepText = "暂时无法读取账号状态；请重新读取后再继续。";
  } else if (!row.active) {
    nextStepText = bound
      ? "员工已停用，仅可查看当前账号与角色；启用后才能补配角色。"
      : "该员工已停用，启用后才能开通登录。";
  } else if (!bound) {
    nextStepText = "下一步：原子创建账号并绑定员工，再分配至少一条学校角色。";
  } else if (!roleDone) {
    nextStepText = roleTarget
      ? "下一步：继续分配本次选择的学校角色。"
      : "下一步：为已绑定账号分配至少一条学校角色。";
  }

  const roleName = (assignment: Assignment) =>
    authorization?.roleLabels?.find((item) => item.id === assignment.roleId)
      ?.name ?? "未知角色";
  const schoolName = (assignment: Assignment) =>
    authorization?.schoolLabels?.find((item) => item.id === assignment.schoolId)
      ?.name ?? "未知学校";

  return (
    <>
      <Button
        onClick={() => {
          setOpen(true);
          setError("");
          setNotice("");
          setLockedMessage("");
          setUncertain(false);
          void personnel.refetch();
          void facts.refetch();
          void options.refetch();
        }}
      >
        人员详情
      </Button>
      <Modal
        title={`人员详情：${row.name}`}
        open={open}
        onCancel={close}
        closable={!busy}
        keyboard={!busy}
        mask={{ closable: !busy }}
        centered
        classNames={{
          container: detailStyles.dialog,
          body: detailStyles.dialogBody,
        }}
        footer={
          <>
            {error ? (
              <Alert
                className={detailStyles.saveError}
                type="error"
                title={error}
              />
            ) : null}
            {lockedMessage ? (
              <Alert
                className={detailStyles.saveError}
                type="error"
                title={lockedMessage}
              />
            ) : null}
            {notice ? (
              <Alert
                className={detailStyles.saveError}
                type="success"
                title={notice}
              />
            ) : null}
            <Button onClick={close} disabled={busy}>
              关闭
            </Button>
            {uncertain && !lockedMessage ? (
              <Button onClick={() => void recheck()} disabled={busy}>
                核对状态
              </Button>
            ) : null}
            {facts.error ? (
              <Button
                onClick={() => {
                  void facts.refetch();
                  void options.refetch();
                }}
                disabled={busy}
              >
                重新读取状态
              </Button>
            ) : null}
            {bound && server?.authorizationError ? (
              <Button
                onClick={() => {
                  void facts.refetch();
                  void options.refetch();
                }}
                disabled={busy}
              >
                重新读取角色
              </Button>
            ) : null}
            {primaryLabel ? (
              <Button
                type="primary"
                htmlType="submit"
                form={formId}
                loading={busy}
                disabled={
                  busy ||
                  !!lockedMessage ||
                  uncertain ||
                  !facts.data ||
                  !!facts.error ||
                  (!roleDone && !!options.error)
                }
              >
                {primaryLabel}
              </Button>
            ) : null}
          </>
        }
        destroyOnHidden
        width={720}
      >
        <section className={detailStyles.section}>
          <h3>基本信息</h3>
          <div className={styles.grid}>
            <Item label="姓名" value={row.name} />
            <Item label="所属学校" value={row.schoolName} />
            <Item label="编码" value={row.code} />
            <Item
              label="工号"
              value={row.jobNumber ?? person?.employeeNumber}
            />
            <Item label="员工类型" value={typeLabel("EMPLOYEE", row.type)} />
            <Item label="手机号" value={person?.personalPhone} />
            <Item label="岗位" value={person?.post} />
            <Item label="入职日期" value={person?.entryDate} />
          </div>
          {personnel.error || personnel.data === null ? (
            <p className={styles.note}>
              人事档案需要单独的查看权限，当前只显示主档信息。
            </p>
          ) : null}
        </section>
        <section className={detailStyles.section}>
          <h3>身份与资质</h3>
          <div className={styles.grid}>
            <Item
              label="教师档案"
              value={row.teacherId ? "已建立" : "未建立"}
            />
            <Item label="教师类型" value={row.teacherId ? "见教师列表" : "—"} />
          </div>
          <p className={styles.note}>
            同一个人既可以是员工也可以是教师；教师档案承载可授课程与排课资质，在教师列表维护。
          </p>
        </section>
        <section className={detailStyles.section}>
          <h3>登录与角色</h3>
          <ol className={styles.steps} aria-label="账号开通进度">
            <Step index={1} title="创建账号" state={createState}>
              {bound ? (
                <span>登录名：{accountLogin ?? "已创建"}</span>
              ) : (
                <span>创建并绑定唯一登录账号；初始密码只用于本次开通。</span>
              )}
            </Step>
            <Step index={2} title="绑定员工" state={bindState}>
              {bound ? (
                <span>已绑定至 {row.name}。</span>
              ) : (
                <span>开户和员工关联在一次操作中完成，不留中间状态。</span>
              )}
            </Step>
            <Step index={3} title="分配学校角色" state={roleState}>
              {roleDone ? (
                <span>已从服务端读回 {assignments.length} 条学校角色。</span>
              ) : roleReadable ? (
                <span>
                  {roleTarget
                    ? "所选学校角色尚未生效。"
                    : "至少需要一条学校角色。"}
                </span>
              ) : bound ? (
                <span>暂无法读取角色授权，请核对权限。</span>
              ) : (
                <span>开户绑定完成后在当前页分配。</span>
              )}
            </Step>
          </ol>
          <p className={styles.note}>{nextStepText}</p>
          {facts.error ? (
            <Alert
              type="error"
              title={
                (facts.error as Error).message ||
                "无法读取员工账号绑定状态，请稍后重试。"
              }
            />
          ) : null}
          {facts.isLoading ? (
            <p role="status">正在读取账号与角色状态…</p>
          ) : null}
          {bound ? (
            <>
              <div className={styles.grid}>
                <Item label="登录账号" value={accountLogin} />
                <Item
                  label="学校角色"
                  value={
                    assignments.length ? `${assignments.length} 条` : "未分配"
                  }
                />
              </div>
              {assignments.length ? (
                <ul className={styles.roles} aria-label="当前学校角色">
                  {assignments.map((assignment) => (
                    <li key={`${assignment.roleId}:${assignment.schoolId}`}>
                      {roleName(assignment)}（{schoolName(assignment)}）
                    </li>
                  ))}
                </ul>
              ) : null}
              {server?.authorizationError ? (
                <p className={styles.note}>
                  账号已绑定，但暂时无法读取角色授权；请关闭后重新打开，或由有权限的管理员核对。
                </p>
              ) : null}
            </>
          ) : null}
          {!row.active ? null : facts.data && showForm && !facts.error ? (
            <Form
              form={form}
              id={formId}
              name={formId}
              layout="vertical"
              onFinish={provision}
              disabled={busy || !!lockedMessage || uncertain}
              scrollToFirstError={{ focus: true }}
            >
              {!bound ? (
                <>
                  <p className={styles.note}>
                    开通后这个人就有唯一登录账号；兼任教师或行政不额外开号，靠角色区分。
                  </p>
                  <p className={styles.note}>
                    开户和员工绑定在服务端原子完成；结果未知时可重新输入相同登录名与密码安全续办。
                  </p>
                  <div className={styles.grid}>
                    <Form.Item
                      name="login"
                      label="登录名"
                      rules={[
                        {
                          required: true,
                          whitespace: true,
                          message: "请输入登录名",
                        },
                      ]}
                    >
                      <Input maxLength={64} autoComplete="off" />
                    </Form.Item>
                    <Form.Item
                      name="password"
                      label="初始密码"
                      extra="至少 12 个字符，首次登录后由本人修改。"
                      rules={[
                        { required: true, message: "请输入初始密码" },
                        { min: 12, message: "至少 12 个字符" },
                      ]}
                    >
                      <Input.Password
                        maxLength={128}
                        autoComplete="new-password"
                      />
                    </Form.Item>
                  </div>
                </>
              ) : (
                <p className={styles.note}>
                  账号已绑定；无需再次输入密码。请继续完成学校角色分配。
                </p>
              )}
              <div className={styles.grid}>
                <Form.Item
                  name="schoolId"
                  label="角色生效学校"
                  rules={[{ required: true, message: "请选择学校" }]}
                >
                  <Select
                    options={(options.data?.schools ?? []).map((item) => ({
                      value: item.id!,
                      label: item.name!,
                    }))}
                    placeholder="选择学校"
                  />
                </Form.Item>
                <Form.Item
                  name="roleId"
                  label="角色模板"
                  extra="至少分配一条角色；已有授权会保留，不会用本次选择覆盖。"
                  rules={[{ required: true, message: "请选择角色模板" }]}
                >
                  <Select
                    options={(options.data?.roles ?? []).map((item) => ({
                      value: item.id!,
                      label: item.name!,
                    }))}
                    placeholder="选择角色模板"
                  />
                </Form.Item>
              </div>
              {options.error ? (
                <Alert
                  type="warning"
                  title={
                    (options.error as Error).message ||
                    "无法读取可分配学校或角色模板。"
                  }
                />
              ) : null}
            </Form>
          ) : null}
          {bound ? (
            <Button
              style={{ marginTop: 8 }}
              disabled={busy}
              onClick={() => {
                close();
                navigate("/permissions");
              }}
            >
              在权限管理中查看
            </Button>
          ) : null}
        </section>
      </Modal>
    </>
  );
}
