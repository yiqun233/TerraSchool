import { afterEach, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { TeacherReportWorkspace } from "./TeacherReportWorkspace";

const { get, downloadCsv, session } = vi.hoisted(() => ({
  get: vi.fn(),
  downloadCsv: vi.fn(),
  session: {
    permissions: {
      grantedActions: ["TEACHER_REPORT_READ", "TEACHER_REPORT_EXPORT"],
    },
  },
}));

vi.mock("../../shared/http", () => ({ api: { GET: get }, downloadCsv }));
vi.mock("../../app/session", () => ({ useSession: () => session }));

afterEach(() => {
  get.mockReset();
  downloadCsv.mockReset();
  session.permissions = {
    grantedActions: ["TEACHER_REPORT_READ", "TEACHER_REPORT_EXPORT"],
  };
});

const CAPABILITIES = {
  schools: [{ id: "school-1", name: "测试学校", maintainable: true }],
};

const TEACHERS = [{ id: "teacher-1", name: "张老师" }];

const ACHIEVEMENT = {
  from: "2026-03-01",
  to: "2026-03-31",
  teachers: [
    {
      teacherId: "teacher-1",
      teacherName: "张老师",
      lessons: 3,
      hours: "3.50",
      students: 2,
      attendancePresent: 2,
      attendanceRecorded: 4,
      attendanceRate: "50.00",
      consumptionAmount: "150.00",
      activityPay: "300.00",
    },
  ],
};

const WORKLOAD = {
  from: "2026-03-01",
  to: "2026-03-31",
  teachers: [
    {
      teacherId: "teacher-1",
      teacherName: "张老师",
      lessons: 3,
      hours: "3.50",
      activityMinutes: 150,
      activityPay: "300.00",
      leaveHours: "44.00",
    },
  ],
};

const DAILY = {
  day: "2026-04-06",
  teacherCount: 2,
  total: 2,
  lessons: [
    {
      lessonId: "lesson-1",
      teacherId: "teacher-1",
      teacherName: "张老师",
      className: "报表班甲",
      roomName: "301教室",
      startsAt: "09:00",
      endsAt: "10:00",
      status: "CLOSED",
      students: 2,
    },
    {
      lessonId: "lesson-2",
      teacherId: "teacher-2",
      teacherName: "李老师",
      className: "报表班乙",
      roomName: "302教室",
      startsAt: "14:00",
      endsAt: "15:00",
      status: "CONFIRMED",
      students: 1,
    },
  ],
};

/** 只应答页面真实会打的四个 GET，任何多余请求直接失败，避免用例假绿。 */
function serve(overrides: Record<string, unknown> = {}) {
  const routes: Record<string, unknown> = {
    "/api/teaching/capabilities": CAPABILITIES,
    "/api/teaching/schools/{schoolId}/teachers": TEACHERS,
    "/api/teaching/reports/teacher-achievement": ACHIEVEMENT,
    "/api/teaching/reports/teacher-workload": WORKLOAD,
    "/api/teaching/reports/teacher-daily": DAILY,
    ...overrides,
  };
  get.mockImplementation(async (path: string) => {
    if (!(path in routes)) throw new Error(`用例没有准备 ${path}`);
    return { data: routes[path], response: { status: 200, ok: true } };
  });
}

function renderWorkspace() {
  const onUnauthorized = vi.fn();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <TeacherReportWorkspace onUnauthorized={onUnauthorized} />
    </QueryClientProvider>,
  );
  return { onUnauthorized };
}

it("教师业绩展示教师行、出勤率与汇总金额", async () => {
  serve();
  renderWorkspace();

  expect(await screen.findByText("张老师")).toBeTruthy();
  const panel = within(screen.getByRole("region", { name: "教师业绩" }));
  expect(panel.getByText("50.00%")).toBeTruthy();
  expect(panel.getByText("¥150.00")).toBeTruthy();
  expect(panel.getByText("¥300.00")).toBeTruthy();
  expect(panel.getByText("3.50")).toBeTruthy();
  expect(panel.getByText("2")).toBeTruthy();
  expect(
    within(screen.getByLabelText("关键指标")).getByText("¥150.00"),
  ).toBeTruthy();
  expect(get).toHaveBeenCalledWith(
    "/api/teaching/reports/teacher-achievement",
    expect.objectContaining({
      params: expect.objectContaining({
        query: expect.objectContaining({ schoolId: "school-1" }),
      }),
    }),
  );
});

it("切换到工作量页签后才请求工作量报表", async () => {
  serve();
  const user = userEvent.setup();
  renderWorkspace();

  await screen.findByText("张老师");
  const requested = get.mock.calls.map((call) => call[0]);
  expect(requested).not.toContain("/api/teaching/reports/teacher-workload");

  await user.click(screen.getByRole("tab", { name: "工作量" }));

  const panel = within(
    await screen.findByRole("region", { name: "教师工作量" }),
  );
  expect(panel.getByText("44.00")).toBeTruthy();
  expect(panel.getByText("150", { selector: "td" })).toBeTruthy();
});

it("每日安排列出多教师课次并可导出 CSV", async () => {
  serve();
  downloadCsv.mockResolvedValue(true);
  const user = userEvent.setup();
  renderWorkspace();

  await screen.findByText("张老师");
  await user.click(screen.getByRole("tab", { name: "每日安排" }));

  expect(await screen.findByText("李老师")).toBeTruthy();
  expect(screen.getByText("09:00–10:00")).toBeTruthy();
  expect(screen.getByText("301教室")).toBeTruthy();
  expect(screen.getByText("已关闭")).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "导出 CSV" }));

  await waitFor(() => expect(downloadCsv).toHaveBeenCalledTimes(1));
  const [path, filename] = downloadCsv.mock.calls[0];
  expect(String(path)).toContain("/api/teaching/reports/teacher-daily/export?");
  expect(String(path)).toContain("schoolId=school-1");
  expect(String(filename)).toMatch(/^教师每日安排-\d{4}-\d{2}-\d{2}\.csv$/);
  expect(await screen.findByText(/^已导出 /)).toBeTruthy();
});

it("没有 TEACHER_REPORT_EXPORT 时不显示导出按钮", async () => {
  session.permissions = { grantedActions: ["TEACHER_REPORT_READ"] };
  serve();
  const user = userEvent.setup();
  renderWorkspace();

  await screen.findByText("张老师");
  await user.click(screen.getByRole("tab", { name: "每日安排" }));
  await screen.findByText("李老师");

  expect(screen.queryByRole("button", { name: "导出 CSV" })).toBeNull();
});

it("空区间显示空态而不是伪造汇总", async () => {
  serve({
    "/api/teaching/reports/teacher-achievement": {
      from: "2026-03-01",
      to: "2026-03-31",
      teachers: [],
    },
  });
  renderWorkspace();

  expect(await screen.findByText("该区间没有课次或活动")).toBeTruthy();
});

it("报表接口 401 时交给外壳处理登录失效", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/capabilities")
      return { data: CAPABILITIES, response: { status: 200, ok: true } };
    if (path === "/api/teaching/schools/{schoolId}/teachers")
      return { data: TEACHERS, response: { status: 200, ok: true } };
    return { data: undefined, response: { status: 401, ok: false } };
  });
  const { onUnauthorized } = renderWorkspace();

  await waitFor(() => expect(onUnauthorized).toHaveBeenCalled());
  expect(await screen.findByText("教师业绩加载失败")).toBeTruthy();
});

it("刷新教师业绩只请求当前页签，失败时隐藏旧统计并允许重试", async () => {
  serve();
  renderWorkspace();
  await screen.findByText("张老师");
  get.mockClear();
  get.mockRejectedValueOnce(new Error("连接中断"));
  await userEvent.click(screen.getByRole("button", { name: /刷\s*新/ }));
  expect(await screen.findByText("教师业绩加载失败")).toBeTruthy();
  expect(screen.queryByLabelText("关键指标")).toBeNull();
  expect(get.mock.calls.map(([path]) => path)).toEqual([
    "/api/teaching/reports/teacher-achievement",
  ]);
  await userEvent.click(screen.getByRole("button", { name: /重\s*试/ }));
  expect(await screen.findByText("张老师")).toBeTruthy();
});
