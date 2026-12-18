import { QueryContent } from "../../shared/ui/Page";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Input, Select, Space, Table, Typography } from "antd";
import type { TableColumnsType } from "antd";
import { downloadCsv } from "../../shared/http";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  StatStrip,
  StatusTag,
  TableFooter,
  Toolbar,
} from "../../shared/ui/Page";

/** 外部回写日志返回结构：端点尚未写入 generated/api.ts，这里就地声明。 */
interface SchoolRef {
  id: string;
  name: string;
}

interface AuditCapabilities {
  schools: SchoolRef[];
}

interface WritebackRow {
  id: string;
  lessonId: string;
  classId?: string | null;
  className?: string | null;
  schoolId: string;
  schoolName?: string | null;
  targetSystem: string;
  operation: string;
  status: string;
  requestSummary?: string | null;
  responseSummary?: string | null;
  actorId?: string | null;
  actorLogin?: string | null;
  occurredAt: string;
}

interface WritebackPage {
  items: WritebackRow[];
  total: number;
  page: number;
  size: number;
}

const PAGE_SIZE = 20;

const STATUS_OPTIONS = [
  { value: "NOT_CONFIGURED", label: "未配置" },
  { value: "SKIPPED", label: "已跳过" },
  { value: "SUCCESS", label: "成功" },
  { value: "FAILED", label: "失败" },
];

const STATUS_LABEL: Record<string, string> = {
  NOT_CONFIGURED: "未配置",
  SKIPPED: "已跳过",
  SUCCESS: "成功",
  FAILED: "失败",
};

const OPERATION_LABEL: Record<string, string> = {
  PUBLISH: "发布",
  RESCHEDULE: "调课",
  ROOM_CHANGE: "换教室",
  CANCEL: "取消",
  ATTENDANCE: "考勤确认",
};

function isoDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function lastDays(days: number) {
  const to = new Date();
  const from = new Date();
  from.setDate(from.getDate() - days);
  return { from: isoDate(from), to: isoDate(to) };
}

function timeText(value: string) {
  const date = new Date(value);
  return Number.isNaN(date.getTime())
    ? "—"
    : date.toLocaleString("zh-CN", { hour12: false });
}

/**
 * 课次外部回写日志。
 *
 * <p>DEC-038 决定不接入外部课表系统：发布、调课、换教室、取消、考勤确认只记录一条
 * “未配置”事实，不发请求、不写外部系统。此页只读，不代表外部系统真的被同步过。
 */
export function ExternalWritebacksPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [status, setStatus] = useState<string>();
  const [lessonInput, setLessonInput] = useState("");
  const [lessonId, setLessonId] = useState("");
  const [range, setRange] = useState(() => lastDays(30));
  const [page, setPage] = useState(0);

  const capabilities = useQuery({
    queryKey: ["audit-capabilities"],
    queryFn: async ({ signal }) => {
      const result = await fetch("/api/audit/capabilities", {
        credentials: "same-origin",
        signal,
      });
      if (result.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (result.status === 403)
        throw new Error("当前账号没有审计日志查看权限（需要 AUDIT_READ）");
      if (!result.ok) throw new Error("无法读取学校范围");
      return (await result.json()) as AuditCapabilities;
    },
  });

  const schools = capabilities.data?.schools ?? [];

  const invalidRange =
    !range.from || !range.to
      ? "请选择起始日期和结束日期"
      : range.from > range.to
        ? "结束日期不能早于起始日期"
        : undefined;
  const writebacks = useQuery({
    queryKey: [
      "external-writebacks",
      schoolId,
      status,
      lessonId,
      range.from,
      range.to,
      page,
    ],
    enabled: capabilities.isSuccess && !invalidRange,
    queryFn: async ({ signal }): Promise<WritebackPage> => {
      const query = new URLSearchParams();
      if (schoolId) query.set("schoolId", schoolId);
      if (status) query.set("status", status);
      if (lessonId) query.set("lessonId", lessonId);
      if (range.from) query.set("from", range.from);
      if (range.to) query.set("to", range.to);
      query.set("page", String(page));
      query.set("size", String(PAGE_SIZE));
      const response = await fetch(
        "/api/teaching/external-writebacks?" + query.toString(),
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new Error("当前账号没有审计日志查看权限（需要 AUDIT_READ）");
      if (!response.ok) {
        const problem = (await response.json().catch(() => null)) as {
          detail?: string;
        } | null;
        throw new Error(problem?.detail ?? "无法读取外部回写日志");
      }
      return (await response.json()) as WritebackPage;
    },
  });

  function reload() {
    if (invalidRange) return;
    if (page === 0) void writebacks.refetch();
    else setPage(0);
  }

  function exportCsv() {
    const query = new URLSearchParams();
    if (schoolId) query.set("schoolId", schoolId);
    if (status) query.set("status", status);
    if (lessonId) query.set("lessonId", lessonId);
    if (range.from) query.set("from", range.from);
    if (range.to) query.set("to", range.to);
    void downloadCsv(
      "/api/teaching/external-writebacks/export?" + query.toString(),
      "外部回写日志-" + range.from + "-" + range.to + ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="外部回写日志"
        description="记录课次操作对外部课表系统的回写尝试。"
        stateTitle="无法读取学校范围"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState
        title="外部回写日志"
        description="正在读取学校范围。"
        loading
      />
    );

  const rows = writebacks.data?.items ?? [];
  const total = writebacks.data?.total ?? 0;
  const notConfigured = rows.filter(
    (row) => row.status === "NOT_CONFIGURED",
  ).length;

  const columns: TableColumnsType<WritebackRow> = [
    {
      title: "发生时间",
      dataIndex: "occurredAt",
      width: 170,
      render: (value: string) => timeText(value),
    },
    {
      title: "课次编号",
      dataIndex: "lessonId",
      width: 290,
      render: (value: string) => (
        <Typography.Text copyable={{ text: value }}>{value}</Typography.Text>
      ),
    },
    {
      title: "班级",
      dataIndex: "className",
      width: 180,
      render: (value?: string | null) => value ?? "—",
    },
    {
      title: "学校",
      dataIndex: "schoolName",
      width: 160,
      render: (value?: string | null) => value ?? "—",
    },
    {
      title: "目标系统",
      dataIndex: "targetSystem",
      width: 110,
      render: (value: string) => (value === "GENERIC" ? "未指定" : value),
    },
    {
      title: "操作",
      dataIndex: "operation",
      width: 100,
      render: (value: string) => OPERATION_LABEL[value] ?? value,
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 100,
      render: (value: string) => (
        <StatusTag
          tone={
            value === "SUCCESS"
              ? "ok"
              : value === "FAILED"
                ? "danger"
                : value === "SKIPPED"
                  ? "neutral"
                  : "warn"
          }
        >
          {STATUS_LABEL[value] ?? value}
        </StatusTag>
      ),
    },
    {
      title: "请求摘要",
      dataIndex: "requestSummary",
      width: 260,
      ellipsis: true,
      render: (value?: string | null) => value ?? "—",
    },
    {
      title: "响应摘要",
      dataIndex: "responseSummary",
      width: 260,
      ellipsis: true,
      render: (value?: string | null) => value ?? "—",
    },
    {
      title: "操作人",
      dataIndex: "actorLogin",
      width: 150,
      render: (value?: string | null) => value ?? "系统",
    },
  ];

  return (
    <Page>
      <PageHeader
        title="外部回写日志"
        description="记录发布、调课、换教室、取消与考勤确认时对外部课表系统的回写尝试。按 DEC-038 不接入外部系统，因此只会出现“未配置”记录，不代表外部系统已同步。"
        actions={
          <Space>
            <Button
              disabled={!!invalidRange}
              onClick={reload}
              loading={writebacks.isFetching}
            >
              刷新
            </Button>
            <Button
              onClick={exportCsv}
              disabled={
                lessonInput.trim() !== lessonId ||
                !writebacks.isSuccess ||
                writebacks.isFetching ||
                !!invalidRange
              }
            >
              导出 CSV
            </Button>
          </Space>
        }
      />
      <Toolbar>
        {!globalSchool && (
          <Select
            aria-label="归属学校"
            allowClear
            placeholder={
              schools.length === 0 ? "当前租户还没有学校" : "全部学校"
            }
            style={{ width: 220 }}
            value={schoolId}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              setPage(0);
            }}
          />
        )}
        <Select
          aria-label="回写状态"
          allowClear
          placeholder="全部状态"
          style={{ width: 140 }}
          value={status}
          options={STATUS_OPTIONS}
          onChange={(value) => {
            setStatus(value);
            setPage(0);
          }}
        />
        <Input.Search
          aria-label="课次编号"
          placeholder="课次编号（UUID）"
          allowClear
          style={{ width: 330 }}
          value={lessonInput}
          onChange={(event) => setLessonInput(event.target.value)}
          onSearch={(value) => {
            setLessonId(value.trim());
            setPage(0);
          }}
          enterButton="查询"
        />
        <Input
          aria-label="开始日期"
          type="date"
          style={{ width: 150 }}
          value={range.from}
          onChange={(event) => {
            setRange((value) => ({ ...value, from: event.target.value }));
            setPage(0);
          }}
        />
        <Typography.Text type="secondary">至</Typography.Text>
        <Input
          aria-label="结束日期"
          type="date"
          style={{ width: 150 }}
          value={range.to}
          onChange={(event) => {
            setRange((value) => ({ ...value, to: event.target.value }));
            setPage(0);
          }}
        />
      </Toolbar>
      <Alert
        type="info"
        showIcon
        title="外部系统未接入（DEC-038）"
        description="当前不会向 CLASSIN、ZWWL 等外部系统发起任何请求；课次操作只记录“外部同步未配置”这一事实。真实对接上线后，同一日志表会承接成功与失败结果。"
      />
      <QueryContent
        invalid={invalidRange}
        error={writebacks.error}
        loading={writebacks.isLoading}
        onRetry={() => void writebacks.refetch()}
      >
        <StatStrip
          items={[
            { label: "记录总数", value: total },
            { label: "本页未配置", value: notConfigured },
            {
              label: "本页涉及课次",
              value: new Set(rows.map((row) => row.lessonId)).size,
            },
            { label: "时间范围", value: range.from + " 至 " + range.to },
          ]}
        />
        <Panel
          ariaLabel="外部回写日志列表"
          footer={
            writebacks.error ? undefined : (
              <TableFooter
                total={total}
                page={page}
                pageSize={PAGE_SIZE}
                onChange={setPage}
                noun="回写日志"
              />
            )
          }
        >
          <Table<WritebackRow>
            rowKey={(row) => row.id}
            size="small"
            loading={writebacks.isPending}
            dataSource={rows}
            columns={columns}
            pagination={false}
            scroll={{ x: 1880 }}
            locale={{
              emptyText:
                "该筛选下没有外部回写记录；课次发布、调课、换教室、取消或考勤确认后会写入“未配置”事实",
            }}
          />
        </Panel>
      </QueryContent>
      <Typography.Paragraph type="secondary">
        请求与响应摘要只保留课次、时间等业务标识，不含姓名、手机号、证书等敏感信息。
        导出上限 5000 行，超过请缩小日期范围。
      </Typography.Paragraph>
    </Page>
  );
}
