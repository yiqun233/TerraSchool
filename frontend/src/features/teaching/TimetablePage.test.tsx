import { App } from "antd";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, it, vi } from "vitest";
import { TimetablePage } from "./TimetablePage";

const { get } = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock("../../shared/http", () => ({ api: { GET: get }, csrf: vi.fn() }));

it("筛选多人班后从计划首周打开，只查询计划内的日期", async () => {
  get.mockImplementation(async (path: string) => {
    const response = { ok: true, status: 200 };
    if (path === "/api/teaching/capabilities")
      return {
        response,
        data: {
          schools: [{ id: "school-1", name: "学校", maintainable: true }],
        },
      };
    if (path === "/api/teaching/classes")
      return {
        response,
        data: [
          {
            id: "class-1",
            name: "周末试排班",
            status: "ACTIVE",
            classType: "NORMAL",
            beginsOn: "2026-12-02",
            endsOn: "2026-12-03",
          },
        ],
      };
    if (path === "/api/teaching/reports/resource-daily-schedule")
      return {
        response,
        data: { lessons: [], total: 0, missingTeacher: 0, missingRoom: 0 },
      };
    return { response, data: [] };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <App>
        <TimetablePage onUnauthorized={vi.fn()} />
      </App>
    </QueryClientProvider>,
  );
  await user.click(await screen.findByRole("combobox", { name: "按班级筛选" }));
  await user.click(
    await screen.findByText("周末试排班", {
      selector: ".ant-select-item-option-content",
    }),
  );
  expect(
    await screen.findByText("班级计划 2026-12-02 至 2026-12-03"),
  ).toBeTruthy();
  expect(
    (screen.getByRole("button", { name: "下一周" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
  await waitFor(() => {
    const selectedDayQueries = get.mock.calls
      .filter(
        ([path, params]) =>
          path === "/api/teaching/reports/resource-daily-schedule" &&
          params.params.query.classId === "class-1",
      )
      .map(([, params]) => params.params.query.day);
    expect(selectedDayQueries.sort()).toEqual(["2026-12-02", "2026-12-03"]);
  });
});
