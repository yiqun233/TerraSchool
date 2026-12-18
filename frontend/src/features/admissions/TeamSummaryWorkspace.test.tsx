import { expect, it, vi } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { TeamSummaryWorkspace } from "./TeamSummaryWorkspace";

const get = vi.hoisted(() => vi.fn());
vi.mock("../../shared/http", () => ({
  api: { GET: get },
  downloadCsv: vi.fn(),
}));

it("看板日期缺失或倒置时暂停统计并禁止导出，修正后恢复", async () => {
  get.mockImplementation(async (path: string) => ({
    response: { ok: true },
    data: path.endsWith("/capabilities")
      ? { schools: [{ id: "school", name: "一校" }] }
      : { rows: [{ ownerId: "one", ownerName: "招生一组" }] },
  }));
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <TeamSummaryWorkspace onUnauthorized={vi.fn()} />
    </QueryClientProvider>,
  );
  await screen.findByText("招生一组");
  const start = screen.getByLabelText("开始日期");
  const original = (start as HTMLInputElement).value;
  const button = screen.getByText(/导出 CSV/).closest("button");
  get.mockClear();
  fireEvent.change(start, { target: { value: "" } });
  screen.getByText("请选择开始日期和结束日期");
  expect(button?.disabled).toBe(true);
  fireEvent.change(start, { target: { value: "9999-12-31" } });
  screen.getByText("结束日期不能早于开始日期");
  expect(button?.disabled).toBe(true);
  expect(get).not.toHaveBeenCalled();
  fireEvent.change(start, { target: { value: original } });
  await screen.findByText("招生一组");
});
