import { QueryContent } from "../../shared/ui/Page";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  InputNumber,
  Modal,
  Segmented,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import type { TableColumnsType } from "antd";
import { api, SessionExpired } from "../../shared/http";
import { Panel } from "../../shared/ui/Page";
import {
  getJson,
  postJson,
  requestId,
  type GroupImpactPreview,
  type GroupMemberImpact,
  type GroupPaymentView,
  type RecordGroupPaymentCommand,
} from "./financeReportApi";
import type { components } from "../../shared/generated/api";

type ClassView = components["schemas"]["ClassView"];

const METHODS = [
  { value: "CASH", label: "现金" },
  { value: "BANK", label: "银行转账" },
  { value: "OTHER", label: "其他" },
] as const;

const ALLOCATION_METHODS = [
  { value: "HEADCOUNT", label: "按人数" },
  { value: "HOURS", label: "按课时" },
] as const;

function today() {
  const now = new Date();
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const day = String(now.getDate()).padStart(2, "0");
  return now.getFullYear() + "-" + month + "-" + day;
}

/**
 * 团体培训付款登记与分摊。
 * 登记只记录付款事实与分摊明细；分摊合计恒等于付款金额，尾差落在最后一名成员。
 * 成员变动后不自动改账，由财务手工触发重算，并先看影响预览。
 */
export function GroupTrainingPanel({
  schoolId,
  canMaintain,
  onUnauthorized,
}: {
  schoolId: string;
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [classId, setClassId] = useState<string>();
  const [error, setError] = useState("");
  const [recordOpen, setRecordOpen] = useState(false);
  const [reallocateOf, setReallocateOf] = useState<GroupPaymentView>();
  const [impactOf, setImpactOf] = useState<GroupPaymentView>();
  const [paymentsOf, setPaymentsOf] = useState<GroupPaymentView>();
  const [form, setForm] = useState<RecordGroupPaymentCommand>({
    requestId: requestId(),
    payerName: "",
    amount: "",
    method: "BANK",
    occurredOn: today(),
    allocationMethod: "HEADCOUNT",
  });
  const [reallocateMethod, setReallocateMethod] = useState<string>("HEADCOUNT");

  const classes = useQuery({
    queryKey: ["group-training-classes", schoolId],
    enabled: !!schoolId,
    queryFn: async ({ signal }): Promise<ClassView[]> => {
      const { data, response } = await api.GET("/api/teaching/classes", {
        params: { query: { schoolId }, signal },
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取班级列表");
      return data;
    },
  });

  const current =
    classId ??
    classes.data?.find((item) => item.groupTraining)?.id ??
    classes.data?.[0]?.id;

  const payments = useQuery({
    queryKey: ["group-payments", current],
    enabled: !!current,
    queryFn: async () => {
      try {
        return await getJson<GroupPaymentView[]>(
          "/api/enrollment/classes/" +
            encodeURIComponent(current!) +
            "/group-payments",
        );
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const impact = useQuery({
    queryKey: ["group-impact", impactOf?.id, reallocateMethod],
    enabled: !!impactOf,
    queryFn: async () => {
      try {
        return await getJson<GroupImpactPreview>(
          "/api/enrollment/group-payments/" +
            encodeURIComponent(impactOf!.id) +
            "/impact?method=" +
            reallocateMethod,
        );
      } catch (error) {
        if (error instanceof SessionExpired) onUnauthorized();
        throw error;
      }
    },
  });

  const invalidate = () => {
    void queryClient.invalidateQueries({ queryKey: ["group-payments"] });
    void queryClient.invalidateQueries({ queryKey: ["group-impact"] });
  };

  const record = useMutation({
    mutationFn: async () =>
      postJson<GroupPaymentView>(
        "/api/enrollment/classes/" +
          encodeURIComponent(current!) +
          "/group-payments",
        form,
      ),
    onSuccess: () => {
      setRecordOpen(false);
      setError("");
      setForm({
        requestId: requestId(),
        payerName: "",
        amount: "",
        method: "BANK",
        occurredOn: today(),
        allocationMethod: "HEADCOUNT",
      });
      invalidate();
    },
    onError: (failure: Error) => setError(failure.message),
  });

  const reallocate = useMutation({
    mutationFn: async () =>
      postJson<GroupPaymentView>(
        "/api/enrollment/group-payments/" +
          encodeURIComponent(reallocateOf!.id) +
          "/reallocate",
        { requestId: requestId(), allocationMethod: reallocateMethod },
      ),
    onSuccess: () => {
      setReallocateOf(undefined);
      setError("");
      invalidate();
    },
    onError: (failure: Error) => setError(failure.message),
  });

  const paymentColumns: TableColumnsType<GroupPaymentView> = [
    { title: "付款方", dataIndex: "payerName" },
    { title: "发生日期", dataIndex: "occurredOn", width: 108 },
    {
      title: "方式",
      dataIndex: "methodLabel",
      width: 92,
    },
    {
      title: "金额",
      dataIndex: "amount",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "已分摊 / 未分摊",
      align: "right",
      className: "ts-numeric",
      render: (_: unknown, row: GroupPaymentView) =>
        row.allocatedAmount + " / " + row.unallocatedAmount,
    },
    { title: "成员数", dataIndex: "memberCount", align: "right", width: 76 },
    { title: "状态", dataIndex: "statusLabel", width: 84 },
    {
      title: "操作",
      width: 200,
      render: (_: unknown, row: GroupPaymentView) => (
        <Space size={8}>
          <Button size="small" onClick={() => setPaymentsOf(row)}>
            分摊明细
          </Button>
          <Button
            size="small"
            disabled={!canMaintain || row.status !== "CONFIRMED"}
            onClick={() => {
              setReallocateOf(row);
              setReallocateMethod(row.allocations[0]?.method ?? "HEADCOUNT");
            }}
          >
            重算分摊
          </Button>
          <Button
            size="small"
            onClick={() => {
              setImpactOf(row);
              setReallocateMethod(row.allocations[0]?.method ?? "HEADCOUNT");
            }}
          >
            影响预览
          </Button>
        </Space>
      ),
    },
  ];

  const memberColumns: TableColumnsType<GroupMemberImpact> = [
    {
      title: "学员",
      dataIndex: "studentName",
      render: (value: string, row: GroupMemberImpact) =>
        (value || row.enrollmentId.slice(0, 8)) +
        (row.newcomer ? "（新进）" : "") +
        (row.left ? "（已退出）" : ""),
    },
    {
      title: "权重",
      dataIndex: "weight",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "当前分摊",
      dataIndex: "currentAmount",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "按所选方式重算",
      dataIndex: "nextAmount",
      align: "right",
      className: "ts-numeric",
    },
    {
      title: "变化",
      dataIndex: "change",
      align: "right",
      className: "ts-numeric",
    },
  ];

  return (
    <Panel
      ariaLabel="团体培训付款"
      head="团体培训付款与分摊"
      headEnd={
        <Space wrap>
          <Select
            aria-label="班级"
            style={{ width: 220 }}
            value={current}
            loading={classes.isFetching}
            placeholder={classes.error ? "无法读取班级" : "选择班级"}
            options={(classes.data ?? []).map((item) => ({
              value: item.id,
              label:
                (item.name ?? "未命名班级") +
                (item.groupTraining ? "（团培）" : "（非团培，登记会被拒绝）"),
            }))}
            onChange={(value) => setClassId(value)}
          />
          <Button
            type="primary"
            disabled={
              !canMaintain ||
              !classes.isSuccess ||
              !classes.data.some((c) => c.id === current && c.groupTraining)
            }
            onClick={() => setRecordOpen(true)}
          >
            登记团培付款
          </Button>
        </Space>
      }
    >
      {classes.error ? (
        <Alert
          type="error"
          showIcon
          action={<Button onClick={() => void classes.refetch()}>重试</Button>}
          title={classes.error.message}
        />
      ) : null}
      {error ? <Alert type="error" showIcon title={error} /> : null}
      <QueryContent
        embedded
        errorTitle="团培付款加载失败"
        error={payments.error}
        loading={payments.isLoading}
        onRetry={() => void payments.refetch()}
        invalid={current ? undefined : "请选择班级查看团培付款"}
      >
        {" "}
        <Table<GroupPaymentView>
          rowKey={(row) => row.id}
          size="small"
          loading={payments.isFetching}
          dataSource={payments.data ?? []}
          pagination={{ pageSize: 20, showSizeChanger: false }}
          scroll={{ x: 1000 }}
          columns={paymentColumns}
          locale={{ emptyText: "该班级还没有团体培训付款" }}
        />
      </QueryContent>{" "}
      <Typography.Paragraph type="secondary">
        团体付款按人数或课时分摊到在班报名；同一笔收款不会在个人收款里重复计。成员退出或转入后分摊不会自动改变，需要手工重算。
      </Typography.Paragraph>
      <Modal
        open={recordOpen}
        title="登记团体培训付款"
        onCancel={() => setRecordOpen(false)}
        onOk={() => record.mutate()}
        okText="登记并分摊"
        confirmLoading={record.isPending}
        closable={!record.isPending}
        keyboard={!record.isPending}
        mask={{ closable: !record.isPending }}
        cancelButtonProps={{ disabled: record.isPending }}
        okButtonProps={{ disabled: !form.payerName || !form.amount }}
      >
        {error && <Alert type="error" title={error} />}
        <Space direction="vertical" size={12} style={{ width: "100%" }}>
          <div>
            <Typography.Text type="secondary">付款方名称</Typography.Text>
            <Input
              aria-label="付款方名称"
              value={form.payerName}
              placeholder="例如：某某单位"
              onChange={(event) =>
                setForm((value) => ({
                  ...value,
                  payerName: event.target.value,
                }))
              }
            />
          </div>
          <div>
            <Typography.Text type="secondary">付款金额</Typography.Text>
            <InputNumber
              aria-label="付款金额"
              style={{ width: "100%" }}
              min={0.01}
              precision={2}
              value={form.amount ? Number(form.amount) : undefined}
              onChange={(value) =>
                setForm((formValue) => ({
                  ...formValue,
                  amount: value == null ? "" : value.toFixed(2),
                }))
              }
            />
          </div>
          <div>
            <Typography.Text type="secondary">收款方式</Typography.Text>
            <Select
              aria-label="收款方式"
              style={{ width: "100%" }}
              value={form.method}
              options={METHODS.map((item) => ({
                value: item.value,
                label: item.label,
              }))}
              onChange={(value) =>
                setForm((formValue) => ({ ...formValue, method: value }))
              }
            />
          </div>
          <div>
            <Typography.Text type="secondary">发生日期</Typography.Text>
            <Input
              aria-label="发生日期"
              type="date"
              value={form.occurredOn}
              onChange={(event) =>
                setForm((formValue) => ({
                  ...formValue,
                  occurredOn: event.target.value,
                }))
              }
            />
          </div>
          <div>
            <Typography.Text type="secondary">
              关联个人收款（可选）
            </Typography.Text>
            <Input
              aria-label="关联收款编号"
              value={form.receiptId ?? ""}
              placeholder="填写已登记的个人收款编号，该笔收款将不再计入个人收入"
              onChange={(event) =>
                setForm((formValue) => ({
                  ...formValue,
                  receiptId: event.target.value || undefined,
                }))
              }
            />
          </div>
          <div>
            <Typography.Text type="secondary">分摊方式</Typography.Text>
            <Segmented
              block
              value={form.allocationMethod}
              options={ALLOCATION_METHODS.map((item) => ({
                value: item.value,
                label: item.label,
              }))}
              onChange={(value) =>
                setForm((formValue) => ({
                  ...formValue,
                  allocationMethod: value as string,
                }))
              }
            />
          </div>
        </Space>
      </Modal>
      <Modal
        open={!!reallocateOf}
        title="重算分摊"
        onCancel={() => setReallocateOf(undefined)}
        onOk={() => reallocate.mutate()}
        okText="确认重算"
        confirmLoading={reallocate.isPending}
        closable={!reallocate.isPending}
        keyboard={!reallocate.isPending}
        mask={{ closable: !reallocate.isPending }}
        cancelButtonProps={{ disabled: reallocate.isPending }}
      >
        {error && <Alert type="error" title={error} />}
        <Space direction="vertical" size={12} style={{ width: "100%" }}>
          <Typography.Text type="secondary">
            {"重算会用当前在班成员替换原分摊；同一笔分摊不会重复计收入。"}
          </Typography.Text>
          <Segmented
            block
            value={reallocateMethod}
            options={ALLOCATION_METHODS.map((item) => ({
              value: item.value,
              label: item.label,
            }))}
            onChange={(value) => setReallocateMethod(value as string)}
          />
          <Table<GroupMemberImpact>
            rowKey={(row) => row.enrollmentId}
            size="small"
            loading={impact.isFetching}
            pagination={false}
            dataSource={impact.data?.members ?? []}
            columns={memberColumns}
            scroll={{ x: 560 }}
          />
        </Space>
      </Modal>
      <Modal
        open={!!impactOf}
        title="成员变动影响预览"
        onCancel={() => setImpactOf(undefined)}
        footer={<Button onClick={() => setImpactOf(undefined)}>关闭</Button>}
        width={720}
      >
        <Space direction="vertical" size={12} style={{ width: "100%" }}>
          <Typography.Text type="secondary">
            {"只做预览，不写账；确认后再用「重算分摊」落账。"}
          </Typography.Text>
          <Segmented
            block
            value={reallocateMethod}
            options={ALLOCATION_METHODS.map((item) => ({
              value: item.value,
              label: item.label,
            }))}
            onChange={(value) => setReallocateMethod(value as string)}
          />
          <Table<GroupMemberImpact>
            rowKey={(row) => row.enrollmentId}
            size="small"
            loading={impact.isFetching}
            pagination={false}
            dataSource={impact.data?.members ?? []}
            columns={memberColumns}
            scroll={{ x: 560 }}
          />
        </Space>
      </Modal>
      <Modal
        open={!!paymentsOf}
        title="分摊明细"
        onCancel={() => setPaymentsOf(undefined)}
        footer={<Button onClick={() => setPaymentsOf(undefined)}>关闭</Button>}
        width={680}
      >
        <Table
          rowKey={(row) => row.id}
          size="small"
          pagination={false}
          dataSource={paymentsOf?.allocations ?? []}
          columns={[
            {
              title: "学员",
              dataIndex: "studentName",
              render: (value: string, row) =>
                value || row.enrollmentId.slice(0, 8),
            },
            { title: "方式", dataIndex: "methodLabel", width: 96 },
            {
              title: "分摊金额",
              dataIndex: "amount",
              align: "right",
              className: "ts-numeric",
            },
            { title: "分摊时间", dataIndex: "allocatedAt", width: 168 },
          ]}
        />
      </Modal>
    </Panel>
  );
}
