import { afterEach, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { SalesReportPage } from "./SalesReportPage";

const { get, downloadCsv, session } = vi.hoisted(() => ({
  get: vi.fn(),
  downloadCsv: vi.fn(),
  session: {
    permissions: { grantedActions: ["REPORT_READ", "REPORT_EXPORT"] },
  },
}));

vi.mock("../../shared/http", () => ({
  api: { GET: get },
  downloadCsv,
  SessionExpired: class SessionExpired extends Error {},
}));
vi.mock("../../app/session", () => ({ useSession: () => session }));

afterEach(() => {
  get.mockReset();
  downloadCsv.mockReset();
  session.permissions = {
    grantedActions: ["REPORT_READ", "REPORT_EXPORT"],
  };
});

const CAPABILITIES = { schools: [{ id: "school-1", name: "测试学校" }] };

const REPORT = {
  schoolId: "school-1",
  schoolName: "测试学校",
  from: "2026-03-01",
  to: "2026-03-31",
  groupBy: "SCHOOL",
  receiptCount: 2,
  collected: "1000.00",
  tuitionCollected: "900.00",
  serviceFeeCollected: "100.00",
  refundCount: 1,
  refunded: "200.00",
  net: "800.00",
  tuitionNet: "700.00",
  serviceFeeNet: "100.00",
  rows: [
    {
      key: "school-1",
      label: "测试学校",
      receiptCount: 2,
      collected: "1000.00",
      tuitionCollected: "900.00",
      serviceFeeCollected: "100.00",
      refundCount: 1,
      refunded: "200.00",
      net: "800.00",
      tuitionNet: "700.00",
      serviceFeeNet: "100.00",
    },
  ],
  note: "实收按收款发生日计入、退款按实际付款日计入，净额=实收−退款。",
};

function serve(report: unknown = REPORT) {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/reports/capabilities")
      return { data: CAPABILITIES, response: { status: 200, ok: true } };
    if (path === "/api/reports/sales")
      return { data: report, response: { status: 200, ok: true } };
    throw new Error("用例没有准备 " + path);
  });
}

function renderPage() {
  const onUnauthorized = vi.fn();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <SalesReportPage onUnauthorized={onUnauthorized} />
    </QueryClientProvider>,
  );
  return { onUnauthorized };
}

it("按学校展示实收、退款、净额与学费服务费拆分", async () => {
  serve();
  renderPage();

  expect(await screen.findByText(/^合计：实收/)).toBeTruthy();
  expect(screen.getAllByText("测试学校").length).toBeGreaterThan(0);
  const stats = within(screen.getByLabelText("关键指标"));
  expect(stats.getByText("1000.00")).toBeTruthy();
  expect(stats.getByText("200.00")).toBeTruthy();
  expect(stats.getByText("800.00")).toBeTruthy();
  expect(stats.getByText("900.00 / 100.00")).toBeTruthy();
  expect(get).toHaveBeenCalledWith(
    "/api/reports/sales",
    expect.objectContaining({
      params: expect.objectContaining({
        query: expect.objectContaining({
          schoolId: "school-1",
          groupBy: "SCHOOL",
        }),
      }),
    }),
  );
});

it("切换分组重算查询，导出带同样的分组口径", async () => {
  serve();
  downloadCsv.mockResolvedValue(true);
  const user = userEvent.setup();
  renderPage();

  await screen.findByText(/^合计：实收/);
  await user.click(screen.getByText("按校区"));
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/reports/sales",
      expect.objectContaining({
        params: expect.objectContaining({
          query: expect.objectContaining({ groupBy: "CAMPUS" }),
        }),
      }),
    ),
  );

  await user.click(screen.getByRole("button", { name: "导出 CSV" }));
  await waitFor(() => expect(downloadCsv).toHaveBeenCalledTimes(1));
  const [path, filename] = downloadCsv.mock.calls[0];
  expect(String(path)).toContain("/api/reports/sales/export?");
  expect(String(path)).toContain("groupBy=CAMPUS");
  expect(String(filename)).toMatch(/^销售额-CAMPUS-/);
});

it("没有 REPORT_EXPORT 时不显示导出按钮", async () => {
  session.permissions = { grantedActions: ["REPORT_READ"] };
  serve();
  renderPage();

  await screen.findByText(/^合计：实收/);
  expect(screen.queryByRole("button", { name: "导出 CSV" })).toBeNull();
});
