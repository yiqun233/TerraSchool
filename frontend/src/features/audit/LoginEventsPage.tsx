import { QueryContent } from "../../shared/ui/Page";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Segmented,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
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

/** 登录事件返回结构：端点尚未写入 generated/api.ts，这里就地声明。 */
interface SchoolRef {
  id: string;
  name: string;
}

interface AuditCapabilities {
  schools: SchoolRef[];
}

interface LoginEventRow {
  id: string;
  subjectType: "EMPLOYEE" | "STUDENT";
  accountId?: string | null;
  login: string;
  succeeded: boolean;
  failureCode?: string | null;
  ip?: string | null;
  userAgent?: string | null;
  occurredAt: string;
}

interface LoginEventPage {
  items: LoginEventRow[];
  total: number;
  page: number;
  size: number;
}

type Subject = "EMPLOYEE" | "STUDENT";

const PAGE_SIZE = 20;

const SUBJECT_OPTIONS = [
  { value: "EMPLOYEE", label: "员工登录" },
  { value: "STUDENT", label: "学员登录" },
];

const RESULT_OPTIONS = [
  { value: "true", label: "成功" },
  { value: "false", label: "失败" },
];

const FAILURE_LABEL: Record<string, string> = {
  AUTHENTICATION_FAILED: "账号或密码错误",
  ACCOUNT_DISABLED: "账号已停用或锁定",
  PASSWORD_CHANGE_REQUIRED: "需要先修改密码",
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
 * 登录日志：员工端与学员端共用一张事实表。
 *
 * <p>登录是账号级事实，不归属某个学校；学校筛选只用于校验查看者是否有该校审计权限，
 * 不改变行过滤口径，避免把“全校”误写成“某校”。
 */
export function LoginEventsPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [subject, setSubject] = useState<Subject>("EMPLOYEE");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [loginInput, setLoginInput] = useState("");
  const [login, setLogin] = useState("");
  const [succeeded, setSucceeded] = useState<string>();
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
  const studentMode = subject === "STUDENT";

  const invalidRange =
    !range.from || !range.to
      ? "请选择起始日期和结束日期"
      : range.from > range.to
        ? "结束日期不能早于起始日期"
        : undefined;
  const events = useQuery({
    queryKey: [
      "login-events",
      subject,
      schoolId,
      login,
      succeeded,
      range.from,
      range.to,
      page,
    ],
    enabled: capabilities.isSuccess && !invalidRange,
    queryFn: async ({ signal }): Promise<LoginEventPage> => {
      const query = new URLSearchParams();
      if (schoolId) query.set("schoolId", schoolId);
      if (login) query.set("login", login);
      if (!studentMode && succeeded) query.set("succeeded", succeeded);
      if (range.from) query.set("from", range.from);
      if (range.to) query.set("to", range.to);
      query.set("page", String(page));
      query.set("size", String(PAGE_SIZE));
      const path = studentMode
        ? "/api/audit/student-login-events"
        : "/api/audit/login-events";
      const response = await fetch(path + "?" + query.toString(), {
        credentials: "same-origin",
        signal,
      });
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
        throw new Error(problem?.detail ?? "无法读取登录日志");
      }
      return (await response.json()) as LoginEventPage;
    },
  });

  function reload() {
    if (invalidRange) return;
    if (page === 0) void events.refetch();
    else setPage(0);
  }

  function exportCsv() {
    const query = new URLSearchParams();
    if (schoolId) query.set("schoolId", schoolId);
    if (login) query.set("login", login);
    if (!studentMode && succeeded) query.set("succeeded", succeeded);
    if (range.from) query.set("from", range.from);
    if (range.to) query.set("to", range.to);
    const path = studentMode
      ? "/api/audit/student-login-events/export"
      : "/api/audit/login-events/export";
    void downloadCsv(
      path + "?" + query.toString(),
      (studentMode ? "学员登录日志-" : "员工登录日志-") +
        range.from +
        "-" +
        range.to +
        ".csv",
    );
  }

  if (capabilities.error)
    return (
      <PageState
        title="登录日志"
        description="员工端与学员端共用同一张登录事件表。"
        stateTitle="无法读取学校范围"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState title="登录日志" description="正在读取学校范围。" loading />
    );

  const rows = events.data?.items ?? [];
  const total = events.data?.total ?? 0;
  const successCount = rows.filter((row) => row.succeeded).length;

  const columns: TableColumnsType<LoginEventRow> = [
    {
      title: "发生时间",
      dataIndex: "occurredAt",
      width: 170,
      render: (value: string) => timeText(value),
    },
    { title: "登录名", dataIndex: "login", width: 180 },
    {
      title: "主体",
      dataIndex: "subjectType",
      width: 90,
      render: (value: string) => (value === "STUDENT" ? "学员" : "员工"),
    },
    {
      title: "结果",
      dataIndex: "succeeded",
      width: 90,
      render: (value: boolean) => (
        <StatusTag tone={value ? "ok" : "danger"}>
          {value ? "成功" : "失败"}
        </StatusTag>
      ),
    },
    {
      title: "失败原因",
      dataIndex: "failureCode",
      width: 170,
      render: (value: string | null | undefined) =>
        value ? (FAILURE_LABEL[value] ?? value) : "—",
    },
    {
      title: "IP",
      dataIndex: "ip",
      width: 140,
      render: (value?: string | null) => value ?? "—",
    },
    {
      title: "客户端",
      dataIndex: "userAgent",
      ellipsis: true,
      render: (value?: string | null) => value ?? "—",
    },
  ];

  return (
    <Page>
      <PageHeader
        title="登录日志"
        description="按时间倒序记录每次登录尝试的结果、失败原因与来源地址；不记录密码。学员端登录入口尚未开发，学员视图只做承接与查询。"
        actions={
          <Space>
            <Button
              disabled={!!invalidRange}
              onClick={reload}
              loading={events.isFetching}
            >
              刷新
            </Button>
            <Button
              onClick={exportCsv}
              disabled={
                loginInput !== login ||
                !events.isSuccess ||
                events.isFetching ||
                !!invalidRange ||
                (studentMode && total === 0)
              }
            >
              导出 CSV
            </Button>
          </Space>
        }
      />
      <Toolbar>
        <Segmented
          value={subject}
          options={SUBJECT_OPTIONS}
          onChange={(value) => {
            setSubject(value as Subject);
            setPage(0);
          }}
        />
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
        <Input.Search
          aria-label="登录名"
          placeholder="登录名包含"
          allowClear
          style={{ width: 200 }}
          value={loginInput}
          onChange={(event) => setLoginInput(event.target.value)}
          onSearch={(value) => {
            setLogin(value);
            setPage(0);
          }}
          enterButton="查询"
        />
        {!studentMode ? (
          <Select
            aria-label="登录结果"
            allowClear
            placeholder="全部结果"
            style={{ width: 130 }}
            value={succeeded}
            options={RESULT_OPTIONS}
            onChange={(value) => {
              setSucceeded(value);
              setPage(0);
            }}
          />
        ) : null}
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
      {studentMode ? (
        <Alert
          type="info"
          showIcon
          title="学员端登录尚未开通"
          description="学员端登录入口（N02-01）尚未开发，当前没有任何学员登录数据。服务端已预留同一登录事件服务的写入点，学员端上线后无需改表；本页只承接查询，不伪造记录。"
        />
      ) : null}
      <QueryContent
        invalid={invalidRange}
        error={events.error}
        loading={events.isLoading}
        onRetry={() => void events.refetch()}
      >
        <StatStrip
          items={[
            { label: "记录总数", value: total },
            { label: "本页成功", value: successCount },
            { label: "本页失败", value: rows.length - successCount },
            {
              label: "时间范围",
              value: range.from + " 至 " + range.to,
              detail: "按机构时区自然日",
            },
          ]}
        />
        <Panel
          ariaLabel="登录日志列表"
          footer={
            events.error ? undefined : (
              <TableFooter
                total={total}
                page={page}
                pageSize={PAGE_SIZE}
                onChange={setPage}
                noun="登录日志"
              />
            )
          }
        >
          <Table<LoginEventRow>
            rowKey={(row) => row.id}
            size="small"
            loading={events.isPending}
            dataSource={rows}
            columns={columns}
            pagination={false}
            scroll={{ x: 1080 }}
            locale={{
              emptyText: studentMode
                ? "学员端尚未开通，暂无可查询的学员登录记录"
                : "该筛选下没有登录记录",
            }}
          />
        </Panel>
      </QueryContent>
      <Typography.Paragraph type="secondary">
        登录事件是账号级事实，不归属某个学校：学校筛选仅校验查看范围，不改变返回行。
        导出上限 5000 行，超过请缩小日期范围。
      </Typography.Paragraph>
    </Page>
  );
}
