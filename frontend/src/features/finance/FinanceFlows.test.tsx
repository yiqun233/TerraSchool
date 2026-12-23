import { App } from "antd";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import {
  fireEvent,
  render,
  screen,
  within,
  waitFor,
} from "@testing-library/react";
import { it, vi, expect, beforeEach } from "vitest";
import { financeAmount } from "./financeDisplay";
import { MonthSettlementPage } from "./MonthSettlementPage";
import { ReceiptReviewWorkspace } from "../funds/ReceiptReviewWorkspace";
const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));
vi.mock("../../app/session", () => ({
  useSession: () => ({
    permissions: {
      grantedActions: [
        "FINANCE_SETTLEMENT_MAINTAIN",
        "FINANCE_SETTLEMENT_REOPEN",
        "RECEIPT_REVIEW_WITHDRAW",
        "REVIEW_DELEGATE",
        "REVIEW_DELEGATE_DECIDE",
      ],
    },
  }),
}));
vi.mock("../shared/schoolDictionaryLabels", () => ({
  PAYMENT_METHODS: [],
  useSchoolDictionaryLabels: () => ({ label: (s: string) => s }),
}));
const schools = [{ id: "a", name: "中心校" }];
function mount(ui: React.ReactNode) {
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <App>{ui}</App>
    </QueryClientProvider>,
  );
}
beforeEach(() => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "token", token: "test" });
  get.mockImplementation(async (path: string, { params }) => {
    const data = path.endsWith("capabilities")
      ? { schools }
      : path.endsWith("/preview")
        ? { period: params.query.period, schoolId: "a", receivable: "12345.60" }
        : path.endsWith("/receipt-reviews") && params.query.mode === "DETAIL"
          ? [
              {
                receiptId: "r1",
                studentName: "测试学员",
                status: "CONFIRMED",
                reviewed: false,
                amount: "1500.00",
              },
            ]
          : [];
    return { response: { status: 200, ok: true }, data };
  });
});
it("金额保留十进制精度，区分零值和缺失", () => {
  expect(financeAmount("0")).toBe("0.00");
  expect(financeAmount(null)).toBe("—");
  expect(financeAmount("-12345678901234567.1234")).toBe(
    "-12,345,678,901,234,567.1234",
  );
});
it("月结固化先核对学校、期间与金额，取消不写入", async () => {
  mount(<MonthSettlementPage onUnauthorized={vi.fn()} />);
  await screen.findByText("12,345.60");
  fireEvent.click(screen.getByText("固化为快照"));
  const dialog = await screen.findByRole("dialog");
  expect(dialog.textContent).toContain("中心校");
  expect(dialog.textContent).toContain(
    (screen.getByLabelText("结算月份") as HTMLInputElement).value,
  );
  expect(dialog.textContent).toContain("12,345.60");
  fireEvent.click(within(dialog).getByRole("button", { name: /取\s*消/ }));
  expect(post).not.toHaveBeenCalled();
});
it("审核切换日期即清除旧选择，日期倒置不发送请求", async () => {
  mount(<ReceiptReviewWorkspace onUnauthorized={vi.fn()} />);
  fireEvent.click(await screen.findByText("明细"));
  await screen.findByText("测试学员");
  fireEvent.click(screen.getByText(/选择待审核/));
  expect(screen.getByText(/批量审核（1）/)).toBeTruthy();
  fireEvent.change(screen.getByLabelText("开始日期"), {
    target: { value: "2001-01-01" },
  });
  await waitFor(() => expect(screen.getByText(/批量审核（0）/)).toBeTruthy());
  const count = get.mock.calls.length;
  fireEvent.change(screen.getByLabelText("结束日期"), {
    target: { value: "2000-01-01" },
  });
  await screen.findByText("请选择有效的起止日期");
  expect(get.mock.calls.length).toBe(count);
  expect(post).not.toHaveBeenCalled();
});
it("月结请求网络中断后保留确认窗口，原样重试复用同一个请求编号", async () => {
  post
    .mockRejectedValueOnce(new Error("offline"))
    .mockResolvedValueOnce({ response: { status: 200, ok: true } });
  mount(<MonthSettlementPage onUnauthorized={vi.fn()} />);
  await screen.findByText("12,345.60");
  fireEvent.click(screen.getByText("固化为快照"));
  const dialog = await screen.findByRole("dialog");
  const submit = within(dialog).getByRole("button", { name: "确认固化" });
  fireEvent.click(submit);
  await within(dialog).findByText(/网络中断/);
  fireEvent.click(submit);
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  const id = post.mock.calls[0][1].body.requestId;
  expect(id).toBeTruthy();
  expect(post.mock.calls[1][1].body.requestId).toBe(id);
});

it("缴费反审核只显示在本人审核行，提交原审核时间和原因", async () => {
  get.mockImplementation(async (path: string, { params }) => ({
    response: { ok: true, status: 200 },
    data: path.endsWith("capabilities")
      ? { schools }
      : params.query.mode === "DETAIL"
        ? [
            {
              receiptId: "mine",
              studentName: "自审限制",
              status: "CONFIRMED",
              selfCollected: true,
            },
            {
              receiptId: "other",
              studentName: "他人",
              status: "CONFIRMED",
              reviewed: true,
              ownReview: false,
            },
            {
              receiptId: "approved",
              studentName: "已核",
              status: "CONFIRMED",
              reviewed: true,
              ownReview: true,
              reviewedAt: "2026-10-02T02:00:00Z",
              amount: "80.00",
            },
          ]
        : [],
  }));
  post.mockResolvedValueOnce({
    response: { ok: false, status: 409 },
    error: { code: "RECEIPT_REVIEW_CLOSED" },
  });
  mount(<ReceiptReviewWorkspace onUnauthorized={vi.fn()} />);
  fireEvent.click(await screen.findByText("明细"));
  await screen.findByText("本人经办，待他人审核");
  fireEvent.click(screen.getByText(/选择待审核/));
  expect(screen.getByText(/批量审核（0）/)).toBeTruthy();
  fireEvent.click(screen.getByText("反审核"));
  const dialog = await screen.findByRole("dialog");
  fireEvent.change(within(dialog).getByLabelText("反审核原因"), {
    target: { value: "凭证待核" },
  });
  fireEvent.click(within(dialog).getByText("确认反审核"));
  await within(dialog).findByText(/收款期或审核期已锁月/);
  expect(post.mock.calls[0][1].body).toMatchObject({
    receiptId: "approved",
    reviewedAt: "2026-10-02T02:00:00Z",
    reason: "凭证待核",
  });
});
it("月结预览突出待审笔数，阻止确认", async () => {
  get.mockImplementation(async (path: string, { params }) => ({
    response: { ok: true, status: 200 },
    data: path.endsWith("capabilities")
      ? { schools }
      : path.endsWith("/preview")
        ? {
            period: params.query.period,
            schoolId: "a",
            pendingReceiptCount: 2,
            settlement: { id: "m", status: "DRAFT", version: 1 },
          }
        : [],
  }));
  mount(<MonthSettlementPage onUnauthorized={vi.fn()} />);
  await screen.findByText(/2 笔收款尚未完成独立审核/);
  expect(
    (screen.getByRole("button", { name: "确认月结" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
});

it("代办审批核对原审核和凭据，申请人不能自批", async () => {
  get.mockImplementation(async (path: string, { params }) => ({
    response: { ok: true, status: 200 },
    data: path.endsWith("capabilities")
      ? { schools }
      : params.query.mode === "DETAIL"
        ? [true, false].map((ownDelegation, i) => ({
            schoolId: "a",
            receiptId: "r" + i,
            studentName: "待审" + i,
            reviewed: true,
            reviewedAt: "2026-12-23T01:00:00Z",
            reviewedBy: "原财务",
            amount: "38",
            delegationId: "d" + i,
            ownDelegation,
            delegationApplicant: "主管",
            delegationReason: "LEAVE · 凭证423",
          }))
        : [],
  }));
  post.mockResolvedValueOnce({
    response: { ok: false, status: 409 },
    error: { code: "DELEGATION_CHANGED" },
  });
  mount(<ReceiptReviewWorkspace onUnauthorized={vi.fn()} />);
  fireEvent.click(await screen.findByText("明细"));
  await screen.findByText("撤销申请");
  fireEvent.click(screen.getByText("批准反审核"));
  const dialog = await screen.findByRole("dialog");
  expect(dialog.textContent).toContain("休假 · 凭证423");
  fireEvent.change(within(dialog).getByLabelText("处理意见及核实依据"), {
    target: { value: "已核实休假记录" },
  });
  fireEvent.click(within(dialog).getByText("确认提交"));
  await within(dialog).findByText(/代办申请、原审核或申请人权限已变化/);
  expect(post.mock.calls[0][1].body).toMatchObject({
    operation: "APPROVE",
    receiptId: "r1",
    delegationId: "d1",
    reason: "已核实休假记录",
  });
});
