import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { screen, render, fireEvent } from "@testing-library/react";
import { it, expect, vi } from "vitest";
import { RevenuePage } from "./RevenuePage";
const get = vi.hoisted(() => vi.fn());
vi.mock("../../shared/http", () => ({ api: { GET: get } }));
it("班级消费明细读取失败不显示空结果，日期变化关闭下钻", async () => {
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/details")) throw new Error("连接中断");
    const data = path.endsWith("capabilities")
      ? { schools: [{ id: "s", name: "学校" }] }
      : [
          {
            classId: "c",
            className: "寒假班",
            amount: 1800,
            hours: 10,
            lessons: 5,
          },
        ];
    return { response: { ok: true, status: 200 }, data };
  });
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <RevenuePage onUnauthorized={vi.fn()} />
    </QueryClientProvider>,
  );
  fireEvent.click(await screen.findByText("班级明细"));
  expect(await screen.findByText("消费明细加载失败")).toBeTruthy();
  expect(screen.queryByText("暂无明细")).toBeNull();
  const count = get.mock.calls.length;
  fireEvent.change(screen.getByLabelText("结束日期"), {
    target: { value: "" },
  });
  expect(screen.queryByText("消费明细加载失败")).toBeNull();
  expect(screen.queryByLabelText("关键指标")).toBeNull();
  expect(get.mock.calls.length).toBe(count);
});
