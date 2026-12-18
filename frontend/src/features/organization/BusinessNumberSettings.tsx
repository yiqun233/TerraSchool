import { useSchoolId } from "../../app/school";
import { useState } from "react";
import {
  Alert,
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
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, csrf } from "../../shared/http";
import { Page, PageHeader, Panel, Toolbar } from "../../shared/ui/Page";

type Scope = "TENANT" | "SCHOOL";
type NumberRule = {
  kind: string;
  label: string;
  prefix: string;
  yearDigits: number;
  serialWidth: number;
  counterScope: "TENANT" | "SCHOOL" | "CAMPUS";
  version: number;
  sourceScope: string;
  sourceVersion: number;
  inherited: boolean;
  canManageTenantDefaults: boolean;
};
type RuleForm = Pick<
  NumberRule,
  "prefix" | "yearDigits" | "serialWidth" | "counterScope"
>;
type RuleImpact = {
  current: NumberRule;
  examples: Array<{
    schoolId?: string | null;
    schoolName?: string | null;
    campusId?: string | null;
    campusName?: string | null;
    number?: string | null;
    blockedReason?: string | null;
  }>;
  omittedExamples: number;
  effectBoundary: string;
  existingNumbersChanged: boolean;
};
type RuleHistory = {
  id: string;
  kind: string;
  version: number;
  action: string;
  occurredAt: string;
  restoredFrom?: string | null;
  prefix: string;
  yearDigits: number;
  serialWidth: number;
  counterScope: string;
  inherited: boolean;
};

const SCOPE_LABEL: Record<string, string> = {
  TENANT: "租户统一计数",
  SCHOOL: "按学校计数",
  CAMPUS: "按校区计数",
};

const ACTION_LABEL: Record<string, string> = {
  SET: "修改规则",
  INHERIT: "恢复继承",
  RESTORE: "恢复历史版本",
};

const LEGACY_LABEL: Record<string, string> = {
  LEGACY_STUDENT: "学员号",
  LEGACY_CONTRACT: "合同号",
  LEGACY_RECEIPT: "收据号",
  LEGACY_REFUND: "退款凭证号",
};

export function BusinessNumberSettings({
  identityKey,
  tenantAdmin,
}: {
  identityKey: string;
  tenantAdmin: boolean;
}) {
  const cache = useQueryClient();
  const [scope, setScope] = useState<Scope>(tenantAdmin ? "TENANT" : "SCHOOL");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [editing, setEditing] = useState<NumberRule>();
  const [pendingChange, setPendingChange] = useState<RuleForm>();
  const [impact, setImpact] = useState<RuleImpact>();
  const [historyKind, setHistoryKind] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm<RuleForm>();

  const capabilities = useQuery({
    queryKey: ["organization-capabilities", identityKey],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/capabilities",
        { signal },
      );
      if (!response.ok) throw new Error("当前账号没有组织维护权限");
      return data;
    },
  });
  const canManageTenant =
    capabilities.data?.canManageTenantDefaults ?? tenantAdmin;
  const activeScope: Scope =
    scope === "TENANT" && !canManageTenant ? "SCHOOL" : scope;
  const schools = useQuery({
    queryKey: ["business-number-schools", identityKey],
    enabled: !!capabilities.data,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/school-options",
        { signal, params: { query: { search: "" } } },
      );
      if (!response.ok) throw new Error("无法读取学校选项");
      const allowed = new Set(capabilities.data?.editableSchoolIds ?? []);
      return (data ?? []).filter((school) => allowed.has(school.id ?? ""));
    },
  });
  const availableSchools = schools.data ?? [];
  const activeSchoolId = schoolId || availableSchools[0]?.id || "";
  const rules = useQuery({
    queryKey: [
      "business-number-rules",
      identityKey,
      activeScope,
      activeSchoolId,
    ],
    enabled: activeScope === "TENANT" || !!activeSchoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/business-number-rules",
        {
          signal,
          params: {
            query: activeScope === "SCHOOL" ? { schoolId: activeSchoolId } : {},
          },
        },
      );
      if (!response.ok) throw new Error("无法读取业务编号规则");
      return (data ?? []) as NumberRule[];
    },
  });
  const conflicts = useQuery({
    queryKey: ["business-number-legacy-conflicts", identityKey],
    enabled: activeScope === "TENANT",
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/business-number-legacy-conflicts",
        { signal },
      );
      if (!response.ok) throw new Error("无法读取旧编号冲突清单");
      return data ?? { conflicts: [], totalConflicts: 0, omittedConflicts: 0 };
    },
  });
  const history = useQuery({
    queryKey: [
      "business-number-history",
      identityKey,
      activeScope,
      activeSchoolId,
      historyKind,
    ],
    enabled: !!historyKind && (activeScope === "TENANT" || !!activeSchoolId),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/business-number-rules/{kind}/history",
        {
          signal,
          params: {
            path: { kind: historyKind },
            query: activeScope === "SCHOOL" ? { schoolId: activeSchoolId } : {},
          },
        },
      );
      if (!response.ok) throw new Error("无法读取规则历史");
      return (data ?? []) as RuleHistory[];
    },
  });

  function openEditor(rule: NumberRule) {
    setError("");
    setEditing(rule);
    form.setFieldsValue({
      prefix: rule.prefix,
      yearDigits: rule.yearDigits,
      serialWidth: rule.serialWidth,
      counterScope: rule.counterScope,
    });
  }

  async function previewChange(values: RuleForm) {
    if (!editing || busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await api.POST(
        "/api/organization/business-number-rules/{kind}/impact-preview",
        {
          params: {
            path: { kind: editing.kind },
            query: activeScope === "SCHOOL" ? { schoolId: activeSchoolId } : {},
          },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: editing.version,
            ...(activeScope === "SCHOOL"
              ? { expectedSourceVersion: editing.sourceVersion }
              : {}),
            ...values,
          },
        },
      );
      if (!result.response.ok) throw new Error("规则预览失败，请刷新后重试");
      setPendingChange(values);
      setImpact(result.data as RuleImpact);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "规则预览失败");
    } finally {
      setBusy(false);
    }
  }

  async function saveChange() {
    if (!editing || !pendingChange || busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await api.POST(
        "/api/organization/business-number-rules/{kind}",
        {
          params: {
            path: { kind: editing.kind },
            query: activeScope === "SCHOOL" ? { schoolId: activeSchoolId } : {},
          },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: editing.version,
            ...(activeScope === "SCHOOL"
              ? { expectedSourceVersion: editing.sourceVersion }
              : {}),
            ...pendingChange,
          },
        },
      );
      if (!result.response.ok)
        throw new Error("规则保存失败；请刷新后核对当前版本");
      setEditing(undefined);
      setImpact(undefined);
      setPendingChange(undefined);
      await cache.invalidateQueries({
        queryKey: ["business-number-rules", identityKey],
      });
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "规则保存失败");
    } finally {
      setBusy(false);
    }
  }

  async function inherit(rule: NumberRule) {
    if (activeScope !== "SCHOOL" || busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await api.POST(
        "/api/organization/business-number-rules/{kind}/inherit",
        {
          params: {
            path: { kind: rule.kind },
            query: { schoolId: activeSchoolId },
          },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: rule.version },
        },
      );
      if (!result.response.ok) throw new Error("恢复继承失败，请刷新后重试");
      await cache.invalidateQueries({
        queryKey: ["business-number-rules", identityKey],
      });
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "恢复继承失败");
    } finally {
      setBusy(false);
    }
  }

  async function restore(version: RuleHistory) {
    const rule = (rules.data ?? []).find((item) => item.kind === version.kind);
    if (!rule || busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await api.POST(
        "/api/organization/business-number-rules/{kind}/history/{historyId}/restore",
        {
          params: {
            path: { kind: version.kind, historyId: version.id },
            query: activeScope === "SCHOOL" ? { schoolId: activeSchoolId } : {},
          },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: rule.version },
        },
      );
      if (!result.response.ok)
        throw new Error("恢复历史版本失败，请刷新后重试");
      await Promise.all([
        cache.invalidateQueries({
          queryKey: ["business-number-rules", identityKey],
        }),
        cache.invalidateQueries({
          queryKey: ["business-number-history", identityKey],
        }),
      ]);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "恢复历史版本失败");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Page>
      <PageHeader
        title="业务编号规则"
        description="配置学员、报名、合同、收据和退款编号。规则只影响后续正式生成的编号。"
      />
      {error ? <Alert type="error" showIcon title={error} /> : null}
      {capabilities.error || schools.error || rules.error ? (
        <Alert
          type="error"
          showIcon
          title="编号规则暂不可用"
          action={
            <Button
              onClick={() =>
                void (
                  capabilities.error
                    ? capabilities
                    : schools.error
                      ? schools
                      : rules
                ).refetch()
              }
            >
              重试
            </Button>
          }
          description={
            capabilities.error?.message ||
            schools.error?.message ||
            rules.error?.message ||
            "请检查当前账号的组织维护范围。"
          }
        />
      ) : null}
      <Panel>
        <Toolbar>
          <Space wrap>
            <Select<Scope>
              aria-label="编号规则范围"
              value={activeScope}
              onChange={setScope}
              style={{ width: 150 }}
              options={[
                ...(canManageTenant
                  ? [{ value: "TENANT" as const, label: "租户默认" }]
                  : []),
                { value: "SCHOOL" as const, label: "学校规则" },
              ]}
            />
            {activeScope === "SCHOOL"
              ? !globalSchool && (
                  <Select
                    aria-label="选择学校"
                    value={activeSchoolId || undefined}
                    onChange={setSchoolId}
                    placeholder="选择学校"
                    style={{ minWidth: 220 }}
                    options={availableSchools.map((school) => ({
                      value: school.id!,
                      label: school.name!,
                    }))}
                  />
                )
              : null}
          </Space>
        </Toolbar>
        {activeScope === "SCHOOL" ? (
          <Alert
            showIcon
            type="info"
            title="学校规则可覆盖租户默认。显示“继承”时，后续租户规则调整会同步生效。"
            style={{ marginBottom: 16 }}
          />
        ) : null}
        {activeScope === "SCHOOL" && !activeSchoolId ? (
          <Alert type="warning" title="当前账号没有可维护的学校。" />
        ) : null}
        <Table<NumberRule>
          rowKey="kind"
          loading={rules.isPending || rules.isFetching}
          pagination={false}
          dataSource={
            rules.error || schools.error || capabilities.error
              ? []
              : (rules.data ?? [])
          }
          scroll={{ x: 900 }}
          columns={[
            { title: "编号类型", dataIndex: "label" },
            {
              title: "当前格式",
              render: (_: unknown, row) => {
                const serial = "0".repeat(Math.min(row.serialWidth, 12));
                if (row.kind === "STUDENT") return `${row.prefix}${serial}`;
                return `${row.prefix}${row.counterScope === "TENANT" ? "" : `-${row.counterScope === "SCHOOL" ? "学校码" : "学校码~校区码"}`}${row.yearDigits ? `-${row.yearDigits === 2 ? "YY" : "YYYY"}` : ""}-${serial}`;
              },
            },
            {
              title: "计数范围",
              render: (_: unknown, row) =>
                SCOPE_LABEL[row.counterScope] ?? row.counterScope,
            },
            {
              title: "生效规则",
              render: (_: unknown, row) => {
                if (row.sourceScope === "SYSTEM_DEFAULT")
                  return (
                    <Tag>
                      {activeScope === "SCHOOL"
                        ? "继承系统初始值"
                        : "系统初始值"}
                    </Tag>
                  );
                if (activeScope === "TENANT")
                  return <Tag color="blue">租户默认 · v{row.version}</Tag>;
                return row.inherited ? (
                  <Tag>继承租户默认 · v{row.sourceVersion}</Tag>
                ) : (
                  <Tag color="gold">学校覆盖 · v{row.version}</Tag>
                );
              },
            },
            {
              title: "操作",
              render: (_: unknown, row) => (
                <Space wrap>
                  {row.kind === "STUDENT" && activeScope === "SCHOOL" ? (
                    <Tag>仅租户可配置</Tag>
                  ) : (
                    <Button size="small" onClick={() => openEditor(row)}>
                      配置
                    </Button>
                  )}
                  {activeScope === "SCHOOL" && !row.inherited ? (
                    <Button
                      size="small"
                      disabled={busy}
                      onClick={() => void inherit(row)}
                    >
                      继承租户默认
                    </Button>
                  ) : null}
                  <Button size="small" onClick={() => setHistoryKind(row.kind)}>
                    版本记录
                  </Button>
                </Space>
              ),
            },
          ]}
        />
      </Panel>

      {activeScope === "TENANT" ? (
        <Panel>
          <Typography.Title level={4}>旧编号跨来源冲突</Typography.Title>
          <Typography.Paragraph type="secondary">
            存量号码保持原样。下表列出学员、合同和收退款凭证之间重复的号码，迁移预检也会保留这些来源记录。
          </Typography.Paragraph>
          {conflicts.error ? (
            <Alert
              type="error"
              title={conflicts.error.message}
              action={
                <Button onClick={() => void conflicts.refetch()}>重试</Button>
              }
            />
          ) : (
            <>
              {conflicts.data?.omittedConflicts ? (
                <Alert
                  type="warning"
                  showIcon
                  title={`共 ${conflicts.data.totalConflicts} 个重复号码，当前显示前 500 个；另有 ${conflicts.data.omittedConflicts} 个未展开。`}
                  style={{ marginBottom: 12 }}
                />
              ) : null}
              <Table
                scroll={{ x: 760 }}
                rowKey="number"
                size="small"
                loading={conflicts.isPending || conflicts.isFetching}
                pagination={{ pageSize: 10 }}
                dataSource={conflicts.data?.conflicts ?? []}
                columns={[
                  { title: "重复号码", dataIndex: "number" },
                  {
                    title: "来源类型",
                    dataIndex: "sourceKinds",
                    render: (kinds: string[]) =>
                      kinds
                        ?.map((kind) => LEGACY_LABEL[kind] ?? kind)
                        .join("、"),
                  },
                ]}
                locale={{ emptyText: "未发现跨来源重复号码" }}
              />
            </>
          )}
        </Panel>
      ) : null}

      <Modal
        title={`配置${editing?.label ?? "业务编号"}`}
        open={!!editing}
        onCancel={() => setEditing(undefined)}
        footer={null}
        destroyOnHidden
      >
        <Form form={form} layout="vertical" onFinish={previewChange}>
          <Form.Item
            label="编号前缀"
            name="prefix"
            rules={[
              { required: true, pattern: /^[A-Za-z0-9][A-Za-z0-9_-]{0,23}$/ },
            ]}
          >
            <Input maxLength={24} placeholder="例如 EN" />
          </Form.Item>
          {editing?.kind === "STUDENT" ? (
            <Alert
              type="info"
              showIcon
              title="学员号由租户统一递增，不含年份，也不支持学校或校区单独计数。"
              style={{ marginBottom: 16 }}
            />
          ) : null}
          <Form.Item
            label="年份位数"
            name="yearDigits"
            rules={[{ required: true }]}
          >
            <Select
              disabled={editing?.kind === "STUDENT"}
              options={[
                { value: 0, label: "不包含年份" },
                { value: 2, label: "两位年份（YY）" },
                { value: 4, label: "四位年份（YYYY）" },
              ]}
            />
          </Form.Item>
          <Form.Item
            label="流水位数"
            name="serialWidth"
            rules={[{ required: true, type: "number", min: 1, max: 12 }]}
          >
            <InputNumber
              min={1}
              max={12}
              precision={0}
              style={{ width: "100%" }}
            />
          </Form.Item>
          <Form.Item
            label="计数范围"
            name="counterScope"
            rules={[{ required: true }]}
          >
            <Select
              disabled={editing?.kind === "STUDENT"}
              options={[
                { value: "TENANT", label: "租户统一计数" },
                { value: "SCHOOL", label: "按学校计数（号码包含学校编码）" },
                {
                  value: "CAMPUS",
                  label: "按校区计数（号码包含学校和校区编码）",
                },
              ]}
            />
          </Form.Item>
          {error ? <Alert type="error" title={error} /> : null}
          <Space>
            <Button onClick={() => setEditing(undefined)}>取消</Button>
            <Button type="primary" htmlType="submit" loading={busy}>
              预览并继续
            </Button>
          </Space>
        </Form>
      </Modal>

      <Modal
        title="编号变更预览"
        open={!!impact}
        confirmLoading={busy}
        onCancel={() => {
          setImpact(undefined);
          setPendingChange(undefined);
        }}
        onOk={() => void saveChange()}
        okText="确认保存规则"
        cancelText="返回修改"
        width={760}
      >
        {impact ? (
          <>
            <Alert
              type={impact.existingNumbersChanged ? "warning" : "info"}
              showIcon
              title={impact.effectBoundary}
              style={{ marginBottom: 16 }}
            />
            <Typography.Paragraph>
              当前规则 v{impact.current.version}
              ；样例基于今天日期，不会消耗流水。
            </Typography.Paragraph>
            <Table
              scroll={{ x: 720 }}
              rowKey={(row) =>
                `${row.schoolId ?? "tenant"}:${row.campusId ?? ""}`
              }
              size="small"
              pagination={false}
              dataSource={impact.examples}
              columns={[
                {
                  title: "计数组织",
                  render: (_: unknown, row) =>
                    [row.schoolName, row.campusName]
                      .filter(Boolean)
                      .join(" / ") || "租户统一",
                },
                {
                  title: "下一号码样例",
                  dataIndex: "number",
                  render: (number: string | null, row) =>
                    number ?? row.blockedReason ?? "—",
                },
              ]}
            />
            {impact.omittedExamples > 0 ? (
              <Typography.Paragraph type="secondary">
                另有 {impact.omittedExamples} 个组织未展开。
              </Typography.Paragraph>
            ) : null}
          </>
        ) : null}
      </Modal>

      <Modal
        title="规则版本记录"
        open={!!historyKind}
        onCancel={() => setHistoryKind("")}
        footer={null}
        width={760}
      >
        {history.error && (
          <Alert
            type="error"
            title={history.error.message}
            action={
              <Button onClick={() => void history.refetch()}>重试</Button>
            }
          />
        )}
        <Table<RuleHistory>
          scroll={{ x: 720 }}
          rowKey="id"
          size="small"
          loading={history.isPending || history.isFetching}
          pagination={{ pageSize: 10 }}
          dataSource={history.error ? [] : (history.data ?? [])}
          columns={[
            { title: "版本", dataIndex: "version" },
            {
              title: "操作",
              dataIndex: "action",
              render: (action: string) => ACTION_LABEL[action] ?? action,
            },
            {
              title: "当时规则",
              render: (_: unknown, row) =>
                `${row.prefix} · ${row.yearDigits ? `${row.yearDigits} 位年份` : "无年份"} · ${row.serialWidth} 位流水 · ${SCOPE_LABEL[row.counterScope] ?? row.counterScope}${row.inherited ? " · 继承租户" : ""}`,
            },
            { title: "时间", dataIndex: "occurredAt" },
            {
              title: "操作",
              render: (_: unknown, row) => (
                <Button
                  size="small"
                  disabled={
                    busy ||
                    row.version ===
                      (rules.data ?? []).find((item) => item.kind === row.kind)
                        ?.version
                  }
                  onClick={() => void restore(row)}
                >
                  恢复为新版本
                </Button>
              ),
            },
          ]}
          locale={{ emptyText: "暂无规则历史" }}
        />
      </Modal>
    </Page>
  );
}
