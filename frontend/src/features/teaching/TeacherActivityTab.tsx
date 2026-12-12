import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Popconfirm,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { SessionExpired } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  ACTIVITY_TYPE_OPTIONS,
  DATE_PATTERN,
  TIME_PATTERN,
  addDaysIso,
  cancelActivity,
  labelOf,
  listActivities,
  listTeachers,
  payrollReport,
  problemMessage,
  recordActivity,
  todayIso,
  type ActivityView,
} from "./teacherLeaveClient";

const PAY_MODE_OPTIONS = [
  { value: "HOURLY", label: "按小时" },
  { value: "FLAT", label: "固定金额" },
];

const COUNTS_OPTIONS = [
  { value: true, label: "计入有效课时" },
  { value: false, label: "不计入" },
];

/** 一次待重试的活动登记：结果未确定时必须原样复用请求号与内容。 */
type ActivityAttempt = { requestId: string; body: Record<string, unknown> };

function timeSpan(row: ActivityView) {
  return row.startsAt + "-" + row.endsAt;
}

/**
 * 教师活动与非教务课时：登记占用（阻止排课）并计算酬劳，同时汇总教师酬劳报表。
 *
 * 登记即写入教师不可用时间；撤销时软撤销该占用并从报表剔除。有效课时只看
 * countsAsTeaching，与酬劳方式无关。
 */
export function TeacherActivityTab({
  schoolId,
  canMaintain,
  onError,
  onMessage,
  onUnauthorized,
}: {
  schoolId: string;
  canMaintain: boolean;
  onError: (message: string) => void;
  onMessage: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [from, setFrom] = useState(() => todayIso());
  const [to, setTo] = useState(() => addDaysIso(todayIso(), 30));
  const [teacherId, setTeacherId] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [attempt, setAttempt] = useState<ActivityAttempt | null>(null);
  const [form] = Form.useForm();
  const payMode = Form.useWatch("payMode", form) ?? "HOURLY";

  const teachers = useQuery({
    queryKey: ["teaching-teachers", schoolId],
    queryFn: async () => listTeachers(schoolId),
    retry: false,
  });
  const teacherOptions = (teachers.data ?? []).map((item) => ({
    value: item.id,
    label: item.name,
  }));

  const activities = useQuery({
    queryKey: ["teacher-activities", schoolId, from, to, teacherId],
    queryFn: async () => listActivities(schoolId, from, to, teacherId),
    retry: false,
  });

  const payroll = useQuery({
    queryKey: ["teacher-payroll", schoolId, from, to],
    queryFn: async () => payrollReport(schoolId, from, to),
    retry: false,
  });

  useEffect(() => {
    if (activities.error instanceof SessionExpired) onUnauthorized();
  }, [activities.error, onUnauthorized]);

  function refresh() {
    void queryClient.invalidateQueries({ queryKey: ["teacher-activities"] });
    void queryClient.invalidateQueries({ queryKey: ["teacher-payroll"] });
  }

  async function saveActivity(values: Record<string, unknown>) {
    const activityDate = String(values.activityDate ?? "").trim();
    const startsAt = String(values.startsAt ?? "").trim();
    const endsAt = String(values.endsAt ?? "").trim();
    if (!DATE_PATTERN.test(activityDate)) {
      onError("活动日期格式应为 YYYY-MM-DD。");
      return;
    }
    if (!TIME_PATTERN.test(startsAt) || !TIME_PATTERN.test(endsAt)) {
      onError("活动时间格式应为 HH:mm，例如 14:00。");
      return;
    }
    if (endsAt <= startsAt) {
      onError("活动结束时间必须晚于开始时间。");
      return;
    }
    const mode = String(values.payMode ?? "HOURLY");
    const body: Record<string, unknown> = attempt?.body ?? {
      schoolId,
      teacherId: values.teacherId,
      activityType: values.activityType,
      title: String(values.title ?? "").trim(),
      activityDate,
      startsAt,
      endsAt,
      countsAsTeaching: Boolean(values.countsAsTeaching),
      payMode: mode,
      hourlyRate: mode === "HOURLY" ? Number(values.hourlyRate) : null,
      flatAmount: mode === "FLAT" ? Number(values.flatAmount) : null,
      note: String(values.note ?? "").trim() || null,
      requestId: newRequestId(),
    };
    setBusy(true);
    try {
      const created = await recordActivity(body);
      setAttempt(null);
      form.resetFields();
      onMessage(
        "已登记活动：" + created.title + "，酬劳 " + created.payAmount + " 元",
      );
      refresh();
    } catch (error) {
      // 4xx 是确定失败，可以放弃原请求号；网络中断与 5xx 结果未知，必须原样重试。
      const status =
        error instanceof Error && "status" in error
          ? Number((error as { status: number }).status)
          : 0;
      if (status > 0 && status < 500) setAttempt(null);
      else setAttempt({ requestId: String(body.requestId), body });
      onError(problemMessage(error));
    } finally {
      setBusy(false);
    }
  }

  async function removeActivity(row: ActivityView) {
    setBusy(true);
    try {
      await cancelActivity(row.id);
      onMessage("已撤销活动，相关不可用时间已释放");
      refresh();
    } catch (error) {
      onError(problemMessage(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Space orientation="vertical" size="middle" style={{ width: "100%" }}>
      <Space wrap>
        <Input
          value={from}
          style={{ width: 130 }}
          placeholder="开始日期"
          onChange={(event) => setFrom(event.target.value)}
        />
        <Input
          value={to}
          style={{ width: 130 }}
          placeholder="结束日期"
          onChange={(event) => setTo(event.target.value)}
        />
        <Select
          allowClear
          showSearch
          optionFilterProp="label"
          placeholder="全部教师"
          style={{ width: 160 }}
          value={teacherId}
          options={teacherOptions}
          onChange={setTeacherId}
        />
        <Button
          onClick={() => void activities.refetch()}
          loading={activities.isFetching}
        >
          刷新
        </Button>
      </Space>
      {activities.isError ? (
        <Alert
          type="error"
          showIcon
          title="无法读取教师活动"
          description={problemMessage(activities.error)}
        />
      ) : null}
      <Table
        rowKey="id"
        size="small"
        loading={activities.isPending}
        dataSource={activities.data ?? []}
        pagination={false}
        locale={{ emptyText: "这段时间没有教师活动" }}
        columns={[
          { title: "日期", dataIndex: "activityDate" },
          { title: "教师", dataIndex: "teacherName" },
          {
            title: "类型",
            dataIndex: "activityType",
            render: (value: string) => labelOf(ACTIVITY_TYPE_OPTIONS, value),
          },
          { title: "名称", dataIndex: "title" },
          { title: "时间", render: (_, row) => timeSpan(row) },
          {
            title: "课时",
            dataIndex: "hours",
            render: (value: number, row) =>
              row.countsAsTeaching ? String(value) + " 小时" : "不计入",
          },
          {
            title: "酬劳",
            dataIndex: "payAmount",
            render: (value: number, row) =>
              String(value) +
              " 元（" +
              (row.payMode === "HOURLY"
                ? String(row.hourlyRate ?? 0) + " 元/小时"
                : "固定额") +
              "）",
          },
          {
            title: "状态",
            dataIndex: "status",
            render: (value: string) => (
              <Tag color={value === "RECORDED" ? "blue" : "default"}>
                {value === "RECORDED" ? "已登记" : "已撤销"}
              </Tag>
            ),
          },
          {
            title: "操作",
            key: "actions",
            render: (_, row) =>
              canMaintain && row.status === "RECORDED" ? (
                <Popconfirm
                  title="撤销这条活动？"
                  description="撤销后该时段不再阻止排课，报表也不再统计这笔酬劳。"
                  okText="撤销活动"
                  cancelText="返回"
                  onConfirm={() => void removeActivity(row)}
                >
                  <Button size="small" danger disabled={busy}>
                    撤销
                  </Button>
                </Popconfirm>
              ) : (
                "—"
              ),
          },
        ]}
      />
      {canMaintain ? (
        <>
          <Typography.Title level={5}>登记活动或非教务课时</Typography.Title>
          <Form
            form={form}
            layout="inline"
            onFinish={(values) => void saveActivity(values)}
          >
            <Form.Item
              name="teacherId"
              rules={[{ required: true, message: "请选择教师" }]}
            >
              <Select
                showSearch
                optionFilterProp="label"
                placeholder="教师"
                style={{ width: 150 }}
                options={teacherOptions}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item
              name="activityType"
              rules={[{ required: true, message: "请选择活动类型" }]}
            >
              <Select
                placeholder="类型"
                style={{ width: 110 }}
                options={ACTIVITY_TYPE_OPTIONS}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item
              name="title"
              rules={[{ required: true, message: "请填写活动名称" }]}
            >
              <Input
                placeholder="活动名称"
                maxLength={100}
                style={{ width: 180 }}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item
              name="activityDate"
              rules={[{ required: true, message: "请填写活动日期" }]}
            >
              <Input
                placeholder="日期"
                style={{ width: 130 }}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item
              name="startsAt"
              rules={[{ required: true, message: "请填写开始时间" }]}
            >
              <Input
                placeholder="开始 HH:mm"
                style={{ width: 120 }}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item
              name="endsAt"
              rules={[{ required: true, message: "请填写结束时间" }]}
            >
              <Input
                placeholder="结束 HH:mm"
                style={{ width: 120 }}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item name="countsAsTeaching">
              <Select
                placeholder="有效课时"
                style={{ width: 150 }}
                options={COUNTS_OPTIONS}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item
              name="payMode"
              rules={[{ required: true, message: "请选择酬劳方式" }]}
            >
              <Select
                placeholder="酬劳方式"
                style={{ width: 120 }}
                options={PAY_MODE_OPTIONS}
                disabled={busy}
              />
            </Form.Item>
            {payMode === "HOURLY" ? (
              <Form.Item
                name="hourlyRate"
                rules={[{ required: true, message: "请填写小时酬劳" }]}
              >
                <InputNumber
                  min={0}
                  max={99999999}
                  step={10}
                  placeholder="元/小时"
                  style={{ width: 130 }}
                  disabled={busy}
                />
              </Form.Item>
            ) : (
              <Form.Item
                name="flatAmount"
                rules={[{ required: true, message: "请填写固定酬劳" }]}
              >
                <InputNumber
                  min={0}
                  max={99999999}
                  step={50}
                  placeholder="固定金额"
                  style={{ width: 130 }}
                  disabled={busy}
                />
              </Form.Item>
            )}
            <Form.Item name="note">
              <Input
                placeholder="备注"
                maxLength={200}
                style={{ width: 160 }}
                disabled={busy}
              />
            </Form.Item>
            <Button
              type="primary"
              htmlType="submit"
              loading={busy}
              disabled={busy}
            >
              {attempt ? "原样重试" : "登记活动"}
            </Button>
          </Form>
          {attempt ? (
            <Alert
              type="warning"
              showIcon
              title="上一次登记结果未确定"
              description="已保留请求号与原始内容；点“原样重试”按同一份内容再次提交，避免重复计酬。"
            />
          ) : null}
        </>
      ) : null}
      <Typography.Title level={5}>教师酬劳与有效课时汇总</Typography.Title>
      {payroll.isError ? (
        <Alert
          type="error"
          showIcon
          title="无法读取酬劳报表"
          description={problemMessage(payroll.error)}
        />
      ) : null}
      <Table
        rowKey="teacherId"
        size="small"
        loading={payroll.isPending}
        dataSource={payroll.data?.rows ?? []}
        pagination={false}
        locale={{ emptyText: "这段时间没有可汇总的教师活动或休假" }}
        columns={[
          { title: "教师", dataIndex: "teacherName" },
          { title: "活动数", dataIndex: "activityCount" },
          {
            title: "有效课时（小时）",
            dataIndex: "teachingHours",
            render: (value: number) => String(value),
          },
          {
            title: "休假天数",
            dataIndex: "leaveDays",
            render: (value: number) => String(value) + " 天",
          },
          {
            title: "酬劳合计（元）",
            dataIndex: "payTotal",
            render: (value: number) => String(value),
          },
        ]}
      />
      <Typography.Text type="secondary">
        {payroll.data
          ? "合计酬劳 " +
            String(payroll.data.totalPay) +
            " 元，有效课时 " +
            String(payroll.data.totalTeachingHours) +
            " 小时（" +
            payroll.data.from +
            " 至 " +
            payroll.data.to +
            "）"
          : ""}
      </Typography.Text>
    </Space>
  );
}
