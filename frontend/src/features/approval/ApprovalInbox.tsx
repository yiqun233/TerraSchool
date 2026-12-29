import { useSchoolId } from "../../app/school";
import { useState, type ReactNode } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  PageState,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";
import { newRequestId } from "../../shared/ids";
import { ApprovalWorkbenchPanel } from "./ApprovalWorkbenchPanel";

type ApprovalRequestView = components["schemas"]["ApprovalRequestView"];
type ApprovalPolicyView = components["schemas"]["ApprovalPolicyView"];
type ApprovalApproverOption = components["schemas"]["ApprovalApproverOption"];

const ACTION_LABEL: Record<string, string> = {
  REFUND_HOURS: "退课时",
  CASH_REFUND: "现金退款",
  ENROLLMENT_DISCOUNT: "报名优惠调整",
  SERVICE_FEE_REFUND: "服务费退费",
  SERVICE_FEE_REVERSAL: "服务费退费冲正",
  ENROLLMENT_TRANSFER: "转班",
  ENROLLMENT_WITHDRAWAL: "退班",
  ENROLLMENT_DEFER: "延期",
  ENROLLMENT_SUSPEND: "停课",
  ENROLLMENT_REDUCTION: "报名减款",
  SERVICE_FEE_REDUCTION: "服务费减款",
  PROMOTION_REDEMPTION: "优惠核销",
  TRIAL_REQUEST: "试听申请",
};
const STATUS_LABEL: Record<string, string> = {
  PENDING: "待审批",
  APPROVED: "已通过",
  REJECTED: "已驳回",
  WITHDRAWN: "已撤回",
  EXPIRED: "已失效",
};

/**
 * 审批工作台：策略维护（免批额度、顺序节点）与待办审批。
 *
 * 申请人不能审批自己的单据；审批通过的单据由退费动作一次性消耗。
 */
export function ApprovalInbox({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [editing, setEditing] = useState<ApprovalPolicyView | null>(null);
  const [requesting, setRequesting] = useState(false);
  const [expiring, setExpiring] = useState<ApprovalRequestView | null>(null);
  const [reassigning, setReassigning] = useState<ApprovalRequestView | null>(
    null,
  );
  const [error, setError] = useState("");
  const [tab, setTab] = useState("records");

  const capabilities = useQuery({
    queryKey: ["approval-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取审批权限");
      return data;
    },
  });
  const current = schoolId ?? capabilities.data?.schools?.[0]?.id;
  const school = capabilities.data?.schools?.find(
    (item) => item.id === current,
  );
  const policies = useQuery({
    queryKey: ["approval-policies", current],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/policies", {
        params: { query: { schoolId: current! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      // 读不到策略不等于“未配置策略”：后者会免审批放行，两者不能混成同一个空表。
      if (!response.ok || !data)
        throw new Error("无法读取审批策略，请稍后重试");
      return data;
    },
  });
  const requests = useQuery({
    queryKey: ["approval-requests", current],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/requests", {
        params: { query: { schoolId: current! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取审批记录，请稍后重试");
      return data;
    },
  });

  // 审批、撤回、执行延期与失效都是一次性动作：请求在途时必须挡住第二次点击，
  // 否则第二次会拿到 409，用户会以为第一次也失败了。
  const [acting, setActing] = useState(false);
  const [expireReason, setExpireReason] = useState("");

  async function runAction(action: () => Promise<void>) {
    if (acting) return;
    setActing(true);
    setError("");
    try {
      await action();
    } catch {
      // 网络中断时无法证明服务端没提交，只能提示刷新核对，不能当作失败让用户重试。
      setError("网络中断，操作结果尚未确认，请刷新后核对。");
    } finally {
      setActing(false);
    }
  }

  async function decide(request: ApprovalRequestView, decision: string) {
    await runAction(async () => {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/approval/requests/{id}/decide",
        {
          params: { path: { id: request.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: request.version, decision, note: undefined },
        },
      );
      if (response.status === 409) {
        setError("审批单已变化或不能审批自己的单据。");
      } else if (!response.ok) {
        setError("审批失败，请核对审批权限。");
      }
      await requests.refetch();
    });
  }

  async function executeDefer(request: ApprovalRequestView) {
    if (!request.id || !request.enrollmentId || !request.requestedUntil) {
      setError("延期申请缺少报名或新有效截止日，请核对审批单。");
      return;
    }
    await runAction(async () => {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/enrollment/enrollments/{id}/defer",
        {
          params: { path: { id: request.enrollmentId! } },
          headers: { [token.headerName!]: token.token! },
          body: { approvalId: request.id!, validUntil: request.requestedUntil },
        },
      );
      if (response.status === 409) {
        setError("延期申请已消耗、日期不再有效或报名版本已变化，请刷新核对。");
      } else if (!response.ok) {
        setError("延期执行失败，请核对报名维护权限、有效期和审批策略。");
      }
      await requests.refetch();
    });
  }

  async function withdraw(request: ApprovalRequestView) {
    await runAction(async () => {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/approval/requests/{id}/withdraw",
        {
          params: { path: { id: request.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: request.version },
        },
      );
      if (response.status === 409) {
        setError("审批单已处理或版本已变化，请刷新记录。");
      } else if (!response.ok) {
        setError("撤回失败，请确认这是本人提交的待审申请。");
      }
      await requests.refetch();
    });
  }

  async function expire() {
    if (!expiring) return;
    const reason = expireReason.trim();
    if (!reason) return;
    const target = expiring;
    await runAction(async () => {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/approval/requests/{id}/expire",
        {
          params: { path: { id: target.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: target.version, reason },
        },
      );
      setExpiring(null);
      setExpireReason("");
      if (response.status === 409) {
        setError("审批单已处理或版本已变化，请刷新记录。");
      } else if (!response.ok) {
        setError("失效操作失败，请核对审批权限和失效原因。");
      }
      await requests.refetch();
    });
  }

  if (capabilities.error)
    return (
      <PageState
        title="审批"
        description="正在确认当前账号的审批权限。"
        stateTitle="无法读取审批权限"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState
        title="审批"
        description="正在确认当前账号的审批权限。"
        loading
      />
    );
  if (!capabilities.data?.canRead)
    return (
      <PageState
        title="审批"
        stateTitle="没有审批读取权限"
        stateHint="需要 APPROVAL_READ 权限；请联系机构管理员在“账号与权限”中开通。"
      />
    );
  const schools = capabilities.data.schools ?? [];
  if (schools.length === 0)
    return (
      <PageState
        title="审批"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，审批策略与记录才会可用。"
      />
    );

  return (
    <Page>
      <PageHeader
        title="审批"
        description="对外退款从报名收款页申请，提交即冻结。对外退款及项目退费逐笔审批，普通部分退课按学校金额与课时双重限额执行。"
        actions={
          <>
            <Button type="primary" onClick={() => setRequesting(true)}>
              申请审批
            </Button>
            <Button
              onClick={() => void requests.refetch()}
              loading={requests.isFetching}
            >
              刷新待办
            </Button>
          </>
        }
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 200 }}
            value={current}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => setSchoolId(value)}
          />
        )}
        <Typography.Text type="secondary">
          强制审批事项不适用免批额度
        </Typography.Text>
      </Toolbar>
      {error ? <Alert title={error} type="error" showIcon /> : null}
      <Tabs
        activeKey={tab}
        onChange={setTab}
        items={[
          {
            key: "records",
            label: "策略与记录",
            children: (
              <>
                <Card
                  title="审批策略"
                  size="small"
                  extra={
                    school?.canConfigure ? (
                      <Space>
                        {!(policies.data ?? []).some(
                          (policy) => policy.action === "ENROLLMENT_DISCOUNT",
                        ) ? (
                          <Button
                            size="small"
                            onClick={() =>
                              setEditing({
                                action: "ENROLLMENT_DISCOUNT",
                                freeBelow: "0.00",
                                active: true,
                                version: 0,
                              } as ApprovalPolicyView)
                            }
                          >
                            配置优惠审批
                          </Button>
                        ) : null}
                        {!(policies.data ?? []).some(
                          (policy) => policy.action === "ENROLLMENT_DEFER",
                        ) ? (
                          <Button
                            size="small"
                            onClick={() =>
                              setEditing({
                                action: "ENROLLMENT_DEFER",
                                freeBelow: "0.00",
                                active: true,
                                version: 0,
                              } as ApprovalPolicyView)
                            }
                          >
                            配置延期审批
                          </Button>
                        ) : null}
                        {!(policies.data ?? []).some(
                          (policy) => policy.action === "ENROLLMENT_SUSPEND",
                        ) ? (
                          <Button
                            size="small"
                            onClick={() =>
                              setEditing({
                                action: "ENROLLMENT_SUSPEND",
                                freeBelow: "0.00",
                                active: true,
                                version: 0,
                              } as ApprovalPolicyView)
                            }
                          >
                            配置停课审批
                          </Button>
                        ) : null}
                        {!(policies.data ?? []).some(
                          (policy) => policy.action === "PROMOTION_REDEMPTION",
                        ) ? (
                          <Button
                            size="small"
                            onClick={() =>
                              setEditing({
                                action: "PROMOTION_REDEMPTION",
                                freeBelow: "0.00",
                                active: true,
                                version: 0,
                              } as ApprovalPolicyView)
                            }
                          >
                            配置优惠核销审批
                          </Button>
                        ) : null}
                      </Space>
                    ) : null
                  }
                >
                  <Table
                    rowKey="action"
                    size="small"
                    loading={policies.isPending || policies.isFetching}
                    dataSource={policies.error ? [] : (policies.data ?? [])}
                    pagination={false}
                    columns={[
                      {
                        title: "动作",
                        dataIndex: "action",
                        render: (action: string) =>
                          ACTION_LABEL[action] ?? action,
                      },
                      {
                        title: "免批额度（元）",
                        dataIndex: "freeBelow",
                        render: (value: string, policy: ApprovalPolicyView) =>
                          [
                            "SERVICE_FEE_REFUND",
                            "SERVICE_FEE_REVERSAL",
                            "CASH_REFUND",
                          ].includes(policy.action ?? "")
                            ? "逐笔审批"
                            : [
                                  "ENROLLMENT_DEFER",
                                  "ENROLLMENT_SUSPEND",
                                ].includes(policy.action ?? "")
                              ? "不适用"
                              : policy.action === "PROMOTION_REDEMPTION"
                                ? "不适用（见优惠审批规则）"
                                : value,
                      },
                      {
                        title: "状态",
                        dataIndex: "active",
                        render: (active: boolean) =>
                          active ? (
                            <StatusTag tone="ok">生效</StatusTag>
                          ) : (
                            <StatusTag tone="neutral">停用</StatusTag>
                          ),
                      },
                      {
                        title: "顺序节点",
                        dataIndex: "stages",
                        render: (stages: ApprovalPolicyView["stages"]) =>
                          stages?.length
                            ? `${stages.length} 级`
                            : "通用审批权限",
                      },
                      {
                        title: "操作",
                        key: "actions",
                        render: (_: unknown, policy: ApprovalPolicyView) =>
                          school?.canConfigure ? (
                            <Button
                              size="small"
                              onClick={() => setEditing(policy)}
                            >
                              调整规则
                            </Button>
                          ) : null,
                      },
                    ]}
                    locale={{ emptyText: "未配置策略：相关业务操作将被拒绝" }}
                  />
                  {policies.error ? (
                    <Alert
                      type="error"
                      title={policies.error.message}
                      showIcon
                      action={
                        <Button
                          size="small"
                          onClick={() => void policies.refetch()}
                        >
                          重试
                        </Button>
                      }
                    />
                  ) : null}
                </Card>
                <Card title="审批记录" size="small" style={{ marginTop: 16 }}>
                  {requests.error ? (
                    <Alert
                      type="error"
                      title={requests.error.message}
                      showIcon
                      style={{ marginBottom: 12 }}
                      action={
                        <Button
                          size="small"
                          onClick={() => void requests.refetch()}
                        >
                          重试
                        </Button>
                      }
                    />
                  ) : null}
                  <Table
                    rowKey="id"
                    size="small"
                    loading={requests.isPending || requests.isFetching}
                    dataSource={requests.error ? [] : (requests.data ?? [])}
                    pagination={false}
                    columns={[
                      {
                        title: "动作",
                        dataIndex: "action",
                        render: (action: string) =>
                          ACTION_LABEL[action] ?? action,
                      },
                      { title: "金额", dataIndex: "amount" },
                      {
                        title: "延期截止日 / 停课区间",
                        dataIndex: "requestedUntil",
                        render: (
                          value: string | null,
                          row: ApprovalRequestView,
                        ) =>
                          row.action === "ENROLLMENT_SUSPEND" ? (
                            <div>
                              {row.requestedFrom} 至 {value}（复课日）
                              <div style={{ overflowWrap: "anywhere" }}>
                                审批编号 {row.id}
                              </div>
                            </div>
                          ) : (
                            (value ?? "—")
                          ),
                      },
                      {
                        title: "原因与核实依据",
                        dataIndex: "reason",
                        render: (
                          reason: string,
                          request: ApprovalRequestView,
                        ) => (
                          <div
                            style={{ overflowWrap: "anywhere", maxWidth: 280 }}
                          >
                            {reason}
                            {request.requestedHours && (
                              <div>申请课时 {request.requestedHours}</div>
                            )}
                            {request.refundSubjectId && (
                              <div>
                                {request.action === "REFUND_HOURS"
                                  ? "课程"
                                  : "收费项目"}{" "}
                                {request.refundSubjectId}
                              </div>
                            )}
                            {Number(request.additionalConsume) > 0 && (
                              <div>
                                附带实际消费 {request.additionalConsume} 元
                              </div>
                            )}
                          </div>
                        ),
                      },
                      {
                        title: "状态",
                        dataIndex: "status",
                        render: (
                          status: string,
                          request: ApprovalRequestView,
                        ) => (
                          <StatusTag
                            tone={
                              status === "PENDING"
                                ? "info"
                                : status === "APPROVED"
                                  ? "ok"
                                  : status === "REJECTED"
                                    ? "danger"
                                    : "neutral"
                            }
                          >
                            {status === "PENDING" &&
                            (request.stageCount ?? 1) > 1
                              ? `待第 ${request.currentStage ?? 1}/${request.stageCount} 级审批`
                              : (STATUS_LABEL[status] ?? status)}
                          </StatusTag>
                        ),
                      },
                      {
                        title: "操作",
                        key: "actions",
                        render: (_: unknown, request: ApprovalRequestView) => {
                          const actions: ReactNode[] = [];
                          if (
                            request.status === "PENDING" &&
                            request.requestedBy ===
                              capabilities.data?.currentAccountId
                          )
                            actions.push(
                              <Button
                                key="withdraw"
                                size="small"
                                danger
                                disabled={acting}
                                onClick={() => void withdraw(request)}
                              >
                                撤回
                              </Button>,
                            );
                          else if (
                            school?.canDecide &&
                            request.status === "PENDING"
                          )
                            actions.push(
                              <Space key="decisions">
                                <Button
                                  key="expire"
                                  size="small"
                                  disabled={acting}
                                  onClick={() => setExpiring(request)}
                                >
                                  设为失效
                                </Button>
                                <Button
                                  key="approve"
                                  size="small"
                                  disabled={acting}
                                  onClick={() =>
                                    void decide(request, "APPROVED")
                                  }
                                >
                                  通过
                                </Button>
                                <Button
                                  key="reject"
                                  size="small"
                                  danger
                                  disabled={acting}
                                  onClick={() =>
                                    void decide(request, "REJECTED")
                                  }
                                >
                                  驳回
                                </Button>
                              </Space>,
                            );
                          if (school?.canManage && request.status === "PENDING")
                            actions.push(
                              <Button
                                key="reassign"
                                size="small"
                                disabled={acting}
                                onClick={() => setReassigning(request)}
                              >
                                转交节点
                              </Button>,
                            );
                          if (
                            request.action === "ENROLLMENT_DEFER" &&
                            request.status === "APPROVED" &&
                            !request.usedAt
                          )
                            actions.push(
                              <Button
                                key="execute-defer"
                                size="small"
                                disabled={acting}
                                onClick={() => void executeDefer(request)}
                              >
                                执行延期
                              </Button>,
                            );
                          return actions.length ? (
                            <Space>{actions}</Space>
                          ) : null;
                        },
                      },
                    ]}
                    locale={{ emptyText: "没有待审批单据" }}
                  />
                </Card>
              </>
            ),
          },
          {
            key: "workbench",
            label: "审批工作台",
            children: school ? (
              <ApprovalWorkbenchPanel
                school={{ id: school.id!, name: school.name! }}
                canManage={!!school.canConfigure}
                canReassign={!!school.canManage}
                canDecide={!!school.canDecide}
                canAudit={!!school.canAudit}
                canExport={!!school.canExport}
                canOpenEnrollment={!!school.canOpenEnrollment}
                key={school.id}
                onUnauthorized={onUnauthorized}
              />
            ) : null,
          },
        ]}
      />
      {editing && current ? (
        <PolicyEditor
          schoolId={current}
          policy={editing}
          onUnauthorized={onUnauthorized}
          onCancel={() => setEditing(null)}
          onSaved={() => {
            setEditing(null);
            void policies.refetch();
          }}
        />
      ) : null}
      {requesting && current ? (
        <RequestEditor
          onCancel={() => setRequesting(false)}
          onSaved={() => {
            setRequesting(false);
            void requests.refetch();
          }}
          onError={setError}
        />
      ) : null}
      {reassigning && current ? (
        <ApprovalStageReassignment
          schoolId={current}
          request={reassigning}
          onUnauthorized={onUnauthorized}
          onCancel={() => setReassigning(null)}
          onSaved={() => {
            setReassigning(null);
            void requests.refetch();
          }}
        />
      ) : null}
      <Modal
        title="审批申请设为失效"
        open={!!expiring}
        onCancel={() => {
          setExpiring(null);
          setExpireReason("");
        }}
        onOk={() => void expire()}
        okText="确认失效"
        okButtonProps={{
          danger: true,
          loading: acting,
          disabled: !expireReason.trim(),
        }}
        cancelText="返回"
      >
        <Typography.Paragraph>
          此操作会关闭待审申请并保留审批人和原因记录；已审批单不能执行此操作。
        </Typography.Paragraph>
        <Typography.Paragraph>失效原因</Typography.Paragraph>
        <Input.TextArea
          rows={2}
          maxLength={200}
          showCount
          value={expireReason}
          placeholder="例如：客户已取消，审批不再需要"
          onChange={(event) => setExpireReason(event.target.value)}
        />
      </Modal>
    </Page>
  );
}

function RequestEditor({
  onCancel,
  onSaved,
  onError,
}: {
  onCancel: () => void;
  onSaved: () => void;
  onError: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [requestId, setRequestId] = useState(() => newRequestId());
  const [form] = Form.useForm();

  const subjectEnrollment = Form.useWatch("enrollmentId", form);
  const subjectAction = Form.useWatch("action", form);
  const subjects = useQuery({
    queryKey: ["approval-subjects", subjectEnrollment, subjectAction],
    enabled:
      /^[a-f0-9-]{36}$/i.test(subjectEnrollment ?? "") &&
      ["REFUND_HOURS", "SERVICE_FEE_REFUND"].includes(subjectAction),
    queryFn: async ({ signal }) => {
      const params = { path: { id: subjectEnrollment } };
      if (subjectAction === "SERVICE_FEE_REFUND") {
        const { data, response } = await api.GET(
          "/api/enrollment/enrollments/{id}/service-fee-items",
          { params, signal },
        );
        if (!response.ok || !data) throw new Error("无法读取收费项目");
        return data.map((r) => ({
          label:
            r.name +
            " · 可退 " +
            r.refundable +
            " 元 · " +
            ((
              {
                GOODS: "实物退回验收",
                THIRD_PARTY: "第三方按追回额",
                NON_REFUNDABLE: "不可退例外",
                EXTERNAL: "原业务办理",
                STANDARD: "服务项目",
              } as Record<string, string>
            )[r.refundPolicy ?? ""] ?? "历史项目"),
          disabled: r.refundPolicy === "EXTERNAL",
          value: r.id,
        }));
      }
      const { data, response } = await api.GET(
        "/api/enrollment/enrollments/{id}",
        { params, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取原课程");
      return (data.courses ?? []).map((r) => ({
        label: r.curriculumName,
        value: r.curriculumId,
      }));
    },
  });
  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      const { response, error: failure } = await api.POST(
        "/api/approval/requests",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            action: values.action,
            enrollmentId: values.enrollmentId,
            amount: String(values.amount),
            reason: values.reason,
            refundSubjectId: ["REFUND_HOURS", "SERVICE_FEE_REFUND"].includes(
              values.action,
            )
              ? values.refundSubjectId
              : undefined,
            feeEvidence:
              values.action === "SERVICE_FEE_REFUND" &&
              (values.feeProof || values.recoverable != null)
                ? {
                    reference: values.feeProof,
                    recoverable:
                      values.recoverable != null
                        ? String(values.recoverable)
                        : undefined,
                  }
                : undefined,
            additionalConsume:
              values.action === "SERVICE_FEE_REFUND" &&
              values.additionalConsume != null
                ? String(values.additionalConsume)
                : undefined,
            requestedHours:
              values.action === "REFUND_HOURS" && values.requestedHours != null
                ? String(values.requestedHours)
                : undefined,
            requestedUntil:
              values.action === "ENROLLMENT_DEFER"
                ? values.requestedUntil
                : undefined,
          },
        },
      );
      if (response.status === 409) {
        const code = (failure as { code?: string } | undefined)?.code ?? "";
        const hints: Record<string, string> = {
          APPROVAL_BELOW_CONTROL_FLOOR:
            "匹配的审批层级低于上级要求，请联系流程管理员调整。",
          DISCOUNT_PRICE_FLOOR: "减款后低于成交底线，当前规则不允许特批。",
          DISCOUNT_STACKING_NOT_ALLOWED: "当前优惠策略不允许追加特殊减款。",
          APPROVAL_STAGE_NO_APPROVER:
            "未找到可独立办理的审批人，请联系本校流程管理员。",
          SERVICE_FEE_RECOVERY_LIMIT:
            "本次与已退金额之和超出可追回金额，或可追回金额高于原项目金额。",
          SERVICE_FEE_ORIGINAL_BUSINESS_REQUIRED: "该项目须回原业务办理。",
          PROMOTION_REVIEW_REQUIRED: "优惠活动未复核或当前版本已失效。",
        };
        onError(
          hints[code] ?? "审批申请已变化或重复提交，请刷新列表后核对原申请。",
        );
        return;
      } else if (!response.ok) {
        onError("申请失败，请核对业务权限、报名和审批策略。");
        return;
      }
      onSaved();
    } catch {
      onError("申请审批时网络中断，请刷新后核对申请状态。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title="申请财务审批" open onCancel={onCancel} footer={null}>
      <Form
        form={form}
        layout="vertical"
        onValuesChange={(changed) => {
          setRequestId(newRequestId());
          if (changed.action === "ENROLLMENT_DEFER")
            form.setFieldsValue({ amount: 0 });
        }}
      >
        <Form.Item label="动作" name="action" rules={[{ required: true }]}>
          <Select
            options={[
              {
                value: "ENROLLMENT_DISCOUNT",
                label: ACTION_LABEL.ENROLLMENT_DISCOUNT,
              },
              { value: "REFUND_HOURS", label: ACTION_LABEL.REFUND_HOURS },

              {
                value: "SERVICE_FEE_REFUND",
                label: ACTION_LABEL.SERVICE_FEE_REFUND,
              },

              {
                value: "ENROLLMENT_TRANSFER",
                label: ACTION_LABEL.ENROLLMENT_TRANSFER,
              },
              {
                value: "ENROLLMENT_WITHDRAWAL",
                label: ACTION_LABEL.ENROLLMENT_WITHDRAWAL,
              },
              {
                value: "ENROLLMENT_DEFER",
                label: ACTION_LABEL.ENROLLMENT_DEFER,
              },
              {
                value: "ENROLLMENT_REDUCTION",
                label: ACTION_LABEL.ENROLLMENT_REDUCTION,
              },
              {
                value: "SERVICE_FEE_REDUCTION",
                label: ACTION_LABEL.SERVICE_FEE_REDUCTION,
              },
            ]}
          />
        </Form.Item>
        <Form.Item
          label="报名编号"
          name="enrollmentId"
          rules={[{ required: true }]}
        >
          <Input />
        </Form.Item>
        {["REFUND_HOURS", "SERVICE_FEE_REFUND"].includes(subjectAction) && (
          <>
            {subjects.error && (
              <Alert type="error" title={subjects.error.message} />
            )}
            {(subjects.data?.length ?? 0) > 0 && (
              <Form.Item
                key={subjectEnrollment + subjectAction}
                name="refundSubjectId"
                preserve={false}
                label={
                  subjectAction === "REFUND_HOURS" ? "原课程" : "原收费项目"
                }
                rules={[{ required: subjects.data!.length > 1 }]}
              >
                <Select
                  options={subjects.data}
                  placeholder="单项默认关联，多项请选择"
                  allowClear
                />
              </Form.Item>
            )}
            {subjectAction === "SERVICE_FEE_REFUND" && (
              <p>
                部分履约须先由业务负责人确认。特殊项目需服务费复核，第三方费用由财务主管终审，其他项目由财务审核。每个节点须由不同人员办理。
              </p>
            )}
            {subjectAction === "SERVICE_FEE_REFUND" && (
              <>
                <Form.Item
                  name="feeProof"
                  preserve={false}
                  label="退回验收、第三方追回或例外凭证编号"
                  extra="实物须先验收。第三方收费和不可退项目例外须附凭据。"
                >
                  <Input maxLength={60} />
                </Form.Item>
                <Form.Item
                  name="recoverable"
                  preserve={false}
                  label="第三方累计可追回金额（元）"
                >
                  <InputNumber min={0.01} precision={2} />
                </Form.Item>
                <Form.Item
                  name="additionalConsume"
                  preserve={false}
                  label="附带实际消费（元）"
                >
                  <InputNumber min={0} precision={2} />
                </Form.Item>
              </>
            )}
          </>
        )}
        <Form.Item
          label="申请金额（元；延期填 0）"
          name="amount"
          rules={[
            { required: true },
            ({ getFieldValue }) => ({
              validator: async (_, value) => {
                if (
                  getFieldValue("action") === "ENROLLMENT_DEFER" &&
                  Number(value) !== 0
                ) {
                  throw new Error("延期申请金额必须为 0");
                }
              },
            }),
          ]}
        >
          <InputNumber min={0} precision={2} style={{ width: "100%" }} />
        </Form.Item>
        <Form.Item
          noStyle
          shouldUpdate={(previous, current) =>
            previous.action !== current.action
          }
        >
          {({ getFieldValue }) =>
            getFieldValue("action") === "REFUND_HOURS" ? (
              <Form.Item
                label="申请退课课时"
                name="requestedHours"
                rules={[{ required: true }]}
              >
                <InputNumber min={0.01} precision={2} />
              </Form.Item>
            ) : getFieldValue("action") === "ENROLLMENT_DEFER" ? (
              <Form.Item
                label="申请延期至"
                name="requestedUntil"
                rules={[{ required: true, message: "请选择新的有效截止日" }]}
              >
                <Input type="date" />
              </Form.Item>
            ) : null
          }
        </Form.Item>
        <Typography.Text type="secondary">
          转班、退班和延期属于非金额动作，金额填 0；延期必须填写新的有效截止日。
        </Typography.Text>
        <Form.Item label="原因" name="reason">
          <Input maxLength={200} />
        </Form.Item>
        <Button
          type="primary"
          loading={busy}
          disabled={busy}
          onClick={() => void save()}
        >
          提交申请
        </Button>
      </Form>
    </Modal>
  );
}

export function PolicyEditor({
  schoolId,
  policy,
  onUnauthorized = () => undefined,
  onCancel,
  onSaved,
}: {
  schoolId: string;
  policy: ApprovalPolicyView;
  onUnauthorized?: () => void;
  onCancel: () => void;
  onSaved: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [search, setSearch] = useState("");
  const [form] = Form.useForm();
  const discountMode = Form.useWatch("discountMode", form);
  const catalog = useQuery({
    queryKey: ["discount-price-catalog", schoolId],
    enabled: policy.action === "ENROLLMENT_DISCOUNT",
    retry: false,
    queryFn: async ({ signal }) => {
      const { data } = await api.GET("/api/product/catalog", {
        params: { query: { schoolId } },
        signal,
      });
      if (!data) throw new Error("无法读取本校产品和课程，仅可配置通用底线。");
      return data;
    },
  });
  const discountRoles = useQuery({
    queryKey: ["discount-roles", schoolId],
    enabled: policy.action === "ENROLLMENT_DISCOUNT",
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/discount-roles", {
        params: { query: { schoolId } },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取优惠岗位");
      return data;
    },
  });
  const departments = useQuery({
    queryKey: ["approval-departments", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/departments", {
        params: { query: { schoolId } },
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
  const approvers = useQuery({
    queryKey: ["approval-approvers", schoolId, search],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/approvers", {
        params: { query: { schoolId, search } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取当前学校的审批人");
      return data;
    },
  });

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/approval/policies", {
        headers: { [token.headerName!]: token.token! },
        body: {
          schoolId,
          action: policy.action,
          freeBelow: String(values.freeBelow),
          discountTerms:
            policy.action === "ENROLLMENT_DISCOUNT"
              ? {
                  mode: values.discountMode,
                  allowAfterPromotion: !!values.allowAfterPromotion,
                  allowSpecialStack: !!values.allowSpecialStack,
                  priceFloors: (values.priceFloors ?? []).map(
                    (r: {
                      scope: string;
                      targetId?: string;
                      minimumAmount: number;
                      minimumRate: number;
                      allowException?: boolean;
                    }) => ({
                      scope: r.scope,
                      targetId: r.targetId || undefined,
                      minimumAmount: String(r.minimumAmount),
                      minimumRate: String(r.minimumRate),
                      allowException: !!r.allowException,
                    }),
                  ),
                  floors: ["RATE", "BOTH"].includes(values.discountMode)
                    ? (values.floors ?? []).map(
                        (f: { roleId: string; minimumRate: number }) => ({
                          roleId: f.roleId,
                          minimumRate: String(f.minimumRate),
                        }),
                      )
                    : [],
                }
              : undefined,
          ...(policy.action === "REFUND_HOURS"
            ? Object.fromEntries(
                [
                  "refundHoursLimit",
                  "refundDailyAmount",
                  "refundDailyHours",
                ].map((k) => [
                  k,
                  values[k] == null ? undefined : String(values[k]),
                ]),
              )
            : {}),
          active: values.active,
          expectedVersion: policy.version,
          stages: values.stages.map(
            (stage: {
              targetType: string;
              targetId: string;
              conditionOperator?: string;
              conditionAmount?: number;
              departmentIds?: string[];
            }) => ({
              ...(stage.targetType === "ROLE"
                ? { roleId: stage.targetId }
                : { accountId: stage.targetId }),
              conditionOperator: stage.conditionOperator ?? "NONE",
              conditionAmount:
                stage.conditionOperator && stage.conditionOperator !== "NONE"
                  ? String(stage.conditionAmount)
                  : null,
              departmentIds: stage.departmentIds?.length
                ? stage.departmentIds
                : null,
            }),
          ),
        },
      });
      if (response.status === 409) {
        setError(
          "策略或审批人范围已变化，请刷新后重试并选择仍有权限的审批人。",
        );
        return;
      }
      if (!response.ok) {
        setError("保存失败，请核对审批策略维护权限。");
        return;
      }
      onSaved();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={`调整审批规则：${ACTION_LABEL[policy.action ?? ""] ?? policy.action}`}
      open
      onCancel={onCancel}
      mask={{ closable: !busy }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" /> : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          freeBelow: Number(policy.freeBelow),
          discountMode:
            policy.discountTerms?.mode ??
            (Number(policy.freeBelow) > 0 ? "AMOUNT" : "ALL"),
          allowAfterPromotion: policy.discountTerms?.allowAfterPromotion,
          floors: policy.discountTerms?.floors ?? [],
          allowSpecialStack: policy.discountTerms?.allowSpecialStack,
          priceFloors: policy.discountTerms?.priceFloors ?? [],
          refundHoursLimit: policy.refundHoursLimit,
          refundDailyAmount: policy.refundDailyAmount,
          refundDailyHours: policy.refundDailyHours,
          active: policy.active ?? true,
          stages: policy.stages?.length
            ? policy.stages.map((stage) => ({
                targetType: stage.roleId ? "ROLE" : "ACCOUNT",
                targetId: stage.roleId ?? stage.accountId,
                conditionOperator: stage.conditionOperator ?? "NONE",
                conditionAmount:
                  stage.conditionAmount != null
                    ? Number(stage.conditionAmount)
                    : undefined,
                departmentIds: stage.departmentIds ?? [],
              }))
            : [
                {
                  targetType: "ROLE",
                  targetId: undefined,
                  conditionOperator: "NONE",
                  departmentIds: [],
                },
              ],
        }}
      >
        <Form.Item
          label={
            ["ENROLLMENT_DEFER", "ENROLLMENT_SUSPEND"].includes(
              policy.action ?? "",
            )
              ? "金额免批额度（不适用）"
              : policy.action === "PROMOTION_REDEMPTION"
                ? "金额免批额度（见优惠审批规则）"
                : "免批额度（元）"
          }
          name="freeBelow"
          rules={[{ required: true, message: "请输入额度" }]}
        >
          <InputNumber
            min={0}
            precision={2}
            style={{ width: "100%" }}
            disabled={busy}
            readOnly={
              [
                "CASH_REFUND",
                "SERVICE_FEE_REFUND",
                "SERVICE_FEE_REVERSAL",
                "SERVICE_FEE_REDUCTION",
                "ENROLLMENT_REDUCTION",
              ].includes(policy.action ?? "") ||
              ["ENROLLMENT_DEFER", "ENROLLMENT_SUSPEND"].includes(
                policy.action ?? "",
              ) ||
              policy.action === "PROMOTION_REDEMPTION"
            }
          />
        </Form.Item>
        <Typography.Text type="secondary">
          {[
            "CASH_REFUND",
            "SERVICE_FEE_REFUND",
            "SERVICE_FEE_REVERSAL",
            "SERVICE_FEE_REDUCTION",
            "ENROLLMENT_REDUCTION",
          ].includes(policy.action ?? "")
            ? "逐笔审批，不适用免批额度。"
            : policy.action === "REFUND_HOURS"
              ? "仅普通部分退课可免批。以下三项须同时配置，任一额度越界即需审批，全部留空则逐笔审批。"
              : ["ENROLLMENT_DEFER", "ENROLLMENT_SUSPEND"].includes(
                    policy.action ?? "",
                  )
                ? "延期和停课不按金额免批，执行时始终要求匹配且未消耗的已批准申请。"
                : policy.action === "PROMOTION_REDEMPTION"
                  ? "优惠核销按“优惠审批规则”的金额阈值与指定类型决定是否审批，本页只配置审批节点与审批人。"
                  : policy.action === "ENROLLMENT_DISCOUNT"
                    ? "累计手工优惠不超过额度且成交比例不低于岗位下限时满足双控，未配置岗位须审批。"
                    : "金额低于该额度免审批；填 0 表示所有金额都要审批。"}
        </Typography.Text>
        {policy.action === "ENROLLMENT_DISCOUNT" && (
          <>
            <Form.Item name="discountMode" label="手工优惠控制">
              <Select
                options={[
                  { value: "ALL", label: "逐笔审批" },
                  { value: "AMOUNT", label: "仅累计金额" },
                  { value: "RATE", label: "仅岗位折扣" },
                  { value: "BOTH", label: "累计金额与岗位折扣双控" },
                ]}
              />
            </Form.Item>
            <Form.Item
              name="allowAfterPromotion"
              valuePropName="checked"
              label="允许在标准活动优惠后追加手工优惠"
            >
              <Switch />
            </Form.Item>
            <Form.Item
              name="allowSpecialStack"
              valuePropName="checked"
              label="允许已有优惠后另行申请特殊减款"
            >
              <Switch />
            </Form.Item>
            <Typography.Title level={5}>成交底线</Typography.Title>
            <p>
              按全部优惠后的学费和各课程分摊金额核对，服务费单列。金额和成交比例均须达标。多条规则同时适用时取严，只有所有被突破的规则都允许特批时，才能单独申请特殊减款。
            </p>
            {catalog.error && (
              <Alert type="warning" title={catalog.error.message} />
            )}
            <Form.List name="priceFloors">
              {(fields, { add, remove }) => (
                <>
                  {fields.map(({ key, name }) => (
                    <Card key={key} size="small" style={{ marginBottom: 12 }}>
                      <Space wrap align="start">
                        <Form.Item
                          name={[name, "scope"]}
                          label="范围"
                          rules={[{ required: true }]}
                        >
                          <Select
                            style={{ width: 110 }}
                            options={[
                              { label: "产品", value: "PRODUCT" },
                              { label: "课程", value: "COURSE" },
                            ]}
                            onChange={() =>
                              form.setFieldValue(
                                ["priceFloors", name, "targetId"],
                                undefined,
                              )
                            }
                          />
                        </Form.Item>
                        <Form.Item noStyle shouldUpdate>
                          {({ getFieldValue }) => (
                            <Form.Item
                              name={[name, "targetId"]}
                              label="适用对象"
                            >
                              <Select
                                allowClear
                                showSearch={{ optionFilterProp: "label" }}
                                style={{ width: 220 }}
                                placeholder="本校全部"
                                options={(
                                  (getFieldValue([
                                    "priceFloors",
                                    name,
                                    "scope",
                                  ]) === "COURSE"
                                    ? catalog.data?.curricula
                                    : catalog.data?.products) ?? []
                                ).map((r) => ({ value: r.id, label: r.name }))}
                              />
                            </Form.Item>
                          )}
                        </Form.Item>
                        <Form.Item
                          name={[name, "minimumAmount"]}
                          label="最低金额（元）"
                          rules={[{ required: true }]}
                        >
                          <InputNumber min={0} precision={2} />
                        </Form.Item>
                        <Form.Item
                          name={[name, "minimumRate"]}
                          label="最低成交比例（%）"
                          rules={[{ required: true }]}
                        >
                          <InputNumber min={0} max={100} precision={2} />
                        </Form.Item>
                        <Form.Item
                          name={[name, "allowException"]}
                          label="允许特批"
                          valuePropName="checked"
                        >
                          <Switch />
                        </Form.Item>
                        <Button danger type="link" onClick={() => remove(name)}>
                          移除底线
                        </Button>
                      </Space>
                    </Card>
                  ))}
                  <Button
                    onClick={() =>
                      add({
                        scope: "PRODUCT",
                        minimumAmount: 0,
                        minimumRate: 0,
                        allowException: false,
                      })
                    }
                  >
                    添加成交底线
                  </Button>
                </>
              )}
            </Form.List>
            {["RATE", "BOTH"].includes(discountMode) && (
              <>
                {discountRoles.error && (
                  <Alert type="error" title={discountRoles.error.message} />
                )}
                <Form.List
                  name="floors"
                  rules={[
                    {
                      validator: async (_, v) => {
                        if (!v?.length) throw new Error("请配置岗位折扣下限");
                      },
                    },
                  ]}
                >
                  {(fields, { add, remove }, { errors }) => (
                    <>
                      {fields.map((f) => (
                        <Space key={f.key} align="start">
                          <Form.Item
                            name={[f.name, "roleId"]}
                            rules={[{ required: true }]}
                          >
                            <Select
                              style={{ width: 190 }}
                              placeholder="优惠岗位"
                              options={discountRoles.data?.map((r) => ({
                                label: r.name,
                                value: r.id,
                              }))}
                            />
                          </Form.Item>
                          <Form.Item
                            name={[f.name, "minimumRate"]}
                            rules={[{ required: true }]}
                          >
                            <InputNumber
                              min={0.01}
                              max={100}
                              precision={2}
                              placeholder="折扣下限"
                              suffix="%"
                            />
                          </Form.Item>
                          <Button onClick={() => remove(f.name)}>移除</Button>
                        </Space>
                      ))}
                      <Form.ErrorList errors={errors} />
                      <Button onClick={() => add()}>添加岗位下限</Button>
                    </>
                  )}
                </Form.List>
              </>
            )}
          </>
        )}
        {policy.action === "REFUND_HOURS" && (
          <>
            <Form.Item name="refundHoursLimit" label="单笔课时上限">
              <InputNumber min={0.01} precision={2} />
            </Form.Item>
            <Form.Item name="refundDailyAmount" label="同一报名当日金额上限">
              <InputNumber min={0.01} precision={2} />
            </Form.Item>
            <Form.Item name="refundDailyHours" label="同一报名当日课时上限">
              <InputNumber min={0.01} precision={2} />
            </Form.Item>
          </>
        )}
        <Form.Item label="策略状态" name="active" valuePropName="checked">
          <Switch
            disabled={busy}
            checkedChildren="启用"
            unCheckedChildren="停用"
          />
        </Form.Item>
        {approvers.error ? (
          <Alert
            type="error"
            title={approvers.error.message}
            showIcon
            action={
              <Button size="small" onClick={() => void approvers.refetch()}>
                重试
              </Button>
            }
          />
        ) : null}
        <Form.List
          name="stages"
          rules={[
            {
              validator: async (_, value) => {
                if (!value?.length) throw new Error("至少保留一个审批节点");
              },
            },
          ]}
        >
          {(fields, { add, remove }, { errors }) => (
            <>
              <Typography.Text strong>顺序审批节点</Typography.Text>
              {fields.map((field, index) => (
                <div
                  key={field.key}
                  style={{
                    border: "1px solid #f0f0f0",
                    borderRadius: 8,
                    padding: 12,
                    marginBottom: 12,
                  }}
                >
                  <Space wrap align="start" style={{ display: "flex" }}>
                    <Typography.Text style={{ paddingTop: 8 }}>
                      第 {index + 1} 级
                    </Typography.Text>
                    <Form.Item
                      name={[field.name, "targetType"]}
                      rules={[{ required: true, message: "请选择审批人类型" }]}
                    >
                      <Select
                        aria-label={`第 ${index + 1} 级审批人类型`}
                        style={{ width: 130 }}
                        disabled={busy}
                        options={[
                          { value: "ROLE", label: "指定角色" },
                          { value: "ACCOUNT", label: "指定账号" },
                        ]}
                        onChange={() =>
                          form.setFieldValue(
                            ["stages", field.name, "targetId"],
                            undefined,
                          )
                        }
                      />
                    </Form.Item>
                    <Form.Item
                      noStyle
                      shouldUpdate={(before, after) =>
                        before.stages?.[field.name]?.targetType !==
                        after.stages?.[field.name]?.targetType
                      }
                    >
                      {({ getFieldValue }) => {
                        const type = getFieldValue([
                          "stages",
                          field.name,
                          "targetType",
                        ]);
                        const options = (approvers.data ?? [])
                          .filter(
                            (item: ApprovalApproverOption) =>
                              item.type === type,
                          )
                          .map((item: ApprovalApproverOption) => ({
                            value: item.id,
                            label: item.name,
                          }));
                        return (
                          <Form.Item
                            name={[field.name, "targetId"]}
                            rules={[
                              {
                                required: true,
                                message: "请选择有审批权限的对象",
                              },
                            ]}
                          >
                            <Select
                              aria-label={`第 ${index + 1} 级审批对象`}
                              style={{ width: 220 }}
                              loading={
                                approvers.isPending || approvers.isFetching
                              }
                              disabled={busy || approvers.isError}
                              showSearch
                              filterOption={false}
                              options={options}
                              placeholder="选择角色；账号请搜索至少两个字符"
                              onSearch={setSearch}
                              notFoundContent={
                                type === "ACCOUNT" && search.trim().length < 2
                                  ? "输入至少两个字符搜索账号"
                                  : "没有符合条件的审批对象"
                              }
                            />
                          </Form.Item>
                        );
                      }}
                    </Form.Item>
                    <Button
                      aria-label={`移除第 ${index + 1} 级审批节点`}
                      disabled={busy || fields.length <= 1}
                      onClick={() => remove(field.name)}
                    >
                      移除
                    </Button>
                  </Space>
                  <Space wrap align="start" style={{ marginTop: 8 }}>
                    <Form.Item
                      label="生效条件"
                      name={[field.name, "conditionOperator"]}
                    >
                      <Select
                        aria-label={`第 ${index + 1} 级生效条件`}
                        style={{ width: 140 }}
                        disabled={busy}
                        options={[
                          { value: "NONE", label: "无条件（总是）" },
                          { value: "GTE", label: "金额 ≥ 阈值" },
                          { value: "LTE", label: "金额 ≤ 阈值" },
                          { value: "TOTAL", label: "累计金额 ≥ 阈值" },
                          ...(policy.action === "REFUND_HOURS"
                            ? [{ value: "HOURS", label: "累计退课课时 ≥ 阈值" }]
                            : []),
                          ...([
                            "ENROLLMENT_DEFER",
                            "ENROLLMENT_SUSPEND",
                          ].includes(policy.action ?? "")
                            ? [{ value: "DAYS", label: "申请天数 ≥ 阈值" }]
                            : []),
                          ...(policy.action === "ENROLLMENT_DISCOUNT"
                            ? [{ value: "RATE", label: "折后比例（%）≤ 阈值" }]
                            : []),
                        ]}
                        onChange={() =>
                          form.setFieldValue(
                            ["stages", field.name, "conditionAmount"],
                            undefined,
                          )
                        }
                      />
                    </Form.Item>
                    <Form.Item
                      noStyle
                      shouldUpdate={(before, after) =>
                        before.stages?.[field.name]?.conditionOperator !==
                        after.stages?.[field.name]?.conditionOperator
                      }
                    >
                      {({ getFieldValue }) => {
                        const operator = getFieldValue([
                          "stages",
                          field.name,
                          "conditionOperator",
                        ]);
                        if (!operator || operator === "NONE") return null;
                        return (
                          <Form.Item
                            label="条件金额（元）"
                            name={[field.name, "conditionAmount"]}
                            rules={[
                              { required: true, message: "请输入条件金额" },
                            ]}
                          >
                            <InputNumber
                              min={0}
                              precision={2}
                              style={{ width: 160 }}
                              disabled={busy}
                            />
                          </Form.Item>
                        );
                      }}
                    </Form.Item>
                    <Form.Item
                      label="部门范围（可空）"
                      name={[field.name, "departmentIds"]}
                      style={{ minWidth: 260 }}
                    >
                      <Select
                        mode="multiple"
                        allowClear
                        aria-label={`第 ${index + 1} 级部门范围`}
                        style={{ minWidth: 240 }}
                        loading={departments.isFetching}
                        disabled={busy || departments.isError}
                        placeholder="不限部门"
                        options={(departments.data ?? []).map((item) => ({
                          value: item.id!,
                          label: item.name ?? item.id!,
                        }))}
                      />
                    </Form.Item>
                  </Space>
                </div>
              ))}
              <Button
                onClick={() => add({ targetType: "ROLE" })}
                disabled={busy || approvers.isError}
              >
                添加审批级别
              </Button>
              <Form.ErrorList errors={errors} />
            </>
          )}
        </Form.List>
        <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>
          节点按顺序执行；金额条件或部门范围不命中的节点会被跳过。条件留空表示该节点总是参与。
        </Typography.Paragraph>
        <Button
          type="primary"
          style={{ marginTop: 12 }}
          onClick={() => void save()}
          loading={busy}
          disabled={busy || approvers.isPending || approvers.isError}
        >
          保存并提交复核
        </Button>
      </Form>
    </Modal>
  );
}

export function ApprovalStageReassignment({
  schoolId,
  request,
  onUnauthorized = () => undefined,
  onCancel,
  onSaved,
}: {
  schoolId: string;
  request: ApprovalRequestView;
  onUnauthorized?: () => void;
  onCancel: () => void;
  onSaved: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [reason, setReason] = useState("");
  const [target, setTarget] = useState<string>();
  const [search, setSearch] = useState("");
  const approvers = useQuery({
    queryKey: ["approval-approvers", schoolId, search],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/approval/approvers", {
        params: { query: { schoolId, search } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取当前学校的审批人");
      return data;
    },
  });

  async function save() {
    if (!target || !reason.trim()) {
      setError("请选择新的审批人并填写转交原因。");
      return;
    }
    const [type, id] = target.split(":", 2);
    if (!id || (type !== "ROLE" && type !== "ACCOUNT")) {
      setError("审批人选择无效，请重新选择。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/approval/requests/{id}/reassign-stage",
        {
          params: { path: { id: request.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: request.version,
            target: type === "ROLE" ? { roleId: id } : { accountId: id },
            reason: reason.trim(),
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        setError("登录已失效，请重新登录。");
      } else if (response.status === 409) {
        setError("审批状态或授权已变化，请刷新后重试。");
      } else if (!response.ok) {
        setError("转交失败，请核对审批管理权限和审批人资格。");
      } else {
        onSaved();
      }
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  const options = (approvers.data ?? []).map((item) => ({
    value: `${item.type}:${item.id}`,
    label: `${item.type === "ROLE" ? "角色" : "账号"} · ${item.name}`,
  }));

  return (
    <Modal
      title="转交当前审批节点"
      open
      onCancel={onCancel}
      onOk={() => void save()}
      okText="确认转交"
      okButtonProps={{
        loading: busy,
        disabled: busy || !target || !reason.trim(),
      }}
      cancelButtonProps={{ disabled: busy }}
      cancelText="返回"
    >
      <Typography.Paragraph>
        当前为第 {request.currentStage ?? 1}/{request.stageCount ?? 1}{" "}
        级。转交会保留原审批人、接收人和原因记录。
      </Typography.Paragraph>
      {approvers.error ? (
        <Alert
          type="error"
          title={approvers.error.message}
          showIcon
          action={
            <Button size="small" onClick={() => void approvers.refetch()}>
              重试
            </Button>
          }
        />
      ) : null}
      {error ? <Alert type="error" title={error} showIcon /> : null}
      <Typography.Paragraph>新审批人</Typography.Paragraph>
      <Select
        aria-label="新的审批人"
        showSearch
        filterOption={false}
        style={{ width: "100%" }}
        loading={approvers.isPending || approvers.isFetching}
        disabled={busy || approvers.isError}
        options={options}
        value={target}
        placeholder="输入至少两个字符查找账号，也可选择有权角色"
        onSearch={setSearch}
        onChange={setTarget}
        notFoundContent={
          search.trim().length < 2
            ? "输入至少两个字符搜索账号"
            : "没有符合条件的审批人"
        }
      />
      <Typography.Paragraph style={{ marginTop: 16 }}>
        转交原因
      </Typography.Paragraph>
      <Input.TextArea
        rows={3}
        maxLength={200}
        showCount
        disabled={busy}
        value={reason}
        placeholder="说明转交原因"
        onChange={(event) => setReason(event.target.value)}
      />
    </Modal>
  );
}
