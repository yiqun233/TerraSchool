import { App } from "antd";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, it, vi } from "vitest";
import { BatchAttendanceDialog } from "./BatchAttendanceDialog";
import { BatchLessonDialog } from "./BatchLessonDialog";
import { TimetablePage } from "./TimetablePage";

import { teachingRangeError } from "./roomBookingClient";
const { get, post } = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrfHeaders: async () => ({ "X-CSRF-TOKEN": "test" }),
}));

it("筛选多人班后从计划首周打开，只查询计划内的日期", async () => {
  get.mockImplementation(async (path: string) => {
    const response = { ok: true, status: 200 };
    if (path.endsWith("/minute-spaces"))
      return { response, data: { items: [] } };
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
            id: "class-0",
            name: "A班",
            status: "ACTIVE",
            classType: "NORMAL",
          },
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
  await user.click(screen.getByRole("button", { name: "批量操作" }));
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/teaching/lessons",
      expect.objectContaining({ params: { query: { classId: "class-1" } } }),
    ),
  );
  expect(
    get.mock.calls.some(
      ([path, opts]) =>
        path === "/api/teaching/lessons" &&
        opts.params.query.classId === "class-0",
    ),
  ).toBe(false);
});

it("冲突检测和教室预订只接受完整的 1 至 62 天范围", () => {
  expect(teachingRangeError("", "2026-03-01")).toBeTruthy();
  expect(teachingRangeError("2026-03-02", "2026-03-01")).toBeTruthy();
  expect(teachingRangeError("2026-03-01", "2026-03-01")).toBeUndefined();
  expect(teachingRangeError("2026-03-01", "2026-05-01")).toBeUndefined();
  expect(teachingRangeError("2026-03-01", "2026-05-02")).toBeTruthy();
});

it("教师改派确认后使用所选周的日期", async () => {
  get.mockClear();
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data: path.endsWith("/minute-spaces")
      ? { items: [] }
      : path.endsWith("capabilities")
        ? { schools: [{ id: "s", name: "学校", maintainable: true }] }
        : path.endsWith("/teachers")
          ? [
              { id: "a", name: "陈老师" },
              { id: "b", name: "王老师" },
            ]
          : path.endsWith("resource-daily-schedule")
            ? { lessons: [] }
            : [],
  }));
  post.mockResolvedValue({ response: { ok: true }, data: { done: 1 } });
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
  async function select(name: string, label: string) {
    await user.click(await screen.findByRole("combobox", { name }));
    await user.click(
      (
        await screen.findAllByText(label, {
          selector: ".ant-select-item-option-content",
        })
      ).at(-1)!,
    );
  }
  await select("课表视图", "按教师");
  await screen.findByRole("combobox", { name: "原教师" });
  await user.click(screen.getByRole("button", { name: "下一周" }));
  await select("原教师", "陈老师");
  await select("新教师", "王老师");
  const weeks = get.mock.calls
    .filter(([path]) => path.endsWith("/reports/timetable"))
    .map(([, args]) => args.params.query);
  expect(weeks.at(-1).from).not.toEqual(weeks[0].from);
  const { from, to } = weeks.at(-1);
  await user.click(screen.getByRole("button", { name: "改派所选周课次" }));
  expect(post).not.toHaveBeenCalled();
  await user.click(await screen.findByRole("button", { name: "确认改派" }));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/teaching/teachers/{teacherId}/lessons/reassign",
      expect.objectContaining({
        headers: { "X-CSRF-TOKEN": "test" },
        body: expect.objectContaining({ from, to, newTeacherId: "b" }),
      }),
    ),
  );
}, 30000);

it("多班批量添加不代选班级，提交使用防伪令牌并明确跳过停课日", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({ response: { ok: true }, data: [] });
  post.mockResolvedValue({
    response: { ok: true },
    data: { created: 1, skipped: [] },
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <App>
        <BatchLessonDialog
          classes={[
            { id: "c1", name: "候选甲", status: "ACTIVE" },
            { id: "c2", name: "候选乙", status: "ACTIVE" },
          ]}
          onClose={vi.fn()}
          onCreated={vi.fn()}
          onUnauthorized={vi.fn()}
        />
      </App>
    </QueryClientProvider>,
  );
  await user.click(screen.getByRole("button", { name: "生成课次" }));
  expect(post).not.toHaveBeenCalled();
  await user.click(screen.getAllByRole("combobox")[0]);
  await user.click(await screen.findByText(/候选乙/));
  await user.click(screen.getByRole("button", { name: "生成课次" }));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/teaching/lessons/batch",
      expect.objectContaining({
        headers: { "X-CSRF-TOKEN": "test" },
        body: expect.objectContaining({
          classId: "c2",
          includeHolidays: false,
        }),
      }),
    ),
  );
}, 30000);

it("批量录入只写变更，不覆盖已有的部分出勤或迟到来源", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string) => ({
    response: { ok: true },
    data: path.endsWith("/members")
      ? ["甲", "乙", "丙"].map((id) => ({
          enrollmentId: id,
          studentName: id,
          status: "ACTIVE",
        }))
      : path.endsWith("/lessons")
        ? [{ id: "l1", lessonDate: "2026-12-29", status: "PUBLISHED" }]
        : path.endsWith("/attendance")
          ? [
              { enrollmentId: "甲", status: "PARTIAL", attendedMinutes: 30 },
              { enrollmentId: "乙", status: "LATE" },
            ]
          : [],
  }));
  post.mockResolvedValue({ response: { ok: true }, data: {} });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <App>
        <BatchAttendanceDialog
          open
          classes={[{ id: "c1", name: "测试班" }]}
          weekStart="2026-12-28"
          weekEnd="2027-01-03"
          onClose={vi.fn()}
          onDone={vi.fn()}
          onUnauthorized={vi.fn()}
        />
      </App>
    </QueryClientProvider>,
  );
  await screen.findByText("部分出勤");
  await user.click(screen.getByRole("button", { name: /未.*录/ }));
  await user.click(screen.getByRole("button", { name: "保存考勤" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.records).toEqual([
    { enrollmentId: "丙", status: "PRESENT", source: "ADMIN" },
  ]);
}, 30000);
