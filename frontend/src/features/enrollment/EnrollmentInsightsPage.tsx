import { toLocalInput } from "../../shared/businessTime";
import { financeAmount } from "../finance/financeDisplay";
import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Input, Select, Space, Table, Typography } from "antd";
import type { ColumnsType } from "antd/es/table";
import { api, downloadCsv } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  PageState,
  Panel,
  StatStrip,
  StateBlock,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";

interface CourseRow {
  courseName?: string;
  hours?: string;
  amount?: string;
  cancelledHours?: string;
  cancelledAmount?: string;
}

interface ServiceFeeRow {
  name?: string;
  amount?: string;
}

interface FeeBreakdown {
  enrollmentId: string;
  enrollmentNo?: string;
  studentName?: string;
  productName?: string;
  status?: string;
  courses: CourseRow[];
  serviceFees: ServiceFeeRow[];
  courseAmount?: string;
  serviceFeeAmount?: string;
  extraAmount?: string;
  discountAmount?: string;
  receivableAmount?: string;
  paidAmount?: string;
  balanceAmount?: string;
  legacyMappingNote?: string;
}

interface TraceEvent {
  happenedAt: string;
  category?: string;
  action?: string;
  label?: string;
  detail?: string;
  actor?: string;
}

interface EnrollmentTrace {
  enrollmentId: string;
  enrollmentNo?: string;
  studentName?: string;
  events: TraceEvent[];
}

interface EnrollmentRow {
  id: string;
  enrollmentNo?: string;
  studentName?: string;
  productName?: string;
  status?: string;
  netAmount?: string;
  createdAt?: string;
}

interface EnrollmentList {
  items: EnrollmentRow[];
  page: number;
  size: number;
  total: number;
}

const STATUS_LABEL: Record<string, string> = {
  PENDING_AUDIT: "待审核",
  ACTIVE: "已生效",
};

const CATEGORY_LABEL: Record<string, string> = {
  CREATED: "创建",
  APPROVED: "审核",
  PRICE: "改价",
  RECEIPT: "收款",
  ALLOCATION: "分配",
  REFUND: "退款",
  TRANSFER: "转班",
  UNAPPROVED: "反审核",
  CONTRACT: "合同",
  PROMOTION: "优惠核销",
  TEACHING: "教务",
  APPROVAL: "审批",
};

const PAGE_SIZE = 20;

async function getJson<T>(
  path: string,
  onUnauthorized: () => void,
): Promise<T> {
  const response = await fetch(path, { credentials: "same-origin" });
  if (response.status === 401) {
    onUnauthorized();
    throw new Error("登录已失效，请重新登录");
  }
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as {
      code?: string;
      detail?: string;
    } | null;
    throw new Error(problem?.detail || problem?.code || "查询失败，请重试");
  }
  return (await response.json()) as T;
}

/**
 * 报名明细与轨迹：费用与课程分列、已收与余额，以及按报名串起来的操作时间线。
 *
 * 旧系统把总额存在一条摘要里，这里把总额承接为单项金额并明确标注映射口径；
 * 轨迹只读审计与业务事实，不另建日志表。
 */
export function EnrollmentInsightsPage({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<EnrollmentRow>();
  const [from, setFrom] = useState("");
  const [to, setTo] = useState("");
  const [message, setMessage] = useState("");

  const capabilities = useQuery({
    queryKey: ["enrollment-capabilities"],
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

  const enrollments = useQuery({
    queryKey: ["enrollment-insights-list", current, page],
    enabled: Boolean(current),
    queryFn: () =>
      getJson<EnrollmentList>(
        `/api/enrollment/enrollments?schoolId=${encodeURIComponent(current!)}&page=${page}&size=${PAGE_SIZE}`,
        onUnauthorized,
      ),
  });

  const breakdown = useQuery({
    queryKey: ["enrollment-fee-breakdown", selected?.id],
    enabled: Boolean(selected),
    queryFn: () =>
      getJson<FeeBreakdown>(
        `/api/enrollment/enrollments/${selected!.id}/fee-breakdown`,
        onUnauthorized,
      ),
  });

  const invalidRange = Boolean(from && to && from > to);
  const trace = useQuery({
    queryKey: ["enrollment-trace", selected?.id, from, to],
    enabled: Boolean(selected) && !invalidRange,
    queryFn: () => {
      const query = new URLSearchParams();
      if (from) query.set("from", from);
      if (to) query.set("to", to);
      const suffix = query.size ? `?${query.toString()}` : "";
      return getJson<EnrollmentTrace>(
        `/api/enrollment/enrollments/${selected!.id}/trace${suffix}`,
        onUnauthorized,
      );
    },
  });

  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader title="报名明细与轨迹" description="正在确认报名权限…" />
        <LoadingBlock>正在确认报名权限…</LoadingBlock>
      </Page>
    );
  if (capabilities.error)
    return (
      <PageState
        title="报名明细与轨迹"
        description="费用分列、已收余额与操作时间线。"
        stateTitle="无法读取报名权限"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (schools.length === 0)
    return (
      <PageState
        title="报名明细与轨迹"
        description="费用分列、已收余额与操作时间线。"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先给账号分配可读学校范围，或确认学校已启用。"
      />
    );

  const courseColumns: ColumnsType<CourseRow> = [
    {
      title: "课程",
      dataIndex: "courseName",
      render: (v?: string) => v || "—",
    },
    { title: "课时", dataIndex: "hours", align: "right" },
    {
      title: "金额",
      dataIndex: "amount",
      render: financeAmount,
      align: "right",
    },
    { title: "已退课时", dataIndex: "cancelledHours", align: "right" },
    {
      title: "已退金额",
      dataIndex: "cancelledAmount",
      render: financeAmount,
      align: "right",
    },
  ];

  const feeColumns: ColumnsType<ServiceFeeRow> = [
    {
      title: "服务费项目",
      dataIndex: "name",
      render: (v?: string) => v || "—",
    },
    {
      title: "金额",
      dataIndex: "amount",
      render: financeAmount,
      align: "right",
    },
  ];

  const listColumns: ColumnsType<EnrollmentRow> = [
    { title: "报名编号", dataIndex: "enrollmentNo" },
    { title: "学员", dataIndex: "studentName" },
    { title: "产品", dataIndex: "productName" },
    {
      title: "净应收",
      dataIndex: "netAmount",
      render: financeAmount,
      align: "right",
    },
    {
      title: "状态",
      dataIndex: "status",
      render: (value?: string) => (
        <StatusTag tone={value === "ACTIVE" ? "ok" : "warn"}>
          {STATUS_LABEL[value ?? ""] ?? value ?? "—"}
        </StatusTag>
      ),
    },
    {
      title: "操作",
      render: (_: unknown, row) => (
        <Button
          size="small"
          type={selected?.id === row.id ? "primary" : "default"}
          onClick={() => {
            setSelected(row);
            setMessage("");
          }}
        >
          查看
        </Button>
      ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="报名明细与轨迹"
        description="费用与课程分列、已收与余额，以及按报名串起来的创建、审核、改价、收款、分配、退款、转班、反审核、合同与优惠核销。"
        actions={
          <Button
            onClick={async () => {
              if (!current) return;
              const ok = await downloadCsv(
                `/api/enrollment/fee-breakdown/export?schoolId=${encodeURIComponent(current)}`,
                "enrollment-fee-breakdown.csv",
              );
              setMessage(ok ? "已导出本校报名费用明细" : "");
            }}
          >
            导出本校费用明细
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
            onChange={(value) => {
              setSchoolId(value);
              setPage(0);
              setSelected(undefined);
            }}
          />
        </Toolbar>
      )}
      {message ? <Alert type="success" showIcon title={message} /> : null}
      <Panel
        ariaLabel="报名列表"
        head={<Typography.Text strong>报名</Typography.Text>}
      >
        {enrollments.error ? (
          <StateBlock
            title="报名列表加载失败"
            hint={enrollments.error.message}
            action={
              <Button onClick={() => void enrollments.refetch()}>重试</Button>
            }
          />
        ) : (
          <Table
            scroll={{ x: 880 }}
            rowKey="id"
            loading={enrollments.isPending}
            dataSource={enrollments.data?.items ?? []}
            columns={listColumns}
            locale={{ emptyText: "该学校还没有报名" }}
            size="middle"
            pagination={{
              current: page + 1,
              pageSize: PAGE_SIZE,
              total:
                enrollments.data?.total ?? enrollments.data?.items.length ?? 0,
              showSizeChanger: false,
              onChange: (next) => {
                setSelected(undefined);
                setPage(next - 1);
              },
            }}
          />
        )}
      </Panel>
      {!selected ? (
        <Panel>
          <StateBlock
            title="请选择一条报名"
            hint="选中后可查看费用分列与操作轨迹；轨迹可按日期区间筛选并导出 CSV。"
          />
        </Panel>
      ) : (
        <>
          <Panel
            ariaLabel="费用明细"
            head={
              <Typography.Text strong>
                费用明细 · {selected.enrollmentNo ?? selected.id}
              </Typography.Text>
            }
            headEnd={
              <Space wrap>
                <Button size="small" onClick={() => void breakdown.refetch()}>
                  刷新
                </Button>
              </Space>
            }
          >
            {breakdown.error ? (
              <StateBlock
                title="费用明细加载失败"
                hint={breakdown.error.message}
                action={
                  <Button onClick={() => void breakdown.refetch()}>重试</Button>
                }
              />
            ) : breakdown.isPending || !breakdown.data ? (
              <LoadingBlock>正在汇总费用…</LoadingBlock>
            ) : (
              <Space direction="vertical" size={12} style={{ width: "100%" }}>
                <StatStrip
                  items={[
                    { label: "应收", value: breakdown.data.receivableAmount },
                    { label: "已收", value: breakdown.data.paidAmount },
                    {
                      label: "余额",
                      value: breakdown.data.balanceAmount,
                      detail: "应收 − 已收",
                    },
                  ]}
                />
                <Table
                  scroll={{ x: 780 }}
                  rowKey={(row) =>
                    `${row.courseName ?? ""}-${row.amount ?? ""}`
                  }
                  dataSource={breakdown.data.courses}
                  columns={courseColumns}
                  pagination={false}
                  size="small"
                  locale={{ emptyText: "没有课程明细" }}
                />
                {breakdown.data.serviceFees.length ? (
                  <Table
                    scroll={{ x: 520 }}
                    rowKey={(row) => `${row.name ?? ""}-${row.amount ?? ""}`}
                    dataSource={breakdown.data.serviceFees}
                    columns={feeColumns}
                    pagination={false}
                    size="small"
                  />
                ) : null}
                <Space wrap size={24}>
                  <Typography.Text>
                    课程合计 {breakdown.data.courseAmount ?? "—"}
                  </Typography.Text>
                  <Typography.Text>
                    服务费 {breakdown.data.serviceFeeAmount ?? "—"}
                  </Typography.Text>
                  <Typography.Text>
                    附加费 {breakdown.data.extraAmount ?? "—"}
                  </Typography.Text>
                  <Typography.Text>
                    优惠 {breakdown.data.discountAmount ?? "—"}
                  </Typography.Text>
                </Space>
                {breakdown.data.legacyMappingNote ? (
                  <Alert
                    type="info"
                    showIcon
                    title={breakdown.data.legacyMappingNote}
                  />
                ) : null}
              </Space>
            )}
          </Panel>
          <Panel
            ariaLabel="报名轨迹"
            head={<Typography.Text strong>报名轨迹</Typography.Text>}
            headEnd={
              <Space wrap>
                <Input
                  aria-label="轨迹起始日期"
                  type="date"
                  value={from}
                  onChange={(event) => setFrom(event.target.value)}
                />
                <Input
                  aria-label="轨迹截止日期"
                  type="date"
                  value={to}
                  onChange={(event) => setTo(event.target.value)}
                />
                <Button
                  disabled={invalidRange}
                  size="small"
                  onClick={() => void trace.refetch()}
                >
                  筛选
                </Button>
                <Button
                  disabled={invalidRange || trace.isFetching || !!trace.error}
                  size="small"
                  onClick={async () => {
                    const query = new URLSearchParams();
                    if (from) query.set("from", from);
                    if (to) query.set("to", to);
                    const ok = await downloadCsv(
                      `/api/enrollment/enrollments/${selected.id}/trace/export?${query.toString()}`,
                      `enrollment-trace-${selected.enrollmentNo ?? selected.id}.csv`,
                    );
                    if (ok) setMessage("已导出报名轨迹");
                  }}
                >
                  导出轨迹
                </Button>
              </Space>
            }
          >
            {invalidRange ? (
              <StateBlock title="结束日期不能早于开始日期" />
            ) : trace.error ? (
              <StateBlock
                title="轨迹加载失败"
                hint={trace.error.message}
                action={
                  <Button onClick={() => void trace.refetch()}>重试</Button>
                }
              />
            ) : trace.isPending || !trace.data ? (
              <LoadingBlock>正在汇总轨迹…</LoadingBlock>
            ) : trace.data.events.length === 0 ? (
              <StateBlock
                title="该区间没有轨迹"
                hint="换一个日期区间，或确认这条报名是否已产生审核、收款等操作。"
              />
            ) : (
              <Table
                scroll={{ x: 850 }}
                rowKey={(row, index) =>
                  `${row.happenedAt}-${row.action ?? ""}-${index}`
                }
                dataSource={trace.data.events}
                pagination={false}
                size="small"
                columns={[
                  {
                    title: "时间",
                    dataIndex: "happenedAt",
                    width: 180,
                    render: (value: string) =>
                      toLocalInput(value).replace("T", " "),
                  },
                  {
                    title: "分类",
                    dataIndex: "category",
                    width: 110,
                    render: (value?: string) => (
                      <StatusTag tone="neutral">
                        {CATEGORY_LABEL[value ?? ""] ?? value ?? "其他"}
                      </StatusTag>
                    ),
                  },
                  { title: "事项", dataIndex: "label", width: 200 },
                  { title: "明细", dataIndex: "detail" },
                  { title: "操作人", dataIndex: "actor", width: 160 },
                ]}
              />
            )}
          </Panel>
        </>
      )}
    </Page>
  );
}
