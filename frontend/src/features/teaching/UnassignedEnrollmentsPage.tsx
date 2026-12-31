import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Select,
  Space,
  Table,
  Tag,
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
import type { components } from "../../shared/generated/api";

type Row = components["schemas"]["UnassignedEnrollmentRow"];
type PageData = components["schemas"]["UnassignedEnrollmentPage"];

const PAGE_SIZE = 20;

/**
 * 未进班监控：报名已生效但没有任何在班关系，按学校与报名日期核对收款与建议班级。
 *
 * 只读页：催办与跟进仍在报名/客户流程里完成，这里只暴露缺口与可落班候选。
 */
export function UnassignedEnrollmentsPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  return <UnassignedEnrollmentsPanel onUnauthorized={onUnauthorized} />;
}
export function UnassignedEnrollmentsPanel({
  onUnauthorized,
  embeddedSchool,
  onAssign,
}: {
  embeddedSchool?: string;
  onAssign?: (classId: string, enrollmentId: string) => void;
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [from, setFrom] = useState("");
  const [to, setTo] = useState("");
  const [paymentStatus, setPaymentStatus] = useState<string>();
  const [classHint, setClassHint] = useState("");
  const [hint, setHint] = useState("");
  const [page, setPage] = useState(0);

  const capabilities = useQuery({
    queryKey: ["teaching-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教务权限");
      return data;
    },
  });

  const schools = capabilities.data?.schools ?? [];
  const effectiveSchool = embeddedSchool ?? schoolId ?? schools[0]?.id;

  const reversed = Boolean(from && to && from > to);
  const result = useQuery({
    queryKey: [
      "unassigned-enrollments",
      effectiveSchool,
      from,
      to,
      paymentStatus,
      hint,
      page,
    ],
    enabled: Boolean(effectiveSchool) && !reversed,
    queryFn: async ({ signal }): Promise<PageData> => {
      const { data, response } = await api.GET(
        "/api/teaching/unassigned-enrollments",
        {
          params: {
            query: {
              schoolId: effectiveSchool!,
              from: from === "" ? undefined : from,
              to: to === "" ? undefined : to,
              paymentStatus: paymentStatus ?? undefined,
              classHint: hint === "" ? undefined : hint,
              page,
              size: PAGE_SIZE,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取未进班报名");
      return data;
    },
  });

  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader title="未进班监控" description="正在确认教务权限…" />
        <LoadingBlock>正在确认教务权限…</LoadingBlock>
      </Page>
    );
  if (capabilities.error)
    return (
      <Page>
        <PageHeader
          title="未进班监控"
          description="报名已生效但还未进班的学员与收款缺口。"
        />
        <Panel>
          <StateBlock
            title="无法读取教务权限"
            hint={capabilities.error.message}
            action={
              <Button onClick={() => void capabilities.refetch()}>重试</Button>
            }
          />
        </Panel>
      </Page>
    );
  if (schools.length === 0)
    return (
      <Page>
        <PageHeader
          title="未进班监控"
          description="报名已生效但还未进班的学员与收款缺口。"
        />
        <Panel>
          <StateBlock
            title="当前范围内没有学校"
            hint="请先建校并给账号分配学校范围，未进班名单才有数据。"
          />
        </Panel>
      </Page>
    );

  const rows = result.data?.items ?? [];
  const summary = result.data?.summary;

  const columns: ColumnsType<Row> = [
    { title: "报名编号", dataIndex: "enrollmentNo" },
    {
      title: "学员",
      dataIndex: "studentName",
      render: (value?: string) => value || "—",
    },
    { title: "报名日期", dataIndex: "enrollmentDate" },
    {
      title: "学员类型",
      dataIndex: "studentType",
      render: (value?: string) => (
        <Tag>{value === "ONE_ON_ONE" ? "一对一" : "常规"}</Tag>
      ),
    },
    {
      title: "应收 / 已收 / 未收",
      render: (_: unknown, row) => (
        <Space size={4}>
          <Typography.Text>{row.dueAmount ?? "0"}</Typography.Text>
          <Typography.Text type="secondary">/</Typography.Text>
          <Typography.Text>{row.receivedAmount ?? "0"}</Typography.Text>
          <Typography.Text type="secondary">/</Typography.Text>
          <Typography.Text
            type={Number(row.outstandingAmount ?? 0) > 0 ? "danger" : undefined}
          >
            {row.outstandingAmount ?? "0"}
          </Typography.Text>
        </Space>
      ),
    },
    {
      title: "建议班级",
      render: (_: unknown, row) =>
        (row.suggestedClasses ?? []).length === 0 ? (
          <Typography.Text type="secondary">
            暂无匹配的新班或已开班班级
          </Typography.Text>
        ) : (
          <Space size={4} wrap>
            {(row.suggestedClasses ?? []).map((item) => (
              <Space key={item.classId}>
                <Tag color="blue">
                  {item.className}
                  {item.remainingCapacity == null
                    ? ""
                    : `（余 ${item.remainingCapacity}）`}
                </Tag>
                {onAssign &&
                  row.enrollmentId &&
                  item.classId &&
                  item.remainingCapacity !== 0 && (
                    <Button
                      size="small"
                      onClick={() => onAssign(item.classId!, row.enrollmentId!)}
                    >
                      安排进班
                    </Button>
                  )}
              </Space>
            ))}
          </Space>
        ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="未进班监控"
        description="已生效报名还没有在班关系：按报名日期核对应收/已收，并用建议班级安排进班。"
        actions={
          <Button
            onClick={() => void result.refetch()}
            disabled={reversed}
            loading={result.isFetching}
          >
            刷新
          </Button>
        }
      />
      <Toolbar>
        {!embeddedSchool && !globalSchool && (
          <Select
            aria-label="归属学校"
            style={{ width: 200 }}
            value={effectiveSchool}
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
        <label>
          报名开始日期
          <Input
            aria-label="报名开始日期"
            type="date"
            value={from}
            onChange={(event) => {
              setFrom(event.target.value);
              setPage(0);
            }}
          />
        </label>
        <label>
          报名结束日期
          <Input
            aria-label="报名结束日期"
            type="date"
            value={to}
            onChange={(event) => {
              setTo(event.target.value);
              setPage(0);
            }}
          />
        </label>
        <Select
          aria-label="付款状态"
          style={{ width: 160 }}
          allowClear
          placeholder="全部付款状态"
          value={paymentStatus}
          options={[
            { value: "PAID", label: "已付清" },
            { value: "PARTIAL", label: "部分付款" },
            { value: "UNPAID", label: "未付款" },
          ]}
          onChange={(value) => {
            setPaymentStatus(value);
            setPage(0);
          }}
        />
        <Input.Search
          aria-label="按建议班级名称筛选"
          style={{ width: 240 }}
          placeholder="按建议班级名称筛选"
          value={classHint}
          allowClear
          onChange={(event) => setClassHint(event.target.value)}
          onSearch={(value) => {
            setHint(value.trim());
            setPage(0);
          }}
        />
      </Toolbar>
      {!reversed && result.isSuccess && summary && (
        <StatStrip
          items={[
            { label: "未进班报名", value: summary?.total ?? 0 },
            {
              label: "已付清未进班",
              value: summary?.paidNotEntered ?? 0,
              detail: "已收不低于应收",
            },
            { label: "未付款未进班", value: summary?.unpaidNotEntered ?? 0 },
          ]}
        />
      )}
      <Panel ariaLabel="未进班报名">
        {reversed ? (
          <StateBlock title="结束日期不能早于开始日期。" />
        ) : result.error ? (
          <StateBlock
            title="未进班名单加载失败"
            hint={result.error.message}
            action={<Button onClick={() => void result.refetch()}>重试</Button>}
          />
        ) : (
          <Table
            rowKey={(row) => row.enrollmentId!}
            scroll={{ x: 1000 }}
            loading={result.isPending}
            dataSource={rows}
            columns={columns}
            locale={{ emptyText: "当前条件下没有未进班报名" }}
            pagination={{
              current: page + 1,
              pageSize: PAGE_SIZE,
              total: result.data?.total ?? 0,
              showSizeChanger: false,
              onChange: (next) => setPage(next - 1),
            }}
            size="middle"
          />
        )}
      </Panel>
      <Alert
        type="info"
        showIcon
        title="判定口径"
        description="按报名业务日期统计已生效且有课程、无在班关系的报名，纯服务费不计入。建议班级按同课程、同校区、新班或已开班、剩余容量倒序取前 3 个。"
        style={{ marginTop: 16 }}
      />
    </Page>
  );
}
