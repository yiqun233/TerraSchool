import { EnrollmentSnapshot } from "./EnrollmentSnapshot";
import { PreassignmentPanel } from "../teaching/PreassignmentPanel";
import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import {
  AllocateAction,
  ApproveButton,
  DiscountModal,
  EnrollmentCreator,
  EnrollmentBatchCreator,
  EnrollmentWorkspace,
  VoidReceiptButton,
  validateCourseLines,
} from "./EnrollmentWorkspace";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const capabilities = {
  canRead: true,
  canMaintain: true,
  canApprove: true,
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
  status: "PENDING_AUDIT",
  netAmount: "1000.00",
  version: 0,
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

it("报名列表展示冻结价格与净应收字符串", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/capabilities")
      return { response: { ok: true, status: 200 }, data: capabilities };
    if (path === "/api/enrollment/enrollments")
      return {
        response: { ok: true, status: 200 },
        data: { items: [enrollment], page: 0, size: 20, total: 1 },
      };
    throw new Error("unexpected path " + path);
  });
  renderWithClient(<EnrollmentWorkspace onUnauthorized={vi.fn()} />);
  expect(await screen.findByText("少儿英语年卡")).toBeTruthy();
  expect(screen.getByText("EN-2026-000001")).toBeTruthy();
  expect(screen.getByText("1000.00 元 / 10.00 课时")).toBeTruthy();
  expect(screen.getByText("1000.00")).toBeTruthy();
});

it("可先登记未分配预收款并在结果不确定时用相同请求重试", async () => {
  get.mockClear();
  post.mockClear();
  csrf.mockClear();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/capabilities")
      return { response: { ok: true, status: 200 }, data: capabilities };
    if (path === "/api/funds/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: {
          canReceipt: true,
          schools: [{ id: "school-1", canReceipt: true }],
        },
      };
    if (path === "/api/enrollment/enrollments")
      return {
        response: { ok: true, status: 200 },
        data: { items: [], page: 0, size: 20, total: 0 },
      };
    if (path === "/api/archive/students")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            {
              id: "student-1",
              studentNo: "S100",
              name: "学员甲",
              schoolId: "school-1",
            },
            {
              id: "student-other-school",
              studentNo: "S200",
              name: "外校学员",
              schoolId: "school-2",
            },
          ],
        },
      };
    throw new Error("unexpected path " + path);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({ response: { ok: false, status: 503 } })
    .mockResolvedValueOnce({ response: { ok: true, status: 201 }, data: {} });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(<EnrollmentWorkspace onUnauthorized={vi.fn()} />);

  await user.click(
    await screen.findByRole("button", { name: "登记学员预收款" }),
  );
  const studentSearch = screen.getByRole("combobox", {
    name: "学员（输入姓名、学员号或电话检索）",
  });
  await user.type(studentSearch, "S100");
  const option = await screen.findByText("S100 学员甲");
  expect(get).toHaveBeenCalledWith(
    "/api/archive/students",
    expect.objectContaining({
      params: {
        query: expect.objectContaining({
          schoolId: "school-1",
          search: "S100",
        }),
      },
    }),
  );
  await user.click(option);
  expect(screen.queryByText("S200 外校学员")).toBeNull();
  await user.type(
    screen.getByRole("spinbutton", { name: "预收金额（元）" }),
    "300",
  );

  await user.click(screen.getByRole("button", { name: "确认收款" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(await screen.findByText(/结果暂时未知/)).toBeTruthy();
  await user.click(screen.getByRole("button", { name: /取\s*消/ }));
  await user.click(screen.getByRole("button", { name: "登记学员预收款" }));
  await user.click(screen.getByRole("button", { name: "确认收款" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[0][0]).toBe("/api/funds/receipts");
  expect(post.mock.calls[0][1].body).toMatchObject({
    schoolId: "school-1",
    studentId: "student-1",
    amount: "300",
  });
  expect(post.mock.calls[1][1].body).toEqual(post.mock.calls[0][1].body);
});

it("多产品报名提交同一学员的独立价格快照并在成功响应时刷新", async () => {
  get.mockClear();
  post.mockClear();
  csrf.mockClear();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/product/sellable")
      return {
        response: { ok: true, status: 200 },
        data: [
          {
            priceVersionId: "price-1",
            productName: "产品一",
            price: "1000.00",
            hours: "10.00",
          },
          {
            priceVersionId: "price-2",
            productName: "产品二",
            price: "500.00",
            hours: "5.00",
          },
        ],
      };
    if (path === "/api/archive/students")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            {
              id: "student-1",
              schoolId: "school-1",
              studentNo: "S100",
              name: "学员甲",
            },
            {
              id: "other",
              schoolId: "school-2",
              studentNo: "S100",
              name: "分校同名",
            },
          ],
        },
      };
    throw new Error("unexpected path " + path);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockResolvedValueOnce({ response: { ok: false, status: 503 } })
    .mockResolvedValueOnce({
      response: { ok: true, status: 201 },
      data: { items: [] },
    });
  const done = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <EnrollmentBatchCreator
      schoolId="school-1"
      onCancel={vi.fn()}
      onCreated={done}
      onUnauthorized={vi.fn()}
    />,
  );

  await user.type(
    screen.getByPlaceholderText("按姓名或学员号检索学员"),
    "S100{enter}",
  );
  await user.click(screen.getByRole("combobox", { name: "选择学员" }));
  const option = await screen.findByText("S100 学员甲");
  expect(screen.queryByText("S100 分校同名")).toBeNull();
  expect(get).toHaveBeenCalledWith(
    "/api/archive/students",
    expect.objectContaining({
      params: {
        query: expect.objectContaining({
          schoolId: "school-1",
          search: "S100",
        }),
      },
    }),
  );
  await user.click(option);
  const products = screen.getByRole("combobox", {
    name: "可售产品（至少两个）",
  });
  await user.click(products);
  await user.click(await screen.findByText(/产品一：1000.00/));
  await user.click(products);
  await user.click(await screen.findByText(/产品二：500.00/));
  await user.click(screen.getByRole("button", { name: "提交多产品报名" }));

  expect(await screen.findByText(/保持表单不变/)).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "提交多产品报名" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[0][0]).toBe("/api/enrollment/enrollments/batch");
  expect(post.mock.calls[0][1].body.items).toHaveLength(2);
  expect(
    post.mock.calls[0][1].body.items.map(
      (item: { studentId: string }) => item.studentId,
    ),
  ).toEqual(["student-1", "student-1"]);
  expect(
    post.mock.calls[0][1].body.items.map(
      (item: { priceVersionId: string }) => item.priceVersionId,
    ),
  ).toEqual(["price-1", "price-2"]);
  expect(post.mock.calls[1][1].body).toEqual(post.mock.calls[0][1].body);
  expect(done).toHaveBeenCalledOnce();
});

it("审核携带读取时的版本", async () => {
  post.mockClear();
  csrf.mockClear();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  const done = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <ApproveButton
      enrollment={enrollment as never}
      onDone={done}
      onError={vi.fn()}
    />,
  );
  await user.click(screen.getByRole("button", { name: /审\s*核/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/enrollment/enrollments/{id}/approve",
  );
  expect(post.mock.calls[0][1].body).toEqual({ expectedVersion: 0 });
  expect(post.mock.calls[0][1].params.path.id).toBe("enrollment-1");
  expect(done).toHaveBeenCalled();
});

it("未生效报名不提供分配入口", () => {
  renderWithClient(
    <AllocateAction
      active={false}
      enrollmentId="pending"
      outstanding="3600"
      receipts={[]}
      onDone={vi.fn()}
      onError={vi.fn()}
    />,
  );
  expect(screen.queryByRole("button", { name: "分配收款" })).toBeNull();
  expect(screen.getByText("报名生效后才可分配收款。")).toBeTruthy();
});

it(
  "分配被拒时提示不覆盖权威金额，撤销收款携带版本",
  { timeout: 15000 },
  async () => {
    csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
    post.mockResolvedValue({ response: { ok: false, status: 409 } });
    const onError = vi.fn();
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    renderWithClient(
      <AllocateAction
        active
        enrollmentId="enrollment-1"
        outstanding="1000.00"
        receipts={[
          {
            id: "receipt-1",
            schoolId: "school-1",
            studentId: "student-1",
            amount: "500.00",
            allocatedAmount: "0.00",
            availableAmount: "500.00",
            method: "CASH",
            occurredOn: "2026-02-10",
            status: "CONFIRMED",
            version: 0,
          } as never,
        ]}
        onDone={vi.fn()}
        onError={onError}
      />,
    );
    await user.click(screen.getByRole("button", { name: /分配收款/ }));
    await user.click(screen.getByRole("button", { name: /确认分配/ }));
    expect(await screen.findByText("请选择收款")).toBeTruthy();
    expect(screen.getByText("请输入金额")).toBeTruthy();
    expect(onError).not.toHaveBeenCalled();
    await user.click(screen.getByRole("combobox", { name: "收款记录" }));
    await user.click(await screen.findByText(/可用 500.00 元/));
    const amount = screen.getByRole("spinbutton", { name: "分配金额（元）" });
    await user.type(amount, "600");
    await user.click(screen.getByRole("button", { name: /确认分配/ }));
    await waitFor(() =>
      expect(onError).toHaveBeenCalledWith(expect.stringContaining("超出可用")),
    );

    renderWithClient(
      <VoidReceiptButton
        receipt={
          {
            id: "receipt-1",
            amount: "500.00",
            status: "CONFIRMED",
            version: 3,
            availableAmount: "500.00",
            occurredOn: "2026-02-10",
            method: "CASH",
          } as never
        }
        onDone={vi.fn()}
        onError={vi.fn()}
      />,
    );
    await user.click(screen.getByRole("button", { name: "误录作废" }));
    await user.type(
      screen.getByRole("textbox", { name: "作废原因" }),
      "模拟未实际收款",
    );
    await user.click(screen.getByRole("button", { name: "确认作废" }));
    await waitFor(() =>
      expect(
        post.mock.calls.some(
          (call) => call[0] === "/api/funds/receipts/{id}/void",
        ),
      ).toBe(true),
    );
    const voidCall = post.mock.calls.find(
      (call) => call[0] === "/api/funds/receipts/{id}/void",
    );
    expect(voidCall![1].body).toEqual({
      expectedVersion: 3,
      reason: "模拟未实际收款",
    });
  },
);

it("课程明细合计校验：课时与费用必须等于价格版本", () => {
  const price = { hours: "4.00", price: "2000.00" };
  // 语文 1 课时 200 + 数学 3 课时 1800 = 4 课时 2000 元。
  expect(
    validateCourseLines(
      [
        { curriculumId: "c-1", hours: "1", amount: "200" },
        { curriculumId: "c-2", hours: "3", amount: "1800" },
      ],
      price,
    ),
  ).toBeNull();
  expect(
    validateCourseLines(
      [{ curriculumId: "c-1", hours: "1", amount: "200" }],
      price,
    ),
  ).toContain("课时合计");
  expect(
    validateCourseLines(
      [
        { curriculumId: "c-1", hours: "1", amount: "200" },
        { curriculumId: "c-1", hours: "3", amount: "1800" },
      ],
      price,
    ),
  ).toBe("同一课程不能重复出现");
  expect(validateCourseLines([{ hours: "4", amount: "2000" }], price)).toBe(
    "每行明细都要选择课程",
  );
});

it("批准减款可选择服务费类别并提交金额、版本和审批单", async () => {
  post.mockClear();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  const done = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <DiscountModal
      enrollmentId="enrollment-1"
      expectedVersion={4}
      reduction
      onCancel={vi.fn()}
      onDone={done}
      onError={vi.fn()}
    />,
  );
  await user.click(screen.getByRole("combobox", { name: "减款类别" }));
  await user.click(await screen.findByText("服务费减款"));
  await user.type(screen.getByRole("spinbutton"), "50");
  await user.click(screen.getByRole("button", { name: "确认减款" }));
  expect(post).not.toHaveBeenCalled();
  await user.type(screen.getByLabelText("原因"), "审核减款");
  await user.type(
    screen.getByLabelText("已通过的特殊减款审批单号"),
    "approval-1",
  );
  await user.click(screen.getByRole("button", { name: "确认减款" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/enrollment/enrollments/{id}/reductions",
  );
  expect(post.mock.calls[0][1]).toMatchObject({
    params: { path: { id: "enrollment-1" } },
    body: {
      action: "SERVICE_FEE_REDUCTION",
      amount: "50",
      expectedVersion: 4,
      approvalId: "approval-1",
      requestId: expect.any(String),
    },
  });
  expect(done).toHaveBeenCalled();
});

it("单产品报名切换检索词清除旧学员，网络中断后原样重试复用请求编号", async () => {
  get.mockReset();
  post.mockReset();
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/archive/students"
        ? {
            items: [
              {
                id: "student-1",
                schoolId: "school-1",
                studentNo: "S100",
                name: "学员甲",
              },
            ],
          }
        : path === "/api/product/sellable"
          ? [
              {
                priceVersionId: "p1",
                productName: "春季课",
                price: "100.00",
                hours: "2.00",
                curriculumId: "math",
              },
            ]
          : [],
  }));
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post
    .mockRejectedValueOnce(new Error("network"))
    .mockResolvedValueOnce({ response: { ok: true, status: 201 } });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const done = vi.fn();
  renderWithClient(
    <EnrollmentCreator
      schoolId="school-1"
      onCancel={vi.fn()}
      onCreated={done}
    />,
  );
  const search = screen.getByPlaceholderText("按姓名或学员号检索学员");
  async function choose() {
    await user.type(search, "S100{enter}");
    await user.click(screen.getByRole("combobox", { name: "选择学员" }));
    await user.click(await screen.findByText("S100 学员甲"));
  }
  await choose();
  await user.clear(search);
  expect(screen.getByRole("dialog").textContent).not.toContain("S100 学员甲");
  await choose();
  await user.click(screen.getByRole("combobox", { name: "可售产品" }));
  await user.click(await screen.findByText(/春季课：100.00/));
  await user.click(screen.getByText("确认登记"));
  await screen.findByText(/报名结果尚未确认/);
  await user.click(screen.getByText("确认登记"));
  await waitFor(() => expect(done).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body).toMatchObject({
    studentId: "student-1",
    priceVersionId: "p1",
    requestId: expect.any(String),
  });
  expect(post.mock.calls[1][1].body).toEqual(post.mock.calls[0][1].body);
});

it("仅服务费报名不展示产品所属课程为实际报名课程", () => {
  renderWithClient(
    <EnrollmentSnapshot
      record={{
        ...enrollment,
        hours: "0.00",
        price: "0.00",
        serviceFee: "120.00",
        netAmount: "120.00",
        courses: [],
      }}
    />,
  );
  expect(screen.getByText("仅服务费")).toBeTruthy();
  expect(screen.getByText("服务费")).toBeTruthy();
  expect(screen.queryByText("少儿英语")).toBeNull();
});
it("预进班登记、撤销、确认均携带会话安全令牌", async () => {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  get.mockImplementation(async (path: string) => ({
    response: { ok: true },
    data:
      path === "/api/teaching/classes"
        ? [{ id: "c", name: "英语新班", status: "ACTIVE" }]
        : {
            items: [
              { id: "p", className: "英语旧班", status: "PENDING", version: 0 },
            ],
          },
  }));
  post.mockClear();
  post.mockResolvedValue({ response: { ok: true } });
  renderWithClient(
    <PreassignmentPanel
      enrollmentId="e"
      schoolId="s"
      canMaintain
      onUnauthorized={vi.fn()}
    />,
  );
  await user.click(
    await screen.findByRole("combobox", { name: "预进班目标班级" }),
  );
  await user.click(await screen.findByText("英语新班"));
  for (const name of ["登记预进班", /撤\s*销/, "确认入班"]) {
    await user.click(await screen.findByRole("button", { name }));
  }
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  for (const [, options] of post.mock.calls)
    expect(options.headers).toEqual({ "X-CSRF-TOKEN": "test" });
}, 30000);
