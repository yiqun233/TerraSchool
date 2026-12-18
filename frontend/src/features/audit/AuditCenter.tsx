import { useSchoolId } from "../../app/school";
import {
  Alert,
  Button,
  Input,
  Select,
  Space,
  Table,
  Tabs,
  Typography,
} from "antd";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { downloadCsv } from "../../shared/http";
import {
  Page,
  PageHeader,
  Panel,
  StateBlock,
  SimplePager,
} from "../../shared/ui/Page";

/** 审计接口返回的原始行：审计中心自己定义类型，仅用于本页展示。 */
type Json = Record<string, unknown>;

interface AuditSchool {
  id: string;
  name: string;
}

type TabKey =
  | "events"
  | "customer"
  | "contact"
  | "student"
  | "membership"
  | "lesson"
  | "export";

interface Column {
  title: string;
  field: string;
}

interface TabConfig {
  key: TabKey;
  label: string;
  /** 后端路径片段，导出为其后再加 /export */
  path: string;
  /** 导出文件名的前缀 */
  prefix: string;
  /** 进班转退不分页，一次返回上限 200 条 */
  paged: boolean;
  columns: Column[];
}

type AuditRow = Record<string, string> & { key: string };

/** 与后端 AuditActionLabels 的业务域一致，标签只做筛选提示。 */
const DOMAIN_OPTIONS = [
  { value: "CUSTOMER", label: "客户" },
  { value: "STUDENT", label: "学员" },
  { value: "TEACHING", label: "教务" },
  { value: "ENROLLMENT", label: "报名" },
  { value: "FUNDS", label: "资金" },
  { value: "PERIOD", label: "财务期间" },
  { value: "APPROVAL", label: "审批" },
  { value: "ORGANIZATION", label: "组织" },
  { value: "AUTHORIZATION", label: "授权" },
  { value: "ACCOUNT", label: "账号" },
  { value: "DOCUMENT", label: "文档" },
  { value: "SURVEY", label: "问卷" },
  { value: "TRIAL", label: "试听" },
];

const EXPORT_STATUS_OPTIONS = [
  { value: "PENDING", label: "排队中" },
  { value: "RUNNING", label: "生成中" },
  { value: "COMPLETED", label: "已完成" },
  { value: "FAILED", label: "失败" },
  { value: "CANCELLED", label: "已取消" },
  { value: "EXPIRED", label: "已过期" },
];

const TABS: TabConfig[] = [
  {
    key: "events",
    label: "全部事件",
    path: "events",
    prefix: "审计事件",
    paged: true,
    columns: [
      { title: "时间", field: "time" },
      { title: "业务域", field: "domain" },
      { title: "动作", field: "action" },
      { title: "主体", field: "subject" },
      { title: "主体名称", field: "subjectName" },
      { title: "操作人", field: "actor" },
      { title: "学校", field: "school" },
      { title: "变更字段", field: "changedFields" },
      { title: "摘要", field: "note" },
    ],
  },
  {
    key: "customer",
    label: "客户变更",
    path: "customer-changes",
    prefix: "客户变更",
    paged: true,
    columns: [
      { title: "时间", field: "time" },
      { title: "客户", field: "customer" },
      { title: "动作", field: "action" },
      { title: "字段级变更", field: "changes" },
      { title: "操作人", field: "actor" },
      { title: "学校", field: "school" },
    ],
  },
  {
    key: "contact",
    label: "联系方式查看",
    path: "contact-access",
    prefix: "联系方式查看",
    paged: true,
    columns: [
      { title: "时间", field: "time" },
      { title: "客户", field: "customer" },
      { title: "动作", field: "action" },
      { title: "结论", field: "result" },
      { title: "操作人", field: "actor" },
      { title: "学校", field: "school" },
    ],
  },
  {
    key: "student",
    label: "学员变更",
    path: "student-changes",
    prefix: "学员变更",
    paged: true,
    columns: [
      { title: "时间", field: "time" },
      { title: "学员", field: "student" },
      { title: "动作", field: "action" },
      { title: "字段", field: "changedFields" },
      { title: "字段级变更", field: "changes" },
      { title: "操作人", field: "actor" },
    ],
  },
  {
    key: "membership",
    label: "进班转退",
    path: "student-memberships",
    prefix: "进班转退",
    paged: false,
    columns: [
      { title: "时间", field: "time" },
      { title: "类型", field: "kind" },
      { title: "班级", field: "className" },
      { title: "状态", field: "status" },
      { title: "方式", field: "method" },
      { title: "原因", field: "reason" },
      { title: "操作人", field: "actor" },
    ],
  },
  {
    key: "lesson",
    label: "课次操作",
    path: "lesson-operations",
    prefix: "课次操作",
    paged: true,
    columns: [
      { title: "时间", field: "time" },
      { title: "课次主题", field: "lessonTopic" },
      { title: "上课日期", field: "lessonDate" },
      { title: "班级", field: "className" },
      { title: "动作", field: "action" },
      { title: "操作人", field: "actor" },
      { title: "变更字段", field: "changedFields" },
      { title: "学校", field: "school" },
    ],
  },
  {
    key: "export",
    label: "数据导出",
    path: "export-tasks",
    prefix: "数据导出",
    paged: true,
    columns: [
      { title: "时间", field: "time" },
      { title: "发起人", field: "owner" },
      { title: "类型", field: "exportType" },
      { title: "行数", field: "rowCount" },
      { title: "状态", field: "status" },
      { title: "来源", field: "source" },
      { title: "完成时间", field: "finishedAt" },
    ],
  },
];

const TAB_DESCRIPTION: Record<TabKey, string> = {
  events:
    "按业务域、动作、主体与操作人检索全部审计事件，跨度最长 366 天；导出会记录一条审计留痕。",
  customer:
    "客户资料、跟进、分配与转入公海等变更的字段级前后值；电话等敏感值按权限脱敏。",
  contact:
    "查看完整电话与验重结论的留痕，按 DEC-037 保留 3 年；本页不展示电话正文。",
  student: "学员档案与联系方式变更的字段级前后值，证件号与电话默认脱敏。",
  membership: "学员进班、转班、退班与结班历史，合并教学记录与审计事件。",
  lesson:
    "课次调课、发布、补课、考勤更正与关课等操作日志，可按课次或班级过滤。",
  export: "跨账号查询业务导出任务与审计查询导出台账，只读。",
};

function isoDay(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

/** 空值统一显示为短横线；审计里“空”本身就是信息，不用 0 或空白替代。 */
function text(value: unknown, empty = "—") {
  if (value === null || value === undefined || value === "") return empty;
  return String(value);
}

function operatorText(name: unknown, id: unknown) {
  const label = text(name, "");
  if (label) return label;
  return text(id);
}

function changeText(changes: unknown) {
  if (!Array.isArray(changes) || changes.length === 0) return "—";
  return changes
    .map((item) => {
      const change = item as Json;
      return `${text(change.label)}：${text(change.before, "（空）")} → ${text(change.after, "（空）")}`;
    })
    .join("；");
}

function cell(row: Json, field: string) {
  return text(row[field]);
}

/** 把接口行映射成表格行的显示文本，避免每个页签各写一套取数逻辑。 */
function mapRow(tab: TabKey, row: Json): AuditRow {
  const base = {
    key: text(row.id, `${text(row.happenedAt)}-${text(row.actorId)}`),
  };
  switch (tab) {
    case "events":
      return {
        ...base,
        time: cell(row, "happenedAt"),
        domain: cell(row, "domainLabel"),
        action: cell(row, "actionLabel"),
        subject: `${cell(row, "subjectType")} ${cell(row, "subjectId")}`,
        subjectName: cell(row, "subjectName"),
        actor: operatorText(row.actorName, row.actorId),
        school: cell(row, "schoolName"),
        changedFields: cell(row, "changedFields"),
        note: cell(row, "note"),
      };
    case "customer":
      return {
        ...base,
        time: cell(row, "happenedAt"),
        customer: `${cell(row, "customerName")} ${cell(row, "customerId")}`,
        action: cell(row, "actionLabel"),
        changes: changeText(row.changes),
        actor: operatorText(row.actorName, row.actorId),
        school: cell(row, "schoolName"),
      };
    case "contact":
      return {
        ...base,
        time: cell(row, "happenedAt"),
        customer: `${cell(row, "customerName")} ${cell(row, "customerId")}`,
        action: cell(row, "actionLabel"),
        result: cell(row, "result"),
        actor: operatorText(row.actorName, row.actorId),
        school: cell(row, "schoolName"),
      };
    case "student":
      return {
        ...base,
        time: cell(row, "happenedAt"),
        student: `${cell(row, "studentName")} ${cell(row, "studentId")}`,
        action: cell(row, "actionLabel"),
        changedFields: cell(row, "changedFields"),
        changes: changeText(row.changes),
        actor: operatorText(row.actorName, row.actorId),
      };
    case "membership":
      return {
        ...base,
        time: cell(row, "happenedAt"),
        kind: cell(row, "kind"),
        className: cell(row, "className"),
        status: cell(row, "status"),
        method: cell(row, "method"),
        reason: cell(row, "reason"),
        actor: operatorText(row.actorName, row.actorId),
      };
    case "lesson":
      return {
        ...base,
        time: cell(row, "happenedAt"),
        lessonTopic: cell(row, "lessonTopic"),
        lessonDate: cell(row, "lessonDate"),
        className: cell(row, "className"),
        action: cell(row, "actionLabel"),
        actor: operatorText(row.actorName, row.actorId),
        changedFields: cell(row, "changedFields"),
        school: cell(row, "schoolName"),
      };
    case "export":
      return {
        ...base,
        time: cell(row, "createdAt"),
        owner: operatorText(row.ownerName, row.ownerAccountId),
        exportType: cell(row, "exportTypeLabel"),
        rowCount: text(row.rowCount, "0"),
        status: cell(row, "statusLabel"),
        source: cell(row, "source"),
        finishedAt: cell(row, "finishedAt"),
      };
  }
}

/**
 * 审计中心：七类只读视图共用一套筛选与导出。
 *
 * 页面不提供任何写入入口；权限、学校范围、脱敏与跨度上限全部由服务端再校验一次，
 * 前端只负责把筛选条件原样带给接口，并区分加载、空数据、无权限三种状态。
 */
export function AuditCenter({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const schoolsQuery = useQuery({
    queryKey: ["audit-schools"],
    queryFn: async ({ signal }) => {
      const response = await fetch("/api/audit/schools", {
        credentials: "same-origin",
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok) throw new Error("没有审计查询权限，请联系管理员。");
      return (await response.json()) as AuditSchool[];
    },
  });
  const schools = schoolsQuery.data ?? [];

  const today = new Date();
  const [tab, setTab] = useState<TabKey>("events");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [from, setFrom] = useState(() =>
    isoDay(new Date(today.getFullYear(), today.getMonth(), 1)),
  );
  const [to, setTo] = useState(() => isoDay(today));
  const [domain, setDomain] = useState<string>();
  const [action, setAction] = useState("");
  const [subjectId, setSubjectId] = useState("");
  const [customerId, setCustomerId] = useState("");
  const [studentId, setStudentId] = useState("");
  const [lessonId, setLessonId] = useState("");
  const [classId, setClassId] = useState("");
  const [status, setStatus] = useState<string>();
  const [page, setPage] = useState(0);
  const [exporting, setExporting] = useState(false);
  const [notice, setNotice] = useState("");

  const config = TABS.find((item) => item.key === tab) ?? TABS[0];

  function buildQuery(target: TabKey, forExport: boolean) {
    const query = new URLSearchParams();
    if (schoolId) query.set("schoolId", schoolId);
    if (from) query.set("from", from);
    if (to) query.set("to", to);
    if (target === "events") {
      if (domain) query.set("domain", domain);
      if (action.trim()) query.set("action", action.trim());
      if (subjectId.trim()) query.set("subjectId", subjectId.trim());
    }
    if (target === "customer" || target === "contact") {
      if (customerId.trim()) query.set("customerId", customerId.trim());
    }
    if (target === "student" || target === "membership") {
      if (studentId.trim()) query.set("studentId", studentId.trim());
    }
    if (target === "lesson") {
      if (lessonId.trim()) query.set("lessonId", lessonId.trim());
      if (classId.trim()) query.set("classId", classId.trim());
      if (action.trim()) query.set("action", action.trim());
    }
    if (target === "export" && status) query.set("status", status);
    if (!forExport) {
      query.set("page", String(page));
      query.set("size", "20");
    }
    return query.toString();
  }

  const invalidRange = !!(from && to && from > to);
  const rowsQuery = useQuery({
    enabled: !invalidRange,
    queryKey: [
      "audit-center",
      tab,
      schoolId,
      from,
      to,
      page,
      domain,
      action,
      subjectId,
      customerId,
      studentId,
      lessonId,
      classId,
      status,
    ],
    queryFn: async ({ signal }) => {
      const response = await fetch(
        `/api/audit/${config.path}?${buildQuery(config.key, false)}`,
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (response.status === 403)
        throw new Error("没有该学校的审计查询权限，请联系管理员。");
      if (!response.ok)
        throw new Error("无法读取审计数据，请核对权限与日期范围。");
      const payload = (await response.json()) as
        | { items?: Json[]; hasMore?: boolean }
        | Json[];
      if (Array.isArray(payload)) return { items: payload, hasMore: false };
      return { items: payload.items ?? [], hasMore: !!payload.hasMore };
    },
  });

  async function exportCsv() {
    setExporting(true);
    setNotice("");
    try {
      const ok = await downloadCsv(
        `/api/audit/${config.path}/export?${buildQuery(config.key, true)}`,
        `${config.prefix}-${from}-${to}.csv`,
      );
      if (ok) setNotice("导出完成，范围与当前筛选条件一致，并已写入审计留痕。");
    } finally {
      setExporting(false);
    }
  }

  const error = schoolsQuery.error ?? rowsQuery.error;
  const rows = (rowsQuery.data?.items ?? []).map((row) => mapRow(tab, row));

  function resetPage() {
    setNotice("");
    setPage(0);
  }

  return (
    <Page>
      <PageHeader
        title="审计中心"
        description="按业务域、主体与操作人汇查审计日志，并提供客户变更、联系方式查看、学员变更、进班转退、课次操作与数据导出的专题视图。全部只读，导出写入审计留痕。"
      />
      {error ? (
        <Alert
          type="error"
          title={error.message}
          action={
            <Button
              onClick={() =>
                void (schoolsQuery.error ? schoolsQuery : rowsQuery).refetch()
              }
            >
              重试
            </Button>
          }
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Tabs
        activeKey={tab}
        onChange={(key) => {
          setTab(key as TabKey);
          resetPage();
          setNotice("");
        }}
        items={TABS.map((item) => ({ key: item.key, label: item.label }))}
      />
      <Panel ariaLabel="审计筛选">
        <Space wrap>
          {!globalSchool && (
            <Select
              aria-label="学校"
              allowClear
              placeholder="全部可读学校"
              style={{ minWidth: 200 }}
              value={schoolId}
              onChange={(value) => {
                setSchoolId(value);
                resetPage();
              }}
              options={schools.map((school) => ({
                value: school.id,
                label: school.name,
              }))}
            />
          )}
          <Input
            aria-label="开始日期"
            type="date"
            style={{ width: 150 }}
            value={from}
            onChange={(event) => {
              setFrom(event.target.value);
              resetPage();
            }}
          />
          <Typography.Text type="secondary">至</Typography.Text>
          <Input
            aria-label="结束日期"
            type="date"
            style={{ width: 150 }}
            value={to}
            onChange={(event) => {
              setTo(event.target.value);
              resetPage();
            }}
          />
          {tab === "events" ? (
            <>
              <Select
                aria-label="业务域"
                allowClear
                placeholder="全部业务域"
                style={{ width: 150 }}
                value={domain}
                onChange={(value) => {
                  setDomain(value);
                  resetPage();
                }}
                options={DOMAIN_OPTIONS}
              />
              <Input
                aria-label="动作"
                placeholder="动作码，如 LESSON_CLOSED"
                style={{ width: 220 }}
                value={action}
                onChange={(event) => {
                  setAction(event.target.value);
                  resetPage();
                }}
              />
              <Input
                aria-label="主体 ID"
                placeholder="主体 ID"
                style={{ width: 220 }}
                value={subjectId}
                onChange={(event) => {
                  setSubjectId(event.target.value);
                  resetPage();
                }}
              />
            </>
          ) : null}
          {tab === "customer" || tab === "contact" ? (
            <Input
              aria-label="客户 ID"
              placeholder="客户 ID"
              style={{ width: 260 }}
              value={customerId}
              onChange={(event) => {
                setCustomerId(event.target.value);
                resetPage();
              }}
            />
          ) : null}
          {tab === "student" || tab === "membership" ? (
            <Input
              aria-label="学员 ID"
              placeholder="学员 ID"
              style={{ width: 260 }}
              value={studentId}
              onChange={(event) => {
                setStudentId(event.target.value);
                resetPage();
              }}
            />
          ) : null}
          {tab === "lesson" ? (
            <>
              <Input
                aria-label="课次 ID"
                placeholder="课次 ID"
                style={{ width: 220 }}
                value={lessonId}
                onChange={(event) => {
                  setLessonId(event.target.value);
                  resetPage();
                }}
              />
              <Input
                aria-label="班级 ID"
                placeholder="班级 ID"
                style={{ width: 220 }}
                value={classId}
                onChange={(event) => {
                  setClassId(event.target.value);
                  resetPage();
                }}
              />
              <Input
                aria-label="动作"
                placeholder="动作码，如 LESSON_CLOSED"
                style={{ width: 220 }}
                value={action}
                onChange={(event) => {
                  setAction(event.target.value);
                  resetPage();
                }}
              />
            </>
          ) : null}
          {tab === "export" ? (
            <Select
              aria-label="任务状态"
              allowClear
              placeholder="全部状态"
              style={{ width: 150 }}
              value={status}
              onChange={(value) => {
                setStatus(value);
                resetPage();
              }}
              options={EXPORT_STATUS_OPTIONS}
            />
          ) : null}
          <Button
            disabled={invalidRange}
            onClick={() => void rowsQuery.refetch()}
            loading={rowsQuery.isFetching}
          >
            刷新
          </Button>
          <Button
            disabled={
              invalidRange ||
              !!error ||
              !rowsQuery.isSuccess ||
              rowsQuery.isFetching
            }
            loading={exporting}
            onClick={() => void exportCsv()}
          >
            导出 CSV
          </Button>
        </Space>
        <Typography.Paragraph
          type="secondary"
          style={{ marginTop: 8, marginBottom: 0 }}
        >
          {TAB_DESCRIPTION[tab]}
        </Typography.Paragraph>
        {notice ? (
          <Typography.Text
            type="secondary"
            style={{ display: "block", marginTop: 8 }}
          >
            {notice}
          </Typography.Text>
        ) : null}
      </Panel>
      <Panel
        ariaLabel="审计结果"
        footer={
          config.paged && !invalidRange && !error && rowsQuery.isSuccess ? (
            <SimplePager
              page={page}
              hasMore={!!rowsQuery.data.hasMore}
              disabled={rowsQuery.isFetching}
              onPrev={() => setPage((n) => Math.max(0, n - 1))}
              onNext={() => setPage((n) => n + 1)}
            />
          ) : undefined
        }
      >
        {invalidRange ? (
          <StateBlock title="结束日期不能早于起始日期" />
        ) : error ? null : rowsQuery.isPending ? (
          <Typography.Text type="secondary">正在查询…</Typography.Text>
        ) : rows.length === 0 && !rowsQuery.isError ? (
          <StateBlock
            title="该条件下没有审计记录"
            hint={
              tab === "customer"
                ? "客户字段级变更只覆盖改造后的写入点，更早的记录只有字段名。"
                : "请调整日期范围、学校或主体后重试；跨度上限 366 天。"
            }
          />
        ) : (
          <Table<AuditRow>
            scroll={{ x: Math.max(840, config.columns.length * 175) }}
            rowKey="key"
            size="small"
            loading={rowsQuery.isFetching}
            dataSource={rows}
            locale={{ emptyText: "该条件下没有审计记录" }}
            pagination={false}
            columns={config.columns.map((column) => ({
              title: column.title,
              dataIndex: column.field,
              ellipsis: true,
            }))}
          />
        )}
        {!config.paged ? (
          <Typography.Text
            type="secondary"
            style={{ display: "block", marginTop: 8 }}
          >
            进班转退一次最多返回 200
            条，按时间倒序；需要更早历史请缩小学员范围。
          </Typography.Text>
        ) : null}
      </Panel>
    </Page>
  );
}
