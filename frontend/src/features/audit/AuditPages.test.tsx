import { expect, it, vi, afterEach } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { AuditCenter } from "./AuditCenter";
import { LoginEventsPage } from "./LoginEventsPage";
import { ExternalWritebacksPage } from "./ExternalWritebacksPage";

afterEach(() => {
  vi.unstubAllGlobals();
});

it.each([
  ["登录日志", LoginEventsPage],
  ["外部回写日志", ExternalWritebacksPage],
  ["审计中心", AuditCenter],
] as const)("%s 日期倒置时停止查询且不能导出", async (_, Page) => {
  const request = vi.fn(async (path: string) =>
    Response.json(
      path.endsWith("/schools")
        ? []
        : { schools: [], items: [], total: 0, hasMore: true },
    ),
  );
  vi.stubGlobal("fetch", request);
  render(
    <QueryClientProvider client={new QueryClient()}>
      <Page onUnauthorized={vi.fn()} />
    </QueryClientProvider>,
  );
  const button = (await screen.findByText(/导出 CSV/)).closest("button");
  await waitFor(() => expect(button?.disabled).toBe(false));
  if (Page === AuditCenter) {
    fireEvent.click(screen.getByText("下一页"));
    await waitFor(() =>
      expect(request.mock.calls.some(([path]) => path.includes("page=1"))).toBe(
        true,
      ),
    );
  }
  request.mockClear();
  fireEvent.change(screen.getByLabelText("开始日期"), {
    target: { value: "9999-12-31" },
  });
  await screen.findByText("结束日期不能早于起始日期");
  expect(button?.disabled).toBe(true);
  expect(request).not.toHaveBeenCalled();
});
