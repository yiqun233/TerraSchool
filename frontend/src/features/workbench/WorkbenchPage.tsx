import { classBatchAccess } from "../../shared/classBatchAccess";
import { workbenchLinks } from "../../app/navigation";
import { useSession } from "../../app/session";
import { useSchoolId } from "../../app/school";

import { useQuery } from "@tanstack/react-query";
import {
  message,
  Alert,
  Dropdown,
  Button,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { api } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  Toolbar,
} from "../../shared/ui/Page";

interface TodoItem {
  kind: string;
  enrollmentId?: string;
  studentId?: string;
  studentName?: string;
  reference?: string;
  amount?: string;
  detail?: string;
  dueAt?: string;
  route?: string;
}

interface TodoSection {
  kind: string;
  label: string;
  total: number;
  items: TodoItem[];
  visible: boolean;
  reason?: string;
}

interface BatchEntry {
  kind: string;
  label: string;
  description: string;
  endpoint: string;
  allowed: boolean;
  requiredAction: string;
}

interface MobileEntry {
  enabled: boolean;
  portalPath: string;
  reason?: string;
}

interface WorkbenchView {
  schoolId: string;
  generatedAt: string;
  businessDate: string;
  sections: TodoSection[];
  batchEntries: BatchEntry[];
  mobileEntry?: MobileEntry;
}

const SECTION_HINT: Record<string, string> = {
  TO_AUDIT: "已提交但未审核的报名，审核后才进入收款与分班。",
  TO_COLLECT: "应收大于已分配收款的报名，按差额继续收款。",
  TO_ASSIGN: "已生效但还没有在班关系的报名，去教务安排进班。",
  TO_FOLLOW_UP: "跟进计划今天到期或已逾期的客户。",
};

const BATCH_ROUTE: Record<string, string> = {
  BATCH_ENROLL: "/enrollment/class-batches",
  BATCH_COLLECT: "/finance/receipt-reviews",
  BATCH_COLLECT_CLASS: "/enrollment/class-batches?intent=collect",
};

/**
 * 统一工作台：只做岗位待办清单与批量办理入口，不另做首页。
 *
 * 四类待办各自按权限判定可见；无权限的分区显示原因而不是伪装成没有数据。
 */
export function WorkbenchPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();

  const { permissions } = useSession();
  const links = workbenchLinks(permissions);
  const capabilities = useQuery({
    queryKey: ["enrollment-capabilities"],
    enabled: !globalSchool,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/enrollment/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取报名权限");
      return data;
    },
  });
  const schools = capabilities.data?.schools ?? [];
  const current = schoolId ?? schools[0]?.id;

  const result = useQuery({
    queryKey: ["workbench", current],
    enabled: Boolean(current),
    queryFn: async ({ signal }): Promise<WorkbenchView> => {
      const response = await fetch(
        `/api/workbench?schoolId=${encodeURIComponent(current!)}`,
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取工作台待办");
      return (await response.json()) as WorkbenchView;
    },
  });

  const actions = permissions?.grantedActions;
  const access = classBatchAccess(actions);
  const batchEntries =
    result.data?.batchEntries?.filter(
      (entry) =>
        entry.allowed &&
        (entry.kind === "BATCH_COLLECT_CLASS"
          ? access.collect
          : entry.kind === "BATCH_ENROLL"
            ? access.create
            : entry.kind === "BATCH_COLLECT" &&
              actions?.includes("RECEIPT_REVIEW")),
    ) ?? [];
  if (!globalSchool && capabilities.isPending)
    return (
      <Page>
        <PageHeader title="工作台" description="正在确认可查看的学校…" />
        <LoadingBlock>正在确认可查看的学校…</LoadingBlock>
      </Page>
    );
  if (!globalSchool && capabilities.error)
    return (
      <Page>
        <PageHeader title="工作台" description="岗位待办与批量办理入口。" />
        <Panel>
          <StateBlock
            title="无法读取工作台权限"
            hint={capabilities.error.message}
            action={
              <Button onClick={() => void capabilities.refetch()}>重试</Button>
            }
          />
        </Panel>
      </Page>
    );
  if (!globalSchool && schools.length === 0)
    return (
      <Page>
        <PageHeader title="工作台" description="岗位待办与批量办理入口。" />
        <Panel>
          <StateBlock
            title="当前范围内没有学校"
            hint="工作台按学校聚合待办；请先建校并给账号分配学校范围。"
          />
        </Panel>
      </Page>
    );

  const sections = result.error
    ? []
    : (result.data?.sections ?? [])
        .filter((s) => s.visible)
        .sort((a, b) => b.total - a.total);
  const total = sections.reduce((sum, item) => sum + item.total, 0);

  const columns = (): ColumnsType<TodoItem> => [
    {
      title: "学员 / 单号",
      render: (_: unknown, row) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text>{row.studentName || "—"}</Typography.Text>
          <Typography.Text type="secondary">
            {row.reference || "—"}
          </Typography.Text>
        </Space>
      ),
    },
    {
      title: "金额",
      dataIndex: "amount",
      render: (value?: string) => value || "—",
    },
    {
      title: "说明",
      dataIndex: "detail",
      render: (value?: string) => value || "—",
    },
    {
      title: "到期 / 时间",
      dataIndex: "dueAt",
      render: (value?: string) => value || "—",
    },
  ];

  return (
    <Page>
      <PageHeader
        title="工作台"
        description={`业务日期 ${result.data?.businessDate ?? "—"}`}
        actions={
          <Button
            onClick={() => void result.refetch()}
            loading={result.isFetching}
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
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => setSchoolId(value)}
          />
        </Toolbar>
      )}
      {links.length > 0 && (
        <Panel head={<strong>常用业务</strong>}>
          <Toolbar>
            {links.slice(0, 4).map((link, index) => (
              <Button
                key={link.path}
                type={index === 0 ? "primary" : "default"}
                href={link.path}
              >
                {link.label}
              </Button>
            ))}
            {links.length > 4 && (
              <Dropdown
                trigger={["click"]}
                menu={{
                  items: links.slice(4).map((link) => ({
                    key: link.path,
                    label: <a href={link.path}>{link.label}</a>,
                  })),
                }}
              >
                <Button>更多业务</Button>
              </Dropdown>
            )}
          </Toolbar>
        </Panel>
      )}
      {result.isPending && <LoadingBlock>正在加载待办…</LoadingBlock>}
      {result.data && !result.error && (
        <StatStrip
          items={[
            { label: "待办条目", value: total },
            ...sections
              .filter((item) => item.visible)
              .map((item) => ({ label: item.label, value: item.total })),
          ]}
        />
      )}
      {result.isSuccess && batchEntries.length > 0 && (
        <Panel head={<strong>快捷办理</strong>}>
          <div
            style={{
              display: "flex",
              gap: 12,
              flexWrap: "wrap",
              padding: 16,
            }}
          >
            {batchEntries.map((entry) => (
              <Button
                key={entry.kind}
                type={
                  entry.kind === "BATCH_COLLECT_CLASS" ? "primary" : "default"
                }
                href={BATCH_ROUTE[entry.kind]}
              >
                {entry.label}
              </Button>
            ))}
          </div>
        </Panel>
      )}
      {result.error ? (
        <Panel>
          <StateBlock
            title="待办加载失败"
            hint={result.error.message}
            action={<Button onClick={() => void result.refetch()}>重试</Button>}
          />
        </Panel>
      ) : (
        <Space orientation="vertical" size={16} style={{ width: "100%" }}>
          {result.isSuccess && !total && (
            <Panel>
              <StateBlock
                title={
                  sections.length ? "当前没有待办" : "暂无可查看的待办分区"
                }
                hint={
                  sections.length
                    ? "刷新可查看最新任务。"
                    : "请核对当前学校的业务权限。"
                }
              />
            </Panel>
          )}
          {sections
            .filter((s) => s.total > 0)
            .map((section) => (
              <Panel
                key={section.kind}
                ariaLabel={section.label}
                head={
                  <Typography.Text strong>
                    {section.label}（{section.total}）
                  </Typography.Text>
                }
              >
                {!section.visible ? (
                  <Typography.Text type="secondary">
                    {section.reason || "当前账号无该分区的读取权限"}
                  </Typography.Text>
                ) : (
                  <>
                    <Typography.Paragraph type="secondary">
                      {SECTION_HINT[section.kind] ?? ""}
                    </Typography.Paragraph>
                    <Table
                      rowKey={(row) =>
                        `${row.kind}-${row.enrollmentId ?? row.studentId ?? row.reference}`
                      }
                      loading={result.isPending}
                      dataSource={section.items}
                      scroll={{ x: 640 }}
                      columns={columns()}
                      pagination={false}
                      size="small"
                      locale={{
                        emptyText:
                          section.kind === "TO_FOLLOW_UP"
                            ? "今天没有需要跟进的客户"
                            : "当前没有待办",
                      }}
                    />
                  </>
                )}
              </Panel>
            ))}
        </Space>
      )}
      <Panel
        ariaLabel="移动端入口"
        head={<Typography.Text strong>移动端入口</Typography.Text>}
      >
        {result.data?.mobileEntry?.enabled ? (
          <Space wrap>
            <Typography.Text type="secondary">
              学员与家长可在移动端查看课表与通知。
            </Typography.Text>
            <Button
              size="small"
              onClick={() => {
                if (!navigator.clipboard) {
                  message.error("当前浏览器不支持复制，请使用安全连接");
                  return;
                }
                void navigator.clipboard
                  .writeText(
                    new URL(
                      result.data!.mobileEntry!.portalPath,
                      window.location.origin,
                    ).href,
                  )
                  .then(
                    () => message.success("已复制门户地址"),
                    () => message.error("复制失败，请检查剪贴板权限"),
                  );
              }}
            >
              复制门户地址
            </Button>
          </Space>
        ) : (
          <Typography.Text type="secondary">
            {result.data?.mobileEntry?.reason ?? "管理员已关闭移动端入口"}
          </Typography.Text>
        )}
      </Panel>
      <Alert
        type="info"
        showIcon
        title="口径"
        description="待审核=已提交未审核；待收款=应收减有效分配大于 0；待分配=已生效且无在班关系；待跟进=跟进计划今天到期或已逾期。每个分区最多展示 20 条，完整清单请进对应页面。"
        style={{ marginTop: 16 }}
      />
    </Page>
  );
}
