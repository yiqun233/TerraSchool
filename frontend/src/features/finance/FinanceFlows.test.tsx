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
