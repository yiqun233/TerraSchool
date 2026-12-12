import { expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { EnrollmentChangeWorkspace } from "./EnrollmentChangeWorkspace";

const { get, post, put, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post, PUT: put },
  csrf,
  SessionExpired: class SessionExpired extends Error {},
}));

const capabilities = {
  canRead: true,
  canMaintain: true,
  schools: [{ id: "school-1", name: "测试学校", maintainable: true }],
};

const enrollment = {
  id: "enrollment-1",
  enrollmentNo: "EN-2026-000001",
  schoolId: "school-1",
  studentId: "student-1",
  studentName: "学员甲",
  productName: "少儿英语年卡",
  curriculumName: "少儿英语",
  price: "1000.00",
  hours: "10.00",
  serviceFee: "0.00",
  settlementMode: 1,
  campusId: "campus-1",
  campusName: "总校区",
  consultantId: "consultant-1",
  consultantName: "顾问甲",
  status: "ACTIVE",
  netAmount: "1000.00",
  validUntil: "2026-12-31",
  version: 3,
  courses: [
    {
      curriculumId: "curriculum-1",
      curriculumName: "少儿英语",
      hours: "10.00",
      amount: "1000.00",
    },
  ],
};

const draftQuote = {
  id: "quote-1",
  schoolId: "school-1",
  studentId: "student-1",
  studentName: "学员甲",
  curriculumId: "curriculum-1",
  curriculumName: "少儿英语",
  hours: "10.00",
  unitPrice: "100.00",
  amount: "1000.00",
  reason: "试听转化",
  status: "DRAFT",
};

function renderWithClient(ui: React.ReactElement) {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      {ui}
    </QueryClientProvider>,
  );
}

function mockReads(options: {
  quotes?: unknown[];
  withdrawals?: () => unknown[];
  deferrals?: () => unknown[];
}) {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/capabilities")
      return { response: { ok: true, status: 200 }, data: capabilities };
    if (path === "/api/enrollment/enrollments")
      return {
        response: { ok: true, status: 200 },
        data: { items: [enrollment], page: 0, size: 20, total: 1 },
      };
    if (path === "/api/enrollment/custom-quotes")
      return {
        response: { ok: true, status: 200 },
        data: options.quotes ?? [],
      };
    if (path === "/api/teaching/classes")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "class-1", name: "周六A班", status: "ACTIVE" }],
      };
    if (path === "/api/enrollment/enrollments/{id}/class-withdrawals")
      return {
        response: { ok: true, status: 200 },
        data: options.withdrawals ? options.withdrawals() : [],
      };
    if (path === "/api/enrollment/enrollments/{id}/deferrals")
      return {
        response: { ok: true, status: 200 },
        data: options.deferrals ? options.deferrals() : [],
      };
    if (path === "/api/enrollment/schools/{schoolId}/campuses")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "campus-1", schoolId: "school-1", name: "总校区" }],
      };
    if (path === "/api/enrollment/schools/{schoolId}/consultants")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "consultant-1", name: "顾问甲" }],
      };
    throw new Error("unexpected path " + path);
  });
}

it("报名变更页同屏展示报名与自选课报价，草稿报价确认携带请求号", async () => {
  get.mockClear();
  post.mockClear();
  mockReads({ quotes: [draftQuote] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: { ...draftQuote, status: "CONFIRMED" },
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(<EnrollmentChangeWorkspace onUnauthorized={vi.fn()} />);

  expect(await screen.findByText("EN-2026-000001")).toBeTruthy();
  expect((await screen.findAllByText("学员甲")).length).toBeGreaterThan(0);
  expect(await screen.findByText("试听转化")).toBeTruthy();
  expect(screen.getByText("草稿")).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "确认报价" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/enrollment/custom-quotes/{id}/confirm",
  );
  expect(post.mock.calls[0][1].params.path.id).toBe("quote-1");
  expect(typeof post.mock.calls[0][1].body.requestId).toBe("string");
  expect(await screen.findByText(/报价已确认/)).toBeTruthy();
});

it("按已确认报价报名只提交 customQuoteId，失败后用同一请求号重试", async () => {
  get.mockClear();
  post.mockClear();
  mockReads({ quotes: [{ ...draftQuote, status: "CONFIRMED" }] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({ response: { ok: false, status: 503 } })
    .mockResolvedValueOnce({
      response: { ok: true, status: 201 },
      data: {
        id: "enrollment-2",
        enrollmentNo: "EN-2026-000002",
        netAmount: "1000.00",
        hours: "10.00",
      },
    });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(<EnrollmentChangeWorkspace onUnauthorized={vi.fn()} />);

  await user.click(await screen.findByRole("button", { name: "按报价报名" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe("/api/enrollment/enrollments");
  const first = post.mock.calls[0][1].body;
  expect(first.customQuoteId).toBe("quote-1");
  expect(first.studentId).toBe("student-1");
  expect(first.priceVersionId).toBeUndefined();
  expect(first.enrolledOn).toMatch(/^\d{4}-\d{2}-\d{2}$/);
  expect(await screen.findByText(/按自选课报价报名失败/)).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "按报价报名" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[1][1].body).toEqual(first);
  expect(await screen.findByText(/已报名：EN-2026-000002/)).toBeTruthy();
});

it("退班先登记再对已审批申请执行，展示服务端剩余课时与建议退费", async () => {
  get.mockClear();
  post.mockClear();
  let rows: Record<string, unknown>[] = [];
  mockReads({ quotes: [], withdrawals: () => rows });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/enrollments/{id}/class-withdrawals") {
      rows = [
        {
          id: "withdrawal-1",
          enrollmentId: "enrollment-1",
          classId: "class-1",
          className: "周六A班",
          reason: "学员搬家",
          effectiveOn: "2026-03-01",
          status: "APPROVED",
          remainingHours: "6.00",
          suggestedRefund: "600.00",
        },
      ];
      return {
        response: { ok: true, status: 201 },
        data: {
          ...rows[0],
          status: "PENDING",
        },
      };
    }
    if (path === "/api/enrollment/class-withdrawals/{id}/execute")
      return {
        response: { ok: true, status: 200 },
        data: { ...rows[0], status: "EXECUTED" },
      };
    throw new Error("unexpected path " + path);
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(<EnrollmentChangeWorkspace onUnauthorized={vi.fn()} />);

  await user.click(await screen.findByRole("button", { name: /退\s*班/ }));
  await user.click(await screen.findByRole("combobox", { name: "退出的班级" }));
  await user.click(await screen.findByText(/周六A班/));
  await user.type(
    screen.getByRole("textbox", { name: "退班原因" }),
    "学员搬家",
  );
  await user.click(screen.getByRole("button", { name: "提交退班申请" }));

  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].params.path.id).toBe("enrollment-1");
  expect(post.mock.calls[0][1].body).toMatchObject({
    classId: "class-1",
    reason: "学员搬家",
  });
  expect(typeof post.mock.calls[0][1].body.requestId).toBe("string");
  expect(await screen.findByText(/剩余课时 6\.00/)).toBeTruthy();
  expect(await screen.findByText(/建议退费 600\.00 元/)).toBeTruthy();

  await user.click(await screen.findByRole("button", { name: "执行退班" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[1][0]).toBe(
    "/api/enrollment/class-withdrawals/{id}/execute",
  );
  expect(post.mock.calls[1][1].params.path.id).toBe("withdrawal-1");
  expect(await screen.findByText(/已退班：周六A班/)).toBeTruthy();
});

it("更正携带读取时的报名版本，有资金或课次事实时显示服务端原因", async () => {
  get.mockClear();
  post.mockClear();
  put.mockClear();
  mockReads({ quotes: [] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  put.mockResolvedValue({
    response: { ok: false, status: 409 },
    error: { code: "ENROLLMENT_HAS_FACTS" },
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(<EnrollmentChangeWorkspace onUnauthorized={vi.fn()} />);

  await user.click(await screen.findByRole("button", { name: /更\s*正/ }));
  await user.type(
    await screen.findByRole("textbox", { name: "更正原因" }),
    "顾问登记错误",
  );
  await user.click(screen.getByRole("button", { name: "提交更正" }));

  await waitFor(() => expect(put).toHaveBeenCalledTimes(1));
  expect(put.mock.calls[0][0]).toBe(
    "/api/enrollment/enrollments/{id}/corrections",
  );
  expect(put.mock.calls[0][1].params.path.id).toBe("enrollment-1");
  expect(put.mock.calls[0][1].body).toMatchObject({
    expectedVersion: 3,
    reason: "顾问登记错误",
  });
  expect(typeof put.mock.calls[0][1].body.requestId).toBe("string");
  expect(await screen.findByText(/只能更正备注、顾问与校区/)).toBeTruthy();
});

it("延期申请按日期登记，应用时消耗审批单", async () => {
  get.mockClear();
  post.mockClear();
  let rows: Record<string, unknown>[] = [];
  mockReads({ quotes: [], deferrals: () => rows });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/enrollments/{id}/deferrals") {
      const view = {
        id: "deferral-1",
        enrollmentId: "enrollment-1",
        currentValidUntil: "2026-12-31",
        requestedValidUntil: "2027-06-30",
        reason: "学员休学",
        status: "PENDING",
      };
      rows = [view];
      return { response: { ok: true, status: 201 }, data: view };
    }
    if (path === "/api/enrollment/deferrals/{id}/apply")
      return {
        response: { ok: true, status: 200 },
        data: { ...rows[0], status: "APPLIED" },
      };
    throw new Error("unexpected path " + path);
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(<EnrollmentChangeWorkspace onUnauthorized={vi.fn()} />);

  await user.click(await screen.findByRole("button", { name: /延\s*期/ }));
  await user.type(
    await screen.findByRole("textbox", { name: "延期至（须晚于当前有效期）" }),
    "2027-06-30",
  );
  await user.type(
    screen.getByRole("textbox", { name: "延期原因" }),
    "学员休学",
  );
  await user.click(screen.getByRole("button", { name: "提交延期申请" }));

  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body).toMatchObject({
    requestedUntil: "2027-06-30",
    reason: "学员休学",
  });
  expect(await screen.findByText(/已登记延期申请/)).toBeTruthy();

  await user.click(await screen.findByRole("button", { name: "应用延期" }));
  // 应用延期的弹窗嵌在延期弹窗内部，取最后打开的那一个。
  const dialogs = await screen.findAllByRole("dialog");
  const dialog = dialogs[dialogs.length - 1];
  await user.type(
    within(dialog).getByRole("textbox", { name: "延期审批单编号" }),
    "approval-1",
  );
  const applyButtons = within(dialog).getAllByRole("button", {
    name: "应用延期",
  });
  await user.click(applyButtons[applyButtons.length - 1]);

  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[1][0]).toBe("/api/enrollment/deferrals/{id}/apply");
  expect(post.mock.calls[1][1].params.path.id).toBe("deferral-1");
  expect(post.mock.calls[1][1].body.approvalId).toBe("approval-1");
});
