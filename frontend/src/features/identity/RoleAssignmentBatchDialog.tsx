import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Modal,
  Radio,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";

type Option = components["schemas"]["Option"];
type RoleOption = components["schemas"]["RoleSummary"];
type Operation = "ADD" | "REMOVE";
type Impact = components["schemas"]["RoleAssignmentImpact"];
type BatchRequest = components["schemas"]["RoleAssignmentBatchRequest"];
type BatchResult = components["schemas"]["RoleAssignmentBatchResult"];
type SelectedOption = { value: string; label: string };

/** 按学校批量增减一个角色；每次写入只改所选关系并由服务端复核预览版本。 */
export function RoleAssignmentBatchDialog({
  onChanged,
}: {
  onChanged: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [schoolSearch, setSchoolSearch] = useState("");
  const [roleSearch, setRoleSearch] = useState("");
  const [accountSearch, setAccountSearch] = useState("");
  const [schoolId, setSchoolId] = useState<string>();
  const [selectedRole, setSelectedRole] = useState<RoleOption>();
  const [accounts, setAccounts] = useState<SelectedOption[]>([]);
  const [operation, setOperation] = useState<Operation>("ADD");
  const [impact, setImpact] = useState<Impact>();
  const [result, setResult] = useState<BatchResult>();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const pendingRequest = useRef<BatchRequest | undefined>(undefined);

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
      const { data, response } = await api.GET(
        "/api/authorization/role-templates",
        {
          signal,
          params: { query: { search: roleSearch, includeInactive: true } },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取可分配角色");
      return data;
    },
  });
  const accountOptions = useQuery({
    queryKey: ["authorization-accounts", accountSearch],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/accounts", {
        signal,
        params: { query: { search: accountSearch } },
      });
      if (!response.ok || !data) throw new Error("无法读取可管理账号");
      return data;
    },
  });

  const queryError = schools.error || roles.error || accountOptions.error;
  const retryUncertain = error.includes("重试会沿用");
  const locked = busy || retryUncertain;

  function invalidatePreview() {
    setImpact(undefined);
    setResult(undefined);
    setError("");
    pendingRequest.current = undefined;
  }

  function close() {
    if (locked) return;
    setOpen(false);
    setSchoolId(undefined);
    setSelectedRole(undefined);
    setAccounts([]);
    setOperation("ADD");
    invalidatePreview();
  }

  async function preview() {
    if (
      !schoolId ||
      !selectedRole?.id ||
      selectedRole.version == null ||
      accounts.length === 0
    ) {
      setError("请选择学校、角色和至少一个账号");
      return;
    }
    setBusy(true);
    setError("");
    setResult(undefined);
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/authorization/role-assignments/preview",
        {
          body: {
            roleId: selectedRole.id,
            schoolId,
            operation,
            expectedRoleVersion: selectedRole.version,
            accountIds: accounts.map((account) => account.value),
          },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (!response.ok || !data) {
        setError(
          response.status === 409
            ? "角色或账号授权已变化，请重新读取后预览"
            : "预览失败，请检查当前管理范围后重试",
        );
        setImpact(undefined);
        return;
      }
      setImpact(data);
      pendingRequest.current = undefined;
    } catch {
      setError("预览请求失败，请检查连接后重试");
    } finally {
      setBusy(false);
    }
  }

  async function confirm() {
    if (!impact || busy) return;
    const request: BatchRequest = pendingRequest.current ?? {
      requestId: newRequestId(),
      roleId: impact.roleId,
      schoolId: impact.schoolId,
      operation,
      expectedRoleVersion: impact.roleVersion,
      accountIds: impact.targets?.map((target) => target.accountId!) ?? [],
      impactToken: impact.impactToken!,
    };
    pendingRequest.current = request;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/authorization/role-assignments/batch",
        { body: request, headers: { [token.headerName!]: token.token! } },
      );
      if (!response.ok || !data) {
        if (response.status === 409) {
          pendingRequest.current = undefined;
          setImpact(undefined);
          setError("角色或账号授权已变化，请重新读取并预览");
        } else if (response.status >= 500) {
          setError("提交结果尚未确认；重试会沿用同一请求身份，不会重复分配");
        } else {
          pendingRequest.current = undefined;
          setImpact(undefined);
          setError(
            `请求被拒绝（HTTP ${response.status}），请检查权限后重新预览`,
          );
        }
        return;
      }
      setResult(data);
      setImpact(undefined);
      pendingRequest.current = undefined;
      onChanged();
    } catch {
      setError("提交结果尚未确认；重试会沿用同一请求身份，不会重复分配");
    } finally {
      setBusy(false);
    }
  }

  const targetRows = impact?.targets ?? [];
  return (
    <>
      <Button
        onClick={() => {
          setError("");
          setOpen(true);
        }}
      >
        批量分配角色
      </Button>
      <Modal
        title="批量分配角色"
        width={820}
        open={open}
        onCancel={close}
        mask={{ closable: !locked }}
        closable={!locked}
        keyboard={!locked}
        footer={
          <Space>
            {impact && !retryUncertain ? (
              <Button type="primary" disabled={busy} onClick={confirm}>
                确认批量变更
              </Button>
            ) : null}
            {retryUncertain ? (
              <Button type="primary" disabled={busy} onClick={confirm}>
                重试相同请求
              </Button>
            ) : null}
            <Button disabled={locked} onClick={close}>
              关闭
            </Button>
          </Space>
        }
      >
        <p>
          一次选择一个学校和一个角色，最多批量处理 20
          个账号。只增减该校的这一条角色关系，其他权限和学校分配保持原样。
        </p>
        <Space orientation="vertical" style={{ width: "100%" }} size="middle">
          <Select
            aria-label="批量分配学校"
            showSearch={{ filterOption: false, onSearch: setSchoolSearch }}
            placeholder="选择学校"
            value={schoolId}
            disabled={locked}
            options={(schools.data ?? []).map((school: Option) => ({
              value: school.id!,
              label: school.name,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              invalidatePreview();
            }}
          />
          <Select
            aria-label="批量分配角色模板"
            showSearch={{ filterOption: false, onSearch: setRoleSearch }}
            placeholder="选择启用中的角色"
            value={selectedRole?.id}
            disabled={locked}
            options={(roles.data ?? []).map((role: RoleOption) => ({
              value: role.id!,
              label: `${role.name}（版本 ${role.version}）${role.active ? "" : " · 停用"}`,
            }))}
            onChange={(value) => {
              const role = roles.data?.find(
                (candidate) => candidate.id === value,
              );
              setSelectedRole(role);
              if (role && !role.active) setOperation("REMOVE");
              invalidatePreview();
            }}
          />
          <Select
            aria-label="批量分配账号"
            mode="multiple"
            labelInValue
            maxCount={20}
            maxTagCount="responsive"
            showSearch={{ filterOption: false, onSearch: setAccountSearch }}
            placeholder="检索并选择 1 到 20 个账号"
            value={accounts}
            disabled={locked}
            options={(accountOptions.data ?? []).map((account: Option) => ({
              value: account.id!,
              label: account.name,
            }))}
            onChange={(values: SelectedOption[]) => {
              setAccounts(values);
              invalidatePreview();
            }}
          />
          <Radio.Group
            aria-label="角色变更方式"
            value={operation}
            disabled={locked}
            options={[
              {
                label: "增加角色",
                value: "ADD",
                disabled: selectedRole?.active === false,
              },
              { label: "移除角色", value: "REMOVE" },
            ]}
            onChange={(event) => {
              setOperation(event.target.value as Operation);
              invalidatePreview();
            }}
          />
          <Button
            disabled={
              locked || !schoolId || !selectedRole || accounts.length === 0
            }
            onClick={preview}
          >
            预览影响
          </Button>
          {queryError ? (
            <Alert type="error" title={queryError.message} />
          ) : null}
          {error ? <Alert type="error" title={error} /> : null}
          {impact ? (
            <>
              <Alert
                type="info"
                showIcon
                title={`将${operation === "ADD" ? "增加" : "移除"}「${impact.roleName}」在所选学校的角色分配，${impact.changedCount} 个账号会变化，${impact.unchangedCount} 个保持不变。`}
              />
              <Table
                rowKey="accountId"
                size="small"
                pagination={false}
                dataSource={targetRows}
                columns={[
                  { title: "账号", dataIndex: "login" },
                  {
                    title: "当前分配",
                    dataIndex: "assigned",
                    render: (assigned: boolean) =>
                      assigned ? "已分配" : "未分配",
                  },
                  {
                    title: "处理结果",
                    dataIndex: "willChange",
                    render: (willChange: boolean) =>
                      willChange ? "将变更" : "无需变更",
                  },
                ]}
              />
            </>
          ) : null}
          {result ? (
            <Alert
              type="success"
              showIcon
              title={`批量处理完成：变更 ${result.changedCount} 个，原状态不变 ${result.unchangedCount} 个。`}
              description={
                <Typography.Text>
                  {result.accounts?.map((account) => account.login).join("、")}
                </Typography.Text>
              }
            />
          ) : null}
        </Space>
      </Modal>
    </>
  );
}
