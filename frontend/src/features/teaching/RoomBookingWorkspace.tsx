import { teachingRangeError } from "./roomBookingClient";
import { TeachingDates, FilterErrors } from "./TeachingFilters";
import { useSchoolId } from "../../app/school";
import { useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { ColumnsType } from "antd/es/table";
import {
  Alert,
  Button,
  Drawer,
  Form,
  Input,
  Popconfirm,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, downloadCsv } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { useSession } from "../../app/session";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StatStrip,
  StateBlock,
  Toolbar,
} from "../../shared/ui/Page";
import {
  BOOKING_STATUS_OPTIONS,
  DATE_PATTERN,
  TIME_PATTERN,
  addDaysIso,
  cancelRoomBooking,
  createRoomBooking,
  exportRoomBookingsUrl,
  labelOf,
  listDepartments,
  listRoomBookings,
  listRooms,
  problemMessage,
  spanDays,
  todayIso,
  weekdayLabel,
  type RoomBookingView,
} from "./roomBookingClient";

const STATUS_COLOR: Record<string, string> = {
  ACTIVE: "green",
  CANCELED: "default",
};

/** 一次结果未确定的登记提交：必须原样复用请求号与内容重试。 */
type BookingAttempt = { requestId: string; body: Record<string, unknown> };

function timeOfText(value?: string | null) {
  if (!value) return "—";
  return value.slice(0, 16).replace("T", " ");
}

function sameBody(
  left: Record<string, unknown>,
  right: Record<string, unknown>,
) {
  return JSON.stringify(left) === JSON.stringify(right);
}

/**
 * 教室预订：按日期段查看教室占用，登记与撤销预订，导出预订清单。
 *
 * 预订是独立于排课的行政占位，不接审批：登记即生效并立刻参与排课硬冲突，撤销即释放。
 * 登记按“请求号 + 完整指纹”幂等，结果未确定时只能原样重试。
 */
export function RoomBookingWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const { permissions } = useSession();
  const canMaintain = !!permissions?.grantedActions?.includes(
    "ROOM_BOOKING_MAINTAIN",
  );
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [from, setFrom] = useState(() => todayIso());
  const [to, setTo] = useState(() => addDaysIso(todayIso(), 30));
  const [roomId, setRoomId] = useState<string>();
  const [status, setStatus] = useState("ACTIVE");
  const [formError, setFormError] = useState("");
  const [notice, setNotice] = useState("");
  const [exporting, setExporting] = useState(false);
  const [saving, setSaving] = useState(false);
  const [creating, setCreating] = useState(false);
  const [attempt, setAttempt] = useState<BookingAttempt | null>(null);
  const [form] = Form.useForm();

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
  const current = schoolId ?? schools[0]?.id;

  const rooms = useQuery({
    queryKey: ["teaching-rooms", current],
    enabled: Boolean(current),
    retry: false,
    queryFn: async () => listRooms(current!),
  });
  const roomOptions = (rooms.data ?? []).map((room) => ({
    value: room.id,
    label: room.code ? `${room.name}（${room.code}）` : room.name,
  }));

  const departments = useQuery({
    queryKey: ["organization-departments", current],
    enabled: Boolean(current && canMaintain && creating),
    retry: false,
    queryFn: async () => listDepartments(current!),
  });
  const departmentOptions = (departments.data ?? []).map((item) => ({
    value: item.id,
    label: item.name,
  }));

  const rangeError = teachingRangeError(from, to);
  const bookings = useQuery({
    queryKey: ["room-bookings", current, from, to, roomId, status],
    enabled: Boolean(current && !rangeError),
    retry: false,
    queryFn: async () => listRoomBookings(current!, from, to, roomId, status),
  });
  const rows = useMemo(() => bookings.data ?? [], [bookings.data]);

  const days = useMemo(
    () => new Set(rows.map((row) => row.bookDate)).size,
    [rows],
  );
  const roomCount = useMemo(
    () => new Set(rows.map((row) => row.roomId)).size,
    [rows],
  );

  const span = spanDays(from, to);

  function reload() {
    void queryClient.invalidateQueries({ queryKey: ["room-bookings"] });
  }

  function search() {
    setFormError("");
    setNotice("");
    if (rangeError || !current) return;
    reload();
  }

  function openCreate() {
    if (!current) return;
    setNotice("");
    setFormError("");
    setAttempt(null);
    form.resetFields();
    form.setFieldsValue({
      roomId: roomId ?? roomOptions[0]?.value,
      bookDate: todayIso(),
      startsAt: "09:00",
      endsAt: "10:00",
    });
    setCreating(true);
  }

  async function submit() {
    if (!current) return;
    setFormError("");
    let values: Record<string, unknown>;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    const body: Record<string, unknown> = {
      schoolId: current,
      roomId: values.roomId,
      bookDate: values.bookDate,
      startsAt: values.startsAt,
      endsAt: values.endsAt,
      purpose: values.purpose,
      reservedBy: values.reservedBy,
      contact: values.contact || null,
      departmentId: values.departmentId || null,
      memo: values.memo || null,
      requestId: attempt?.requestId ?? newRequestId(),
    };
    if (attempt && !sameBody(attempt.body, body)) {
      setFormError(
        "上一次提交的结果未知。请按原内容重试，或先放弃上一次提交再重新填写。",
      );
      return;
    }
    setSaving(true);
    try {
      await createRoomBooking(body);
      setCreating(false);
      setAttempt(null);
      form.resetFields();
      setNotice("预订已登记，该教室该时段不再接受排课。");
      reload();
    } catch (error) {
      // 业务拒绝是确定的失败：换新请求号，允许修正后重新提交。
      if (error instanceof Error && "code" in error) {
        setFormError(problemMessage(error));
        setAttempt(null);
      } else {
        setAttempt({ requestId: body.requestId as string, body });
        setFormError(problemMessage(error));
      }
    } finally {
      setSaving(false);
    }
  }

  async function cancel(row: RoomBookingView) {
    setSaving(true);
    setFormError("");
    try {
      await cancelRoomBooking(row.id);
      setNotice("预订已撤销，该时段已释放。");
      reload();
    } catch (error) {
      setFormError(problemMessage(error));
    } finally {
      setSaving(false);
    }
  }

  async function exportCsv() {
    if (!current) return;
    setExporting(true);
    setNotice("");
    try {
      const ok = await downloadCsv(
        exportRoomBookingsUrl(current, from, to, roomId, status),
        `room-bookings-${from}-${to}.csv`,
      );
      if (ok) setNotice("导出完成，范围与当前筛选条件一致，并已写入审计留痕。");
    } finally {
      setExporting(false);
    }
  }

  const columns: ColumnsType<RoomBookingView> = [
    {
      title: "日期",
      width: 150,
      render: (_, row) =>
        `${row.bookDate} ${weekdayLabel(row.bookDate)}`.trim(),
      sorter: (left, right) => left.bookDate.localeCompare(right.bookDate),
    },
    {
      title: "时段",
      width: 120,
      render: (_, row) => `${row.startsAt}–${row.endsAt}`,
    },
    {
      title: "教室",
      width: 200,
      render: (_, row) => (
        <Space direction="vertical" size={0}>
          <Typography.Text>
            {row.roomName}
            {row.roomCode ? `（${row.roomCode}）` : ""}
          </Typography.Text>
          <Typography.Text type="secondary">
            {row.campusName ?? "—"}
          </Typography.Text>
        </Space>
      ),
    },
    { title: "用途", dataIndex: "purpose", width: 180 },
    {
      title: "预订人 / 联系人",
      width: 170,
      render: (_, row) =>
        row.contact ? `${row.reservedBy} / ${row.contact}` : row.reservedBy,
    },
    {
      title: "部门",
      width: 160,
      render: (_, row) => row.departmentName ?? "—",
    },
    {
      title: "状态",
      width: 100,
      render: (_, row) => (
        <Tag color={STATUS_COLOR[row.status] ?? "default"}>
          {labelOf(BOOKING_STATUS_OPTIONS, row.status)}
        </Tag>
      ),
    },
    {
      title: "登记",
      width: 180,
      render: (_, row) => (
        <Space direction="vertical" size={0}>
          <Typography.Text>{row.createdByLogin ?? "—"}</Typography.Text>
          <Typography.Text type="secondary">
            {timeOfText(row.createdAt)}
          </Typography.Text>
        </Space>
      ),
    },
    {
      title: "撤销",
      width: 150,
      render: (_, row) =>
        row.status === "ACTIVE" && canMaintain ? (
          <Popconfirm
            title="撤销这条预订？"
            description="撤销后该教室该时段立即释放，可重新排课或再次预订。"
            okText="撤销预订"
            cancelText="取消"
            onConfirm={() => void cancel(row)}
          >
            <Button danger size="small" disabled={saving}>
              撤销
            </Button>
          </Popconfirm>
        ) : row.status === "CANCELED" ? (
          <Typography.Text type="secondary">
            {row.canceledByLogin ? `${row.canceledByLogin} 已撤销` : "已撤销"}
          </Typography.Text>
        ) : (
          <Typography.Text type="secondary">—</Typography.Text>
        ),
    },
  ];

  if (capabilities.isLoading)
    return <LoadingBlock>正在读取教务权限</LoadingBlock>;
  if (capabilities.isError)
    return (
      <Page>
        <PageHeader title="教室预订" description="登记与撤销教室的行政占用" />
        <StateBlock
          action={
            <Button onClick={() => void capabilities.refetch()}>重试</Button>
          }
          title="无法读取权限"
          hint="请稍后重试或联系管理员。"
        />
      </Page>
    );

  return (
    <Page>
      <PageHeader
        title="教室预订"
        description="按教室与日期段登记行政占用；登记即生效并参与排课冲突判断，撤销即释放。"
      />
      <Toolbar>
        <Space wrap>
          {!globalSchool && (
            <Select
              style={{ width: 220 }}
              value={current}
              onChange={(value) => {
                setSchoolId(value);
                setRoomId(undefined);
              }}
              options={schools.map((school) => ({
                value: school.id!,
                label: school.name,
              }))}
              placeholder="选择学校"
            />
          )}
          <TeachingDates from={from} to={to} onFrom={setFrom} onTo={setTo} />
          <Select
            style={{ width: 200 }}
            allowClear
            showSearch
            optionFilterProp="label"
            value={roomId}
            onChange={setRoomId}
            options={roomOptions}
            placeholder="全部教室"
          />
          <Select
            style={{ width: 110 }}
            value={status}
            onChange={setStatus}
            options={BOOKING_STATUS_OPTIONS}
          />
          <Button
            type="primary"
            disabled={!current || !!rangeError}
            loading={bookings.isFetching}
            onClick={search}
          >
            查询
          </Button>
          <Button
            disabled={!current || !!rangeError}
            onClick={() => void exportCsv()}
            loading={exporting}
          >
            导出 CSV
          </Button>
          {canMaintain ? (
            <Button disabled={!current} onClick={openCreate}>
              登记预订
            </Button>
          ) : null}
        </Space>
      </Toolbar>
      <FilterErrors queries={{ 教室: rooms }} />
      {!creating && formError ? (
        <Alert title={formError} type="warning" showIcon />
      ) : null}
      {notice ? <Alert title={notice} type="success" showIcon /> : null}
      <Alert
        type="info"
        showIcon
        title="预订与课次、不可用时间互斥：同教室同日时间只要重叠，两边都会互相阻断。"
        description="撤销预订后该时段立刻可排课；直接改课次覆盖已预订时段会被拒绝。"
        style={{ marginBottom: 12 }}
      />
      {!rangeError && bookings.isSuccess && (
        <StatStrip
          items={[
            { label: "覆盖日期", value: days },
            { label: "预订条数", value: rows.length },
            { label: "涉及教室", value: roomCount },
            { label: "查询跨度", value: `${span} 天` },
          ]}
        />
      )}
      <Panel head="预订清单">
        {rangeError ? (
          <StateBlock title={rangeError} />
        ) : !current ? (
          <StateBlock title="请选择学校" hint="教室预订按学校隔离。" />
        ) : bookings.isLoading ? (
          <LoadingBlock>正在读取教室预订</LoadingBlock>
        ) : bookings.isError ? (
          <StateBlock
            action={
              <Button onClick={() => void bookings.refetch()}>重试</Button>
            }
            title="查询失败"
            hint={problemMessage(bookings.error)}
          />
        ) : rows.length === 0 ? (
          <StateBlock
            title="该条件下没有预订"
            hint="可放宽日期范围或把状态切到「全部」；登记后这里会出现记录。"
          />
        ) : (
          <Table<RoomBookingView>
            rowKey="id"
            size="middle"
            columns={columns}
            dataSource={rows}
            scroll={{ x: 960 }}
            pagination={{ pageSize: 20, showSizeChanger: false }}
          />
        )}
      </Panel>
      <Drawer
        title="登记教室预订"
        size={480}
        closable={!saving}
        keyboard={!saving}
        mask={{ closable: !saving }}
        forceRender
        open={creating}
        onClose={() => {
          if (saving) return;
          setCreating(false);
          setAttempt(null);
        }}
        footer={
          <Space>
            <Button
              onClick={() => {
                setCreating(false);
                setAttempt(null);
              }}
              disabled={saving}
            >
              取消
            </Button>
            <Button
              type="primary"
              loading={saving}
              onClick={() => void submit()}
            >
              登记
            </Button>
          </Space>
        }
      >
        {formError && <Alert title={formError} type="warning" showIcon />}
        {attempt ? (
          <Alert
            type="warning"
            showIcon
            title="上次提交结果未知"
            description="请保持表单内容不变重新点「登记」；要改内容请先「放弃本次提交」。"
            action={
              <Button
                size="small"
                onClick={() => {
                  setAttempt(null);
                  setFormError("");
                }}
              >
                放弃本次提交
              </Button>
            }
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Form
          form={form}
          layout="vertical"
          initialValues={{
            startsAt: "09:00",
            endsAt: "10:00",
            bookDate: todayIso(),
          }}
        >
          <Form.Item
            name="roomId"
            label="教室"
            rules={[{ required: true, message: "请选择教室" }]}
          >
            <Select
              showSearch
              optionFilterProp="label"
              options={roomOptions}
              placeholder="选择教室"
            />
          </Form.Item>
          <Form.Item
            name="bookDate"
            label="日期"
            rules={[
              { required: true, message: "请填写日期" },
              {
                pattern: DATE_PATTERN,
                message: "日期格式应为 YYYY-MM-DD",
              },
            ]}
          >
            <Input placeholder="YYYY-MM-DD" />
          </Form.Item>
          <Space size="middle" align="start">
            <Form.Item
              name="startsAt"
              label="开始时间"
              rules={[
                { required: true, message: "请填写开始时间" },
                { pattern: TIME_PATTERN, message: "时间格式应为 HH:mm" },
              ]}
            >
              <Input style={{ width: 140 }} placeholder="09:00" />
            </Form.Item>
            <Form.Item
              name="endsAt"
              label="结束时间"
              rules={[
                { required: true, message: "请填写结束时间" },
                { pattern: TIME_PATTERN, message: "时间格式应为 HH:mm" },
                ({ getFieldValue }) => ({
                  validator: async (_, value: string) => {
                    const startsAt = getFieldValue("startsAt") as string;
                    if (startsAt && value && value <= startsAt)
                      throw new Error("结束时间必须晚于开始时间");
                  },
                }),
              ]}
            >
              <Input style={{ width: 140 }} placeholder="10:00" />
            </Form.Item>
          </Space>
          <Form.Item
            name="purpose"
            label="用途"
            rules={[
              { required: true, message: "请填写用途" },
              { max: 100, message: "用途最多 100 个字" },
            ]}
          >
            <Input placeholder="教研活动、家长会、考试占用等" />
          </Form.Item>
          <Form.Item
            name="reservedBy"
            label="预订人"
            rules={[
              { required: true, message: "请填写预订人" },
              { max: 50, message: "预订人最多 50 个字" },
            ]}
          >
            <Input placeholder="登记人姓名" />
          </Form.Item>
          <Form.Item
            name="contact"
            label="联系人（可空）"
            rules={[{ max: 50, message: "联系人最多 50 个字" }]}
          >
            <Input placeholder="现场联系人及电话" />
          </Form.Item>
          <FilterErrors queries={{ 部门: departments }} />
          <Form.Item name="departmentId" label="申请部门（可空）">
            <Select
              allowClear
              showSearch
              optionFilterProp="label"
              options={departmentOptions}
              placeholder="选择部门"
            />
          </Form.Item>
          <Form.Item
            name="memo"
            label="备注（可空）"
            rules={[{ max: 200, message: "备注最多 200 个字" }]}
          >
            <Input.TextArea rows={3} maxLength={200} showCount />
          </Form.Item>
        </Form>
      </Drawer>
    </Page>
  );
}
