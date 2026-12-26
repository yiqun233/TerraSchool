import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Badge,
  Button,
  Card,
  Descriptions,
  Drawer,
  Input,
  InputNumber,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Typography,
} from "antd";
import { csrf, downloadCsv } from "../../shared/http";
import { StatusTag } from "../../shared/ui/Page";

/** 审批工作台：我的申请 / 待我审批 / 我已审批 / 全量查询（含审计事件与导出）。 */
type Box = "MINE" | "PENDING" | "DECIDED" | "ALL";

interface WorkbenchRow {
  id: string;
  schoolId: string;
  action: string;
  enrollmentId: string;
  studentName?: string | null;
  amount: string;
  reason?: string | null;
  status: string;
  requestedBy: string;
  requestedByName?: string | null;
  decidedBy?: string | null;
  decidedByName?: string | null;
  decisionNote?: string | null;
  usedAt?: string | null;
  executionStatus?: string;
  paymentStatus?: string | null;
  payments?: { refundId: string; status: string }[];
  version: number;
  createdAt?: string | null;
  requestedUntil?: string | null;
  currentStage: number;
  stageCount: number;
  promotionId?: string | null;
  couponCode?: string | null;
  currentApprover?: string | null;
  unread: boolean;
}

interface WorkbenchPage {
  items: WorkbenchRow[];
  total: number;
  offset: number;
  limit: number;
}

interface Handoff {
  previousRoleName?: string | null;
  previousAccountName?: string | null;
  nextRoleName?: string | null;
  nextAccountName?: string | null;
  actorName?: string | null;
  reason?: string | null;
  happenedAt?: string | null;
}

interface Stage {
  stageNumber: number;
  status: string;
  targetRoleId?: string | null;
  targetRoleName?: string | null;
  targetAccountId?: string | null;
  targetAccountName?: string | null;
  decidedBy?: string | null;
  decidedByName?: string | null;
  decisionNote?: string | null;
  decidedAt?: string | null;
  durationSeconds?: number | null;
  handoffs?: Handoff[];
}

interface AuditEvent {
  id: string;
  action: string;
  actorName?: string | null;
  amount?: string | null;
  changedFields?: string | null;
  at?: string | null;
}

interface Timeline {
  request: WorkbenchRow;
  stages: Stage[];
  events: AuditEvent[];
}

interface EventPage {
  items: AuditEvent[];
  total: number;
}

interface PromotionRule {
  schoolId: string;
  minDiscountAmount: string;
  requireCoupon: boolean;
  requireCampaign: boolean;
  active: boolean;
  version: number;
}

const ACTION_LABEL: Record<string, string> = {
  REFUND_HOURS: "退课时",
  CASH_REFUND: "现金退款",
  ENROLLMENT_DISCOUNT: "报名优惠调整",
  SERVICE_FEE_REFUND: "服务费退费",
  SERVICE_FEE_REVERSAL: "服务费退费冲正",
  ENROLLMENT_TRANSFER: "转班",
  ENROLLMENT_WITHDRAWAL: "退班",
  ENROLLMENT_DEFER: "延期",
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
  SKIPPED: "已跳过",
};

const AUDIT_LABEL: Record<string, string> = {
  REQUESTED: "提交申请",
  APPROVED: "审批通过",
  REJECTED: "审批驳回",
  WITHDRAWN: "申请人撤回",
  EXPIRED: "设为失效",
  CONSUMED: "审批单核销",
  POLICY_UPDATED: "策略变更",
  APPROVER_REASSIGNED: "节点转交",
  PROMOTION_RULE_UPDATED: "优惠审批规则变更",
  EXPORTED: "导出审批数据",
};

function qs(params: Record<string, string | number | undefined | null>) {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== "")
      search.set(key, String(value));
  }
  const text = search.toString();
  return text ? `?${text}` : "";
}

function when(value?: string | null) {
  return value ? value.replace("T", " ").slice(0, 19) : "—";
}

function duration(seconds?: number | null) {
  if (seconds === null || seconds === undefined) return "—";
  if (seconds < 60) return `${seconds} 秒`;
  if (seconds < 3600)
    return `${Math.floor(seconds / 60)} 分 ${seconds % 60} 秒`;
  return `${Math.floor(seconds / 3600)} 小时 ${Math.floor((seconds % 3600) / 60)} 分`;
}

const payments: Record<string, string> = {
  PENDING: "等待审批",
  READY: "待付款",
  EXECUTING: "付款中",
  UNKNOWN: "结果未知，请先核实，勿重复付款",
  FAILED: "付款失败",
  PAID: "已付",
  CANCELLED: "已取消",
  PARTIAL: "部分已付",
  MIXED: "多笔状态不一致，请核对",
};
function execution(row: WorkbenchRow) {
  if (row.status !== "APPROVED") return "—";
  if (row.paymentStatus) return payments[row.paymentStatus] ?? "付款状态待核实";
  return row.executionStatus === "EXECUTED" || row.usedAt ? "已执行" : "待执行";
}
function tone(status: string) {
  if (status === "APPROVED") return "ok" as const;
  if (status === "REJECTED") return "danger" as const;
  if (status === "PENDING") return "info" as const;
  return "neutral" as const;
}

async function getJson<T>(
  path: string,
  signal: AbortSignal | undefined,
  onUnauthorized: () => void,
): Promise<T> {
  const response = await fetch(path, { credentials: "same-origin", signal });
  if (response.status === 401) {
    onUnauthorized();
    throw new Error("登录已失效，请重新登录。");
  }
  if (!response.ok) {
    const detail = (await response.json().catch(() => null)) as {
      code?: string;
      message?: string;
    } | null;
    throw new Error(
      detail?.message ??
        (response.status === 403
          ? "没有该学校的审批查询权限，请联系管理员。"
          : "读取审批数据失败，请稍后重试。"),
    );
  }
  return (await response.json()) as T;
}

export function ApprovalWorkbenchPanel({
  school,
  canManage,
  canReassign = false,
  canDecide,
  canAudit,
  canExport = false,
  canOpenEnrollment = false,
  onUnauthorized,
}: {
  school: { id: string; name: string };
  canManage: boolean;
  canReassign?: boolean;
  canDecide: boolean;
  canAudit: boolean;
  canExport?: boolean;
  canOpenEnrollment?: boolean;
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const limit = 20;
  const [box, setBox] = useState<Box>("MINE");
  const [page, setPage] = useState(0);
  const [eventPage, setEventPage] = useState(0);
  const [draft, setDraft] = useState<Record<string, string>>({});
  const [applied, setApplied] = useState<Record<string, string>>({});
  const [eventAction, setEventAction] = useState("");
  const [selected, setSelected] = useState<string>();
  const [notice, setNotice] = useState("");

  const coverage = useQuery({
    queryKey: ["approval-coverage", school.id],
    enabled: canReassign,
    refetchInterval: 60000,
    queryFn: ({ signal }) =>
      getJson<string[]>(
        `/api/approval/coverage-warnings${qs({ schoolId: school.id })}`,
        signal,
        onUnauthorized,
      ),
  });
  const unread = useQuery({
    queryKey: ["approval-unread", school.id],
    enabled: canDecide,
    queryFn: ({ signal }) =>
      getJson<{ pending: number }>(
        "/api/approval/unread",
        signal,
        onUnauthorized,
      ),
  });

  const rows = useQuery({
    queryKey: ["approval-workbench", school.id, box, applied, page],
    refetchInterval: 30000,
    queryFn: ({ signal }) =>
      getJson<WorkbenchPage>(
        `/api/approval/workbench${qs({
          schoolId: school.id,
          box,
          action: applied.action,
          status: applied.status,
          applicant: applied.applicant,
          from: applied.from,
          to: applied.to,
          offset: page * limit,
          limit,
        })}`,
        signal,
        onUnauthorized,
      ),
  });

  const events = useQuery({
    queryKey: [
      "approval-events",
      school.id,
      eventAction,
      applied.from,
      applied.to,
      eventPage,
    ],
    enabled: box === "ALL" && canAudit,
    queryFn: ({ signal }) =>
      getJson<EventPage>(
        `/api/approval/events${qs({
          schoolId: school.id,
          action: eventAction,
          from: applied.from,
          to: applied.to,
          offset: eventPage * limit,
          limit,
        })}`,
        signal,
        onUnauthorized,
      ),
  });

  const timeline = useQuery({
    queryKey: ["approval-timeline", selected],
    refetchInterval: 30000,
    enabled: !!selected,
    queryFn: ({ signal }) =>
      getJson<Timeline>(
        `/api/approval/requests/${selected}/timeline`,
        signal,
        onUnauthorized,
      ),
  });

  function changeBox(next: Box) {
    setBox(next);
    setPage(0);
    setEventPage(0);
    setNotice("");
  }

  function applyFilters() {
    setApplied(draft);
    setPage(0);
    setEventPage(0);
  }

  async function markRead(id: string) {
    try {
      const token = await csrf();
      const response = await fetch(`/api/approval/requests/${id}/read`, {
        method: "POST",
        credentials: "same-origin",
        headers:
          token.headerName && token.token
            ? { [token.headerName]: token.token }
            : {},
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) throw new Error("标记已读失败");
      await client.invalidateQueries({ queryKey: ["approval-unread"] });
      await client.invalidateQueries({ queryKey: ["approval-workbench"] });
    } catch {
      setNotice("标记已读失败，请重试。");
    }
  }

  async function openTimeline(row: WorkbenchRow) {
    setSelected(row.id);
    if (row.unread) await markRead(row.id);
  }

  async function exportRequests() {
    const ok = await downloadCsv(
      `/api/approval/requests/export.csv${qs({
        schoolId: school.id,
        box,
        action: applied.action,
        status: applied.status,
        applicant: applied.applicant,
        from: applied.from,
        to: applied.to,
      })}`,
      `审批单-${new Date().toISOString().slice(0, 10)}.csv`,
    );
    if (ok) setNotice("导出完成，范围与当前筛选一致，并已写入审计留痕。");
  }

  async function exportEvents() {
    const ok = await downloadCsv(
      `/api/approval/events/export.csv${qs({
        schoolId: school.id,
        action: eventAction,
        from: applied.from,
        to: applied.to,
      })}`,
      `审批审计事件-${new Date().toISOString().slice(0, 10)}.csv`,
    );
    if (ok) setNotice("审计事件导出完成，并已写入审计留痕。");
  }

  const tabs = [
    { key: "MINE", label: "我的申请" },
    {
      key: "PENDING",
      label: (
        <Space size={6}>
          待我审批
          <Badge
            count={unread.data?.pending ?? 0}
            size="small"
            title="待我审批且未读的审批单数量"
          />
        </Space>
      ),
    },
    { key: "DECIDED", label: "我已审批" },
  ];
  if (canAudit) tabs.push({ key: "ALL", label: "全量查询" });

  const data = rows.data?.items ?? [];

  return (
    <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
      {canReassign && coverage.error && (
        <Alert type="error" title="未能核查审批人员，请刷新后重试" />
      )}
      {canReassign && !!coverage.data?.length && (
        <Alert
          type="warning"
          showIcon
          title="审批流程缺少有效办理人"
          description={
            <ul>
              {coverage.data.map((item) => (
                <li key={item}>{item}</li>
              ))}
            </ul>
          }
        />
      )}
      {notice ? (
        <Alert
          type="success"
          title={notice}
          showIcon
          closable
          onClose={() => setNotice("")}
        />
      ) : null}
      <Tabs
        activeKey={box}
        onChange={(key) => changeBox(key as Box)}
        items={tabs}
      />
      <Space wrap>
        <Select
          aria-label="审批类型"
          allowClear
          placeholder="全部审批类型"
          style={{ width: 170 }}
          value={draft.action}
          options={Object.entries(ACTION_LABEL).map(([value, label]) => ({
            value,
            label,
          }))}
          onChange={(value) => setDraft({ ...draft, action: value })}
        />
        <Select
          aria-label="审批状态"
          allowClear
          placeholder="全部状态"
          style={{ width: 140 }}
          value={draft.status}
          options={Object.entries(STATUS_LABEL)
            .filter(([value]) => value !== "SKIPPED")
            .map(([value, label]) => ({ value, label }))}
          onChange={(value) => setDraft({ ...draft, status: value })}
        />
        <Input
          aria-label="申请人"
          allowClear
          placeholder="申请人登录名或姓名"
          style={{ width: 180 }}
          value={draft.applicant}
          onChange={(event) =>
            setDraft({ ...draft, applicant: event.target.value })
          }
        />
        <Input
          aria-label="起始日期"
          placeholder="起始日期 2026-01-01"
          style={{ width: 170 }}
          value={draft.from}
          onChange={(event) => setDraft({ ...draft, from: event.target.value })}
        />
        <Input
          aria-label="结束日期"
          placeholder="结束日期 2026-01-31"
          style={{ width: 170 }}
          value={draft.to}
          onChange={(event) => setDraft({ ...draft, to: event.target.value })}
        />
        <Button type="primary" onClick={applyFilters}>
          查询
        </Button>
        <Button
          onClick={() => {
            setDraft({});
            setApplied({});
            setPage(0);
            setEventPage(0);
          }}
        >
          重置
        </Button>
        {canAudit && canExport ? (
          <Button onClick={() => void exportRequests()}>导出当前筛选</Button>
        ) : null}
      </Space>
      {rows.error ? (
        <Alert
          type="error"
          title={rows.error.message}
          showIcon
          action={
            <Button size="small" onClick={() => void rows.refetch()}>
              重试
            </Button>
          }
        />
      ) : null}
      <Table
        rowKey="id"
        size="small"
        loading={rows.isPending || rows.isFetching}
        dataSource={rows.error ? [] : data}
        pagination={{
          current: page + 1,
          pageSize: limit,
          total: rows.data?.total ?? 0,
          showSizeChanger: false,
          onChange: (next) => setPage(next - 1),
        }}
        locale={{ emptyText: "没有符合条件的审批单" }}
        columns={[
          {
            title: "提交时间",
            dataIndex: "createdAt",
            width: 160,
            render: (value: string | null) => when(value),
          },
          {
            title: "类型",
            dataIndex: "action",
            render: (value: string) => ACTION_LABEL[value] ?? value,
          },
          {
            title: "学员",
            dataIndex: "studentName",
            render: (value: string | null) => value ?? "—",
          },
          { title: "金额", dataIndex: "amount" },
          {
            title: "申请人",
            dataIndex: "requestedByName",
            render: (value: string | null) => value ?? "—",
          },
          {
            title: "状态",
            dataIndex: "status",
            render: (value: string, row: WorkbenchRow) => (
              <StatusTag tone={tone(value)}>
                {value === "PENDING" && row.stageCount > 1
                  ? `待第 ${row.currentStage}/${row.stageCount} 级审批`
                  : (STATUS_LABEL[value] ?? value)}
              </StatusTag>
            ),
          },
          {
            title: "业务执行 / 付款",
            render: (_: unknown, row: WorkbenchRow) => (
              <Typography.Text
                type={
                  row.paymentStatus === "UNKNOWN" ||
                  row.paymentStatus === "FAILED"
                    ? "danger"
                    : undefined
                }
              >
                {execution(row)}
              </Typography.Text>
            ),
          },
          {
            title: "当前审批人",
            dataIndex: "currentApprover",
            render: (value: string | null) => value ?? "—",
          },
          {
            title: "未读",
            dataIndex: "unread",
            width: 90,
            render: (value: boolean) => (
              <Badge
                status={value ? "processing" : "default"}
                text={value ? "未读" : "已读"}
              />
            ),
          },
          {
            title: "操作",
            key: "actions",
            render: (_: unknown, row: WorkbenchRow) => (
              <Space>
                <Button size="small" onClick={() => void openTimeline(row)}>
                  查看轨迹
                </Button>
                {row.unread ? (
                  <Button size="small" onClick={() => void markRead(row.id)}>
                    标记已读
                  </Button>
                ) : null}
              </Space>
            ),
          },
        ]}
      />
      {box === "ALL" && canAudit ? (
        <Card
          title="审批审计事件"
          size="small"
          extra={
            <Space>
              <Input
                aria-label="审计动作"
                allowClear
                placeholder="动作，例如 EXPORTED"
                style={{ width: 200 }}
                value={eventAction}
                onChange={(event) => {
                  setEventAction(event.target.value.toUpperCase());
                  setEventPage(0);
                }}
              />
              {canExport && (
                <Button size="small" onClick={() => void exportEvents()}>
                  导出事件
                </Button>
              )}
            </Space>
          }
        >
          {events.error ? (
            <Alert type="error" title={events.error.message} showIcon />
          ) : (
            <Table
              rowKey="id"
              size="small"
              loading={events.isPending || events.isFetching}
              dataSource={events.data?.items ?? []}
              pagination={{
                current: eventPage + 1,
                pageSize: limit,
                total: events.data?.total ?? 0,
                showSizeChanger: false,
                onChange: (next) => setEventPage(next - 1),
              }}
              columns={[
                { title: "时间", dataIndex: "at", width: 160, render: when },
                {
                  title: "动作",
                  dataIndex: "action",
                  render: (value: string) => AUDIT_LABEL[value] ?? value,
                },
                {
                  title: "操作人",
                  dataIndex: "actorName",
                  render: (value: string | null) => value ?? "—",
                },
                { title: "金额", dataIndex: "amount" },
                {
                  title: "变更内容",
                  dataIndex: "changedFields",
                  render: (value: string | null) => value ?? "—",
                },
              ]}
            />
          )}
        </Card>
      ) : null}
      {canManage ? (
        <PromotionApprovalRuleCard
          schoolId={school.id}
          onUnauthorized={onUnauthorized}
          onNotice={setNotice}
        />
      ) : null}
      <Drawer
        title="审批轨迹"
        size={760}
        open={!!selected}
        onClose={() => setSelected(undefined)}
      >
        {timeline.error ? (
          <Alert type="error" title={timeline.error.message} showIcon />
        ) : timeline.isPending ? (
          <Typography.Text type="secondary">正在加载审批轨迹…</Typography.Text>
        ) : timeline.data ? (
          <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
            <Descriptions
              size="small"
              column={2}
              items={[
                {
                  key: "action",
                  label: "类型",
                  children:
                    ACTION_LABEL[timeline.data.request.action] ??
                    timeline.data.request.action,
                },
                {
                  key: "amount",
                  label: "金额",
                  children: timeline.data.request.amount,
                },
                {
                  key: "student",
                  label: "学员",
                  children: timeline.data.request.studentName ?? "—",
                },
                {
                  key: "execution",
                  label: "业务执行 / 付款",
                  children: (
                    <Space orientation="vertical">
                      {execution(timeline.data.request)}
                      {timeline.data.request.usedAt && (
                        <span>审批使用时间 {timeline.data.request.usedAt}</span>
                      )}
                      {timeline.data.request.payments?.map((p) => (
                        <Typography.Text
                          key={p.refundId}
                          copyable={{ text: p.refundId }}
                        >
                          退款单 {p.refundId} · {payments[p.status] ?? "待核实"}
                        </Typography.Text>
                      ))}
                      {canOpenEnrollment &&
                        timeline.data.request.enrollmentId && (
                          <a
                            href={`/enrollment?schoolId=${school.id}&enrollmentId=${timeline.data.request.enrollmentId}`}
                          >
                            查看原报名单
                          </a>
                        )}
                    </Space>
                  ),
                },
                {
                  key: "applicant",
                  label: "申请人",
                  children: timeline.data.request.requestedByName ?? "—",
                },
                {
                  key: "status",
                  label: "状态",
                  children:
                    STATUS_LABEL[timeline.data.request.status] ??
                    timeline.data.request.status,
                },
                {
                  key: "reason",
                  label: "原因",
                  children: timeline.data.request.reason ?? "—",
                },
                {
                  key: "promotion",
                  label: "优惠活动/券",
                  children: timeline.data.request.promotionId
                    ? `${timeline.data.request.promotionId}${timeline.data.request.couponCode ? ` / ${timeline.data.request.couponCode}` : ""}`
                    : "—",
                },
              ]}
            />
            <Table
              rowKey="stageNumber"
              size="small"
              pagination={false}
              dataSource={timeline.data.stages}
              columns={[
                {
                  title: "级别",
                  dataIndex: "stageNumber",
                  width: 70,
                  render: (value: number) => `第 ${value} 级`,
                },
                {
                  title: "审批节点",
                  key: "target",
                  render: (_: unknown, stage: Stage) =>
                    stage.targetAccountName ??
                    stage.targetRoleName ??
                    "通用节点",
                },
                {
                  title: "状态",
                  dataIndex: "status",
                  render: (value: string) => STATUS_LABEL[value] ?? value,
                },
                {
                  title: "决定人",
                  dataIndex: "decidedByName",
                  render: (value: string | null) => value ?? "—",
                },
                { title: "决定时间", dataIndex: "decidedAt", render: when },
                {
                  title: "耗时",
                  dataIndex: "durationSeconds",
                  render: duration,
                },
                {
                  title: "转交",
                  key: "handoffs",
                  render: (_: unknown, stage: Stage) =>
                    (stage.handoffs ?? []).length === 0
                      ? "—"
                      : (stage.handoffs ?? []).map((item, index) => (
                          <div key={index}>
                            {(item.previousAccountName ??
                              item.previousRoleName ??
                              "原节点") +
                              " → " +
                              (item.nextAccountName ??
                                item.nextRoleName ??
                                "新节点")}
                            {item.reason ? `（${item.reason}）` : ""}
                          </div>
                        )),
                },
              ]}
            />
            <Typography.Title level={5} style={{ margin: 0 }}>
              审计动作
            </Typography.Title>
            <Table
              rowKey="id"
              size="small"
              pagination={false}
              dataSource={timeline.data.events}
              columns={[
                { title: "时间", dataIndex: "at", width: 160, render: when },
                {
                  title: "动作",
                  dataIndex: "action",
                  render: (value: string) => AUDIT_LABEL[value] ?? value,
                },
                {
                  title: "操作人",
                  dataIndex: "actorName",
                  render: (value: string | null) => value ?? "—",
                },
                {
                  title: "变更内容",
                  dataIndex: "changedFields",
                  render: (value: string | null) => value ?? "—",
                },
              ]}
            />
          </Space>
        ) : null}
      </Drawer>
    </Space>
  );
}

function PromotionApprovalRuleCard({
  schoolId,
  onUnauthorized,
  onNotice,
}: {
  schoolId: string;
  onUnauthorized: () => void;
  onNotice: (message: string) => void;
}) {
  const client = useQueryClient();
  const [minDiscountAmount, setMinDiscountAmount] = useState("0.00");
  const [requireCoupon, setRequireCoupon] = useState(false);
  const [requireCampaign, setRequireCampaign] = useState(false);
  const [active, setActive] = useState(true);
  const [version, setVersion] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const rule = useQuery({
    queryKey: ["approval-promotion-rule", schoolId],
    queryFn: ({ signal }) =>
      getJson<PromotionRule>(
        `/api/approval/promotion-rule${qs({ schoolId })}`,
        signal,
        onUnauthorized,
      ),
    retry: false,
  });

  useEffect(() => {
    if (!rule.data) return;
    setMinDiscountAmount(rule.data.minDiscountAmount ?? "0.00");
    setRequireCoupon(!!rule.data.requireCoupon);
    setRequireCampaign(!!rule.data.requireCampaign);
    setActive(!!rule.data.active);
    setVersion(rule.data.version ?? 0);
  }, [rule.data]);

  async function save() {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch("/api/approval/promotion-rule", {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          ...(token.headerName && token.token
            ? { [token.headerName]: token.token }
            : {}),
        },
        body: JSON.stringify({
          schoolId,
          minDiscountAmount,
          requireCoupon,
          requireCampaign,
          active,
          expectedVersion: version > 0 ? version : null,
        }),
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        const detail = (await response.json().catch(() => null)) as {
          code?: string;
          message?: string;
        } | null;
        throw new Error(
          detail?.code === "VERSION_CONFLICT"
            ? "规则已被他人修改，请刷新后重新提交。"
            : (detail?.message ?? "保存优惠审批规则失败。"),
        );
      }
      if (!rule.data) throw new Error("请刷新核对当前规则");
      setVersion(rule.data.version);
      setMinDiscountAmount(rule.data.minDiscountAmount ?? "0.00");
      setRequireCoupon(!!rule.data.requireCoupon);
      setRequireCampaign(!!rule.data.requireCampaign);
      setActive(!!rule.data.active);
      await client.invalidateQueries({
        queryKey: ["policy-revisions", schoolId],
      });
      await client.invalidateQueries({
        queryKey: ["approval-promotion-rule", schoolId],
      });
      onNotice(
        "优惠核销规则已提交。请由独立复核人在「审批类型与节点」审核，发布前仍执行原规则。",
      );
    } catch (failure) {
      setError(
        failure instanceof Error ? failure.message : "保存失败，请重试。",
      );
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card
      title="优惠核销审批规则"
      size="small"
      extra={
        <Typography.Text type="secondary">
          独立减免审批（报名优惠调整）不受影响
        </Typography.Text>
      }
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {rule.error ? (
        <Alert
          type="error"
          title={rule.error.message}
          showIcon
          action={
            <Button size="small" onClick={() => void rule.refetch()}>
              重试
            </Button>
          }
        />
      ) : (
        <Space orientation="vertical" size="small">
          <Space wrap>
            <span>优惠额达到</span>
            <InputNumber
              aria-label="优惠审批阈值"
              min={0}
              precision={2}
              style={{ width: 140 }}
              value={Number(minDiscountAmount)}
              onChange={(value) =>
                setMinDiscountAmount(value == null ? "0.00" : String(value))
              }
              addonAfter="元"
            />
            <span>时须审批</span>
          </Space>
          <Space wrap>
            <Switch checked={requireCoupon} onChange={setRequireCoupon} />
            <span>用券核销一律审批</span>
            <Switch checked={requireCampaign} onChange={setRequireCampaign} />
            <span>用活动核销一律审批</span>
            <Switch checked={active} onChange={setActive} />
            <span>规则启用</span>
          </Space>
          <Space>
            <Button type="primary" loading={busy} onClick={() => void save()}>
              提交复核
            </Button>
            <Typography.Text type="secondary">
              当前版本 {version}
              ；审批节点与审批人在“审批策略”中按“优惠核销”配置。
            </Typography.Text>
          </Space>
        </Space>
      )}
    </Card>
  );
}
