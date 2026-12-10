import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { SchedulePlanner, SchedulePreviewCard } from "./SchedulePlanner";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

function renderWithClient(ui: React.ReactElement) {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      {ui}
    </QueryClientProvider>,
  );
}

it("预览卡片展示可排与跳过数量，并把原因码翻译成中文", () => {
  render(
    <SchedulePreviewCard
      preview={{
        classId: "class-1",
        total: 6,
        available: 2,
        skipped: 4,
        teacherName: "教师甲",
        roomName: "教室乙",
        roomCapacity: 30,
        slots: [
          {
            lessonDate: "2026-05-02",
            startsAt: "09:00",
            endsAt: "10:00",
            available: true,
          },
          {
            lessonDate: "2026-05-09",
            startsAt: "09:00",
            endsAt: "10:00",
            available: false,
            reason: "TEACHER_CLASH",
          },
          {
            lessonDate: "2026-05-16",
            startsAt: "09:00",
            endsAt: "10:00",
            available: false,
            reason: "DUPLICATE",
          },
          {
            lessonDate: "2026-05-23",
            startsAt: "09:00",
            endsAt: "10:00",
            available: true,
          },
          {
            lessonDate: "2026-05-30",
            startsAt: "09:00",
            endsAt: "10:00",
            available: false,
            reason: "NO_FEASIBLE_RESOURCE_PAIR",
            severity: "HARD",
          },
          {
            lessonDate: "2026-06-06",
            startsAt: "09:00",
            endsAt: "10:00",
            available: false,
            reason: "ROOM_CAPACITY_INSUFFICIENT",
            severity: "HARD",
          },
        ],
      }}
    />,
  );
  expect(screen.getByText(/可排\s*2/)).toBeTruthy();
  expect(screen.getByText(/跳过\s*4/)).toBeTruthy();
  expect(screen.getByText("教师已有课")).toBeTruthy();
  expect(screen.getByText("该时段已存在课次")).toBeTruthy();
  expect(screen.getByText("所选日期范围内无可行的教师与教室组合")).toBeTruthy();
  expect(screen.getByText("所选教室容量不足以容纳当前班级学员")).toBeTruthy();
  expect(screen.getByText("2026-05-02")).toBeTruthy();
  expect(screen.getByText("教师：教师甲；教室：教室乙")).toBeTruthy();
  // 已知容量不显示“未维护”提示。
  expect(screen.queryByText("教室容量未维护")).toBeNull();
});

it("实际挂载自动排课弹窗时选中同名教室第二项，提交对应 roomId 并提示容量未维护", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  get.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/classes/{id}/room-options") {
      return {
        response: { ok: true, status: 200 },
        data: [
          {
            id: "room-a",
            name: "同名教室",
            code: "A-101",
            campusName: "甲校区",
            capacity: 30,
            available: true,
            reason: "",
          },
          {
            id: "room-b",
            name: "同名教室",
            code: "B-202",
            campusName: "乙校区",
            capacity: null,
            available: true,
            reason: "教室容量未维护",
          },
        ],
      };
    }
    return { response: { ok: true, status: 200 }, data: [] };
  });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/classes/{id}/schedule/preview") {
      return {
        response: { ok: true, status: 200 },
        data: {
          classId: "class-1",
          total: 1,
          available: 1,
          skipped: 0,
          roomName: "同名教室",
          roomCapacity: null,
          slots: [
            {
              lessonDate: "2026-05-02",
              startsAt: "09:00",
              endsAt: "10:00",
              available: true,
            },
          ],
        },
      };
    }
    if (path === "/api/teaching/classes/{id}/schedule/confirm") {
      return {
        response: { ok: true, status: 200 },
        data: { created: 1, skipped: 0, skippedDates: [] },
      };
    }
    return { response: { ok: false, status: 404 }, data: undefined };
  });

  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <SchedulePlanner
      classId="class-1"
      onClose={vi.fn()}
      onScheduled={vi.fn()}
      onUnauthorized={vi.fn()}
    />,
  );

  await user.type(screen.getByLabelText("开始日期"), "2026-05-02");
  await user.type(screen.getByLabelText("结束日期"), "2026-05-23");
  await user.type(screen.getByLabelText("开始时间"), "09:00");
  await user.type(screen.getByLabelText("结束时间"), "10:00");
  await user.click(screen.getByRole("combobox", { name: "每周" }));
  await user.click(
    await screen.findByText("周六", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.keyboard("{Escape}");

  // 教室候选由当前班级和首日/时段触发，而不是再查组织学校选项。
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/teaching/classes/{id}/room-options",
      expect.objectContaining({
        params: {
          path: { id: "class-1" },
          query: { day: "2026-05-02", startsAt: "09:00", endsAt: "10:00" },
        },
        signal: expect.anything(),
      }),
    ),
  );
  await user.click(screen.getByRole("combobox", { name: "教室" }));
  // 两项同名，用编码/校区定位第二项，确保提交的是页面实际选中的实体。
  await user.click(
    await screen.findByText(/B-202/, {
      selector: ".ant-select-item-option-content",
    }),
  );

  // 裸 AntD 会为两字中文按钮插入空格，实际无障碍名称为“预 览”。
  await user.click(screen.getByRole("button", { name: /^预\s*览$/ }));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/teaching/classes/{id}/schedule/preview",
      expect.objectContaining({ params: { path: { id: "class-1" } } }),
    ),
  );
  const previewCall = post.mock.calls.find(
    ([path]) => path === "/api/teaching/classes/{id}/schedule/preview",
  );
  expect(previewCall?.[1].body.roomId).toBe("room-b");
  expect(await screen.findByText("教室容量未维护")).toBeTruthy();

  // 确认复用预览过的规则，不会按当前表单重新拼出另一间教室。
  await user.click(screen.getByRole("button", { name: "确认生成" }));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/teaching/classes/{id}/schedule/confirm",
      expect.objectContaining({
        params: { path: { id: "class-1" } },
        body: expect.objectContaining({ roomId: "room-b" }),
      }),
    ),
  );
});
