import { useId, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Form, Input, Modal, Select } from "antd";
import { useNavigate } from "react-router-dom";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import detailStyles from "./ResourceDetails.module.css";
import styles from "./PersonDetail.module.css";
import { typeLabel } from "./personTypes";

type Resource = components["schemas"]["ResourceView"];
type Personnel = components["schemas"]["PersonnelData"];
type Role = components["schemas"]["RoleOption"];
type Option = components["schemas"]["Option"];

type Provision = {
  login: string;
  password: string;
  roleId: string;
  schoolId: string;
};

const accountError: Record<string, string> = {
  ACCOUNT_LOGIN_UNAVAILABLE: "该登录名已被占用，请换一个。",
  ACCOUNT_PASSWORD_WEAK: "初始密码不满足要求（至少 12 个字符）。",
};

function Item({ label, value }: { label: string; value?: string | null }) {
  return (
    <div className={styles.item}>
      <span className={styles.label}>{label}</span>
      <span className={styles.value}>{value?.trim() ? value : "—"}</span>
    </div>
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
  const [open, setOpen] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [notice, setNotice] = useState("");
  const sending = useRef(false);
  const id = row.id!;
  const linked = !!row.accountLogin;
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
  const options = useQuery({
    queryKey: ["person-provision-options"],
    enabled: open && !linked,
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
  function close() {
    if (busy) return;
    setOpen(false);
    setError("");
    setNotice("");
    queryClient.removeQueries({ queryKey: ["person-detail", id], exact: true });
  }
  async function provision(values: Provision) {
    if (sending.current) return;
    sending.current = true;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      const link = await api.GET(
        "/api/organization/employees/{id}/account-link",
        { params: { path: { id } } },
      );
      if (!link.response.ok || link.data?.version == null) {
        setError("无法读取该员工的最新资料，请关闭后重试。");
        return;
      }
      const created = await api.POST("/api/authorization/account-lifecycle", {
        headers,
        body: { login: values.login, password: values.password },
      });
      if (!created.response.ok || !created.data?.id) {
        const code = (created.error as { code?: string } | undefined)?.code;
        setError(accountError[code ?? ""] ?? "账号创建失败，请核对登录名与密码。");
        return;
      }
      const bound = await api.POST(
        "/api/organization/employees/{id}/account-link",
        {
          params: { path: { id } },
          headers,
          body: { expectedVersion: link.data.version, accountId: created.data.id },
        },
      );
      if (!bound.response.ok) {
        setError(`账号已创建，但绑定未完成。请重新打开人员详情，用账号绑定关联 ${values.login}。`);
        return;
      }
      const role = (options.data?.roles ?? []).find(
        (item) => item.id === values.roleId,
      );
      const granted = await api.POST(
        "/api/authorization/accounts/{id}/replace",
        {
          params: { path: { id: created.data.id } },
          headers,
          body: {
            expectedVersion: created.data.version,
            rules: [],
            assignments: [
              {
                roleId: values.roleId,
                schoolId: values.schoolId,
                expectedRoleVersion: role?.version,
              },
            ],
          },
        },
      );
      if (!granted.response.ok) {
        setError(`账号已创建并绑定，但角色未分配。请到权限管理为该账号补配 ${values.schoolId ? "角色" : "授权"}。`);
        return;
      }
      setOpen(false);
      queryClient.removeQueries({ queryKey: ["person-detail", id], exact: true });
      onSaved();
    } catch {
      setError("开通结果尚未确认，请关闭后按登录名检索核对。");
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }
  const person = personnel.data as Personnel | null | undefined;
  return (
    <>
      <Button
        onClick={() => {
          setOpen(true);
          setError("");
          setNotice("");
          void personnel.refetch();
          if (!linked) void options.refetch();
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
        classNames={{ container: detailStyles.dialog, body: detailStyles.dialogBody }}
        footer={
          <>
            {error ? <Alert className={detailStyles.saveError} type="error" title={error} /> : null}
            {notice ? <Alert className={detailStyles.saveError} type="info" title={notice} /> : null}
            <Button onClick={close} disabled={busy}>
              关闭
            </Button>
            {!linked && row.active ? (
              <Button type="primary" htmlType="submit" form={formId} loading={busy}>
                开通登录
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
            <Item label="工号" value={row.jobNumber ?? person?.employeeNumber} />
            <Item label="员工类型" value={typeLabel("EMPLOYEE", row.type)} />
            <Item label="手机号" value={person?.personalPhone} />
            <Item label="岗位" value={person?.post} />
            <Item label="入职日期" value={person?.entryDate} />
          </div>
          {personnel.error || personnel.data === null ? (
            <p className={styles.note}>人事档案需要单独的查看权限，当前只显示主档信息。</p>
          ) : null}
        </section>
        <section className={detailStyles.section}>
          <h3>身份与资质</h3>
          <div className={styles.grid}>
            <Item label="教师档案" value={row.teacherId ? "已建立" : "未建立"} />
            <Item label="教师类型" value={row.teacherId ? "见教师列表" : "—"} />
          </div>
          <p className={styles.note}>
            同一个人既可以是员工也可以是教师；教师档案承载可授课程与排课资质，在教师列表维护。
          </p>
        </section>
        <section className={detailStyles.section}>
          <h3>登录与角色</h3>
          {linked ? (
            <>
              <div className={styles.grid}>
                <Item label="登录账号" value={row.accountLogin} />
              </div>
              <Button
                style={{ marginTop: 8 }}
                onClick={() => {
                  close();
                  navigate("/permissions");
                }}
              >
                去权限管理配角色
              </Button>
            </>
          ) : !row.active ? (
            <p className={styles.note}>该员工已停用，启用后才能开通登录。</p>
          ) : (
            <Form id={formId} name={formId} layout="vertical" onFinish={provision} disabled={busy}>
              <p className={styles.note}>
                开通后这个人就有唯一登录账号；兼任教师或行政不额外开号，靠角色区分。
              </p>
              <div className={styles.grid}>
                <Form.Item
                  name="login"
                  label="登录名"
                  rules={[{ required: true, whitespace: true, message: "请输入登录名" }]}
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
                  <Input.Password maxLength={128} autoComplete="new-password" />
                </Form.Item>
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
                  extra="至少分配一条角色；后续可在权限管理增删。"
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
                <Alert type="warning" title={(options.error as Error).message} />
              ) : null}
            </Form>
          )}
        </section>
      </Modal>
    </>
  );
}
