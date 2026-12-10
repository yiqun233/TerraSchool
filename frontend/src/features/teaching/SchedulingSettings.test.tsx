import { expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import {
  BlocksTab,
  PolicyTab,
  SchedulingSettings,
  SchoolCalendarTab,
} from "./SchedulingSettings";

const { get, post, del, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  del: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post, DELETE: del },
  csrf,
}));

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
    path?: { kind?: string };
    query?: {
      includeRevoked?: boolean;
      schoolId?: string;
      page?: number;
      size?: number;
    };
  };
};

type ResourceRow = {
  id: string;
  schoolId: string;
  name: string;
};

const TEACHER_RESOURCES: ResourceRow[] = [
  { id: "teacher-1", schoolId: "school-1", name: "张老师" },
];
const ROOM_RESOURCES: ResourceRow[] = [
  { id: "room-1", schoolId: "school-1", name: "101教室" },
  { id: "room-2", schoolId: "school-1", name: "102教室" },
];

function resourcePage(items: ResourceRow[], page = 0, total = items.length) {
  return {
    response: { ok: true, status: 200 },
    data: { items, page, size: 100, total },
  };
}

/** 模拟契约省略 total 的响应：前端不能把本页 fetched 当成权威总数。 */
function resourcePageWithoutTotal(items: ResourceRow[], page = 0) {
  return {
    response: { ok: true, status: 200 },
    data: { items, page, size: 100 },
  };
}

function mockGetWithResources(blocksData: unknown[] = []) {
  get.mockImplementation(async (path: string, init?: MockGetOptions) => {
    if (path === "/api/teaching/resource-blocks")
      return { response: { ok: true, status: 200 }, data: blocksData };
    if (path === "/api/organization/resources/{kind}") {
      const kind = init?.params?.path?.kind;
      return resourcePage(kind === "ROOM" ? ROOM_RESOURCES : TEACHER_RESOURCES);
    }
    if (path === "/api/organization/resources/{kind}/options") {
      // 旧组织选项接口按契约返回学校选项数组；资源下拉不得再使用或显示它。
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "school-1", name: "测试学校" }],
      };
    }
    return { response: { ok: true, status: 200 }, data: [] };
  });
}

function roomPreview(overrides: Record<string, unknown> = {}) {
  return {
    schoolId: "school-1",
    roomId: "room-1",
    roomName: "101教室",
    blockDate: "2026-05-02",
    startsAt: "09:00",
    endsAt: "10:00",
    affectedLessonCount: 1,
    truncated: false,
    lessons: [
      {
        lessonId: "lesson-1",
        classId: "class-1",
        className: "周末数学班",
        lessonDate: "2026-05-02",
        startsAt: "09:00",
        endsAt: "10:00",
        status: "PUBLISHED",
        version: 1,
      },
    ],
    detailsVisible: true,
    impactToken: "impact-1",
    ...overrides,
  };
}

async function chooseRoom(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByRole("combobox", { name: "资源类型" }));
  await user.click(
    await screen.findByText("教室", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/organization/resources/{kind}",
      expect.objectContaining({
        params: {
          path: { kind: "ROOM" },
          query: { schoolId: "school-1", page: 0, size: 100 },
        },
      }),
    ),
  );
  await user.click(screen.getByRole("combobox", { name: "资源" }));
  await user.click(
    await screen.findByText("101教室", {
      selector: ".ant-select-item-option-content",
    }),
  );
}

async function fillRoomForm(
  user: ReturnType<typeof userEvent.setup>,
  values: {
    date?: string;
    startsAt?: string;
    endsAt?: string;
    reason?: string;
  } = {},
) {
  await chooseRoom(user);
  await user.type(screen.getByLabelText("日期"), values.date ?? "2026-05-02");
  await user.type(screen.getByLabelText("开始"), values.startsAt ?? "09:00");
  await user.type(screen.getByLabelText("结束"), values.endsAt ?? "10:00");
  if (values.reason)
    await user.type(screen.getByLabelText("原因"), values.reason);
}

async function runRoomPreview(
  user: ReturnType<typeof userEvent.setup>,
  values: {
    date?: string;
    startsAt?: string;
    endsAt?: string;
    reason?: string;
  } = {},
) {
  await fillRoomForm(user, values);
  await user.click(screen.getByRole("button", { name: /预览教室预订影响/ }));
  await screen.findByText("教室预订影响预览");
}

function previewCall() {
  return post.mock.calls.find(
    ([path]) => path === "/api/teaching/resource-blocks/preview",
  );
}

function createCall() {
  return post.mock.calls.find(
    ([path]) => path === "/api/teaching/resource-blocks",
  );
}

it("策略页先预览规则影响，再按版本确认保存", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  const saved = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <PolicyTab
      schoolId="school-1"
      canMaintain
      policy={{
        schoolId: "school-1",
        blockTeacherUnavailable: true,
        blockRoomUnavailable: false,
        minGapMinutes: 15,
        version: 3,
      }}
      onError={vi.fn()}
      onMessage={vi.fn()}
      onSaved={saved}
    />,
  );
  const gap = screen.getByRole("spinbutton", {
    name: /教师两节课之间最小间隔/,
  });
  expect((gap as HTMLInputElement).value).toBe("15");
  await user.clear(gap);
  await user.type(gap, "30");
  await user.click(
    screen.getByRole("switch", {
      name: "已维护的跨校区通勤时间不足时（发布阶段）",
    }),
  );
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  expect(await screen.findByText("排课策略影响预览")).toBeTruthy();
  expect(screen.getByText(/教师最小课间从 15 分钟调整为 30 分钟/)).toBeTruthy();
  expect(
    screen.getByText(/已维护的跨校区通勤时间不足时将阻断发布/),
  ).toBeTruthy();
  expect(screen.getByText(/距离未维护时仍仅提示、不阻断/)).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
  await user.click(screen.getByRole("button", { name: "确认保存策略" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe("/api/teaching/schedule-policy");
  expect(post.mock.calls[0][1].body).toMatchObject({
    blockTeacherUnavailable: true,
    blockRoomUnavailable: false,
    minGapMinutes: 30,
    requireCampusDistance: true,
    expectedVersion: 3,
  });
  expect(saved).toHaveBeenCalled();
});

it("修改策略输入后清除旧预览并阻止未预览保存", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <PolicyTab
      schoolId="school-1"
      canMaintain
      policy={{
        schoolId: "school-1",
        blockTeacherUnavailable: true,
        blockRoomUnavailable: true,
        minGapMinutes: 0,
        minutesPerHour: 60,
        requireCampusDistance: false,
        version: 2,
      }}
      onError={vi.fn()}
      onMessage={vi.fn()}
      onSaved={vi.fn()}
    />,
  );
  const gap = screen.getByRole("spinbutton", {
    name: /教师两节课之间最小间隔/,
  });
  await user.clear(gap);
  await user.type(gap, "15");
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  expect(await screen.findByText("排课策略影响预览")).toBeTruthy();
  expect(
    (
      screen.getByRole("button", {
        name: "确认保存策略",
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(false);

  await user.clear(gap);
  await user.type(gap, "30");
  expect(
    (
      screen.getByRole("button", {
        name: "确认保存策略",
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(true);
  expect(screen.queryByText("排课策略影响预览")).toBeNull();
  expect(post).not.toHaveBeenCalled();
});

it("不可用时间列表展示资源与时段，无维护权限时不显示新增表单", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks")
      return {
        response: { ok: true, status: 200 },
        data: [
          {
            id: "b1",
            teacherId: "t1",
            teacherName: "张老师",
            blockDate: "2026-05-02",
            startsAt: "09:00",
            endsAt: "18:00",
            reason: "休假",
          },
        ],
      };
    return { response: { ok: true, status: 200 }, data: [] };
  });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain={false}
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );
  expect(await screen.findByText("教师：张老师")).toBeTruthy();
  expect(screen.getByText("休假")).toBeTruthy();
  expect(screen.queryByRole("button", { name: /新\s*增/ })).toBeNull();
});

it("登记停课日并按版本取消，保留校历结果", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  const closures = {
    response: { ok: true, status: 200 },
    data: [
      {
        id: "closure-1",
        schoolId: "school-1",
        closedOn: "2026-11-14",
        reason: "校历休息日",
        active: true,
        version: 0,
      },
    ],
  };
  get.mockImplementation(async (path: string) =>
    path === "/api/teaching/conflicts"
      ? {
          response: { ok: true },
          data: [
            {
              lessonId: "lesson-1",
              className: "周末数学班",
              startsAt: "09:00",
              endsAt: "10:00",
            },
          ],
        }
      : closures,
  );
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <SchoolCalendarTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );
  expect(await screen.findByText("校历休息日")).toBeTruthy();
  await user.type(screen.getByLabelText("停课日期"), "2026-11-14");
  await user.type(screen.getByLabelText("原因"), "校历休息日");
  await user.click(screen.getByRole("button", { name: "登记停课日" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe("/api/teaching/school-closures");
  expect(post.mock.calls[0][1].body).toEqual({
    schoolId: "school-1",
    closedOn: "2026-11-14",
    reason: "校历休息日",
  });
  expect(await screen.findByText("周末数学班")).toBeTruthy();
  expect(get).toHaveBeenCalledWith(
    "/api/teaching/conflicts",
    expect.objectContaining({
      params: {
        query: {
          schoolId: "school-1",
          from: "2026-11-14",
          to: "2026-11-14",
          type: "SCHOOL_CLOSED",
        },
      },
    }),
  );
  await user.click(screen.getByRole("button", { name: /取\s*消/ }));
  await user.click(await screen.findByRole("button", { name: "取消停课" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[1][0]).toBe(
    "/api/teaching/school-closures/{id}/cancel",
  );
  expect(post.mock.calls[1][1].body).toEqual({ expectedVersion: 0 });
  await waitFor(() => expect(screen.queryByText("周末数学班")).toBeNull());
});

it("教室预订先预览，确认只提交同轮令牌和同一事实", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  mockGetWithResources();
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return { response: { ok: true, status: 200 }, data: roomPreview() };
    if (path === "/api/teaching/resource-blocks")
      return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
    return { response: { ok: true, status: 200 }, data: {} };
  });
  const onError = vi.fn();
  const onMessage = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={onError}
      onMessage={onMessage}
    />,
  );
  await runRoomPreview(user, { reason: "教研" });

  const preview = previewCall();
  expect(preview?.[1].body).toEqual({
    schoolId: "school-1",
    roomId: "room-1",
    blockDate: "2026-05-02",
    startsAt: "09:00",
    endsAt: "10:00",
    reason: "教研",
  });
  expect(createCall()).toBeUndefined();
  expect(await screen.findByText("周末数学班")).toBeTruthy();
  expect(screen.getByText(/受影响未来课次：\s*1/)).toBeTruthy();
  expect(screen.queryByText("impact-1")).toBeNull();

  await user.click(screen.getByRole("button", { name: "确认登记教室预订" }));
  await waitFor(() => expect(createCall()).toBeDefined());
  const created = createCall();
  expect(created?.[1].body).toMatchObject({
    schoolId: "school-1",
    roomId: "room-1",
    blockDate: "2026-05-02",
    startsAt: "09:00",
    endsAt: "10:00",
    reason: "教研",
    impactToken: "impact-1",
    confirmed: true,
  });
  expect(created?.[1].body.requestId).toMatch(
    /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i,
  );
  await waitFor(() => expect(onMessage).toHaveBeenCalledWith("已新增教室预订"));
  expect(onError).not.toHaveBeenCalled();
  await waitFor(() =>
    expect(screen.queryByText("教室预订影响预览")).toBeNull(),
  );
  await waitFor(() =>
    expect(
      get.mock.calls.filter(
        ([path]) => path === "/api/teaching/resource-blocks",
      ),
    ).toHaveLength(2),
  );
});

it("资源下拉按当前学校读取教室而不是学校选项，预览使用所选教室 ID", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  const targetRoom = {
    id: "room-a15-02",
    schoolId: "school-1",
    name: "A15-02预订教室",
  };
  const otherSchoolRoom = {
    id: "room-other-school",
    schoolId: "school-2",
    name: "外校教室",
  };
  get.mockImplementation(async (path: string, init?: MockGetOptions) => {
    if (path === "/api/teaching/resource-blocks")
      return { response: { ok: true, status: 200 }, data: [] };
    if (path === "/api/organization/resources/{kind}/options") {
      // 旧接口的 type=SCHOOL 返回学校；若误用，下拉会出现“测试学校”。
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "school-1", name: "测试学校" }],
      };
    }
    if (path === "/api/organization/resources/{kind}") {
      return init?.params?.path?.kind === "ROOM"
        ? resourcePage([targetRoom, otherSchoolRoom])
        : resourcePage(TEACHER_RESOURCES);
    }
    return { response: { ok: true, status: 200 }, data: [] };
  });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return {
        response: { ok: true, status: 200 },
        data: roomPreview({ roomId: targetRoom.id, roomName: targetRoom.name }),
      };
    return { response: { ok: true, status: 200 }, data: {} };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );

  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/organization/resources/{kind}",
      expect.objectContaining({
        params: {
          path: { kind: "TEACHER" },
          query: { schoolId: "school-1", page: 0, size: 100 },
        },
      }),
    ),
  );
  await user.click(screen.getByRole("combobox", { name: "资源类型" }));
  await user.click(
    await screen.findByText("教室", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/organization/resources/{kind}",
      expect.objectContaining({
        params: {
          path: { kind: "ROOM" },
          query: { schoolId: "school-1", page: 0, size: 100 },
        },
      }),
    ),
  );
  expect(
    get.mock.calls.some(
      ([path]) => path === "/api/organization/resources/{kind}/options",
    ),
  ).toBe(false);

  await user.click(screen.getByRole("combobox", { name: "资源" }));
  const targetOption = await screen.findByText("A15-02预订教室", {
    selector: ".ant-select-item-option-content",
  });
  expect(screen.queryByText("测试学校")).toBeNull();
  expect(screen.queryByText("外校教室")).toBeNull();
  await user.click(targetOption);
  await user.type(screen.getByLabelText("日期"), "2026-05-02");
  await user.type(screen.getByLabelText("开始"), "09:00");
  await user.type(screen.getByLabelText("结束"), "10:00");
  await user.click(screen.getByRole("button", { name: /预览教室预订影响/ }));

  await waitFor(() => expect(previewCall()).toBeDefined());
  expect(previewCall()?.[1].body).toMatchObject({
    schoolId: "school-1",
    roomId: "room-a15-02",
  });
});

it("资源列表首次只读 page=0，点击加载更多后才读 page=1 并可搜索选择首屏外资源", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  const firstPage: ResourceRow[] = Array.from({ length: 100 }, (_, index) => ({
    id: `room-first-${index}`,
    schoolId: "school-1",
    name: `首屏教室${index}`,
  }));
  const targetRoom = {
    id: "room-a15-02",
    schoolId: "school-1",
    name: "A15-02预订教室",
  };
  get.mockImplementation(async (path: string, init?: MockGetOptions) => {
    if (path === "/api/teaching/resource-blocks")
      return { response: { ok: true, status: 200 }, data: [] };
    if (path === "/api/organization/resources/{kind}") {
      if (init?.params?.path?.kind !== "ROOM")
        return resourcePage(TEACHER_RESOURCES);
      const page = init?.params?.query?.page ?? 0;
      // 模拟契约省略 total：首页满 100 条，前端只能据此认为可能还有下一页。
      return page === 0
        ? resourcePageWithoutTotal(firstPage, 0)
        : resourcePageWithoutTotal([targetRoom], 1);
    }
    return { response: { ok: true, status: 200 }, data: [] };
  });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return {
        response: { ok: true, status: 200 },
        data: roomPreview({ roomId: targetRoom.id, roomName: targetRoom.name }),
      };
    return { response: { ok: true, status: 200 }, data: {} };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );

  await user.click(screen.getByRole("combobox", { name: "资源类型" }));
  await user.click(
    await screen.findByText("教室", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/organization/resources/{kind}",
      expect.objectContaining({
        params: {
          path: { kind: "ROOM" },
          query: { schoolId: "school-1", page: 0, size: 100 },
        },
      }),
    ),
  );
  const roomPageCalls = () =>
    get.mock.calls.filter(
      ([path, init]) =>
        path === "/api/organization/resources/{kind}" &&
        init?.params?.path?.kind === "ROOM",
    );
  // 初始只允许 page=0，不能因为首屏满页就在挂载时自动继续翻页。
  expect(roomPageCalls()).toHaveLength(1);
  expect(roomPageCalls()[0]?.[1]?.params?.query?.page).toBe(0);

  await user.click(screen.getByRole("combobox", { name: "资源" }));
  await user.type(screen.getByRole("combobox", { name: "资源" }), "A15-02");
  expect(
    await screen.findByText("当前已加载资源中无匹配，可加载更多资源继续查找"),
  ).toBeTruthy();

  await user.click(screen.getByRole("button", { name: /加载更多资源/ }));
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/organization/resources/{kind}",
      expect.objectContaining({
        params: {
          path: { kind: "ROOM" },
          query: { schoolId: "school-1", page: 1, size: 100 },
        },
      }),
    ),
  );
  // 加载下一页不会清空搜索输入，目标资源出现后可继续选中。
  const resourceSearch = screen.getByRole("combobox", {
    name: "资源",
  }) as HTMLInputElement;
  expect(resourceSearch.value).toBe("A15-02");
  await user.click(
    await screen.findByText("A15-02预订教室", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.type(screen.getByLabelText("日期"), "2026-05-02");
  await user.type(screen.getByLabelText("开始"), "09:00");
  await user.type(screen.getByLabelText("结束"), "10:00");
  await user.click(screen.getByRole("button", { name: /预览教室预订影响/ }));

  await waitFor(() => expect(previewCall()).toBeDefined());
  expect(previewCall()?.[1].body).toMatchObject({
    schoolId: "school-1",
    roomId: "room-a15-02",
  });
});

it("已知 total 未取满但下一页返回空页时，加载更多显示错误而不是谎称空列表", async () => {
  vi.clearAllMocks();
  const firstPage: ResourceRow[] = Array.from({ length: 100 }, (_, index) => ({
    id: `room-first-${index}`,
    schoolId: "school-1",
    name: `首屏教室${index}`,
  }));
  get.mockImplementation(async (path: string, init?: MockGetOptions) => {
    if (path === "/api/teaching/resource-blocks")
      return { response: { ok: true, status: 200 }, data: [] };
    if (path === "/api/organization/resources/{kind}") {
      if (init?.params?.path?.kind !== "ROOM")
        return resourcePage(TEACHER_RESOURCES);
      const page = init?.params?.query?.page ?? 0;
      // 已知 total=150，但第 2 页提前为空：不能静默接受这份不完整结果。
      return page === 0
        ? resourcePage(firstPage, 0, 150)
        : resourcePage([], 1, 150);
    }
    return { response: { ok: true, status: 200 }, data: [] };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );

  await user.click(screen.getByRole("combobox", { name: "资源类型" }));
  await user.click(
    await screen.findByText("教室", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/organization/resources/{kind}",
      expect.objectContaining({
        params: {
          path: { kind: "ROOM" },
          query: { schoolId: "school-1", page: 0, size: 100 },
        },
      }),
    ),
  );
  expect(
    get.mock.calls.some(
      ([path, init]) =>
        path === "/api/organization/resources/{kind}" &&
        init?.params?.path?.kind === "ROOM" &&
        init?.params?.query?.page === 1,
    ),
  ).toBe(false);

  await user.click(screen.getByRole("combobox", { name: "资源" }));
  await user.click(screen.getByRole("button", { name: /加载更多资源/ }));
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/organization/resources/{kind}",
      expect.objectContaining({
        params: {
          path: { kind: "ROOM" },
          query: { schoolId: "school-1", page: 1, size: 100 },
        },
      }),
    ),
  );

  expect(await screen.findByText("无法加载更多资源，请稍后重试")).toBeTruthy();
  // 已加载页仍保留，但错误状态不能被“没有可选择的资源”掩盖。
  expect(screen.queryByText("没有可选择的资源")).toBeNull();
});

type TestUser = ReturnType<typeof userEvent.setup>;

const invalidationCases: Array<[string, (user: TestUser) => Promise<void>]> = [
  [
    "日期",
    async (user) => {
      const input = screen.getByLabelText("日期");
      await user.clear(input);
      await user.type(input, "2026-05-03");
    },
  ],
  [
    "开始时间",
    async (user) => {
      const input = screen.getByLabelText("开始");
      await user.clear(input);
      await user.type(input, "10:00");
    },
  ],
  [
    "原因",
    async (user) => {
      const input = screen.getByLabelText("原因");
      await user.clear(input);
      await user.type(input, "改期");
    },
  ],
  [
    "资源",
    async (user) => {
      await user.click(screen.getByRole("combobox", { name: "资源" }));
      await user.click(
        await screen.findByText("102教室", {
          selector: ".ant-select-item-option-content",
        }),
      );
    },
  ],
];

it.each(invalidationCases)(
  "修改%s使旧预览和旧令牌失效，不能确认",
  async (_label, mutate) => {
    vi.clearAllMocks();
    csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
    mockGetWithResources();
    post.mockImplementation(async (path: string) => {
      if (path === "/api/teaching/resource-blocks/preview")
        return { response: { ok: true, status: 200 }, data: roomPreview() };
      return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
    });
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    renderWithClient(
      <BlocksTab
        schoolId="school-1"
        canMaintain
        onError={vi.fn()}
        onMessage={vi.fn()}
      />,
    );
    await runRoomPreview(user, { reason: "教研" });
    expect(
      screen.getByRole("button", { name: "确认登记教室预订" }),
    ).toBeTruthy();

    await mutate(user);
    await waitFor(() =>
      expect(
        screen.queryByRole("button", { name: "确认登记教室预订" }),
      ).toBeNull(),
    );
    expect(createCall()).toBeUndefined();
  },
);

it("隐藏明细时只显示中性提示，不泄露数量、截断、课程或令牌，但仍带令牌确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  mockGetWithResources();
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return {
        response: { ok: true, status: 200 },
        data: roomPreview({
          detailsVisible: false,
          affectedLessonCount: null,
          truncated: true,
          lessons: [
            {
              lessonId: "secret-lesson",
              className: "绝密班级",
              lessonDate: "2026-05-02",
              startsAt: "09:00",
              endsAt: "10:00",
              status: "PUBLISHED",
            },
          ],
          impactToken: "hidden-token",
        }),
      };
    return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );
  await runRoomPreview(user);

  expect(
    screen.getByText("当前账号无教务读取明细权限，请按本次令牌确认"),
  ).toBeTruthy();
  expect(screen.queryByText(/受影响未来课次/)).toBeNull();
  expect(screen.queryByText(/截断|仅展示前/)).toBeNull();
  expect(screen.queryByText(/没有受影响的未来课次/)).toBeNull();
  expect(screen.queryByText("绝密班级")).toBeNull();
  expect(screen.queryByText("hidden-token")).toBeNull();

  await user.click(screen.getByRole("button", { name: "确认登记教室预订" }));
  await waitFor(() => expect(createCall()).toBeDefined());
  expect(createCall()?.[1].body).toMatchObject({
    impactToken: "hidden-token",
    confirmed: true,
  });
});

const impactTokenCases: Array<[string, string | undefined]> = [
  ["缺失", undefined],
  ["为空串", ""],
];

it.each(impactTokenCases)(
  "预览影响令牌%s时拒绝确认且不提交创建",
  async (_label, impactToken) => {
    vi.clearAllMocks();
    csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
    mockGetWithResources();
    post.mockImplementation(async (path: string) => {
      if (path === "/api/teaching/resource-blocks/preview")
        return {
          response: { ok: true, status: 200 },
          data: roomPreview({ impactToken }),
        };
      return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
    });
    const onError = vi.fn();
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    renderWithClient(
      <BlocksTab
        schoolId="school-1"
        canMaintain
        onError={onError}
        onMessage={vi.fn()}
      />,
    );
    await fillRoomForm(user, { reason: "教研" });
    await user.click(screen.getByRole("button", { name: /预览教室预订影响/ }));

    await waitFor(() =>
      expect(onError).toHaveBeenCalledWith(expect.stringContaining("影响令牌")),
    );
    expect(
      screen.queryByRole("button", { name: "确认登记教室预订" }),
    ).toBeNull();
    expect(createCall()).toBeUndefined();
  },
);

it("预览令牌按服务端原值进入创建请求，不裁剪首尾空白", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  mockGetWithResources();
  // 令牌在契约中是不透明字符串：首尾空白也是凭证的一部分，不能被前端规范化。
  const rawImpactToken = "  opaque-impact-token  ";
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return {
        response: { ok: true, status: 200 },
        data: roomPreview({ impactToken: rawImpactToken }),
      };
    return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );
  await runRoomPreview(user, { reason: "教研" });
  await user.click(screen.getByRole("button", { name: "确认登记教室预订" }));

  await waitFor(() => expect(createCall()).toBeDefined());
  expect(createCall()?.[1].body.impactToken).toBe(rawImpactToken);
});

it("预览回显与本次输入不一致时拒绝确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  mockGetWithResources();
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return {
        response: { ok: true, status: 200 },
        data: roomPreview({ roomId: "room-2" }),
      };
    return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
  });
  const onError = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={onError}
      onMessage={vi.fn()}
    />,
  );
  await fillRoomForm(user, { reason: "教研" });
  await user.click(screen.getByRole("button", { name: /预览教室预订影响/ }));

  await waitFor(() =>
    expect(onError).toHaveBeenCalledWith(
      "预览回显与本次输入不一致，请重新预览。",
    ),
  );
  expect(screen.queryByRole("button", { name: "确认登记教室预订" })).toBeNull();
  expect(createCall()).toBeUndefined();
});

it("创建结果未知时保留原始请求号和 body，并允许原样重试", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  mockGetWithResources();
  let createAttempts = 0;
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return { response: { ok: true, status: 200 }, data: roomPreview() };
    if (path === "/api/teaching/resource-blocks") {
      createAttempts += 1;
      if (createAttempts === 1) throw new Error("network");
      return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
    }
    return { response: { ok: true, status: 200 }, data: {} };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );
  await runRoomPreview(user, { reason: "教研" });
  await user.click(screen.getByRole("button", { name: "确认登记教室预订" }));
  await screen.findByText(/请求结果未确定/);
  expect(createAttempts).toBe(1);
  const createCalls = () =>
    post.mock.calls.filter(
      ([path]) => path === "/api/teaching/resource-blocks",
    );
  const firstBody = createCalls()[0][1].body;
  expect(firstBody.requestId).toBeTruthy();

  // 未确定请求未解决前，事实输入和取消预览都不能让 UI 丢掉原始请求身份。
  for (const input of [
    screen.getByLabelText("日期"),
    screen.getByLabelText("开始"),
    screen.getByLabelText("结束"),
    screen.getByLabelText("原因"),
  ]) {
    expect((input as HTMLInputElement).disabled).toBe(true);
  }
  for (const name of ["资源类型", "资源"]) {
    expect(
      (screen.getByRole("combobox", { name }) as HTMLInputElement).disabled,
    ).toBe(true);
  }
  const cancelPreview = screen.getByRole("button", { name: "取消预览" });
  expect((cancelPreview as HTMLButtonElement).disabled).toBe(true);
  await user.click(cancelPreview);
  expect(screen.getByRole("button", { name: "原样重试" })).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "原样重试" }));
  await waitFor(() => expect(createAttempts).toBe(2));
  const secondBody = createCalls()[1][1].body;
  expect(secondBody).toEqual(firstBody);
  await waitFor(() =>
    expect(screen.queryByText("教室预订影响预览")).toBeNull(),
  );
});

const unknownResultCases: Array<[string, { ok: boolean; status: number }]> = [
  ["成功状态 201 但缺少响应体", { ok: true, status: 201 }],
  ["HTTP 408", { ok: false, status: 408 }],
];

it.each(unknownResultCases)(
  "%s时按结果未知保留原样重试请求",
  async (_label, firstResponse) => {
    vi.clearAllMocks();
    csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
    mockGetWithResources();
    let createAttempts = 0;
    post.mockImplementation(async (path: string) => {
      if (path === "/api/teaching/resource-blocks/preview")
        return { response: { ok: true, status: 200 }, data: roomPreview() };
      if (path === "/api/teaching/resource-blocks") {
        createAttempts += 1;
        if (createAttempts === 1)
          return { response: firstResponse, data: undefined };
        return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
      }
      return { response: { ok: true, status: 200 }, data: {} };
    });
    const onMessage = vi.fn();
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    renderWithClient(
      <BlocksTab
        schoolId="school-1"
        canMaintain
        onError={vi.fn()}
        onMessage={onMessage}
      />,
    );
    await runRoomPreview(user, { reason: "教研" });
    await user.click(screen.getByRole("button", { name: "确认登记教室预订" }));
    await screen.findByText(/请求结果未确定/);
    expect(createAttempts).toBe(1);
    const createCalls = () =>
      post.mock.calls.filter(
        ([path]) => path === "/api/teaching/resource-blocks",
      );
    const firstBody = createCalls()[0][1].body;
    expect(firstBody.requestId).toBeTruthy();

    await user.click(screen.getByRole("button", { name: "原样重试" }));
    await waitFor(() => expect(createAttempts).toBe(2));
    expect(createCalls()[1][1].body).toEqual(firstBody);
    await waitFor(() =>
      expect(onMessage).toHaveBeenCalledWith("已新增教室预订"),
    );
  },
);

it("确定的影响令牌变化会清除旧预览并要求重新预览", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  mockGetWithResources();
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return { response: { ok: true, status: 200 }, data: roomPreview() };
    if (path === "/api/teaching/resource-blocks")
      return {
        response: { ok: false, status: 409 },
        error: { code: "ROOM_BLOCK_IMPACT_CHANGED" },
      };
    return { response: { ok: true, status: 200 }, data: {} };
  });
  const onError = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={onError}
      onMessage={vi.fn()}
    />,
  );
  await runRoomPreview(user, { reason: "教研" });
  await user.click(screen.getByRole("button", { name: "确认登记教室预订" }));
  await waitFor(() =>
    expect(onError).toHaveBeenCalledWith(
      "教室影响已变化，请重新预览后再确认。",
    ),
  );
  expect(screen.queryByText("教室预订影响预览")).toBeNull();
  expect(screen.queryByRole("button", { name: "确认登记教室预订" })).toBeNull();
  expect(screen.queryByRole("button", { name: "原样重试" })).toBeNull();
});

it("教师不可用仍直接创建，不触发教室预览", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  mockGetWithResources();
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks")
      return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
    return { response: { ok: true, status: 200 }, data: {} };
  });
  const onMessage = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={onMessage}
    />,
  );
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/organization/resources/{kind}",
      expect.objectContaining({
        params: {
          path: { kind: "TEACHER" },
          query: { schoolId: "school-1", page: 0, size: 100 },
        },
      }),
    ),
  );
  await user.click(screen.getByRole("combobox", { name: "资源" }));
  await user.click(
    await screen.findByText("张老师", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.type(screen.getByLabelText("日期"), "2026-05-02");
  await user.type(screen.getByLabelText("开始"), "09:00");
  await user.type(screen.getByLabelText("结束"), "10:00");
  await user.type(screen.getByLabelText("原因"), "休假");
  await user.click(screen.getByRole("button", { name: /新\s*增/ }));

  await waitFor(() => expect(createCall()).toBeDefined());
  expect(previewCall()).toBeUndefined();
  const body = createCall()?.[1].body;
  expect(body).toMatchObject({
    schoolId: "school-1",
    teacherId: "teacher-1",
    blockDate: "2026-05-02",
    startsAt: "09:00",
    endsAt: "10:00",
    reason: "休假",
  });
  expect(body).not.toHaveProperty("roomId");
  expect(body).not.toHaveProperty("impactToken");
  expect(body).not.toHaveProperty("confirmed");
  await waitFor(() =>
    expect(onMessage).toHaveBeenCalledWith("已新增不可用时间"),
  );
});

it("切换包含已撤销记录会带 includeRevoked 查询，历史行不显示再次撤销", async () => {
  vi.clearAllMocks();
  const active = {
    id: "b-active",
    teacherId: "t1",
    teacherName: "张老师",
    blockDate: "2026-05-02",
    startsAt: "09:00",
    endsAt: "10:00",
    reason: "休假",
    revoked: false,
  };
  const revoked = {
    id: "b-revoked",
    teacherId: "t2",
    teacherName: "李老师",
    blockDate: "2026-05-03",
    startsAt: "09:00",
    endsAt: "10:00",
    reason: "培训",
    revoked: true,
    revokedAt: "2026-05-03T10:00:00Z",
  };
  get.mockImplementation(async (path: string, init?: MockGetOptions) => {
    if (path === "/api/teaching/resource-blocks") {
      const include = init?.params?.query?.includeRevoked === true;
      return {
        response: { ok: true, status: 200 },
        data: include ? [active, revoked] : [active],
      };
    }
    return { response: { ok: true, status: 200 }, data: [] };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <BlocksTab
      schoolId="school-1"
      canMaintain
      onError={vi.fn()}
      onMessage={vi.fn()}
    />,
  );
  expect(await screen.findByText("教师：张老师")).toBeTruthy();
  expect(screen.queryByText("教师：李老师")).toBeNull();
  expect(get).toHaveBeenCalledWith(
    "/api/teaching/resource-blocks",
    expect.objectContaining({
      params: { query: { schoolId: "school-1", includeRevoked: false } },
    }),
  );

  await user.click(screen.getByRole("switch", { name: "包含已撤销记录" }));
  expect(await screen.findByText("教师：李老师")).toBeTruthy();
  expect(await screen.findByText(/已撤销 · 2026-05-03/)).toBeTruthy();
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/teaching/resource-blocks",
      expect.objectContaining({
        params: { query: { schoolId: "school-1", includeRevoked: true } },
      }),
    ),
  );
  expect(screen.getAllByRole("button", { name: /撤\s*销/ })).toHaveLength(1);
});

it("未确定请求期间外层弹窗不能通过 X、Escape、遮罩或取消预览关闭，原样重试后恢复", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "t" });
  get.mockImplementation(async (path: string, init?: MockGetOptions) => {
    if (path === "/api/teaching/schedule-policy")
      return {
        response: { ok: true, status: 200 },
        data: {
          schoolId: "school-1",
          blockTeacherUnavailable: true,
          blockRoomUnavailable: true,
          minGapMinutes: 0,
          minutesPerHour: 60,
          version: 0,
        },
      };
    if (path === "/api/teaching/resource-blocks")
      return { response: { ok: true, status: 200 }, data: [] };
    if (path === "/api/organization/resources/{kind}") {
      const kind = init?.params?.path?.kind;
      return resourcePage(kind === "ROOM" ? ROOM_RESOURCES : TEACHER_RESOURCES);
    }
    if (path === "/api/teaching/school-closures")
      return { response: { ok: true, status: 200 }, data: [] };
    return { response: { ok: true, status: 200 }, data: [] };
  });
  let createAttempts = 0;
  post.mockImplementation(async (path: string) => {
    if (path === "/api/teaching/resource-blocks/preview")
      return { response: { ok: true, status: 200 }, data: roomPreview() };
    if (path === "/api/teaching/resource-blocks") {
      createAttempts += 1;
      if (createAttempts === 1) throw new Error("network");
      return { response: { ok: true, status: 201 }, data: { id: "block-1" } };
    }
    return { response: { ok: true, status: 200 }, data: {} };
  });
  const onClose = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWithClient(
    <SchedulingSettings
      schoolId="school-1"
      canMaintain
      onClose={onClose}
      onUnauthorized={vi.fn()}
    />,
  );
  await runRoomPreview(user, { reason: "教研" });
  await user.click(screen.getByRole("button", { name: "确认登记教室预订" }));
  await screen.findByText(/暂时不能关闭排课设置/);

  const closeButton = screen.getByRole("button", { name: "Close" });
  expect((closeButton as HTMLButtonElement).disabled).toBe(true);
  await user.click(closeButton);
  fireEvent.keyDown(window, { key: "Escape", code: "Escape" });
  // 遮罩本身 pointer-events 为 none，真实点击落在 wrap 上；按实际关闭路径触发。
  expect(document.querySelector(".ant-modal-mask")).toBeTruthy();
  const wrap = document.querySelector(".ant-modal-wrap");
  expect(wrap).toBeTruthy();
  fireEvent.mouseDown(wrap!);
  fireEvent.click(wrap!);
  const cancelPreview = screen.getByRole("button", { name: "取消预览" });
  expect((cancelPreview as HTMLButtonElement).disabled).toBe(true);
  await user.click(cancelPreview);
  expect(onClose).not.toHaveBeenCalled();
  expect(screen.getByRole("button", { name: "原样重试" })).toBeTruthy();

  const createCalls = () =>
    post.mock.calls.filter(
      ([path]) => path === "/api/teaching/resource-blocks",
    );
  const firstBody = createCalls()[0][1].body;
  await user.click(screen.getByRole("button", { name: "原样重试" }));
  await waitFor(() => expect(createAttempts).toBe(2));
  expect(createCalls()[1][1].body).toEqual(firstBody);

  // 确定成功后恢复关闭：提示消失，X 可以正常调用 onClose。
  await waitFor(() =>
    expect(screen.queryByText(/暂时不能关闭排课设置/)).toBeNull(),
  );
  await waitFor(() =>
    expect(
      (screen.getByRole("button", { name: "Close" }) as HTMLButtonElement)
        .disabled,
    ).toBe(false),
  );
  await user.click(screen.getByRole("button", { name: "Close" }));
  await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
});
