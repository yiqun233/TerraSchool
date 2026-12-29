import { toLocalInput } from "../../shared/businessTime";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tabs,
  Tag,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { useSession } from "../../app/session";
import { csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  Toolbar,
} from "../../shared/ui/Page";

interface AdvisorClassRow {
  classId: string;
  className: string;
  status: string;
  role: "OWNER" | "TEACHER";
  ownerAccountId?: string | null;
  version: number;
  activeStudents: number;
}

interface AdvisorStudentRow {
  studentId: string;
  studentNo: string;
  name: string;
  nextFollowUpOn?: string | null;
  lastFollowedOn?: string | null;
  lastKind?: string | null;
  version: number;
}

interface AdvisorTodoRow {
  kind: string;
  studentId: string;
  studentNo: string;
  studentName: string;
  dueOn?: string | null;
  followedOn?: string | null;
  summary?: string | null;
}

interface AdvisorReminderRow {
  notificationId: string;
  kind: string;
  title: string;
  body?: string | null;
  businessUrl?: string | null;
  createdAt: string;
}

interface AdvisorWorkbenchView {
  schoolId: string;
  generatedAt: string;
  businessDate: string;
  classes: AdvisorClassRow[];
  students: AdvisorStudentRow[];
  followupDue: AdvisorTodoRow[];
  renewalDue: AdvisorTodoRow[];
  interviewDue: AdvisorTodoRow[];
  unreadReminderCount: number;
  unreadReminders: AdvisorReminderRow[];
}

interface TeamMemberStats {
  employeeId: string;
  accountId: string;
  name: string;
  students: number;
  pendingFollowUps: number;
  followUps30d: number;
  completionRate?: string | null;
  renewalIntentions: number;
  overdueFollowUps: number;
}

interface AdvisorTeamBoard {
  schoolId: string;
  memberCount: number;
  members: TeamMemberStats[];
}

interface AdvisorSchoolOption {
  id: string;
  name: string;
}

interface AdvisorAssignee {
  employeeId: string;
  accountId: string;
  name: string;
}

interface DispatchTarget {
  resourceKind: "STUDENT" | "CLASS";
  resourceId: string;
  label: string;
  expectedVersion: number;
}

const CLASS_STATUS: Record<string, { label: string; color: string }> = {
  ACTIVE: { label: "在读", color: "green" },
  PLANNED: { label: "计划中", color: "blue" },
  FINISHED: { label: "已结课", color: "default" },
  CANCELED: { label: "已取消", color: "red" },
};

const TODO_KIND: Record<string, string> = {
  FOLLOWUP: "待跟进",
  RENEWAL: "续费意愿",
  INTERVIEW: "访谈到期",
  PHONE: "电话跟进",
  VISIT: "到访跟进",
  ONLINE: "线上跟进",
  OTHER: "其它跟进",
};

const DISPATCH_ERROR: Record<string, string> = {
  VERSION_CONFLICT: "资源已被他人修改，请刷新后重新分派",
  IDEMPOTENCY_MISMATCH: "请求编号已用于其它分派，请刷新后重试",
  ADVISOR_NOT_ACTIVE_IN_SCHOOL: "目标学习顾问不在本校在职",
  CLASS_NOT_EDITABLE: "当前班级状态不允许分派",
  STUDENT_NOT_EDITABLE: "当前学员状态不允许分派",
  ASSIGNEE_NOT_ACTIVE: "目标学习顾问不在本校在职",
};

async function readError(response: Response) {
  const body = (await response.json().catch(() => null)) as {
    code?: string;
    detail?: string;
  } | null;
  if (response.status === 403) return "没有该操作的分派权限";
  if (body?.code && DISPATCH_ERROR[body.code]) return DISPATCH_ERROR[body.code];
  return body?.detail || body?.code || `请求失败（HTTP ${response.status}）`;
}

/**
 * 学习顾问工作台：我的班级、专属学员、到期待办与未读提醒，外加直属主管的团队看板与分派。
 *
 * <p>入口按 ADVISOR_WORKBENCH_READ 显示；团队看板只在 ADVISOR_TEAM_READ 时出现。
 * 分派只做转交，权限、幂等、版本与审计仍由档案/教务模块校验。
 */
export function AdvisorWorkbenchPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [tab, setTab] = useState("workbench");
  const [target, setTarget] = useState<DispatchTarget>();
  const [assignee, setAssignee] = useState<string>();
  const [reason, setReason] = useState("");
  const [dispatching, setDispatching] = useState(false);
  const [dispatchError, setDispatchError] = useState<string>();
  const [notice, setNotice] = useState<string>();

  const canTeam =
    permissions?.grantedActions?.includes("ADVISOR_TEAM_READ") ?? false;

  const schools = useQuery({
    queryKey: ["advisor-workbench-schools"],
    queryFn: async ({ signal }) => {
      const response = await fetch("/api/workbench/advisor/schools", {
        credentials: "same-origin",
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取工作台学校范围");
      return (await response.json()) as AdvisorSchoolOption[];
    },
  });
  const options = schools.data ?? [];
  const current = schoolId ?? options[0]?.id;

  const workbench = useQuery({
    queryKey: ["advisor-workbench", current],
    enabled: Boolean(current),
    queryFn: async ({ signal }): Promise<AdvisorWorkbenchView> => {
      const response = await fetch(
        `/api/workbench/advisor?schoolId=${encodeURIComponent(current!)}`,
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取学习顾问工作台");
      return (await response.json()) as AdvisorWorkbenchView;
    },
  });

  const team = useQuery({
    queryKey: ["advisor-team", current],
    enabled: Boolean(current) && canTeam && tab === "team",
    queryFn: async ({ signal }): Promise<AdvisorTeamBoard> => {
      const response = await fetch(
        `/api/workbench/team?schoolId=${encodeURIComponent(current!)}`,
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取主管看板");
      return (await response.json()) as AdvisorTeamBoard;
    },
  });

  const assignees = useQuery({
    queryKey: ["advisor-assignees", current],
    enabled: Boolean(current) && Boolean(target),
    queryFn: async ({ signal }): Promise<AdvisorAssignee[]> => {
      const response = await fetch(
        `/api/workbench/advisor/assignees?schoolId=${encodeURIComponent(current!)}`,
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取可分配的学习顾问");
      return (await response.json()) as AdvisorAssignee[];
    },
  });

  const openDispatch = (next: DispatchTarget) => {
    setAssignee(undefined);
    setReason("");
    setDispatchError(undefined);
    setNotice(undefined);
    setTarget(next);
  };

  const submitDispatch = async () => {
    if (!target) return;
    if (!assignee) {
      setDispatchError("请选择要分派给的学习顾问");
      return;
    }
    setDispatching(true);
    setDispatchError(undefined);
    try {
      const token = await csrf();
      const response = await fetch("/api/workbench/dispatch", {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "content-type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify({
          requestId: newRequestId(),
          resourceKind: target.resourceKind,
          resourceId: target.resourceId,
          assigneeAccountId: assignee,
          expectedVersion: target.expectedVersion,
          reason: reason.trim() || null,
        }),
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) {
        setDispatchError(await readError(response));
        return;
      }
      const assigneeName =
        assignees.data?.find((item) => item.accountId === assignee)?.name ??
        "所选学习顾问";
      setTarget(undefined);
      setNotice(`已把「${target.label}」分派给 ${assigneeName}`);
      await Promise.all([
        workbench.refetch(),
        canTeam ? team.refetch() : undefined,
      ]);
    } catch (error) {
      setDispatchError(
        error instanceof Error ? error.message : "分派失败，请检查网络后重试",
      );
    } finally {
      setDispatching(false);
    }
  };

  const classColumns: ColumnsType<AdvisorClassRow> = [
    {
      title: "班级",
      dataIndex: "className",
      render: (value: string, row) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text>{value}</Typography.Text>
          <Typography.Text type="secondary">{row.classId}</Typography.Text>
        </Space>
      ),
    },
    {
      title: "状态",
      dataIndex: "status",
      render: (value: string) => {
        const badge = CLASS_STATUS[value] ?? { label: value, color: "default" };
        return <Tag color={badge.color}>{badge.label}</Tag>;
      },
    },
    {
      title: "我的角色",
      dataIndex: "role",
      render: (value: "OWNER" | "TEACHER") =>
        value === "OWNER" ? "班主任" : "授课教师",
    },
    { title: "在班人数", dataIndex: "activeStudents" },
    {
      title: "操作",
      width: 110,
      render: (_: unknown, row) => (
        <Button
          size="small"
          onClick={() =>
            openDispatch({
              resourceKind: "CLASS",
              resourceId: row.classId,
              label: row.className,
              expectedVersion: row.version,
            })
          }
        >
          分派
        </Button>
      ),
    },
  ];

  const studentColumns: ColumnsType<AdvisorStudentRow> = [
    {
      title: "学员",
      render: (_: unknown, row) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text>{row.name}</Typography.Text>
          <Typography.Text type="secondary">{row.studentNo}</Typography.Text>
        </Space>
      ),
    },
    {
      title: "下次跟进",
      dataIndex: "nextFollowUpOn",
      render: (value?: string | null) => value || "未安排",
    },
    {
      title: "最近跟进",
      dataIndex: "lastFollowedOn",
      render: (value?: string | null) => value || "—",
    },
    {
      title: "最近类型",
      dataIndex: "lastKind",
      render: (value?: string | null) => TODO_KIND[value ?? ""] ?? value ?? "—",
    },
    {
      title: "操作",
      width: 110,
      render: (_: unknown, row) => (
        <Button
          size="small"
          onClick={() =>
            openDispatch({
              resourceKind: "STUDENT",
              resourceId: row.studentId,
              label: row.name,
              expectedVersion: row.version,
            })
          }
        >
          分派
        </Button>
      ),
    },
  ];

  const todoColumns: ColumnsType<AdvisorTodoRow> = [
    {
      title: "学员",
      render: (_: unknown, row) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text>{row.studentName}</Typography.Text>
          <Typography.Text type="secondary">{row.studentNo}</Typography.Text>
        </Space>
      ),
    },
    {
      title: "类型",
      dataIndex: "kind",
      render: (value: string) => TODO_KIND[value] ?? value,
    },
    {
      title: "到期",
      dataIndex: "dueOn",
      render: (value?: string | null) => value || "—",
    },
    {
      title: "最近跟进",
      dataIndex: "followedOn",
      render: (value?: string | null) => value || "—",
    },
    {
      title: "摘要",
      dataIndex: "summary",
      render: (value?: string | null) => value || "—",
    },
  ];

  const reminderColumns: ColumnsType<AdvisorReminderRow> = [
    { title: "标题", dataIndex: "title" },
    {
      title: "类型",
      dataIndex: "kind",
      render: (value: string) => <Tag>{value}</Tag>,
    },
    {
      title: "内容",
      dataIndex: "body",
      render: (value?: string | null) => value || "—",
    },
    {
      title: "时间",
      dataIndex: "createdAt",
      render: (value: string) => toLocalInput(value).replace("T", " "),
    },
    {
      title: "操作",
      width: 100,
      render: (_: unknown, row) =>
        row.businessUrl ? (
          <Button size="small" href={row.businessUrl}>
            去处理
          </Button>
        ) : (
          "—"
        ),
    },
  ];

  const teamColumns: ColumnsType<TeamMemberStats> = [
    { title: "成员", dataIndex: "name" },
    { title: "专属学员", dataIndex: "students" },
    { title: "待跟进", dataIndex: "pendingFollowUps" },
    { title: "近 30 天跟进", dataIndex: "followUps30d" },
    {
      title: "完成率",
      dataIndex: "completionRate",
      render: (value?: string | null) => (value ? `${value}%` : "—"),
    },
    { title: "续费意愿", dataIndex: "renewalIntentions" },
    { title: "跟进超期", dataIndex: "overdueFollowUps" },
  ];

  if (schools.isPending)
    return (
      <Page>
        <PageHeader
          title="学习顾问工作台"
          description="正在确认可查看的学校…"
        />
        <LoadingBlock>正在确认可查看的学校…</LoadingBlock>
      </Page>
    );
  if (schools.error)
    return (
      <Page>
        <PageHeader
          title="学习顾问工作台"
          description="我的班级、专属学员、到期待办与主管看板。"
        />
        <Panel>
          <StateBlock
            title="无法读取工作台学校范围"
            hint={schools.error.message}
            action={
              <Button onClick={() => void schools.refetch()}>重试</Button>
            }
          />
        </Panel>
      </Page>
    );
  if (options.length === 0)
    return (
      <Page>
        <PageHeader
          title="学习顾问工作台"
          description="我的班级、专属学员、到期待办与主管看板。"
        />
        <Panel>
          <StateBlock
            title="当前范围内没有学校"
            hint="学习顾问工作台按学校聚合；请先给账号分配学习顾问学校范围。"
          />
        </Panel>
      </Page>
    );

  const view = workbench.data;
  const dueRows = [
    ...(view?.followupDue ?? []),
    ...(view?.renewalDue ?? []),
    ...(view?.interviewDue ?? []),
  ];
  const workbenchBody = workbench.error ? (
    <Panel>
      <StateBlock
        title="工作台加载失败"
        hint={workbench.error.message}
        action={<Button onClick={() => void workbench.refetch()}>重试</Button>}
      />
    </Panel>
  ) : (
    <Space orientation="vertical" size={16} style={{ width: "100%" }}>
      {notice ? <Alert type="success" showIcon title={notice} /> : null}
      <Panel
        ariaLabel="我的班级"
        head={
          <Typography.Text strong>
            我的班级（{view?.classes.length ?? 0}）
          </Typography.Text>
        }
      >
        <Table
          rowKey="classId"
          loading={workbench.isPending}
          dataSource={view?.classes ?? []}
          columns={classColumns}
          pagination={false}
          size="small"
          locale={{ emptyText: "当前没有你负责或授课的班级" }}
        />
      </Panel>
      <Panel
        ariaLabel="专属学员"
        head={
          <Typography.Text strong>
            专属学员（{view?.students.length ?? 0}）
          </Typography.Text>
        }
      >
        <Table
          rowKey="studentId"
          loading={workbench.isPending}
          dataSource={view?.students ?? []}
          columns={studentColumns}
          pagination={false}
          size="small"
          locale={{ emptyText: "当前没有你负责的学员" }}
        />
      </Panel>
      <Panel
        ariaLabel="待办"
        head={
          <Typography.Text strong>待办（{dueRows.length}）</Typography.Text>
        }
      >
        <Table
          rowKey={(row) => `${row.kind}-${row.studentId}`}
          loading={workbench.isPending}
          dataSource={dueRows}
          columns={todoColumns}
          pagination={false}
          size="small"
          locale={{ emptyText: "今天没有需要处理的跟进或访谈" }}
        />
      </Panel>
      <Panel
        ariaLabel="未读提醒"
        head={
          <Typography.Text strong>
            未读提醒（{view?.unreadReminderCount ?? 0}）
          </Typography.Text>
        }
      >
        <Table
          rowKey="notificationId"
          loading={workbench.isPending}
          dataSource={view?.unreadReminders ?? []}
          columns={reminderColumns}
          pagination={false}
          size="small"
          locale={{ emptyText: "没有未读提醒" }}
        />
      </Panel>
    </Space>
  );

  const teamBody = team.error ? (
    <Panel>
      <StateBlock
        title="主管看板加载失败"
        hint={team.error.message}
        action={<Button onClick={() => void team.refetch()}>重试</Button>}
      />
    </Panel>
  ) : (
    <Panel
      ariaLabel="团队看板"
      head={
        <Typography.Text strong>
          直属主管看板（{team.data?.memberCount ?? 0} 人）
        </Typography.Text>
      }
    >
      <Typography.Paragraph type="secondary">
        含本人与直接、间接下属；完成率=近 30 天跟进数 ÷（近 30 天跟进数 +
        当前待跟进数），没有任务时显示 —。
      </Typography.Paragraph>
      <Table
        rowKey="employeeId"
        loading={team.isPending}
        dataSource={team.data?.members ?? []}
        columns={teamColumns}
        pagination={false}
        size="small"
        locale={{ emptyText: "团队里还没有绑定账号的成员" }}
      />
    </Panel>
  );

  return (
    <Page>
      <PageHeader
        title="学习顾问工作台"
        description={`我的班级、专属学员、到期待办与主管看板。业务日期 ${
          view?.businessDate ?? "—"
        }`}
        actions={
          <Button
            onClick={() => {
              void workbench.refetch();
              if (canTeam) void team.refetch();
            }}
            loading={workbench.isFetching}
          >
            刷新
          </Button>
        }
      />
      {!globalSchool && (
        <Toolbar>
          <Select
            aria-label="归属学校"
            style={{ width: 220 }}
            value={current}
            options={options.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              setNotice(undefined);
            }}
          />
        </Toolbar>
      )}
      <StatStrip
        items={[
          { label: "我的班级", value: view?.classes.length ?? 0 },
          { label: "专属学员", value: view?.students.length ?? 0 },
          { label: "待跟进", value: view?.followupDue.length ?? 0 },
          { label: "待续费意愿", value: view?.renewalDue.length ?? 0 },
          { label: "访谈到期", value: view?.interviewDue.length ?? 0 },
          { label: "未读提醒", value: view?.unreadReminderCount ?? 0 },
        ]}
      />
      {canTeam ? (
        <Tabs
          activeKey={tab}
          onChange={setTab}
          items={[
            { key: "workbench", label: "我的工作台", children: workbenchBody },
            { key: "team", label: "团队看板", children: teamBody },
          ]}
        />
      ) : (
        workbenchBody
      )}
      <Modal
        title={target ? `分派「${target.label}」` : "分派"}
        open={Boolean(target)}
        onCancel={() => setTarget(undefined)}
        onOk={() => void submitDispatch()}
        okText="确认分派"
        cancelText="取消"
        confirmLoading={dispatching}
        destroyOnHidden
      >
        <Space orientation="vertical" size={12} style={{ width: "100%" }}>
          <Typography.Text type="secondary">
            分派把
            {target?.resourceKind === "CLASS" ? "班级负责人" : "学员负责人"}
            转给所选学习顾问； 请求带幂等编号与版本校验，成功后写审计。
          </Typography.Text>
          <Select
            aria-label="分派给"
            style={{ width: "100%" }}
            placeholder="选择学习顾问"
            value={assignee}
            loading={assignees.isPending}
            showSearch
            optionFilterProp="label"
            options={(assignees.data ?? []).map((item) => ({
              value: item.accountId,
              label: item.name,
            }))}
            onChange={(value) => setAssignee(value)}
          />
          {assignees.error ? (
            <Typography.Text type="danger">
              {assignees.error.message}
            </Typography.Text>
          ) : null}
          <Input.TextArea
            aria-label="分派原因"
            placeholder="分派原因（可选，最多 200 字）"
            maxLength={200}
            showCount
            rows={3}
            value={reason}
            onChange={(event) => setReason(event.target.value)}
          />
          {dispatchError ? (
            <Alert type="error" showIcon title={dispatchError} />
          ) : null}
        </Space>
      </Modal>
    </Page>
  );
}
