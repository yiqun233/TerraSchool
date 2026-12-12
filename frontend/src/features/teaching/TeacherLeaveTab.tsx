import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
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
  DATE_PATTERN,
  LEAVE_STATUS_OPTIONS,
  LEAVE_TYPE_OPTIONS,
  TIME_PATTERN,
  addDaysIso,
  decideLeave,
  labelOf,
  leaveBalance,
  listEntitlements,
  listLeaves,
  listTeachers,
  problemMessage,
  setEntitlement,
  submitLeave,
  todayIso,
  type LeaveView,
} from "./teacherLeaveClient";

const STATUS_COLOR: Record<string, string> = {
  PENDING: "gold",
  APPROVED: "green",
  REJECTED: "red",
  CANCELLED: "default",
};

function leaveSpan(row: LeaveView) {
  const days =
    row.startsOn === row.endsOn
      ? row.startsOn
      : row.startsOn + " 至 " + row.endsOn;
  return row.startsAt && row.endsAt
    ? days + " " + row.startsAt + "-" + row.endsAt
    : days;
}

/** 一次待重试的休假提交：结果未确定时必须原样复用请求号与内容。 */
type LeaveAttempt = { requestId: string; body: Record<string, unknown> };

type DecisionState = {
  leave: LeaveView;
  decision: "APPROVED" | "REJECTED" | "CANCELLED";
  requestId: string;
};

/**
 * 教师休假：登记申请、教务审批、年度额度与余额。
 *
 * 审批通过时按天写入教师不可用时间，自动参与排课校验；撤销时逐条软撤销占用。
 * 提交结果未确定（网络中断或 5xx）时保留原请求号，只能原样重试。
 */
export function TeacherLeaveTab({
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
  const [status, setStatus] = useState<string>();
  const [teacherId, setTeacherId] = useState<string>();
  const [from, setFrom] = useState(() => todayIso());
  const [to, setTo] = useState(() => addDaysIso(todayIso(), 60));
  const [busy, setBusy] = useState(false);
  const [attempt, setAttempt] = useState<LeaveAttempt | null>(null);
  const [decision, setDecision] = useState<DecisionState | null>(null);
  const [decisionNote, setDecisionNote] = useState("");
  const [balanceTeacher, setBalanceTeacher] = useState<string>();
  const [balanceYear, setBalanceYear] = useState(() =>
    new Date().getFullYear(),
  );
  const [form] = Form.useForm();
  const [entitlementForm] = Form.useForm();

  const teachers = useQuery({
    queryKey: ["teaching-teachers", schoolId],
    queryFn: async () => listTeachers(schoolId),
    enabled: canMaintain,
    retry: false,
  });
  const teacherRows = teachers.data ?? [];
  const teacherOptions = teacherRows.map((item) => ({
    value: item.id,
    label: item.name,
  }));
  const balanceTeacherId = balanceTeacher ?? teacherRows[0]?.id;

  const leaves = useQuery({
    queryKey: ["teacher-leaves", schoolId, from, to, status, teacherId],
    queryFn: async () => listLeaves(schoolId, from, to, status, teacherId),
    retry: false,
  });

  const balance = useQuery({
    queryKey: [
      "teacher-leave-balance",
      schoolId,
      balanceTeacherId,
      balanceYear,
    ],
    // 教务按所选教师查余额；教师本人不带 teacherId，由服务端按登录账号解析。
    enabled: canMaintain ? Boolean(balanceTeacherId) : true,
    queryFn: async () =>
      leaveBalance(
        schoolId,
        canMaintain ? balanceTeacherId : undefined,
        balanceYear,
      ),
    retry: false,
  });

  const entitlements = useQuery({
    queryKey: [
      "teacher-leave-entitlements",
      schoolId,
      balanceYear,
      balanceTeacherId,
    ],
    enabled: canMaintain && Boolean(balanceTeacherId),
    queryFn: async () =>
      listEntitlements(schoolId, balanceYear, balanceTeacherId),
    retry: false,
  });

  useEffect(() => {
    if (leaves.error instanceof SessionExpired) onUnauthorized();
  }, [leaves.error, onUnauthorized]);

  function refresh() {
    void queryClient.invalidateQueries({ queryKey: ["teacher-leaves"] });
    void queryClient.invalidateQueries({ queryKey: ["teacher-leave-balance"] });
    void queryClient.invalidateQueries({
      queryKey: ["teacher-leave-entitlements"],
    });
  }

  function rangeProblem(start: string, end: string) {
    if (!DATE_PATTERN.test(start) || !DATE_PATTERN.test(end))
      return "日期格式应为 YYYY-MM-DD。";
    if (end < start) return "结束日期不能早于开始日期。";
    return "";
  }

  async function saveLeave(values: Record<string, unknown>) {
    const startsOn = String(values.startsOn ?? "").trim();
    const endsOn = String(values.endsOn ?? "").trim() || startsOn;
    const invalid = rangeProblem(startsOn, endsOn);
    if (invalid) {
      onError(invalid);
      return;
    }
    const halfDay = Boolean(values.halfDay);
    const startsAt = halfDay ? String(values.startsAt ?? "").trim() : "";
    const endsAt = halfDay ? String(values.endsAt ?? "").trim() : "";
    if (
      halfDay &&
      (!TIME_PATTERN.test(startsAt) || !TIME_PATTERN.test(endsAt))
    ) {
      onError("半天假的时间格式应为 HH:mm，例如 09:00。");
      return;
    }
    if (halfDay && startsOn !== endsOn) {
      onError("半天假必须是同一天；跨天休假请按整日登记。");
      return;
    }
    if (halfDay && startsAt >= endsAt) {
      onError("半天假的结束时间必须晚于开始时间。");
      return;
    }
    const body: Record<string, unknown> = attempt?.body ?? {
      schoolId,
      // 教师本人不带 teacherId，由服务端按登录账号取自己的档案。
      teacherId: canMaintain ? values.teacherId : undefined,
      leaveType: values.leaveType,
      startsOn,
      endsOn,
      startsAt: halfDay ? startsAt : null,
      endsAt: halfDay ? endsAt : null,
      reason: String(values.reason ?? "").trim(),
      requestId: newRequestId(),
    };
    setBusy(true);
    try {
      const created = await submitLeave(body);
      setAttempt(null);
      form.resetFields();
      onMessage("已提交 " + created.teacherName + " 的休假申请，等待审批");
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

  async function submitDecision() {
    if (!decision) return;
    setBusy(true);
    try {
      const updated = await decideLeave(
        decision.leave.id,
        decision.decision,
        decisionNote.trim(),
        decision.requestId,
      );
      onMessage(
        decision.decision === "APPROVED"
          ? "已批准，按天生成了教师不可用时间（" +
              updated.occupancyBlockIds.length +
              " 天）"
          : decision.decision === "REJECTED"
            ? "已驳回该休假申请"
            : "已撤销该休假，相关不可用时间已释放",
      );
      setDecision(null);
      setDecisionNote("");
      refresh();
    } catch (error) {
      onError(problemMessage(error));
    } finally {
      setBusy(false);
    }
  }

  async function saveEntitlement(values: Record<string, unknown>) {
    const body = {
      schoolId,
      teacherId: values.teacherId,
      leaveType: values.leaveType,
      leaveYear: Number(values.leaveYear),
      allottedDays: Number(values.allottedDays),
      note: String(values.note ?? "").trim() || null,
      requestId: newRequestId(),
    };
    setBusy(true);
    try {
      await setEntitlement(body);
      onMessage("已保存年度额度");
      entitlementForm.resetFields(["allottedDays", "note"]);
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
          placeholder="全部状态"
          style={{ width: 130 }}
          value={status}
          options={LEAVE_STATUS_OPTIONS}
          onChange={setStatus}
        />
        {canMaintain ? (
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
        ) : null}
        <Button
          onClick={() => void leaves.refetch()}
          loading={leaves.isFetching}
        >
          刷新
        </Button>
      </Space>
      {leaves.isError ? (
        <Alert
          type="error"
          showIcon
          title="无法读取休假申请"
          description={problemMessage(leaves.error)}
        />
      ) : null}
      <Table
        rowKey="id"
        size="small"
        loading={leaves.isPending}
        dataSource={leaves.data ?? []}
        pagination={false}
        locale={{ emptyText: "这段时间没有休假申请" }}
        columns={[
          { title: "教师", dataIndex: "teacherName" },
          {
            title: "类型",
            dataIndex: "leaveType",
            render: (value: string) => labelOf(LEAVE_TYPE_OPTIONS, value),
          },
          { title: "日期", render: (_, row) => leaveSpan(row) },
          { title: "原因", dataIndex: "reason" },
          {
            title: "状态",
            dataIndex: "status",
            render: (value: string) => (
              <Tag color={STATUS_COLOR[value] ?? "default"}>
                {labelOf(LEAVE_STATUS_OPTIONS, value)}
              </Tag>
            ),
          },
          {
            title: "审批说明",
            dataIndex: "decisionNote",
            render: (value?: string | null) => value || "—",
          },
          {
            title: "操作",
            key: "actions",
            render: (_, row) => {
              if (!canMaintain) return "—";
              if (row.status === "PENDING")
                return (
                  <Space wrap>
                    <Button
                      size="small"
                      type="primary"
                      onClick={() =>
                        setDecision({
                          leave: row,
                          decision: "APPROVED",
                          requestId: newRequestId(),
                        })
                      }
                    >
                      批准
                    </Button>
                    <Button
                      size="small"
                      danger
                      onClick={() =>
                        setDecision({
                          leave: row,
                          decision: "REJECTED",
                          requestId: newRequestId(),
                        })
                      }
                    >
                      驳回
                    </Button>
                  </Space>
                );
              if (row.status === "APPROVED")
                return (
                  <Popconfirm
                    title="撤销这条已批准的休假？"
                    description="撤销后按天生成的不可用时间会一并释放，排课不再被阻断。"
                    okText="撤销休假"
                    cancelText="返回"
                    onConfirm={() =>
                      setDecision({
                        leave: row,
                        decision: "CANCELLED",
                        requestId: newRequestId(),
                      })
                    }
                  >
                    <Button size="small" danger>
                      撤销
                    </Button>
                  </Popconfirm>
                );
              return "—";
            },
          },
        ]}
      />
      <Typography.Title level={5}>
        {canMaintain ? "登记休假" : "登记我的休假"}
      </Typography.Title>
      {canMaintain ? null : (
        <Typography.Text type="secondary">
          只能登记自己的休假；代其他教师登记请由教务操作。
        </Typography.Text>
      )}
      <Form
        form={form}
        layout="inline"
        onFinish={(values) => void saveLeave(values)}
      >
        {canMaintain ? (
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
        ) : null}
        <Form.Item
          name="leaveType"
          rules={[{ required: true, message: "请选择休假类型" }]}
        >
          <Select
            placeholder="类型"
            style={{ width: 110 }}
            options={LEAVE_TYPE_OPTIONS}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item
          name="startsOn"
          rules={[{ required: true, message: "请填写开始日期" }]}
        >
          <Input
            placeholder="开始日期"
            style={{ width: 130 }}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item name="endsOn">
          <Input
            placeholder="结束日期（默认同日）"
            style={{ width: 170 }}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item name="halfDay">
          <Select
            placeholder="整日/半天"
            style={{ width: 110 }}
            disabled={busy}
            options={[
              { value: false, label: "整日" },
              { value: true, label: "半天" },
            ]}
          />
        </Form.Item>
        <Form.Item name="startsAt">
          <Input
            placeholder="如 09:00"
            style={{ width: 100 }}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item name="endsAt">
          <Input
            placeholder="如 12:00"
            style={{ width: 100 }}
            disabled={busy}
          />
        </Form.Item>
        <Form.Item
          name="reason"
          rules={[{ required: true, message: "请填写原因" }]}
        >
          <Input
            placeholder="原因"
            maxLength={200}
            style={{ width: 200 }}
            disabled={busy}
          />
        </Form.Item>
        <Button type="primary" htmlType="submit" loading={busy} disabled={busy}>
          {attempt ? "原样重试" : "提交申请"}
        </Button>
      </Form>
      {attempt ? (
        <Alert
          type="warning"
          showIcon
          title="上一次提交结果未确定"
          description="已保留请求号与原始内容；点“原样重试”按同一份内容再次提交，避免重复登记。"
        />
      ) : null}
      <Typography.Title level={5}>
        {canMaintain ? "年度额度与余额" : "我的年度额度与余额"}
      </Typography.Title>
      <Space wrap>
        {canMaintain ? (
          <Select
            allowClear
            showSearch
            optionFilterProp="label"
            placeholder="选择教师查看余额"
            style={{ width: 180 }}
            value={balanceTeacherId}
            options={teacherOptions}
            onChange={setBalanceTeacher}
          />
        ) : null}
        <InputNumber
          min={2000}
          max={2100}
          value={balanceYear}
          onChange={(value) =>
            setBalanceYear(Number(value ?? new Date().getFullYear()))
          }
        />
      </Space>
      {balance.isError ? (
        <Alert
          type="error"
          showIcon
          title="无法读取休假余额"
          description={problemMessage(balance.error)}
        />
      ) : null}
      <Table
        rowKey="leaveType"
        size="small"
        loading={balance.isPending}
        dataSource={balance.data?.rows ?? []}
        pagination={false}
        locale={{
          emptyText: canMaintain
            ? balanceTeacherId
              ? "该年度没有休假记录"
              : "请选择教师"
            : "该年度没有休假记录",
        }}
        columns={[
          {
            title: "类型",
            dataIndex: "leaveType",
            render: (value: string) => labelOf(LEAVE_TYPE_OPTIONS, value),
          },
          {
            title: "年度额度",
            dataIndex: "allottedDays",
            render: (_value: number | null, row) =>
              row.quotaMaintained
                ? String(row.allottedDays ?? 0) + " 天"
                : "未维护（不限）",
          },
          {
            title: "已批准",
            dataIndex: "approvedDays",
            render: (value: number) => String(value) + " 天",
          },
          {
            title: "待审批",
            dataIndex: "pendingDays",
            render: (value: number) => String(value) + " 天",
          },
          {
            title: "结余",
            dataIndex: "remainingDays",
            render: (value: number | null) =>
              value === null ? "—" : String(value) + " 天",
          },
        ]}
      />
      {canMaintain ? (
        <Form
          form={entitlementForm}
          layout="inline"
          initialValues={{ leaveYear: balanceYear }}
          onFinish={(values) => void saveEntitlement(values)}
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
            name="leaveType"
            rules={[{ required: true, message: "请选择类型" }]}
          >
            <Select
              placeholder="类型"
              style={{ width: 110 }}
              options={LEAVE_TYPE_OPTIONS}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item
            name="leaveYear"
            rules={[{ required: true, message: "请填写年度" }]}
          >
            <InputNumber
              min={2000}
              max={2100}
              placeholder="年度"
              style={{ width: 100 }}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item
            name="allottedDays"
            rules={[{ required: true, message: "请填写额度天数" }]}
          >
            <InputNumber
              min={0}
              max={366}
              step={0.5}
              placeholder="额度天数"
              style={{ width: 120 }}
              disabled={busy}
            />
          </Form.Item>
          <Form.Item name="note">
            <Input
              placeholder="说明"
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
            保存额度
          </Button>
        </Form>
      ) : null}
      {canMaintain ? (
        <Table
          rowKey="id"
          size="small"
          loading={entitlements.isPending}
          dataSource={entitlements.data ?? []}
          pagination={false}
          locale={{ emptyText: "尚未维护年度额度" }}
          columns={[
            { title: "教师", dataIndex: "teacherName" },
            { title: "年度", dataIndex: "leaveYear" },
            {
              title: "类型",
              dataIndex: "leaveType",
              render: (value: string) => labelOf(LEAVE_TYPE_OPTIONS, value),
            },
            { title: "额度（天）", dataIndex: "allottedDays" },
            {
              title: "说明",
              dataIndex: "note",
              render: (value?: string | null) => value || "—",
            },
          ]}
        />
      ) : null}
      <Modal
        title="处理休假申请"
        open={Boolean(decision)}
        okText={decision?.decision === "APPROVED" ? "确认批准" : "确认"}
        cancelText="返回"
        confirmLoading={busy}
        onOk={() => void submitDecision()}
        onCancel={() => {
          setDecision(null);
          setDecisionNote("");
        }}
      >
        {decision ? (
          <Space orientation="vertical" style={{ width: "100%" }}>
            <Typography.Paragraph style={{ marginBottom: 0 }}>
              {decision.leave.teacherName} ·{" "}
              {labelOf(LEAVE_TYPE_OPTIONS, decision.leave.leaveType)} ·{" "}
              {leaveSpan(decision.leave)}
            </Typography.Paragraph>
            <Typography.Text type="secondary">
              原因：{decision.leave.reason}
            </Typography.Text>
            <Input.TextArea
              rows={3}
              maxLength={200}
              placeholder="审批说明（可留空）"
              value={decisionNote}
              onChange={(event) => setDecisionNote(event.target.value)}
            />
          </Space>
        ) : null}
      </Modal>
    </Space>
  );
}
