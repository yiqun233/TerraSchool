import { expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import {
  BalanceView,
  CancelHoursModal,
  PrepareRefundModal,
  ConfirmPaidModal,
  RefundPanel,
} from "./RefundPanel";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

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

const balance = {
  studentId: "student-1",
  studentName: "学员甲",
  total: "200.00",
  reserved: "200.00",
  allocated: "800.00",
  available: "0.00",
};

it("账户展示总额、冻结与可用，冻结占满时不能准备退款", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/funds/balance")
      return { response: { ok: true, status: 200 }, data: balance };
    if (path === "/api/funds/refunds")
      return {
        response: { ok: true, status: 200 },
        data: [
          {
            id: "refund-1",
            enrollmentId: "enrollment-1",
            studentId: "student-1",
            amount: "200.00",
            status: "PREPARED",
            version: 0,
            preparedAt: "2026-03-01T00:00:00Z",
          },
        ],
      };
    if (path === "/api/funds/enrollments/{id}/service-fee-refunds")
      return { response: { ok: true, status: 200 }, data: [] };
    throw new Error("unexpected path " + path);
  });
  renderWithClient(
    <RefundPanel
      enrollmentId="enrollment-1"
      studentId="student-1"
      schoolId="school-1"
      courses={[
        {
          curriculumId: "c-1",
          curriculumName: "语文",
          hours: "1.00",
          amount: "200.00",
        },
        {
          curriculumId: "c-2",
          curriculumName: "数学",
          hours: "3.00",
          amount: "1800.00",
        },
      ]}
      onUnauthorized={vi.fn()}
      onChanged={vi.fn()}
    />,
  );
  expect((await screen.findAllByText("200.00")).length).toBeGreaterThan(0);
  const prepare = screen.getByRole("button", {
    name: /准备现金退款/,
  }) as HTMLButtonElement;
  expect(prepare.disabled).toBe(true);
  expect(screen.getByText("待支付")).toBeTruthy();
});

it("退课时提交本次课时与请求身份", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  const done = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <CancelHoursModal
      enrollmentId="enrollment-1"
      onCancel={vi.fn()}
      onDone={done}
      onError={vi.fn()}
    />,
  );
  const hours = screen.getByRole("spinbutton", { name: "本次退课时" });
  await user.type(hours, "2");
  await user.click(screen.getByRole("button", { name: /确认退课时/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/funds/enrollments/{id}/cancel-hours",
  );
  expect(post.mock.calls[0][1].body.hours).toBe("2");
  expect(post.mock.calls[0][1].body.requestId).toBeTruthy();
  expect(done).toHaveBeenCalled();
});

it("执行登记不提供直接确认成功或失败的选项", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "csrf", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const done = vi.fn();
  renderWithClient(
    <ConfirmPaidModal
      refund={{ id: "refund", status: "PREPARED", version: 2, amount: "100" }}
      onCancel={vi.fn()}
      onDone={done}
      onError={vi.fn()}
    />,
  );
  expect(screen.queryByText("核实结果")).toBeNull();
  await user.type(screen.getByLabelText("执行单号"), "EX01");
  await user.click(screen.getByRole("button", { name: "确认登记执行" }));
  await waitFor(() => expect(done).toHaveBeenCalledOnce());
  expect(post.mock.calls[0][1].body).toEqual({
    expectedVersion: 2,
    reference: "EX01",
    result: "EXECUTE",
  });
});
it("确认已付必须填写凭据并携带版本", async () => {
  vi.clearAllMocks();
  const done = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const refund = {
    id: "refund-1",
    enrollmentId: "enrollment-1",
    studentId: "student-1",
    amount: "200.00",
    status: "EXECUTING",
    version: 3,
  };
  renderWithClient(
    <ConfirmPaidModal
      refund={refund as never}
      onCancel={vi.fn()}
      onDone={done}
      onError={vi.fn()}
    />,
  );
  await user.click(screen.getByRole("button", { name: /保存支付结果/ }));
  expect(post).not.toHaveBeenCalled();
  const reference = screen.getByLabelText("支付凭据");
  await user.type(reference, "CASH-2026-0001");
  await user.click(screen.getByRole("button", { name: /保存支付结果/ }));
  expect(post).not.toHaveBeenCalled();
  fireEvent.change(screen.getByLabelText("实际付款时间（上海）"), {
    target: { value: "2026-01-31T23:59:59" },
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  await user.click(screen.getByRole("button", { name: /保存支付结果/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body).toEqual({
    expectedVersion: 3,
    reference: "CASH-2026-0001",
    paidAt: "2026-01-31T23:59:59+08:00",
  });
  expect(done).toHaveBeenCalled();
});

it("余额组件按服务端字符串展示", () => {
  renderWithClient(<BalanceView balance={balance as never} />);
  expect(screen.getByText("总额")).toBeTruthy();
  expect(screen.getByText("冻结")).toBeTruthy();
});

it("普通退课自动携带唯一课程，不提供改额入口", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <CancelHoursModal
      enrollmentId="e1"
      courses={[{ curriculumId: "c1" }]}
      onDone={vi.fn()}
      onCancel={vi.fn()}
      onError={vi.fn()}
    />,
  );
  expect(screen.queryByText(/自定义退费额/)).toBeNull();
  await user.type(screen.getByRole("spinbutton", { name: "本次退课时" }), "1");
  await user.click(screen.getByRole("button", { name: /确认退课时/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.curriculumId).toBe("c1");
});
it("特殊改额缺少原因和他人审批时不提交", async () => {
  vi.clearAllMocks();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const error = vi.fn();
  renderWithClient(
    <CancelHoursModal
      canOverride
      enrollmentId="e1"
      onDone={vi.fn()}
      onCancel={vi.fn()}
      onError={error}
    />,
  );
  await user.type(screen.getByRole("spinbutton", { name: "本次退课时" }), "1");
  await user.type(
    screen.getByRole("spinbutton", { name: /自定义退费额/ }),
    "99",
  );
  await user.click(screen.getByRole("button", { name: /确认退课时/ }));
  await waitFor(() =>
    expect(error).toHaveBeenCalledWith(expect.stringContaining("他人")),
  );
  expect(post).not.toHaveBeenCalled();
});

it("结果不明时禁止取消和重复付款，只允许有权限的对账人核查", async () => {
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/funds/refunds"
        ? [{ id: "u", amount: "20", status: "UNKNOWN", version: 1 }]
        : path === "/api/funds/balance"
          ? balance
          : [],
  }));
  renderWithClient(
    <RefundPanel
      enrollmentId="e"
      studentId="s"
      schoolId="school-1"
      courses={[]}
      canReconcile={false}
      canReconcileRefund
      onUnauthorized={vi.fn()}
      onChanged={vi.fn()}
    />,
  );
  expect(await screen.findByText("待对账 · 已冻结")).toBeTruthy();
  expect(screen.queryByText("确认未付并取消")).toBeNull();
  expect(screen.queryByText("登记支付结果")).toBeNull();
  expect(screen.getByText("核实结果")).toBeTruthy();
});

it("退款按原收款提交审批，定金不能选作来源", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "csrf", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 201 } });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const done = vi.fn();
  renderWithClient(
    <PrepareRefundModal
      enrollmentId="e1"
      available="30"
      receipts={[
        {
          id: "receipt123456",
          method: "CASH",
          occurredOn: "2026-02-10",
          status: "CONFIRMED",
          availableAmount: "30",
        },
        {
          id: "receipt654321",
          method: "CASH",
          occurredOn: "2026-02-10",
          purpose: "DEPOSIT",
          status: "CONFIRMED",
          availableAmount: "30",
        },
      ]}
      onCancel={vi.fn()}
      onDone={done}
    />,
  );
  await user.type(screen.getByLabelText("已核实的原付款人或单位"), "家长");
  await user.type(screen.getByLabelText("退款原因及核验依据"), "已核对");
  await user.type(screen.getByLabelText("申请总金额"), "20");
  await user.click(screen.getByRole("combobox", { name: "原收款" }));
  expect(screen.queryByText(/654321/)).toBeNull();
  await user.click(
    await screen.findByText("2026-02-10 CASH 可退 30 元 · 123456"),
  );
  await user.type(screen.getByLabelText("本来源金额"), "20");
  for (const [code, message] of [
    ["APPROVAL_BELOW_CONTROL_FLOOR", /审批层级低于上级要求/],
    ["APPROVAL_STAGE_NO_APPROVER", /缺少可独立办理的审批人/],
  ] as const) {
    post.mockResolvedValueOnce({
      response: { ok: false, status: 409 },
      error: { code },
    });
    await user.click(screen.getByRole("button", { name: "提交审批并冻结" }));
    expect(
      (await screen.findByText(message)).closest('[role="dialog"]'),
    ).not.toBeNull();
    expect(done).not.toHaveBeenCalled();
  }
  await user.click(screen.getByRole("button", { name: "提交审批并冻结" }));
  await waitFor(() => expect(done).toHaveBeenCalledOnce());
  expect(post.mock.calls[0][0]).toBe("/api/approval/requests");
  expect(post.mock.calls[0][1].body).toMatchObject({
    action: "CASH_REFUND",
    amount: "20",
    payee: "家长",
    refundSources: [{ receiptId: "receipt123456", amount: "20" }],
  });
});

it("冲正按原单和当前步骤办理，必须填写核实依据", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data: path.endsWith("hours-reversals")
      ? [
          {
            id: "original",
            stage: 1,
            hours: "2.00",
            amount: "200.00",
            released: "80.00",
            proof: "凭证001",
          },
        ]
      : path.endsWith("balance")
        ? balance
        : [],
  }));
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const changed = vi.fn();
  renderWithClient(
    <RefundPanel
      enrollmentId="e"
      studentId="s"
      schoolId="school"
      courses={[]}
      canReconcile={false}
      onUnauthorized={vi.fn()}
      onChanged={changed}
      reversalAllowed={(code) => code === "HOURS_REVERSAL_VERIFY"}
    />,
  );
  const user = userEvent.setup();
  await user.click(await screen.findByRole("button", { name: "业务核实" }));
  expect(screen.getByText(/凭证001/)).toBeTruthy();
  const confirm = screen.getByRole("button", {
    name: "确认办理",
  }) as HTMLButtonElement;
  expect(confirm.disabled).toBe(true);
  await user.type(
    screen.getByPlaceholderText("填写核实依据或办理意见"),
    "已核对原单",
  );
  await user.click(confirm);
  await waitFor(() => expect(changed).toHaveBeenCalledOnce());
  expect(post).toHaveBeenCalledWith(
    "/api/funds/enrollments/{id}/hours-reversals/{original}",
    expect.objectContaining({
      params: { path: { id: "e", original: "original" } },
      body: { action: "VERIFY", attempt: 1, note: "已核对原单" },
    }),
  );
});

it("实际追回须用同一学员的新收款，原收款和定金不能重复关联", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data: path.endsWith("/refunds")
      ? [
          {
            id: "paid",
            status: "PAID",
            studentId: "s",
            sourceReceiptId: "origin",
            recoveredAmount: "80.00",
            recoveryReceiptIds: ["used"],
            amount: "200.00",
          },
        ]
      : path.endsWith("balance")
        ? balance
        : [],
  }));
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const changed = vi.fn();
  const receipt = {
    status: "CONFIRMED",
    amount: "200.00",
    availableAmount: "200.00",
    studentId: "s",
    method: "CASH",
    occurredOn: "2026-12-22",
  };
  renderWithClient(
    <RefundPanel
      enrollmentId="e"
      studentId="s"
      schoolId="school"
      courses={[]}
      receipts={[
        { ...receipt, id: "origin" },
        { ...receipt, id: "deposit", purpose: "DEPOSIT" },
        { ...receipt, id: "other", studentId: "other" },
        { ...receipt, id: "excess" },
        { ...receipt, id: "used", amount: "80", availableAmount: "80" },
        { ...receipt, id: "recovered", amount: "120", availableAmount: "120" },
      ]}
      canReconcileRefund
      canReconcile={false}
      onUnauthorized={vi.fn()}
      onChanged={changed}
    />,
  );
  const user = userEvent.setup();
  await user.click(await screen.findByRole("button", { name: "核实追回" }));
  expect(screen.getByText(/待追回 120.00/)).toBeTruthy();
  await user.click(screen.getByRole("combobox", { name: "追回收款单" }));
  expect(
    screen.queryByText(
      /CASH.*origin|CASH.*deposit|CASH.*other|CASH.*used|CASH.*excess/,
    ),
  ).toBeNull();
  await user.click(await screen.findByText(/CASH.*recovered/));
  await user.type(
    screen.getByPlaceholderText("填写实际追回凭证及核实依据"),
    "回单001",
  );
  await user.click(screen.getByRole("button", { name: "确认关联" }));
  await waitFor(() => expect(changed).toHaveBeenCalledOnce());
  expect(post).toHaveBeenCalledWith(
    "/api/funds/refunds/{id}/recovery",
    expect.objectContaining({
      params: { path: { id: "paid" } },
      body: { receiptId: "recovered", proof: "回单001" },
    }),
  );
});
it("项目退费驳回保留轮次及真实消费说明", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data: path.endsWith("hours-reversals")
      ? [
          {
            id: "fee",
            kind: "SERVICE",
            stage: 2,
            attempt: 3,
            amount: "100.00",
            released: "75.00",
          },
        ]
      : path.endsWith("balance")
        ? balance
        : [],
  }));
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  renderWithClient(
    <RefundPanel
      enrollmentId="e"
      studentId="s"
      schoolId="school"
      courses={[]}
      canReconcile={false}
      onUnauthorized={vi.fn()}
      onChanged={vi.fn()}
      reversalAllowed={(code) => code === "HOURS_REVERSAL_APPROVE"}
    />,
  );
  const user = userEvent.setup();
  await user.click(await screen.findByRole("button", { name: /驳\s*回/ }));
  expect(screen.getByText(/已发生的额外消费保留/)).toBeTruthy();
  await user.type(screen.getByPlaceholderText("填写终止原因"), "凭证不足");
  await user.click(screen.getByRole("button", { name: "确认办理" }));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/funds/enrollments/{id}/hours-reversals/{original}",
      expect.objectContaining({
        body: { action: "REJECT_APPROVE", attempt: 3, note: "凭证不足" },
      }),
    ),
  );
});

it("变更去向附带授权和银行尾号", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "csrf", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 201 } });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const done = vi.fn();
  renderWithClient(
    <PrepareRefundModal
      enrollmentId="e1"
      available="30"
      receipts={[
        {
          id: "receipt123456",
          method: "CASH",
          occurredOn: "2026-02-10",
          status: "CONFIRMED",
          availableAmount: "30",
        },
        {
          id: "receipt654321",
          method: "CASH",
          occurredOn: "2026-02-10",
          purpose: "DEPOSIT",
          status: "CONFIRMED",
          availableAmount: "30",
        },
      ]}
      onCancel={vi.fn()}
      onDone={done}
    />,
  );
  await user.click(screen.getByText("申请变更收款人或渠道"));
  await user.type(screen.getByLabelText("实际收款人或单位"), "代理人");
  await user.click(screen.getByRole("combobox", { name: "实际退款渠道" }));
  await user.click(await screen.findByText("银行转账"));
  await user.type(screen.getByLabelText("收款账号末四位"), "1234");
  await user.type(screen.getByLabelText("变更原因"), "销户");
  await user.type(screen.getByLabelText("身份核实及授权凭据编号"), "A01");
  await user.type(screen.getByLabelText("已核实的原付款人或单位"), "家长");
  await user.type(screen.getByLabelText("退款原因及核验依据"), "已核对");
  await user.type(screen.getByLabelText("申请总金额"), "20");
  await user.click(screen.getByRole("combobox", { name: "原收款" }));
  expect(screen.queryByText(/654321/)).toBeNull();
  await user.click(
    await screen.findByText("2026-02-10 CASH 可退 30 元 · 123456"),
  );
  await user.type(screen.getByLabelText("本来源金额"), "20");
  await user.click(screen.getByRole("button", { name: "提交审批并冻结" }));
  await waitFor(() => expect(done).toHaveBeenCalledOnce());
  expect(post.mock.calls[0][1].body.destination).toEqual({
    recipient: "代理人",
    channel: "BANK",
    bankTail: "1234",
    reason: "销户",
    authorizationRef: "A01",
  });
});
