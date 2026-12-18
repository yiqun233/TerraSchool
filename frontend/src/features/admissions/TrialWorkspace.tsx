import { useSchoolId } from "../../app/school";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Tabs,
  Tag,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";
import { Page, PageHeader, Panel, StateBlock } from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import { checked, errorMessage } from "../shared/commercial";
import { CampusTrialCoursesTab } from "./CampusTrialCoursesTab";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";

type Course = components["schemas"]["TrialCourse"];
type Booking = components["schemas"]["TrialBooking"];
type Customer = components["schemas"]["Customer"];
type Sellable = components["schemas"]["SellablePrice"];
type Campus = components["schemas"]["CampusOption"];

const statusLabels: Record<string, string> = {
  BOOKED: "已预约",
  ATTENDED: "已到课",
  NO_SHOW: "未到课",
  CANCELED: "已取消",
  CONVERTED: "已转报名",
};

const statusColors: Record<string, string> = {
  BOOKED: "processing",
  ATTENDED: "success",
  NO_SHOW: "warning",
  CANCELED: "default",
  CONVERTED: "purple",
};

/** 本地日期，用于价格版本的可售日期；不引入时区库。 */
function isoDay(date: Date) {
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return date.getFullYear() + "-" + month + "-" + day;
}

/** 预约时间由后端按 Asia/Shanghai 归一后返回 ISO 带偏移串，这里只做展示裁剪。 */
function timeText(value?: string) {
  return value ? value.replace("T", " ").slice(0, 16) : "-";
}

/**
 * 试听体验课：课程维护 + 预约签到 + 转报名一条直线，不走审批引擎。
 *
 * 课程属于校区，跨校不可见；预约只允许本校客户与本校课程；
 * 转报名复用客户转学员与报名登记两条既有命令，由后端在同一事务内串起来。
 */
export function TrialWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const { permissions } = useSession();
  const canRead = !!permissions?.grantedActions?.includes("TRIAL_READ");
  const canMaintain = !!permissions?.grantedActions?.includes("TRIAL_MAINTAIN");
  const schools = useCustomerSchools(onUnauthorized);
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const current = schoolId ?? schools.schools[0]?.id;
  const [tab, setTab] = useState("courses");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [courseOpen, setCourseOpen] = useState(false);
  const [editing, setEditing] = useState<Course>();
  const [bookingOpen, setBookingOpen] = useState(false);
  const [converting, setConverting] = useState<Booking>();
  const [from, setFrom] = useState("");
  const [to, setTo] = useState("");
  const [status, setStatus] = useState<string>();
  const queryClient = useQueryClient();

  const courses = useQuery({
    queryKey: ["trial-courses", current],
    enabled: canRead && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/admissions/trial-courses", {
          params: { query: { schoolId: current! } },
          signal,
        }),
        "无法读取试听课程",
      ),
  });
  const bookings = useQuery({
    queryKey: ["trial-bookings", current, from, to, status],
    enabled: canRead && tab === "bookings" && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/admissions/trial-bookings", {
          params: {
            query: {
              schoolId: current!,
              from: from || undefined,
              to: to || undefined,
              status: status || undefined,
            },
          },
          signal,
        }),
        "无法读取试听预约",
      ),
  });
  const customers = useQuery({
    queryKey: ["trial-customers", current],
    enabled: canMaintain && tab === "bookings" && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/admissions/customers", {
          params: { query: { schoolId: current!, page: 0, size: 100 } },
          signal,
        }),
        "无法读取客户列表",
      ),
  });
  const campuses = useQuery({
    queryKey: ["trial-campuses", current],
    enabled: canMaintain && !!converting && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/schools/{schoolId}/campuses", {
          params: { path: { schoolId: current! } },
          signal,
        }),
        "无法读取校区列表",
      ),
  });
  const sellable = useQuery({
    queryKey: ["trial-sellable", current],
    enabled: canMaintain && !!converting && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/product/sellable", {
          params: { query: { schoolId: current!, on: isoDay(new Date()) } },
          signal,
        }),
        "无法读取可售价格版本",
      ),
  });

  function refreshed() {
    void queryClient.invalidateQueries({ queryKey: ["trial-courses"] });
    void queryClient.invalidateQueries({ queryKey: ["trial-bookings"] });
  }

  /** 签到与爽约走独立端点，登记到课时间；取消仍走通用状态端点。 */
  async function changeStatus(booking: Booking, next: string) {
    setError("");
    setNotice("");
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      if (next === "ATTENDED" || next === "NO_SHOW") {
        const path =
          next === "ATTENDED"
            ? "/api/admissions/trial-bookings/{id}/check-in"
            : "/api/admissions/trial-bookings/{id}/no-show";
        checked(
          await api.POST(path, {
            params: { path: { id: booking.id! } },
            headers,
            body: {
              requestId: newRequestId(),
              expectedVersion: booking.version,
            },
          }),
          next === "ATTENDED" ? "登记到课失败" : "登记缺席失败",
        );
      } else {
        checked(
          await api.POST("/api/admissions/trial-bookings/{id}/status", {
            params: { path: { id: booking.id! } },
            headers,
            body: {
              requestId: newRequestId(),
              expectedVersion: booking.version,
              status: next,
            },
          }),
          "更新签到状态失败",
        );
      }
      setNotice("预约已登记为" + (statusLabels[next] ?? next) + "。");
      await queryClient.invalidateQueries({ queryKey: ["trial-bookings"] });
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    }
  }

  function confirmCancel(booking: Booking) {
    Modal.confirm({
      title: "取消这条试听预约？",
      content: "取消后该时段会释放名额，本条预约不能再改签到课或缺席。",
      okText: "确认取消",
      cancelText: "返回",
      onOk: () => changeStatus(booking, "CANCELED"),
    });
  }

  const activeCourses = (courses.data ?? []).filter(
    (course) => course.status === "ACTIVE",
  );

  return (
    <Page>
      <PageHeader
        title="试听体验课"
        description="维护本校试听课程，代客户预约试听并登记到课、缺席或取消；到课后可一键转为正式报名，预约单会标记为已转报名。"
      />
      {error || bookings.error || courses.error || customers.error ? (
        <Alert
          type="error"
          title={
            error ||
            bookings.error?.message ||
            courses.error?.message ||
            customers.error?.message
          }
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {notice ? (
        <Alert
          type="success"
          title={notice}
          showIcon
          closable
          onClose={() => setNotice("")}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Panel ariaLabel="试听设置">
        <Space wrap>
          {!globalSchool && (
            <CustomerSchoolSelect
              schools={schools.schools}
              value={current}
              onChange={(value) => {
                setSchoolId(value);
                setError("");
                setNotice("");
              }}
            />
          )}
          <span style={{ color: "var(--ts-muted, #666)" }}>
            课程与预约只在本校区内可见，不能跨校区操作。
          </span>
        </Space>
      </Panel>
      {!canRead ? (
        <StateBlock
          title="没有试听查看权限"
          hint="请联系机构管理员在角色模板中授予「试听查看」后再访问。"
        />
      ) : !current ? (
        <StateBlock
          title="没有可操作的校区"
          hint="当前账号未在任一校区获得招生权限。"
        />
      ) : (
        <Tabs
          activeKey={tab}
          onChange={setTab}
          items={[
            {
              key: "courses",
              label: "试听课程",
              children: (
                <Panel
                  ariaLabel="试听课程列表"
                  headEnd={
                    canMaintain ? (
                      <Button
                        type="primary"
                        onClick={() => setCourseOpen(true)}
                      >
                        新建试听课程
                      </Button>
                    ) : null
                  }
                >
                  <Table<Course>
                    scroll={{ x: 720 }}
                    size="small"
                    rowKey="id"
                    loading={courses.isLoading}
                    dataSource={courses.data ?? []}
                    pagination={false}
                    locale={{ emptyText: "还没有试听课程" }}
                    columns={[
                      { title: "课程名称", dataIndex: "name" },
                      {
                        title: "科目",
                        dataIndex: "subject",
                        render: (value: string) => value || "-",
                      },
                      {
                        title: "时长",
                        dataIndex: "durationMinutes",
                        render: (value: number) => value + " 分钟",
                      },
                      { title: "每时段容量", dataIndex: "capacity" },
                      {
                        title: "状态",
                        dataIndex: "status",
                        render: (value: string) => (
                          <Tag
                            color={value === "ACTIVE" ? "success" : "default"}
                          >
                            {value === "ACTIVE" ? "启用" : "停用"}
                          </Tag>
                        ),
                      },
                      {
                        title: "操作",
                        render: (_: unknown, row: Course) =>
                          canMaintain ? (
                            <Button
                              size="small"
                              onClick={() => setEditing(row)}
                            >
                              调整
                            </Button>
                          ) : (
                            "-"
                          ),
                      },
                    ]}
                  />
                </Panel>
              ),
            },
            {
              key: "bookings",
              label: "预约与签到",
              children: (
                <Panel
                  ariaLabel="试听预约与签到"
                  headEnd={
                    canMaintain ? (
                      <Button
                        type="primary"
                        onClick={() => setBookingOpen(true)}
                      >
                        新建预约
                      </Button>
                    ) : null
                  }
                >
                  <Space wrap style={{ marginBottom: 12 }}>
                    <Input
                      aria-label="开始日期"
                      type="date"
                      value={from}
                      onChange={(event) => setFrom(event.target.value)}
                      style={{ width: 160 }}
                    />
                    <Input
                      aria-label="结束日期"
                      type="date"
                      value={to}
                      onChange={(event) => setTo(event.target.value)}
                      style={{ width: 160 }}
                    />
                    <Select
                      aria-label="预约状态"
                      allowClear
                      placeholder="全部状态"
                      value={status}
                      onChange={setStatus}
                      style={{ width: 160 }}
                      options={Object.entries(statusLabels).map(
                        ([value, label]) => ({ value, label }),
                      )}
                    />
                    <Button
                      onClick={() =>
                        void queryClient.invalidateQueries({
                          queryKey: ["trial-bookings"],
                        })
                      }
                    >
                      刷新
                    </Button>
                  </Space>
                  <Table<Booking>
                    scroll={{ x: 1050 }}
                    size="small"
                    rowKey="id"
                    loading={bookings.isLoading}
                    dataSource={bookings.data ?? []}
                    pagination={false}
                    locale={{ emptyText: "该筛选范围内没有试听预约" }}
                    columns={[
                      {
                        title: "试听时间",
                        dataIndex: "scheduledAt",
                        render: (value?: string) => timeText(value),
                      },
                      { title: "客户", dataIndex: "customerName" },
                      { title: "课程", dataIndex: "courseName" },
                      {
                        title: "顾问",
                        dataIndex: "advisorName",
                        render: (value?: string) => value || "-",
                      },
                      {
                        title: "状态",
                        dataIndex: "status",
                        render: (value: string) => (
                          <Tag color={statusColors[value] ?? "default"}>
                            {statusLabels[value] ?? value}
                          </Tag>
                        ),
                      },
                      {
                        title: "转化状态",
                        dataIndex: "enrollmentId",
                        render: (value?: string) =>
                          value ? (
                            <Tag color="purple">已转化</Tag>
                          ) : (
                            <span style={{ color: "var(--ts-muted, #666)" }}>
                              未转化
                            </span>
                          ),
                      },
                      {
                        title: "操作",
                        render: (_: unknown, row: Booking) =>
                          !canMaintain ? (
                            "-"
                          ) : row.status === "BOOKED" ? (
                            <Space>
                              <Button
                                size="small"
                                onClick={() =>
                                  void changeStatus(row, "ATTENDED")
                                }
                              >
                                到课
                              </Button>
                              <Button
                                size="small"
                                onClick={() =>
                                  void changeStatus(row, "NO_SHOW")
                                }
                              >
                                缺席
                              </Button>
                              <Button
                                size="small"
                                danger
                                onClick={() => confirmCancel(row)}
                              >
                                取消
                              </Button>
                            </Space>
                          ) : row.status === "ATTENDED" ? (
                            <Button
                              size="small"
                              onClick={() => setConverting(row)}
                            >
                              转报名
                            </Button>
                          ) : (
                            "-"
                          ),
                      },
                    ]}
                  />
                </Panel>
              ),
            },
            {
              key: "campuses",
              label: "校区可约课程",
              children: (
                <CampusTrialCoursesTab
                  schoolId={current}
                  canRead={canRead}
                  canMaintain={canMaintain}
                  onUnauthorized={onUnauthorized}
                />
              ),
            },
          ]}
        />
      )}
      {courseOpen && current ? (
        <CourseForm
          schoolId={current}
          onClose={() => setCourseOpen(false)}
          onDone={() => {
            setCourseOpen(false);
            setNotice("试听课程已创建。");
            refreshed();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {editing ? (
        <CourseEditForm
          course={editing}
          onClose={() => setEditing(undefined)}
          onDone={() => {
            setEditing(undefined);
            setNotice("试听课程已更新。");
            refreshed();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {bookingOpen && current ? (
        <BookingForm
          schoolId={current}
          courses={activeCourses}
          customers={customers.data?.items ?? []}
          onClose={() => setBookingOpen(false)}
          onDone={() => {
            setBookingOpen(false);
            setNotice("试听预约已登记。");
            void queryClient.invalidateQueries({
              queryKey: ["trial-bookings"],
            });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {converting ? (
        <ConvertForm
          booking={converting}
          sellable={sellable.data ?? []}
          campuses={campuses.data ?? []}
          onClose={() => setConverting(undefined)}
          onDone={(enrollmentNo) => {
            setConverting(undefined);
            setNotice("已转为报名 " + enrollmentNo + "，学员档案同步创建。");
            refreshed();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
    </Page>
  );
}

function CourseForm({
  schoolId,
  onClose,
  onDone,
  onUnauthorized,
}: {
  schoolId: string;
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save(values: {
    name: string;
    subject?: string;
    durationMinutes: number;
    capacity: number;
  }) {
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/admissions/trial-courses", {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            schoolId,
            name: values.name,
            subject: values.subject,
            durationMinutes: values.durationMinutes,
            capacity: values.capacity,
          },
        }),
        "新建试听课程失败",
      );
      onDone();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title="新建试听课程" open onCancel={onClose} footer={null}>
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{ durationMinutes: 60, capacity: 8 }}
        onFinish={(values) =>
          void save(
            values as {
              name: string;
              subject?: string;
              durationMinutes: number;
              capacity: number;
            },
          )
        }
      >
        <Form.Item
          label="课程名称"
          name="name"
          rules={[
            { required: true, whitespace: true, message: "请输入课程名称" },
          ]}
        >
          <Input maxLength={120} disabled={busy} />
        </Form.Item>
        <Form.Item label="科目" name="subject">
          <Input
            maxLength={60}
            disabled={busy}
            placeholder="例如 数学、英语口语"
          />
        </Form.Item>
        <Form.Item
          label="单次时长（分钟）"
          name="durationMinutes"
          rules={[{ required: true, message: "请输入时长" }]}
        >
          <InputNumber
            min={15}
            max={480}
            disabled={busy}
            style={{ width: "100%" }}
          />
        </Form.Item>
        <Form.Item
          label="同一时段容量"
          name="capacity"
          rules={[{ required: true, message: "请输入容量" }]}
        >
          <InputNumber
            min={1}
            max={500}
            disabled={busy}
            style={{ width: "100%" }}
          />
        </Form.Item>
        <Button type="primary" htmlType="submit" loading={busy}>
          保存
        </Button>
      </Form>
    </Modal>
  );
}

function CourseEditForm({
  course,
  onClose,
  onDone,
  onUnauthorized,
}: {
  course: Course;
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save(values: {
    name: string;
    capacity: number;
    status: string;
  }) {
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      checked(
        await api.PUT("/api/admissions/trial-courses/{id}", {
          params: { path: { id: course.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: course.version,
            name: values.name,
            capacity: values.capacity,
            status: values.status,
          },
        }),
        "更新试听课程失败",
      );
      onDone();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title="调整试听课程" open onCancel={onClose} footer={null}>
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          name: course.name,
          capacity: course.capacity,
          status: course.status,
        }}
        onFinish={(values) =>
          void save(
            values as { name: string; capacity: number; status: string },
          )
        }
      >
        <Form.Item
          label="课程名称"
          name="name"
          rules={[
            { required: true, whitespace: true, message: "请输入课程名称" },
          ]}
        >
          <Input maxLength={120} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="同一时段容量"
          name="capacity"
          rules={[{ required: true, message: "请输入容量" }]}
        >
          <InputNumber
            min={1}
            max={500}
            disabled={busy}
            style={{ width: "100%" }}
          />
        </Form.Item>
        <Form.Item label="状态" name="status" rules={[{ required: true }]}>
          <Select
            disabled={busy}
            options={[
              { value: "ACTIVE", label: "启用" },
              { value: "INACTIVE", label: "停用" },
            ]}
          />
        </Form.Item>
        <Button type="primary" htmlType="submit" loading={busy}>
          保存
        </Button>
      </Form>
    </Modal>
  );
}

function BookingForm({
  schoolId,
  courses,
  customers,
  onClose,
  onDone,
  onUnauthorized,
}: {
  schoolId: string;
  courses: Course[];
  customers: Customer[];
  onClose: () => void;
  onDone: () => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save(values: {
    customerId: string;
    trialCourseId: string;
    scheduledAt: string;
  }) {
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      checked(
        await api.POST("/api/admissions/trial-bookings", {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            schoolId,
            customerId: values.customerId,
            trialCourseId: values.trialCourseId,
            scheduledAt: values.scheduledAt,
          },
        }),
        "新建试听预约失败",
      );
      onDone();
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title="新建试听预约" open onCancel={onClose} footer={null}>
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        onFinish={(values) =>
          void save(
            values as {
              customerId: string;
              trialCourseId: string;
              scheduledAt: string;
            },
          )
        }
      >
        <Form.Item
          label="客户"
          name="customerId"
          rules={[{ required: true, message: "请选择客户" }]}
        >
          <Select
            showSearch
            optionFilterProp="label"
            placeholder="选择本校客户"
            disabled={busy}
            options={customers.map((customer) => ({
              value: customer.id!,
              label: (customer.name ?? "") + " " + (customer.maskedPhone ?? ""),
            }))}
          />
        </Form.Item>
        <Form.Item
          label="试听课程"
          name="trialCourseId"
          rules={[{ required: true, message: "请选择课程" }]}
        >
          <Select
            placeholder="只列出启用的课程"
            disabled={busy}
            options={courses.map((course) => ({
              value: course.id!,
              label: course.name + "（" + course.capacity + " 人/时段）",
            }))}
          />
        </Form.Item>
        <Form.Item
          label="试听时间"
          name="scheduledAt"
          rules={[{ required: true, message: "请选择试听时间" }]}
        >
          <Input type="datetime-local" disabled={busy} />
        </Form.Item>
        <p style={{ color: "var(--ts-muted, #666)", marginTop: 0 }}>
          顾问默认记为当前操作人；同一客户同一课程同一时段只能有一条未取消预约。
        </p>
        <Button type="primary" htmlType="submit" loading={busy}>
          登记预约
        </Button>
      </Form>
    </Modal>
  );
}

function ConvertForm({
  booking,
  sellable,
  campuses,
  onClose,
  onDone,
  onUnauthorized,
}: {
  booking: Booking;
  sellable: Sellable[];
  campuses: Campus[];
  onClose: () => void;
  onDone: (enrollmentNo: string) => void;
  onUnauthorized: () => void;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function save(values: {
    priceVersionId: string;
    enrolledOn: string;
    campusId?: string;
    studentName: string;
    studentNameEnglish?: string;
    sex: string;
    birthday?: string;
    certType?: string;
    certCode?: string;
    studentPhone?: string;
    email?: string;
    customerContactRelation: string;
    confirmDuplicate?: boolean;
  }) {
    setError("");
    setBusy(true);
    try {
      const token = await csrf();
      const result = checked(
        await api.POST("/api/admissions/trial-bookings/{id}/convert", {
          params: { path: { id: booking.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            expectedVersion: booking.version,
            expectedCustomerVersion: booking.customerVersion,
            priceVersionId: values.priceVersionId,
            enrolledOn: values.enrolledOn,
            campusId: values.campusId,
            studentName: values.studentName,
            studentNameEnglish: values.studentNameEnglish,
            sex: values.sex,
            birthday: values.birthday,
            certType: values.certType,
            certCode: values.certCode,
            studentPhone: values.studentPhone,
            email: values.email,
            customerContactRelation: values.customerContactRelation,
            confirmDuplicate: values.confirmDuplicate ?? false,
          },
        }),
        "转为报名失败",
      );
      onDone(result.enrollmentNo ?? "已生成");
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={
        "转报名：" +
        (booking.customerName ?? "") +
        " · " +
        (booking.courseName ?? "")
      }
      open
      onCancel={onClose}
      footer={null}
      width={640}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          studentName: booking.customerName,
          sex: "UNKNOWN",
          customerContactRelation: "GUARDIAN",
          enrolledOn: isoDay(new Date()),
        }}
        onFinish={(values) =>
          void save(
            values as {
              priceVersionId: string;
              enrolledOn: string;
              campusId?: string;
              studentName: string;
              studentNameEnglish?: string;
              sex: string;
              birthday?: string;
              certType?: string;
              certCode?: string;
              studentPhone?: string;
              email?: string;
              customerContactRelation: string;
              confirmDuplicate?: boolean;
            },
          )
        }
      >
        <Form.Item
          label="价格版本"
          name="priceVersionId"
          rules={[{ required: true, message: "请选择价格版本" }]}
        >
          <Select
            showSearch
            optionFilterProp="label"
            placeholder="选择在售价格版本"
            disabled={busy}
            options={sellable.map((item) => ({
              value: item.priceVersionId!,
              label:
                (item.productName ?? "") +
                " · " +
                (item.curriculumName ?? "") +
                " · " +
                (item.price ?? "") +
                " 元 / " +
                (item.hours ?? "") +
                " 课时",
            }))}
          />
        </Form.Item>
        <Form.Item
          label="报名日期"
          name="enrolledOn"
          rules={[{ required: true, message: "请选择报名日期" }]}
        >
          <Input type="date" disabled={busy} />
        </Form.Item>
        <Form.Item label="校区" name="campusId">
          <Select
            allowClear
            placeholder="不选则沿用学员档案校区"
            disabled={busy}
            options={campuses.map((campus) => ({
              value: campus.id!,
              label: campus.name ?? "",
            }))}
          />
        </Form.Item>
        <Form.Item
          label="学员姓名"
          name="studentName"
          rules={[
            { required: true, whitespace: true, message: "请输入学员姓名" },
          ]}
        >
          <Input maxLength={50} disabled={busy} />
        </Form.Item>
        <Form.Item label="英文名" name="studentNameEnglish">
          <Input maxLength={80} disabled={busy} />
        </Form.Item>
        <Form.Item label="性别" name="sex" rules={[{ required: true }]}>
          <Select
            disabled={busy}
            options={[
              { value: "UNKNOWN", label: "未填写" },
              { value: "MALE", label: "男" },
              { value: "FEMALE", label: "女" },
            ]}
          />
        </Form.Item>
        <Form.Item label="生日" name="birthday">
          <Input type="date" disabled={busy} />
        </Form.Item>
        <Form.Item label="证件类型" name="certType">
          <Input maxLength={20} disabled={busy} placeholder="例如 ID_CARD" />
        </Form.Item>
        <Form.Item label="证件号" name="certCode">
          <Input maxLength={40} disabled={busy} />
        </Form.Item>
        <Form.Item label="学员手机号" name="studentPhone">
          <Input maxLength={30} disabled={busy} />
        </Form.Item>
        <Form.Item label="邮箱" name="email">
          <Input maxLength={120} disabled={busy} />
        </Form.Item>
        <Form.Item
          label="与学员关系"
          name="customerContactRelation"
          rules={[{ required: true }]}
        >
          <Select
            disabled={busy}
            options={[
              { value: "FATHER", label: "父亲" },
              { value: "MOTHER", label: "母亲" },
              { value: "GUARDIAN", label: "监护人" },
              { value: "OTHER", label: "其他" },
            ]}
          />
        </Form.Item>
        <Form.Item
          label="重复学员确认"
          name="confirmDuplicate"
          valuePropName="checked"
        >
          <input type="checkbox" aria-label="确认允许创建可能重复的学员档案" />
        </Form.Item>
        <p style={{ color: "var(--ts-muted, #666)", marginTop: 0 }}>
          转报名会先创建学员档案再登记报名；同一客户已有学员档案时会拒绝并提示，不会重复建档。
        </p>
        <Button type="primary" htmlType="submit" loading={busy}>
          确认转报名
        </Button>
      </Form>
    </Modal>
  );
}
