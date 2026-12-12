import { afterEach, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MonthlyReportPage } from "./MonthlyReportPage";

const { get, post, csrf, downloadCsv, session } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
  downloadCsv: vi.fn(),
  session: {
    permissions: {
      grantedActions: [
        "REPORT_READ",
        "REPORT_EXPORT",
        "REPORT_MONTHLY_FINALIZE",
      ],
    },
  },
}));

vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf,
  downloadCsv,
  SessionExpired: class SessionExpired extends Error {},
}));
vi.mock("../../app/session", () => ({ useSession: () => session }));

afterEach(() => {
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  downloadCsv.mockReset();
  session.permissions = {
    grantedActions: ["REPORT_READ", "REPORT_EXPORT", "REPORT_MONTHLY_FINALIZE"],
  };
});

const CAPABILITIES = { schools: [{ id: "school-1", name: "测试学校" }] };

const DRAFT = {
  schoolId: "school-1",
  schoolName: "测试学校",
  period: "2026-03",
  status: "DRAFT",
  provisional: true,
  generatedAt: "2026-04-01T02:00:00Z",
  blocks: [
    {
      key: "ADMISSIONS",
      label: "招生",
      metrics: [
        {
          key: "converted",
          label: "转学员",
          value: "5",
          previous: "4",
          change: "1",
          changeRate: "25.00",
          unit: "人",
        },
      ],
      note: "登记按客户建档时间归月。",
    },
  ],
  note: "该月尚未定稿，数据按当前业务事实实时计算。",
};

const FINALIZED = {
  ...DRAFT,
  status: "FINALIZED",
  provisional: false,
  finalizedAt: "2026-04-02T02:00:00Z",
  finalizedByName: "admin",
  note: "该月报告已定稿，读取的是定稿时保存的快照。",
};

function serve(overrides: Record<string, unknown> = {}) {
  const routes: Record<string, unknown> = {
    "/api/reports/capabilities": CAPABILITIES,
    "/api/reports/monthly": DRAFT,
    ...overrides,
  };
  get.mockImplementation(async (path: string) => {
    if (!(path in routes)) throw new Error("用例没有准备 " + path);
    return { data: routes[path], response: { status: 200, ok: true } };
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
      <MonthlyReportPage onUnauthorized={onUnauthorized} />
    </QueryClientProvider>,
  );
  return { onUnauthorized };
}

it("实时计算的月份标出状态并按区块展示环比", async () => {
  serve();
  renderPage();

  expect(await screen.findByText("实时计算")).toBeTruthy();
  const panel = within(await screen.findByRole("region", { name: "招生" }));
  expect(panel.getByText("转学员")).toBeTruthy();
  expect(panel.getByText("5")).toBeTruthy();
  expect(panel.getByText("25.00%")).toBeTruthy();
  expect(panel.getByText("登记按客户建档时间归月。")).toBeTruthy();
  expect(
    within(screen.getByLabelText("关键指标")).getByText("5 人"),
  ).toBeTruthy();
  expect(get).toHaveBeenCalledWith(
    "/api/reports/monthly",
    expect.objectContaining({
      params: expect.objectContaining({
        query: expect.objectContaining({ schoolId: "school-1" }),
      }),
    }),
  );
});

it("定稿提交 requestId 与期间，成功后读取快照状态", async () => {
  serve();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "token" });
  post.mockImplementation(async () => ({
    data: FINALIZED,
    response: { status: 200, ok: true },
  }));
  const user = userEvent.setup();
  renderPage();

  await screen.findByText("实时计算");
  await user.click(screen.getByRole("button", { name: "定稿本月报告" }));
  await user.click(await screen.findByRole("button", { name: "确认定稿" }));

  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  const [path, options] = post.mock.calls[0];
  expect(path).toBe("/api/reports/monthly/finalize");
  expect(options.body.schoolId).toBe("school-1");
  expect(options.body.period).toMatch(/^\d{4}-\d{2}$/);
  expect(options.body.requestId).toMatch(/^[0-9a-f-]{36}$/);
  expect(options.headers["X-CSRF-TOKEN"]).toBe("token");
});

it("已定稿月份不再提供定稿按钮，导出走月度 CSV", async () => {
  serve({ "/api/reports/monthly": FINALIZED });
  downloadCsv.mockResolvedValue(true);
  const user = userEvent.setup();
  renderPage();

  expect(await screen.findByText("已定稿")).toBeTruthy();
  expect(screen.queryByRole("button", { name: "定稿本月报告" })).toBeNull();
  expect(screen.getByText(/定稿于/)).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "导出 CSV" }));
  await waitFor(() => expect(downloadCsv).toHaveBeenCalledTimes(1));
  const [path, filename] = downloadCsv.mock.calls[0];
  expect(String(path)).toContain("/api/reports/monthly/export?");
  expect(String(path)).toContain("schoolId=school-1");
  expect(String(filename)).toMatch(/^月度运营报告-\d{4}-\d{2}\.csv$/);
});

it("没有 REPORT_MONTHLY_FINALIZE 时不显示定稿按钮", async () => {
  session.permissions = { grantedActions: ["REPORT_READ", "REPORT_EXPORT"] };
  serve();
  renderPage();

  await screen.findByText("实时计算");
  expect(screen.queryByRole("button", { name: "定稿本月报告" })).toBeNull();
});
