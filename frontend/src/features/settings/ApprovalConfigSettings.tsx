import { useSchoolId } from "../../app/school";
import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Descriptions,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Statistic,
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
import { PolicyEditor } from "../approval/ApprovalInbox";
import styles from "./settings.module.css";

type TypeView = components["schemas"]["ApprovalTypeView"];
type PolicyView = components["schemas"]["ApprovalPolicyView"];
type PreviewView = components["schemas"]["ApprovalPathPreview"];
type ImpactView = components["schemas"]["ApprovalImpact"];

const DOMAINS = [
  { value: "FINANCE", label: "财务" },
  { value: "SETTLEMENT", label: "结算" },
  { value: "ENROLLMENT", label: "报名" },
];

const OPERATOR_LABELS: Record<string, string> = {
  NONE: "无条件",
  GTE: "金额 ≥",
  LTE: "金额 ≤",
  TOTAL: "累计金额 ≥",
  HOURS: "累计退课课时 ≥",
  RATE: "折后比例（%）≤",
  DAYS: "天数 ≥",
};

/**
 * 审批类型目录与节点条件配置。
 *
 * 类型查看走 APPROVAL_CONFIG_READ，维护走 APPROVAL_CONFIG_MANAGE，
 * 路径与影响预览走 APPROVAL_CONFIG_PREVIEW；节点保存沿用既有策略接口。
 */
export function ApprovalConfigSettings({
  onUnauthorized: onUnauthorizedProp,
}: {
  onUnauthorized?: () => void;
} = {}) {
  const { permissions, onUnauthorized: sessionUnauthorized } = useSession();
  const onUnauthorized = onUnauthorizedProp ?? sessionUnauthorized;
  const { message } = AntApp.useApp();
  const granted = (action: string) =>
    !!permissions?.grantedActions?.includes(action);

  const canRead =
    granted("APPROVAL_CONFIG_REVIEW") ||
    granted("APPROVAL_CONFIG_PUBLISH") ||
    granted("APPROVAL_CONFIG_READ") ||
    granted("APPROVAL_CONFIG_MANAGE");

  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [editing, setEditing] = useState<TypeView>();
  const [savingType, setSavingType] = useState(false);
  const [busyAction, setBusyAction] = useState<string>();
  const [policyEditing, setPolicyEditing] = useState<PolicyView>();
  const [previewAction, setPreviewAction] = useState<string>();
  const [previewAmount, setPreviewAmount] = useState<number>(0);
  const [previewDepartment, setPreviewDepartment] = useState<string>();
  const [assumptions, setAssumptions] = useState<
    Record<string, number | undefined>
  >({});
  const [previewRequest, setPreviewRequest] = useState<{
    action: string;
    amount: string;
    departmentId?: string;
    nonce: number;
    assumptions: Record<string, string>;
  }>();
  const [impactAction, setImpactAction] = useState<string>();

  const capabilities = useQuery({
    queryKey: ["approval-config-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/approval/config-capabilities",
        { signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取审批配置权限，请稍后重试");
      return data;
    },
  });

  useEffect(() => {
    const first = capabilities.data?.schools?.[0]?.id;
    if (!schoolId && first) setSchoolId(first);
  }, [capabilities.data, schoolId]);

  const schoolPermissions = capabilities.data?.schools?.find(
    (s) => s.id === schoolId,
  );
  const canManage = !!schoolPermissions?.canManage;
  const canPreview = !!schoolPermissions?.canPreview;
  const canReview = !!schoolPermissions?.canReview;
  const canPublish = !!schoolPermissions?.canPublish;
  useEffect(() => {
    setPolicyEditing(undefined);
    setPreviewRequest(undefined);
    setEditing(undefined);
    setAssumptions({});
    setPreviewDepartment(undefined);
  }, [schoolId]);
  const revisions = useQuery({
    queryKey: ["policy-revisions", schoolId],
    enabled:
      !!schoolId &&
      (canManage || canReview || canPublish || granted("APPROVAL_CONFIG_READ")),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/approval/policy-revisions",
        { params: { query: { schoolId: schoolId! } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取复核记录");
      return data;
    },
  });
  const types = useQuery({
    queryKey: ["approval-types", schoolId],
    enabled: !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/types", {
        params: { query: { schoolId: schoolId! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取审批类型目录，请确认审批配置查看权限");
      return data;
    },
  });

  const policies = useQuery({
    queryKey: ["approval-policies-config", schoolId],
    enabled: !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/policies", {
        params: { query: { schoolId: schoolId! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取本校审批节点配置");
      return data;
    },
  });

  const departments = useQuery({
    queryKey: ["approval-config-departments", schoolId],
    enabled: !!schoolId && (canManage || canPreview),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/departments", {
        params: { query: { schoolId: schoolId! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取本校部门列表");
      return data;
    },
  });

  const preview = useQuery({
    queryKey: ["approval-preview", schoolId, previewRequest?.nonce],
    enabled: !!schoolId && !!previewRequest && canPreview,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/preview", {
        params: {
          query: {
            schoolId: schoolId!,
            ...previewRequest!.assumptions,
            action: previewRequest!.action,
            amount: previewRequest!.amount,
            departmentId: previewRequest!.departmentId,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error(
          "预览失败，请核对预览权限和模拟值，累计金额不能小于本单金额",
        );
      return data;
    },
  });

  const impact = useQuery({
    queryKey: ["approval-impact", impactAction],
    enabled: !!impactAction && canPreview,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/impact", {
        params: { query: { action: impactAction! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取审批影响范围");
      return data;
    },
  });

  async function saveType() {
    if (!editing) return;
    setSavingType(true);
    try {
      const token = await csrf();
      const {
        data,
        error: problem,
        response,
      } = await api.POST("/api/approval/types", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId: newRequestId(),
          schoolId: schoolId!,
          action: editing.action!,
          name: editing.name,
          description: editing.description,
          domain: editing.domain,
          active: editing.active,
          expectedVersion: editing.version,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        message.error(
          businessError(
            problem,
            response.status === 409
              ? "审批类型已被他人修改，请刷新后重新编辑。"
              : "审批类型保存失败，请核对名称与说明。",
          ),
        );
        void types.refetch();
        return;
      }
      message.success("审批类型已保存。");
      setEditing(undefined);
      void types.refetch();
    } catch {
      message.error("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setSavingType(false);
    }
  }

  async function toggleType(type: TypeView, active: boolean) {
    setBusyAction(type.action);
    try {
      const token = await csrf();
      const { error: problem, response } = await api.POST(
        "/api/approval/types",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            schoolId: schoolId!,
            action: type.action!,
            name: type.name,
            description: type.description,
            domain: type.domain,
            active,
            expectedVersion: type.version,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        message.error(
          businessError(
            problem,
            "启停失败：类型可能已被他人修改，请刷新后重试。",
          ),
        );
        void types.refetch();
        return;
      }
      message.success(active ? "已启用该审批类型。" : "已停用该审批类型。");
      void types.refetch();
    } catch {
      message.error("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusyAction(undefined);
    }
  }

  function openPolicy(type: TypeView) {
    if (!policies.isSuccess || policies.isFetching) return;
    const existing = (policies.data ?? []).find(
      (policy) => policy.action === type.action,
    );
    setPolicyEditing(
      existing ??
        ({
          id: undefined,
          schoolId,
          action: type.action,
          freeBelow: "0",
          active: true,
          version: 0,
          stages: [],
        } as unknown as PolicyView),
    );
  }

  const freeBelowOf = (action?: string) => {
    const policy = (policies.data ?? []).find((item) => item.action === action);
    return policy ? Number(policy.freeBelow) : 0;
  };

  function runPreview() {
    if (!previewAction) {
      message.warning("请先选择审批类型。");
      return;
    }
    setPreviewRequest({
      action: previewAction,
      amount: String(previewAmount ?? 0),
      departmentId: previewDepartment,
      nonce: Date.now(),
      assumptions: Object.fromEntries(
        Object.entries(assumptions)
          .filter(([, v]) => v != null)
          .map(([k, v]) => [k, String(v)]),
      ),
    });
    setImpactAction(previewAction);
  }

  if (!capabilities.isPending && !canRead) {
    return (
      <Page>
        <PageHeader
          title="审批类型与节点配置"
          description="维护审批类型的显示名、说明、启停与节点条件，并预览这类单据会走哪些节点。"
        />
        <Panel>
          <StateBlock
            title="没有查看审批配置的权限"
            hint="请联系机构管理员授予本校策略查看、维护、复核或发布权限。"
          />
        </Panel>
      </Page>
    );
  }

  const schoolOptions = capabilities.data?.schools ?? [];
  const actionOptions = (types.data ?? []).map((type) => ({
    value: type.action!,
    label: `${type.name}（${type.action}）`,
  }));
  const previewResult = preview.data;
  const impactResult: ImpactView | undefined = impact.data;

  return (
    <Page>
      <PageHeader
        title="审批类型与节点配置"
        description="顺序节点按配置执行；金额阈值与部门范围不命中的节点会被跳过。直属主管节点依赖组织监督能力，本批未开放。"
        actions={
          <div className={styles.actions}>
            {!globalSchool && (
              <Select
                aria-label="学校"
                style={{ minWidth: 180 }}
                value={schoolId}
                onChange={setSchoolId}
                loading={capabilities.isFetching}
                placeholder="选择学校"
                options={schoolOptions.map((school) => ({
                  value: school.id!,
                  label: school.name ?? school.id!,
                }))}
              />
            )}
          </div>
        }
      />

      {revisions.error && (
        <Alert
          type="error"
          title={revisions.error.message}
          action={
            <Button onClick={() => void revisions.refetch()}>重试</Button>
          }
        />
      )}
      {schoolId && !!revisions.data?.length && (
        <PolicyHistory
          key={schoolId}
          rows={revisions.data}
          policies={policies.data ?? []}
          canManage={canManage}
          canReview={canReview}
          canPublish={canPublish}
          reload={() => {
            void policies.refetch();
            void revisions.refetch();
          }}
        />
      )}
      {capabilities.error ? (
        <Alert
          type="error"
          showIcon
          title={capabilities.error.message}
          action={
            <Button onClick={() => void capabilities.refetch()}>重试</Button>
          }
        />
      ) : null}
      {departments.error && (
        <Alert
          type="error"
          title={departments.error.message}
          action={
            <Button onClick={() => void departments.refetch()}>重试</Button>
          }
        />
      )}
      {policies.error && (
        <Alert
          type="error"
          title={policies.error.message}
          action={<Button onClick={() => void policies.refetch()}>重试</Button>}
        />
      )}
      {types.error ? (
        <Alert
          type="error"
          showIcon
          title={types.error.message}
          action={<Button onClick={() => void types.refetch()}>重试</Button>}
        />
      ) : null}

      <Panel
        head={<h2 className={styles.sectionTitle}>审批类型目录</h2>}
        headEnd={
          canManage ? null : (
            <span className={styles.sectionHint}>
              当前只能查看；维护类型与节点需要 APPROVAL_CONFIG_MANAGE。
            </span>
          )
        }
      >
        {!schoolId ? (
          <StateBlock
            title="还没有可配置的学校"
            hint="审批配置查看范围内没有学校时不能维护类型；请先确认学校与审批配置权限。"
          />
        ) : (
          <Table
            scroll={{ x: 880 }}
            rowKey="action"
            size="small"
            loading={types.isFetching}
            dataSource={
              types.error || capabilities.error ? [] : (types.data ?? [])
            }
            pagination={false}
            columns={[
              {
                title: "审批类型",
                dataIndex: "name",
                render: (value: string, type: TypeView) => (
                  <Space orientation="vertical" size={0}>
                    <span>{value}</span>
                    <span className={styles.sectionHint}>{type.action}</span>
                  </Space>
                ),
              },
              { title: "说明", dataIndex: "description" },
              {
                title: "业务域",
                dataIndex: "domain",
                render: (value: string) =>
                  DOMAINS.find((item) => item.value === value)?.label ?? value,
              },
              {
                title: "节点",
                key: "stages",
                render: (_: unknown, type: TypeView) => {
                  const policy = (policies.data ?? []).find(
                    (item) => item.action === type.action,
                  );
                  return policy?.stages?.length
                    ? `${policy.stages.length} 级`
                    : "—";
                },
              },
              {
                title: "启用",
                dataIndex: "active",
                render: (value: boolean, type: TypeView) => (
                  <Switch
                    checked={value}
                    disabled={!canManage || busyAction === type.action}
                    loading={busyAction === type.action}
                    onChange={(checked) => void toggleType(type, checked)}
                  />
                ),
              },
              {
                title: "操作",
                key: "actions",
                render: (_: unknown, type: TypeView) => (
                  <Space wrap>
                    <Button
                      size="small"
                      disabled={!canManage}
                      onClick={() => setEditing(type)}
                    >
                      编辑类型
                    </Button>
                    <Button
                      size="small"
                      disabled={
                        !canManage || !policies.isSuccess || policies.isFetching
                      }
                      onClick={() => openPolicy(type)}
                    >
                      配置节点
                    </Button>
                  </Space>
                ),
              },
            ]}
          />
        )}
      </Panel>

      <Panel
        head={<h2 className={styles.sectionTitle}>路径预览与影响</h2>}
        headEnd={
          canPreview ? null : (
            <span className={styles.sectionHint}>
              预览需要 APPROVAL_CONFIG_PREVIEW。
            </span>
          )
        }
      >
        <Space wrap align="end">
          <div>
            <label htmlFor="preview-action">审批类型</label>
            <Select
              id="preview-action"
              style={{ minWidth: 240 }}
              value={previewAction}
              onChange={(action) => {
                setPreviewAction(action);
                setPreviewRequest(undefined);
                setAssumptions({});
              }}
              options={actionOptions}
              placeholder="选择审批类型"
            />
          </div>
          <div>
            <label htmlFor="preview-amount">单据金额（元）</label>
            <InputNumber
              id="preview-amount"
              min={0}
              precision={2}
              value={previewAmount}
              onChange={(value) => setPreviewAmount(value ?? 0)}
              style={{ width: 160 }}
            />
          </div>
          {Object.entries({
            total: "累计金额（含本单）",
            hours: "累计退课课时",
            rate: "折后比例（%）",
            days: "申请天数",
          }).map(([key, label]) => (
            <div key={key}>
              <label htmlFor={"preview-" + key}>{label}</label>
              <InputNumber
                id={"preview-" + key}
                min={0}
                max={key === "rate" ? 100 : undefined}
                precision={key === "days" ? 0 : 2}
                value={assumptions[key] ?? null}
                onChange={(v) =>
                  setAssumptions((prev) => ({ ...prev, [key]: v ?? undefined }))
                }
                placeholder="留空按加审模拟"
                style={{ width: 160 }}
              />
            </div>
          ))}
          <div>
            <label htmlFor="preview-department">申请人部门（可空）</label>
            <Select
              id="preview-department"
              allowClear
              style={{ minWidth: 200 }}
              value={previewDepartment}
              onChange={setPreviewDepartment}
              loading={departments.isFetching}
              options={(departments.data ?? []).map((item) => ({
                value: item.id!,
                label: item.name ?? item.id!,
              }))}
              placeholder="不限部门"
            />
          </div>
          <Button
            type="primary"
            disabled={!canPreview || !previewAction}
            loading={preview.isFetching}
            onClick={runPreview}
          >
            预览路径
          </Button>
        </Space>

        {preview.error ? (
          <Alert
            style={{ marginTop: 12 }}
            type="error"
            showIcon
            title={preview.error.message}
          />
        ) : null}
        {previewResult ? (
          <div style={{ marginTop: 12 }}>
            <Descriptions size="small" column={3}>
              <Descriptions.Item label="免批额度">
                {previewResult.freeBelow ?? "0.00"} 元
              </Descriptions.Item>
              <Descriptions.Item label="申请人部门">
                {previewResult.departmentName ?? "未选择"}
              </Descriptions.Item>
              <Descriptions.Item label="是否免批">
                {previewResult.exempt ? "免批" : "需要审批"}
              </Descriptions.Item>
            </Descriptions>
            {previewResult.exempt ? (
              <Alert
                type="success"
                showIcon
                title="金额低于免批额度，这类单据不需要审批。"
              />
            ) : (
              <Table
                scroll={{ x: 680 }}
                rowKey={(row) => String(row.stageNumber)}
                size="small"
                pagination={false}
                dataSource={previewResult.stages ?? []}
                columns={[
                  {
                    title: "顺序",
                    dataIndex: "stageNumber",
                    render: (value: number) => `第 ${value} 级`,
                  },
                  {
                    title: "审批人",
                    dataIndex: "approverName",
                    render: (value: string) => value ?? "—",
                  },
                  {
                    title: "条件",
                    key: "condition",
                    render: (
                      _: unknown,
                      row: NonNullable<PreviewView["stages"]>[number],
                    ) =>
                      (row.conditionOperator ?? "NONE") === "NONE"
                        ? "无条件"
                        : `${OPERATOR_LABELS[row.conditionOperator ?? "NONE"]} ${row.conditionAmount ?? ""} 元${
                            row.departmentIds?.length
                              ? `，限 ${row.departmentIds.length} 个部门`
                              : ""
                          }`,
                  },
                  {
                    title: "结果",
                    dataIndex: "matched",
                    render: (value: boolean) =>
                      value ? <Tag color="green">命中</Tag> : <Tag>跳过</Tag>,
                  },
                  { title: "说明", dataIndex: "reason" },
                ]}
              />
            )}
          </div>
        ) : null}

        <div style={{ marginTop: 16 }}>
          <Space wrap align="end">
            <Statistic
              title={`在途审批（${impactAction ?? "未选择"}）`}
              value={impactResult?.pendingRequests ?? 0}
            />
            <Statistic
              title="涉及金额（元）"
              value={impactResult?.pendingAmount ?? "0.00"}
            />
            <Button
              disabled={!canPreview || !impactAction}
              loading={impact.isFetching}
              onClick={() => void impact.refetch()}
            >
              刷新影响
            </Button>
          </Space>
          {impact.error ? (
            <Alert
              style={{ marginTop: 12 }}
              type="error"
              showIcon
              title={impact.error.message}
            />
          ) : null}
          {impactResult?.schools?.length ? (
            <Table
              scroll={{ x: 680 }}
              style={{ marginTop: 12 }}
              rowKey={(row) => row.schoolId ?? ""}
              size="small"
              pagination={false}
              dataSource={impactResult.schools}
              columns={[
                { title: "学校", dataIndex: "schoolName" },
                { title: "在途数", dataIndex: "pendingRequests" },
                { title: "金额", dataIndex: "pendingAmount" },
              ]}
            />
          ) : null}
          <span className={styles.sectionHint}>
            预览或选择类型后，这里显示该类型当前在途审批数与金额；直属主管节点本批未接入。
          </span>
        </div>
      </Panel>

      <Modal
        open={!!editing}
        title={`编辑审批类型：${editing?.action ?? ""}`}
        onCancel={() => setEditing(undefined)}
        onOk={() => void saveType()}
        confirmLoading={savingType}
        okText="保存"
        cancelText="取消"
        destroyOnHidden
      >
        {editing ? (
          <Form layout="vertical">
            <Form.Item label="显示名" required>
              <Input
                value={editing.name}
                maxLength={60}
                onChange={(event) =>
                  setEditing({ ...editing, name: event.target.value })
                }
              />
            </Form.Item>
            <Form.Item label="说明">
              <Input.TextArea
                value={editing.description}
                rows={3}
                maxLength={200}
                onChange={(event) =>
                  setEditing({ ...editing, description: event.target.value })
                }
              />
            </Form.Item>
            <Form.Item label="业务域">
              <Select
                value={editing.domain}
                options={DOMAINS}
                onChange={(value) => setEditing({ ...editing, domain: value })}
              />
            </Form.Item>
            <Form.Item label="启用">
              <Switch
                checked={editing.active}
                onChange={(checked) =>
                  setEditing({ ...editing, active: checked })
                }
              />
            </Form.Item>
            <span className={styles.sectionHint}>
              免批额度与节点在“配置节点”里维护；当前额度{" "}
              {freeBelowOf(editing.action).toFixed(2)} 元。
            </span>
          </Form>
        ) : null}
      </Modal>

      {policyEditing ? (
        <PolicyEditor
          schoolId={schoolId!}
          policy={policyEditing}
          onUnauthorized={onUnauthorized}
          onCancel={() => setPolicyEditing(undefined)}
          onSaved={() => {
            setPolicyEditing(undefined);
            message.success("已提交复核，复核并发布后生效。");
            void revisions.refetch();
            void policies.refetch();
            void types.refetch();
          }}
        />
      ) : null}
    </Page>
  );
}

type Revision = components["schemas"]["PolicyRevision"];
function policyDetails(p?: Revision["proposed"]) {
  if (!p) return "无历史配置";
  const labels: Record<string, string> = {
    TOTAL: "累计金额 ≥",
    HOURS: "累计课时 ≥",
    RATE: "折后百分比 ≤",
    DAYS: "天数 ≥",
    GTE: "金额 ≥",
    LTE: "金额 ≤",
    NONE: "无条件",
  };
  return (
    <div style={{ overflowWrap: "anywhere" }}>
      {p.active ? "启用" : "停用"} · 免批阈值 {p.freeBelow} 元
      {p.action === "REFUND_HOURS" && (
        <div>
          单笔 {p.refundHoursLimit ?? "未设"} 课时，单日{" "}
          {p.refundDailyAmount ?? "未设"} 元 / {p.refundDailyHours ?? "未设"}{" "}
          课时
        </div>
      )}
      {p.discountTerms && (
        <div>
          优惠控制 ·{" "}
          {
            (
              {
                ALL: "逐笔",
                RATE: "岗位折扣",
                AMOUNT: "累计金额",
                BOTH: "双控",
              } as Record<string, string>
            )[p.discountTerms.mode ?? "ALL"]
          }{" "}
          ·{" "}
          {p.discountTerms.allowAfterPromotion
            ? "允许活动后手工优惠"
            : "禁止叠加"}
          <div>
            {p.discountTerms.allowSpecialStack
              ? "允许另行特批叠加"
              : "禁止特殊减款叠加"}
          </div>
          {p.discountTerms.priceFloors?.map((r, i) => (
            <div key={i}>
              {r.scope === "COURSE" ? "课程" : "产品"}{" "}
              {r.targetId || "本校全部"} · 至少 {r.minimumAmount} 元且不低于{" "}
              {r.minimumRate}% · {r.allowException ? "允许特批" : "不得突破"}
            </div>
          ))}
          {p.discountTerms.floors?.map((r) => (
            <div key={r.roleId}>
              岗位 {r.roleId} · 下限 {r.minimumRate}%
            </div>
          ))}
        </div>
      )}
      {p.stages?.map((s, i) => (
        <div key={i}>
          {i + 1}. {s.roleId ? "角色" : "账号"} {s.roleId ?? s.accountId} ·{" "}
          {labels[s.conditionOperator ?? "NONE"]} {s.conditionAmount} ·{" "}
          {s.departmentIds?.join("、") || "全部部门"}
        </div>
      ))}
    </div>
  );
}
function promotionDetails(rule?: Revision["proposedPromotion"]) {
  if (!rule) return "尚未配置";
  return (
    <div>
      {rule.active ? "启用" : "停用"} · 满 {rule.minDiscountAmount} 元须审批 ·{" "}
      {rule.requireCoupon ? "使用券必批" : "券按额度审批"} ·{" "}
      {rule.requireCampaign ? "使用活动必批" : "活动按额度审批"}
    </div>
  );
}
function PolicyHistory({
  rows,
  policies,
  canManage,
  canReview,
  canPublish,
  reload,
}: {
  rows: Revision[];
  policies: PolicyView[];
  canManage: boolean;
  canReview: boolean;
  canPublish: boolean;
  reload: () => void;
}) {
  const { message } = AntApp.useApp();
  const [selected, setSelected] = useState<Revision>();
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  async function submit(row: Revision, approve?: boolean | "publish") {
    setBusy(true);
    try {
      const t = await csrf();
      const headers = { [t.headerName!]: t.token! };
      const current = policies.find((p) => p.action === row.action);
      if (approve === undefined && !current && !row.proposedPromotion)
        throw new Error();
      const result =
        approve === "publish"
          ? await api.POST("/api/approval/policy-revisions/{id}/publish", {
              headers,
              params: { path: { id: row.id! } },
            })
          : approve === undefined && row.proposedPromotion
            ? await api.POST("/api/approval/promotion-rule", {
                headers,
                body: {
                  ...row.proposedPromotion,
                  expectedVersion: Math.max(
                    ...rows
                      .filter(
                        (r) => r.proposedPromotion && r.status === "PUBLISHED",
                      )
                      .map((r) => (r.baseVersion ?? 0) + 1),
                  ),
                },
              })
            : approve === undefined
              ? await api.POST("/api/approval/policies", {
                  headers,
                  body: { ...row.proposed, expectedVersion: current?.version },
                })
              : await api.POST("/api/approval/policy-revisions/{id}/review", {
                  headers,
                  params: { path: { id: row.id! } },
                  body: { approve, note },
                });
      if (!result.response.ok) {
        const code = (result.error as { code?: string } | undefined)?.code;
        const hints: Record<string, string> = {
          APPROVAL_STAGE_NO_APPROVER: "缺少独立审批人，请核对任职和授权。",
          APPROVAL_BELOW_CONTROL_FLOOR: "层级低于上级管控要求。",
          POLICY_REVIEW_CONFLICT: "复核人与审批岗位存在利益冲突。",
          VERSION_CONFLICT: "版本已变化，请刷新并重新提交。",
        };
        if (code && hints[code]) {
          message.error(hints[code]);
          reload();
          return;
        }
        throw new Error();
      }
      message.success(
        approve === undefined
          ? "历史版本已重新提交复核"
          : approve === "publish"
            ? "已发布"
            : approve
              ? "复核通过，等待授权发布"
              : "已驳回",
      );
      setSelected(undefined);
      reload();
    } catch {
      message.error("操作未完成，请刷新并核对版本、权限和复核人是否独立。");
      reload();
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <h3>策略复核与版本记录</h3>
      <Table<Revision>
        size="small"
        dataSource={rows}
        rowKey="id"
        pagination={{ pageSize: 4 }}
        columns={[
          {
            title: "业务",
            dataIndex: "action",
            render: (value: string) =>
              value === "PROMOTION_RULE" ? "优惠核销规则" : value,
          },
          { title: "提交时间", dataIndex: "submittedAt" },
          {
            title: "状态",
            render: (_, r) =>
              r.status === "PENDING"
                ? "待复核"
                : r.status === "REVIEWED"
                  ? "待发布"
                  : r.status === "PUBLISHED"
                    ? "已发布"
                    : "已驳回",
          },
          {
            title: "操作",
            render: (_, r) => (
              <Button
                onClick={() => {
                  setSelected(r);
                  setNote("");
                }}
              >
                查看变更
              </Button>
            ),
          },
        ]}
      />
      <Modal
        title={selected?.action + " · 策略变更"}
        open={!!selected}
        onCancel={() => setSelected(undefined)}
        footer={null}
      >
        {selected && (
          <Space orientation="vertical" style={{ width: "100%" }}>
            提交人 {selected.author}
            <strong>提交前 · 版本 {selected.baseVersion}</strong>
            {selected.proposedPromotion
              ? promotionDetails(selected.previousPromotion)
              : policyDetails(selected.previous)}
            <strong>拟发布配置</strong>
            {selected.proposedPromotion
              ? promotionDetails(selected.proposedPromotion)
              : policyDetails(selected.proposed)}
            {selected.reviewer && (
              <div>
                复核人 {selected.reviewer} · {selected.note}
              </div>
            )}
            {selected.publisher && (
              <div>
                发布人 {selected.publisher} · {selected.publishedAt}
              </div>
            )}
            {selected.returnedBy && (
              <div>
                退回人 {selected.returnedBy} · {selected.returnNote}
              </div>
            )}
            {canPublish && selected.status === "REVIEWED" && (
              <Button
                loading={busy}
                type="primary"
                onClick={() => void submit(selected, "publish")}
              >
                发布此版本
              </Button>
            )}
            {canReview &&
              (selected.status === "PENDING" ||
                selected.status === "REVIEWED") && (
                <>
                  <Input.TextArea
                    placeholder="复核意见（必填）"
                    maxLength={200}
                    value={note}
                    onChange={(e) => setNote(e.target.value)}
                  />
                  <Space>
                    {(selected.status === "REVIEWED"
                      ? [false]
                      : [true, false]
                    ).map((ok) => (
                      <Button
                        key={String(ok)}
                        type={ok ? "primary" : "default"}
                        loading={busy}
                        disabled={!note.trim()}
                        onClick={() => void submit(selected, ok)}
                      >
                        {ok ? "复核通过" : "驳回"}
                      </Button>
                    ))}
                  </Space>
                </>
              )}
            {canManage && selected.status === "PUBLISHED" && (
              <Button loading={busy} onClick={() => void submit(selected)}>
                按此版本重新提交复核
              </Button>
            )}
          </Space>
        )}
      </Modal>
    </>
  );
}
