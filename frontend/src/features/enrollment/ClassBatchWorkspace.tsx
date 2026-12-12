import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { api, csrf, SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StateBlock,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";

interface BatchItemRow {
  classId: string;
  priceVersionId: string;
}

interface BatchEntry {
  classId: string;
  className?: string;
  curriculumId?: string;
  curriculumName?: string;
  enrollmentId: string;
  enrollmentNo?: string;
  amount?: string;
  status?: string;
}

interface BatchView {
  id: string;
  schoolId: string;
  studentId: string;
  studentName?: string;
  enrolledOn: string;
  items: BatchEntry[];
  createdAt: string;
}

interface BatchSummary {
  id: string;
  studentName?: string;
  enrolledOn: string;
  classCount: number;
  totalAmount?: string;
  createdAt: string;
}

interface BatchPage {
  items: BatchSummary[];
  page: number;
  size: number;
  hasMore: boolean;
}

interface CollectResult {
  enrollmentId: string;
  receiptId: string;
  allocationId?: string;
  amount: string;
  status: string;
}

const STATUS_LABEL: Record<string, string> = {
  PENDING_AUDIT: "待审核",
  ACTIVE: "已生效",
};

const PAGE_SIZE = 20;

async function postJson(path: string, body: unknown) {
  const token = await csrf();
  const response = await fetch(path, {
    method: "POST",
    credentials: "same-origin",
    headers: {
      "Content-Type": "application/json",
      [token.headerName ?? "X-CSRF-TOKEN"]: token.token ?? "",
    },
    body: JSON.stringify(body),
  });
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as {
      code?: string;
      detail?: string;
    } | null;
    throw new Error(problem?.detail || problem?.code || "操作失败，请重试");
  }
  return response.json();
}

/**
 * 按班独立报名：一次选多个班，每个班各自建一条报名、各自收款。
 *
 * 与报名页的“同一报名多产品”不同：这里不合并金额、不合并课时，审核与进班仍走原有流程。
 */
export function ClassBatchWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId] = useState<string>();
  const [studentId, setStudentId] = useState("");
  const [campusId, setCampusId] = useState("");
  const [consultantId, setConsultantId] = useState("");
  const [enrolledOn, setEnrolledOn] = useState(
    new Date().toISOString().slice(0, 10),
  );
  const [rows, setRows] = useState<BatchItemRow[]>([
    { classId: "", priceVersionId: "" },
    { classId: "", priceVersionId: "" },
  ]);
  const [page, setPage] = useState(0);
  const [created, setCreated] = useState<BatchView>();
  const [collecting, setCollecting] = useState<BatchView>();
  const [amounts, setAmounts] = useState<Record<string, string>>({});
  const [message, setMessage] = useState("");
  const queryClient = useQueryClient();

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

  const batches = useQuery({
    queryKey: ["class-batches", current, page],
    enabled: Boolean(current),
    queryFn: async ({ signal }): Promise<BatchPage> => {
      const response = await fetch(
        `/api/enrollment/class-batches?schoolId=${encodeURIComponent(current!)}&page=${page}&size=${PAGE_SIZE}`,
        { credentials: "same-origin", signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取按班报名批次");
      return (await response.json()) as BatchPage;
    },
  });

  const create = useMutation({
    mutationFn: async () => {
      const items = rows
        .filter((row) => row.classId.trim() && row.priceVersionId.trim())
        .map((row) => ({
          classId: row.classId.trim(),
          priceVersionId: row.priceVersionId.trim(),
          courses: [],
        }));
      if (!current) throw new Error("请选择学校");
      if (!studentId.trim()) throw new Error("请填写学员编号");
      if (items.length < 2) throw new Error("至少选择两个班");
      return (await postJson("/api/enrollment/class-batches", {
        requestId: newRequestId(),
        studentId: studentId.trim(),
        campusId: campusId.trim() || null,
        consultantId: consultantId.trim() || null,
        enrolledOn,
        items,
      })) as BatchView;
    },
    onSuccess: (data) => {
      setCreated(data);
      setMessage(
        `已生成 ${data.items.length} 条独立报名，可逐班收款或先去审核。`,
      );
      void queryClient.invalidateQueries({ queryKey: ["class-batches"] });
    },
    onError: (error: Error) => {
      if (error instanceof SessionExpired) onUnauthorized();
      setMessage(error.message);
    },
  });

  const collect = useMutation({
    mutationFn: async (batch: BatchView) => {
      const items = batch.items.map((item) => ({
        enrollmentId: item.enrollmentId,
        amount: amounts[item.enrollmentId] || item.amount || "0",
        method: "CASH",
        occurredOn: batch.enrolledOn,
        purpose: "TUITION",
        bankAccountId: null,
        bankReference: null,
        valueDate: null,
      }));
      return (await postJson(
        `/api/enrollment/class-batches/${batch.id}/collections`,
        { requestId: newRequestId(), items },
      )) as CollectResult[];
    },
    onSuccess: (data) => {
      setCollecting(undefined);
      setMessage(
        `已按班登记 ${data.length} 笔收款：` +
          data
            .map((item) =>
              item.status === "COLLECTED"
                ? `${item.amount} 已分配`
                : `${item.amount} 待审核后分配`,
            )
            .join("，"),
      );
      void queryClient.invalidateQueries({ queryKey: ["class-batches"] });
    },
    onError: (error: Error) => {
      if (error instanceof SessionExpired) onUnauthorized();
      setMessage(error.message);
    },
  });

  const openCollect = async (batchId: string) => {
    setMessage("");
    const response = await fetch(`/api/enrollment/class-batches/${batchId}`, {
      credentials: "same-origin",
    });
    if (response.status === 401) {
      onUnauthorized();
      return;
    }
    if (!response.ok) {
      setMessage("无法读取批次明细");
      return;
    }
    const view = (await response.json()) as BatchView;
    setCollecting(view);
    setAmounts(
      Object.fromEntries(
        view.items.map((item) => [item.enrollmentId, item.amount ?? "0"]),
      ),
    );
  };

  if (capabilities.isPending)
    return (
      <Page>
        <PageHeader title="按班报名" description="正在确认报名权限…" />
        <LoadingBlock>正在确认报名权限…</LoadingBlock>
      </Page>
    );
  if (capabilities.error)
    return (
      <Page>
        <PageHeader
          title="按班报名"
          description="一次选择多个班，逐班建立独立报名。"
        />
        <Panel>
          <StateBlock
            title="无法读取报名权限"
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
          title="按班报名"
          description="一次选择多个班，逐班建立独立报名。"
        />
        <Panel>
          <StateBlock
            title="当前范围内没有可报名学校"
            hint="请先建校并给账号分配可维护的学校范围。"
          />
        </Panel>
      </Page>
    );

  const columns: ColumnsType<BatchSummary> = [
    {
      title: "学员",
      dataIndex: "studentName",
      render: (v?: string) => v || "—",
    },
    { title: "报名日期", dataIndex: "enrolledOn" },
    { title: "班数", dataIndex: "classCount" },
    {
      title: "合计金额",
      dataIndex: "totalAmount",
      render: (v?: string) => v || "—",
    },
    { title: "创建时间", dataIndex: "createdAt" },
    {
      title: "操作",
      render: (_: unknown, row) => (
        <Button size="small" onClick={() => void openCollect(row.id)}>
          逐班收款
        </Button>
      ),
    },
  ];

  return (
    <Page>
      <PageHeader
        title="按班报名"
        description="一次选择多个班：每个班各自建一条报名并单独收费，金额与课时互不合并；审核与进班沿用原流程。"
        actions={
          <Button
            onClick={() => void batches.refetch()}
            loading={batches.isFetching}
          >
            刷新
          </Button>
        }
      />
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
            setCreated(undefined);
          }}
        />
      </Toolbar>
      <Panel head={<Typography.Text strong>新建按班报名批次</Typography.Text>}>
        <Space direction="vertical" size={12} style={{ width: "100%" }}>
          <Space wrap>
            <Input
              aria-label="学员编号"
              placeholder="学员编号（UUID）"
              style={{ width: 300 }}
              value={studentId}
              onChange={(event) => setStudentId(event.target.value)}
            />
            <Input
              aria-label="校区编号"
              placeholder="校区编号（可空，默认学员校区）"
              style={{ width: 260 }}
              value={campusId}
              onChange={(event) => setCampusId(event.target.value)}
            />
            <Input
              aria-label="顾问编号"
              placeholder="顾问账号编号（可空）"
              style={{ width: 220 }}
              value={consultantId}
              onChange={(event) => setConsultantId(event.target.value)}
            />
            <Input
              aria-label="报名日期"
              type="date"
              value={enrolledOn}
              onChange={(event) => setEnrolledOn(event.target.value)}
            />
          </Space>
          {rows.map((row, index) => (
            <Space key={index} wrap>
              <Input
                aria-label={`第 ${index + 1} 个班编号`}
                placeholder="班级编号（UUID）"
                style={{ width: 300 }}
                value={row.classId}
                onChange={(event) =>
                  setRows(
                    rows.map((item, position) =>
                      position === index
                        ? { ...item, classId: event.target.value }
                        : item,
                    ),
                  )
                }
              />
              <Input
                aria-label={`第 ${index + 1} 个价格版本`}
                placeholder="价格版本编号（UUID）"
                style={{ width: 300 }}
                value={row.priceVersionId}
                onChange={(event) =>
                  setRows(
                    rows.map((item, position) =>
                      position === index
                        ? { ...item, priceVersionId: event.target.value }
                        : item,
                    ),
                  )
                }
              />
              {rows.length > 2 ? (
                <Button
                  danger
                  size="small"
                  onClick={() =>
                    setRows(rows.filter((_, position) => position !== index))
                  }
                >
                  删除
                </Button>
              ) : null}
            </Space>
          ))}
          <Space>
            <Button
              size="small"
              disabled={rows.length >= 10}
              onClick={() =>
                setRows([...rows, { classId: "", priceVersionId: "" }])
              }
            >
              增加一个班
            </Button>
            <Button
              type="primary"
              loading={create.isPending}
              onClick={() => {
                setMessage("");
                create.mutate();
              }}
            >
              生成逐班报名
            </Button>
          </Space>
          {message ? <Alert type="info" showIcon title={message} /> : null}
          {created ? (
            <Table
              rowKey={(row) => row.enrollmentId}
              dataSource={created.items}
              pagination={false}
              size="small"
              columns={[
                { title: "班级", dataIndex: "className" },
                { title: "课程", dataIndex: "curriculumName" },
                { title: "报名编号", dataIndex: "enrollmentNo" },
                { title: "金额", dataIndex: "amount" },
                {
                  title: "状态",
                  dataIndex: "status",
                  render: (value?: string) => (
                    <StatusTag tone={value === "ACTIVE" ? "ok" : "warn"}>
                      {STATUS_LABEL[value ?? ""] ?? value ?? "—"}
                    </StatusTag>
                  ),
                },
              ]}
            />
          ) : null}
        </Space>
      </Panel>
      <Panel
        ariaLabel="按班报名批次"
        head={<Typography.Text strong>最近批次</Typography.Text>}
      >
        {batches.error ? (
          <StateBlock
            title="批次列表加载失败"
            hint={batches.error.message}
            action={
              <Button onClick={() => void batches.refetch()}>重试</Button>
            }
          />
        ) : (
          <Table
            rowKey={(row) => row.id}
            loading={batches.isPending}
            dataSource={batches.data?.items ?? []}
            columns={columns}
            locale={{ emptyText: "还没有按班报名批次" }}
            pagination={{
              current: page + 1,
              pageSize: PAGE_SIZE,
              total:
                (batches.data?.items.length ?? 0) +
                (batches.data?.hasMore ? 1 : 0),
              showSizeChanger: false,
              onChange: (next) => setPage(next - 1),
            }}
            size="middle"
          />
        )}
      </Panel>
      <Modal
        open={Boolean(collecting)}
        title="逐班收款"
        onCancel={() => setCollecting(undefined)}
        onOk={() => collecting && collect.mutate(collecting)}
        confirmLoading={collect.isPending}
        okText="确认收款"
        cancelText="取消"
        width={760}
      >
        <Space direction="vertical" size={8} style={{ width: "100%" }}>
          <Typography.Text type="secondary">
            每条报名单独一笔收款；报名未审核时只挂收款单，审核通过后再分配。
          </Typography.Text>
          {(collecting?.items ?? []).map((item) => (
            <Space key={item.enrollmentId} wrap>
              <Typography.Text style={{ width: 260 }}>
                {item.className} · {item.enrollmentNo}
              </Typography.Text>
              <InputNumber
                aria-label={`${item.className} 收款金额`}
                min={0}
                precision={2}
                value={Number(amounts[item.enrollmentId] ?? item.amount ?? 0)}
                onChange={(value) =>
                  setAmounts({
                    ...amounts,
                    [item.enrollmentId]: String(value ?? 0),
                  })
                }
              />
              <Typography.Text type="secondary">
                应缴 {item.amount ?? "—"}
              </Typography.Text>
            </Space>
          ))}
        </Space>
      </Modal>
    </Page>
  );
}
