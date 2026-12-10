import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { RoomAdjustmentsTab } from "./RoomAdjustmentsTab";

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

type MockGetOptions = {
  params?: {
    query?: { status?: string; page?: number };
  };
};

const openAdjustment = {
  id: "adj-1",
  schoolId: "school-1",
  lessonId: "lesson-1",
  classId: "class-1",
  className: "待调整班级A",
  roomId: "room-1",
  roomName: "101教室",
  lessonDate: "2026-05-02",
  startsAt: "09:00",
  endsAt: "10:00",
  lessonStatus: "PUBLISHED",
  reason: "ROOM_UNAVAILABLE",
  source: "RESOURCE_BLOCK",
  status: "OPEN",
  detail: "教室临时不可用影响课次",
  version: 7,
};

const secondOpenAdjustment = {
  ...openAdjustment,
  id: "adj-2",
  className: "待调整班级B",
  lessonDate: "2026-05-03",
};

const resolvedAdjustment = {
  ...openAdjustment,
  id: "adj-3",
  className: "已解除班级",
  status: "RESOLVED",
  resolvedAt: "2026-05-03T10:00:00Z",
  resolveNote: "已换到 102 教室",
  version: 8,
};

it("默认查 OPEN 并遵守返回分页，可切换到已解除历史", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string, init?: MockGetOptions) => {
    if (path !== "/api/teaching/room-adjustments")
      return { response: { ok: true, status: 200 }, data: {} };
    const query = init?.params?.query;
    if (query?.status === "RESOLVED") {
      return {
        response: { ok: true, status: 200 },
        data: { items: [resolvedAdjustment], page: 0, size: 20, total: 1 },
      };
    }
    return {
      response: { ok: true, status: 200 },
      data: {
        items: query?.page === 0 ? [openAdjustment] : [secondOpenAdjustment],
        page: query?.page ?? 0,
        size: 20,
        total: 45,
      },
    };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <RoomAdjustmentsTab
      schoolId="school-1"
      canMaintain={false}
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );

  expect(await screen.findByText("待调整班级A")).toBeTruthy();
  expect(get).toHaveBeenCalledWith(
    "/api/teaching/room-adjustments",
    expect.objectContaining({
      params: {
        query: { schoolId: "school-1", status: "OPEN", page: 0, size: 20 },
      },
    }),
  );
  expect(screen.getByText("第 1 页 · 每页 20 条 · 共 45 条")).toBeTruthy();
  expect(screen.getByText("教室临时不可用")).toBeTruthy();
  expect(screen.getByText("教室预订")).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "下一页" }));
  expect(await screen.findByText("待调整班级B")).toBeTruthy();
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/teaching/room-adjustments",
      expect.objectContaining({
        params: {
          query: { schoolId: "school-1", status: "OPEN", page: 1, size: 20 },
        },
      }),
    ),
  );
  expect(screen.getByText("第 2 页 · 每页 20 条 · 共 45 条")).toBeTruthy();

  await user.click(screen.getByRole("combobox", { name: "待调整状态" }));
  await user.click(
    await screen.findByText(/已解除历史/, {
      selector: ".ant-select-item-option-content",
    }),
  );
  expect(await screen.findByText("已解除班级")).toBeTruthy();
  expect(screen.getByText("已解除")).toBeTruthy();
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/teaching/room-adjustments",
      expect.objectContaining({
        params: {
          query: {
            schoolId: "school-1",
            status: "RESOLVED",
            page: 0,
            size: 20,
          },
        },
      }),
    ),
  );
  expect(screen.getByText("第 1 页 · 每页 20 条 · 共 1 条")).toBeTruthy();
});

it("逐条处理携带 expectedVersion 和处理说明，并刷新列表", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: { items: [openAdjustment], page: 0, size: 20, total: 1 },
  });
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: { ...openAdjustment, status: "RESOLVED", version: 8 },
  });
  const onMessage = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <RoomAdjustmentsTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={onMessage}
    />,
  );
  expect(await screen.findByText("待调整班级A")).toBeTruthy();
  await user.click(screen.getByRole("button", { name: /处\s*理/ }));
  expect(await screen.findByRole("dialog")).toBeTruthy();
  await user.type(screen.getByLabelText("处理说明"), "已换到 102 教室");
  await user.click(screen.getByRole("button", { name: "确认解除" }));

  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/teaching/room-adjustments/{id}/resolve",
  );
  expect(post.mock.calls[0][1].params).toEqual({ path: { id: "adj-1" } });
  expect(post.mock.calls[0][1].body).toEqual({
    expectedVersion: 7,
    note: "已换到 102 教室",
  });
  await waitFor(() =>
    expect(onMessage).toHaveBeenCalledWith(
      "已解除待调整记录，历史仍可按已解除状态查询",
    ),
  );
  await waitFor(() =>
    expect(
      get.mock.calls.filter(
        ([path]) => path === "/api/teaching/room-adjustments",
      ),
    ).toHaveLength(2),
  );
  await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
});

it("只读账号没有逐条处理入口", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: { items: [openAdjustment], page: 0, size: 20, total: 1 },
  });
  renderWithClient(
    <RoomAdjustmentsTab
      schoolId="school-1"
      canMaintain={false}
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );
  expect(await screen.findByText("待调整班级A")).toBeTruthy();
  expect(screen.queryByRole("button", { name: "处理" })).toBeNull();
  expect(screen.queryByRole("dialog")).toBeNull();
});

it("读取权限或网络失败时显示错误状态，不伪装成空列表", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({
    response: { ok: false, status: 403 },
    data: undefined,
  });
  renderWithClient(
    <RoomAdjustmentsTab
      schoolId="school-1"
      canMaintain={false}
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );
  expect(await screen.findByText("无法读取待调整课次")).toBeTruthy();
  expect(screen.queryByText("暂无待调整课次")).toBeNull();
  expect(screen.getByRole("button", { name: /重\s*试/ })).toBeTruthy();
});
