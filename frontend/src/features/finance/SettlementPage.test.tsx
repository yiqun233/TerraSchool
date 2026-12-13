import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { SettlementPage } from "./SettlementPage";

const { get } = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock("../../shared/http", () => ({ api: { GET: get }, csrf: vi.fn() }));
// 团体培训与试算抽屉各有自己的请求，这里只验证报名分页，子面板整体替身。
vi.mock("./GroupTrainingPanel", () => ({
  GroupTrainingPanel: () => null,
}));
vi.mock("./SettlementPreviewDrawer", () => ({
  SettlementPreviewDrawer: () => null,
}));

type GetOptions = { params?: { query?: { page?: number } } };

function items(from: number, count: number) {
  return Array.from({ length: count }, (_, index) => ({
    id: `e${from + index}`,
    studentName: `学员${from + index}`,
    enrollmentNo: `E${from + index}`,
    productName: "课程",
    settlementMode: 4,
  }));
}

function renderPage() {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({
          defaultOptions: { queries: { retry: false } },
        })
      }
    >
      <SettlementPage onUnauthorized={() => undefined} />
    </QueryClientProvider>,
  );
}

it("报名按每页 100 条读取，第 101 条要靠加载更多才取到", async () => {
  get.mockImplementation(async (path: string, options?: GetOptions) => {
    if (path === "/api/finance/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { schools: [{ id: "school-1", name: "学校一" }] },
      };
    if (path === "/api/enrollment/enrollments") {
      const page = options?.params?.query?.page;
      return {
        response: { ok: true, status: 200 },
        data: {
          items: page === 0 ? items(1, 100) : items(101, 50),
          page,
          size: 100,
          total: 150,
        },
      };
    }
    throw new Error(`未预期的请求：${path}`);
  });

  renderPage();

  // 服务端 size 上限 100，超出即 400；首屏必须是 100 而不是旧代码写死的 200。
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith("/api/enrollment/enrollments", {
      params: { query: { schoolId: "school-1", page: 0, size: 100 } },
    }),
  );

  await userEvent.click(screen.getByRole("combobox", { name: "报名" }));
  expect(await screen.findByText(/已列出 100 \/ 共 150 条/)).toBeTruthy();

  await userEvent.click(screen.getByRole("button", { name: "加载更多报名" }));

  await waitFor(() =>
    expect(get).toHaveBeenCalledWith("/api/enrollment/enrollments", {
      params: { query: { schoolId: "school-1", page: 1, size: 100 } },
    }),
  );
  expect(await screen.findByText(/已列出 150 \/ 共 150 条/)).toBeTruthy();
});

it("没有下一页时不再显示加载更多", async () => {
  get.mockClear();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/finance/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { schools: [{ id: "school-1", name: "学校一" }] },
      };
    if (path === "/api/enrollment/enrollments")
      return {
        response: { ok: true, status: 200 },
        data: { items: items(1, 3), page: 0, size: 100, total: 3 },
      };
    throw new Error(`未预期的请求：${path}`);
  });

  renderPage();
  await userEvent.click(await screen.findByRole("combobox", { name: "报名" }));
  expect(await screen.findByText(/已列出 3 \/ 共 3 条/)).toBeTruthy();
  expect(screen.queryByRole("button", { name: "加载更多报名" })).toBeNull();
});
