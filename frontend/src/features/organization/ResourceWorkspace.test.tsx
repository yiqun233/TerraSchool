import { expect, it, vi } from "vitest";
import type { ComponentProps } from "react";
import {
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import { ResourceForm, ResourceWorkspace } from "./ResourceWorkspace";
import type { components } from "../../shared/generated/api";
const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

// 资源表单要读会话权限（直属主管维护、教务读取），这里按统一约定替换会话模块。
const session = {
  session: {
    accountId: "account-1",
    tenantId: "tenant-1",
    tenantName: "测试租户",
    login: "tester",
    displayName: "测试员",
    tenantAdmin: true,
    passwordChangeRequired: false,
  },
  permissions: { grantedActions: [] as string[] },
  permissionsLoading: false,
  onUnauthorized: vi.fn(),
  reload: vi.fn(),
};
vi.mock("../../app/session", () => ({ useSession: () => session }));
it("资源编辑固定读取版本，冲突时保留草稿并禁止覆盖", async () => {
  get.mockResolvedValue({ response: { ok: true }, data: [] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({
    response: { ok: false, status: 409 },
    error: { code: "VERSION_CONFLICT" },
  });
  const props = {
    kind: "ROOM" as const,
    selected: {
      id: "room",
      schoolId: "school",
      schoolName: "学校甲",
      kind: "ROOM" as const,
      name: "教室甲",
      capacity: 30,
      active: true,
      version: 4,
    },
    onBusy: vi.fn(),
    onLocked: vi.fn(),
    onSaved: vi.fn(),
    onCancel: vi.fn(),
  };
  const client = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    }),
    user = userEvent.setup();
  const view = render(
    <QueryClientProvider client={client}>
      <ResourceForm {...props} />
    </QueryClientProvider>,
  );
  view.rerender(
    <QueryClientProvider client={client}>
      <ResourceForm {...props} selected={{ ...props.selected, version: 99 }} />
    </QueryClientProvider>,
  );
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));
  await screen.findByText(/资料版本已变化，请关闭后刷新/);
  expect(post.mock.calls[0][1].body.expectedVersion).toBe(4);
  expect((screen.getByLabelText("教室名称") as HTMLInputElement).value).toBe(
    "教室甲",
  );
  expect(
    (screen.getByRole("button", { name: /保\s*存/ }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
});

it("员工重新入职沿用档案并要求新的入职日期", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({ response: { ok: true }, data: [] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const client = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    }),
    user = userEvent.setup(),
    onSaved = vi.fn();
  render(
    <QueryClientProvider client={client}>
      <ResourceForm
        kind="EMPLOYEE"
        selected={{
          id: "employee-returning",
          schoolId: "school-a",
          schoolName: "学校甲",
          kind: "EMPLOYEE",
          name: "返聘员工",
          active: false,
          version: 4,
          hireDate: "2025-01-01",
          terminationDate: "2026-06-30",
          type: "OFFICIAL",
        }}
        onBusy={vi.fn()}
        onLocked={vi.fn()}
        onSaved={onSaved}
        onCancel={vi.fn()}
      />
    </QueryClientProvider>,
  );
  await user.click(screen.getByRole("switch"));
  expect(
    screen.getByText(
      "重新入职只恢复员工档案状态，不会自动启用登录账号、教师档案或角色授权。",
    ),
  ).toBeTruthy();
  fireEvent.change(screen.getByLabelText("重新入职日期"), {
    target: { value: "2026-07-01" },
  });
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body).toMatchObject({
    expectedVersion: 4,
    active: true,
    hireDate: "2026-07-01",
  });
  expect(onSaved).toHaveBeenCalledTimes(1);
});

it(
  "创建资源在令牌获取失败后重新编辑，提交修改后的草稿",
  { timeout: 15000 },
  async () => {
    vi.clearAllMocks();
    get.mockImplementation(
      async (
        _path: string,
        options: { params: { query: { type: string } } },
      ) => ({
        response: { ok: true },
        data:
          options.params.query.type === "SCHOOL"
            ? [{ id: "school-a", name: "学校甲" }]
            : [],
      }),
    );
    csrf
      .mockRejectedValueOnce(new Error("offline"))
      .mockResolvedValueOnce({ headerName: "X-CSRF-TOKEN", token: "test" });
    post.mockResolvedValue({ response: { ok: true, status: 201 } });
    const client = new QueryClient({
        defaultOptions: { queries: { retry: false } },
      }),
      user = userEvent.setup();
    render(
      <QueryClientProvider client={client}>
        <ResourceForm
          kind="EMPLOYEE"
          onBusy={vi.fn()}
          onLocked={vi.fn()}
          onSaved={vi.fn()}
          onCancel={vi.fn()}
        />
      </QueryClientProvider>,
    );
    await user.click(screen.getByLabelText("学校"));
    await user.click(await screen.findByText("学校甲"));
    const name = screen.getByLabelText("员工名称");
    await user.type(name, "旧名称");
    fireEvent.change(screen.getByLabelText("入职日期"), {
      target: { value: "2026-01-01" },
    });
    await user.click(screen.getByRole("button", { name: /保\s*存/ }));
    await screen.findByText("无法获取安全令牌，请重试。");
    await user.clear(name);
    await user.type(name, "新名称");
    await user.click(screen.getByRole("button", { name: /保\s*存/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][1].body.name).toBe("新名称");
  },
);

it("教师关联员工支持搜索首批20项以外的员工", async () => {
  vi.clearAllMocks();
  get.mockImplementation(
    async (
      _path: string,
      options: { params: { query: { type: string; search: string } } },
    ) => ({
      response: { ok: true },
      data:
        options.params.query.type === "EMPLOYEE"
          ? options.params.query.search.includes("远端员工")
            ? [{ id: "employee-21", name: "远端员工" }]
            : Array.from({ length: 20 }, (_, i) => ({
                id: `employee-${i}`,
                name: `员工${i}`,
              }))
          : [],
    }),
  );
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceForm
        kind="TEACHER"
        selected={{
          id: "teacher",
          schoolId: "school-a",
          schoolName: "学校甲",
          kind: "TEACHER",
          name: "教师",
          type: "FULL_TIME",
          active: true,
          version: 0,
        }}
        onBusy={vi.fn()}
        onLocked={vi.fn()}
        onSaved={vi.fn()}
        onCancel={vi.fn()}
      />
    </QueryClientProvider>,
  );
  await user.type(screen.getByLabelText("对应员工（可选）"), "远端员工");
  await user.click(await screen.findByText("远端员工"));
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.employeeId).toBe("employee-21");
});

const roomSelected = {
  id: "room",
  schoolId: "school-a",
  schoolName: "学校甲",
  kind: "ROOM" as const,
  name: "教室甲",
  campusId: "campus-a",
  campusName: "东校区",
  capacity: 30,
  active: true,
  version: 4,
};

function renderForm(props: Partial<ComponentProps<typeof ResourceForm>> = {}) {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceForm
        kind="ROOM"
        selected={roomSelected}
        onBusy={vi.fn()}
        onLocked={vi.fn()}
        onSaved={vi.fn()}
        onCancel={vi.fn()}
        {...props}
      />
    </QueryClientProvider>,
  );
}

it("容量降低先真实预览；取消不写入，确认只提交预览值和令牌", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({ response: { ok: true }, data: [] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/organization/resources/ROOM/batch/preview")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            {
              roomId: "room",
              roomName: "教室甲",
              campusId: "campus-a",
              campusName: "东校区",
              version: 4,
              currentCapacity: 30,
              targetCapacity: 20,
              affectedLessonCount: 1,
              truncated: false,
              detailsVisible: true,
              lessons: [
                {
                  lessonId: "lesson-1",
                  className: "班级甲",
                  lessonDate: "2027-01-05",
                  startsAt: "09:00",
                  endsAt: "10:00",
                  memberCount: 25,
                },
              ],
              impactToken: "impact-1",
            },
          ],
        },
      };
    if (path === "/api/organization/resources/{kind}/{id}/update")
      return { response: { ok: true, status: 200 }, data: {} };
    throw new Error("unexpected " + path);
  });

  const user = userEvent.setup();
  renderForm();
  const capacity = screen.getByLabelText("容量");
  await user.clear(capacity);
  await user.type(capacity, "20");
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));

  const dialog = await screen.findByRole("dialog", { name: "确认容量降低" });
  await within(dialog).findByText(/当前版本 v4/);
  expect(within(dialog).getByText(/未来超容课次：1 节/)).toBeTruthy();
  expect(within(dialog).getByText(/班级甲/)).toBeTruthy();
  expect(post).toHaveBeenCalledTimes(1);
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/resources/ROOM/batch/preview",
  );
  expect(post.mock.calls[0][1].body).toMatchObject({
    schoolId: "school-a",
    roomIds: ["room"],
    capacity: 20,
  });
  // 影响确认弹窗与父编辑弹窗同为 Portal，显式抬高一层避免被盖住。
  expect(
    [...document.querySelectorAll<HTMLElement>(".ant-modal-wrap")].some(
      (element) => element.style.zIndex === "1100",
    ),
  ).toBe(true);

  await user.click(within(dialog).getByRole("button", { name: /取\s*消/ }));
  expect(post).toHaveBeenCalledTimes(1);
  await waitFor(() =>
    expect(screen.queryByRole("dialog", { name: "确认容量降低" })).toBeNull(),
  );

  // 再次保存会重新预览；只有确认弹窗的动作才会发更新请求。
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));
  const confirmed = await screen.findByRole("dialog", {
    name: "确认容量降低",
  });
  await user.click(
    within(confirmed).getByRole("button", {
      name: /确\s*认\s*调\s*整\s*并\s*保\s*存/,
    }),
  );
  await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
  const preview = post.mock.calls[1];
  const update = post.mock.calls[2];
  expect(preview[0]).toBe("/api/organization/resources/ROOM/batch/preview");
  expect(update[0]).toBe("/api/organization/resources/{kind}/{id}/update");
  expect(update[1].body).toMatchObject({
    expectedVersion: 4,
    capacity: 20,
    capacityImpactToken: "impact-1",
  });
});

it("无教务读取权限时不返回精确超容数量，也不渲染看似完整的课次明细", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({ response: { ok: true }, data: [] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/organization/resources/ROOM/batch/preview")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            {
              roomId: "room",
              roomName: "教室甲",
              version: 4,
              currentCapacity: 30,
              targetCapacity: 20,
              affectedLessonCount: null,
              truncated: false,
              detailsVisible: false,
              // 即使响应夹带明细，界面也不能把无权读取的课次配成完整记录。
              lessons: [
                {
                  lessonId: "lesson-hidden",
                  className: "无权读取的班级",
                  lessonDate: "2027-01-05",
                  startsAt: "09:00",
                  endsAt: "10:00",
                  memberCount: 25,
                },
              ],
              impactToken: "impact-2",
            },
          ],
        },
      };
    throw new Error("unexpected " + path);
  });

  const user = userEvent.setup();
  renderForm();
  const capacity = screen.getByLabelText("容量");
  await user.clear(capacity);
  await user.type(capacity, "20");
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));

  const dialog = await screen.findByRole("dialog", { name: "确认容量降低" });
  await within(dialog).findByText(/当前账号没有该学校的教务读取权限/);
  expect(within(dialog).getByText(/需教务复核（未提供数量）/)).toBeTruthy();
  expect(within(dialog).queryByText(/3 节/)).toBeNull();
  expect(within(dialog).queryByText(/无权读取的班级/)).toBeNull();
  expect(post).toHaveBeenCalledTimes(1);
});

it("首次填写容量先预览；服务端无影响令牌时直接保存", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({ response: { ok: true }, data: [] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/organization/resources/ROOM/batch/preview")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            {
              roomId: "room",
              roomName: "教室甲",
              version: 4,
              currentCapacity: null,
              targetCapacity: 20,
              affectedLessonCount: 0,
              truncated: false,
              detailsVisible: true,
              lessons: [],
              impactToken: null,
            },
          ],
        },
      };
    if (path === "/api/organization/resources/{kind}/{id}/update")
      return { response: { ok: true, status: 200 }, data: {} };
    throw new Error("unexpected " + path);
  });

  const user = userEvent.setup();
  renderForm({ selected: { ...roomSelected, capacity: undefined } });
  const capacity = screen.getByLabelText("容量");
  await user.type(capacity, "20");
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));

  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/resources/ROOM/batch/preview",
  );
  expect(post.mock.calls[0][1].body).toMatchObject({
    roomIds: ["room"],
    capacity: 20,
  });
  expect(post.mock.calls[1][0]).toBe(
    "/api/organization/resources/{kind}/{id}/update",
  );
  expect(post.mock.calls[1][1].body).toMatchObject({ capacity: 20 });
  expect(post.mock.calls[1][1].body.capacityImpactToken).toBeUndefined();
  expect(screen.queryByRole("dialog", { name: "确认容量调整" })).toBeNull();
});

it("首次填写容量预览返回令牌时必须确认后再保存", async () => {
  vi.clearAllMocks();
  get.mockResolvedValue({ response: { ok: true }, data: [] });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockImplementation(async (path: string) => {
    if (path === "/api/organization/resources/ROOM/batch/preview")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            {
              roomId: "room",
              roomName: "教室甲",
              version: 4,
              currentCapacity: null,
              targetCapacity: 20,
              affectedLessonCount: 2,
              truncated: false,
              detailsVisible: true,
              lessons: [
                {
                  lessonId: "lesson-1",
                  className: "班级甲",
                  lessonDate: "2027-01-05",
                  startsAt: "09:00",
                  endsAt: "10:00",
                  memberCount: 25,
                },
              ],
              impactToken: "impact-first",
            },
          ],
        },
      };
    if (path === "/api/organization/resources/{kind}/{id}/update")
      return { response: { ok: true, status: 200 }, data: {} };
    throw new Error("unexpected " + path);
  });

  const user = userEvent.setup();
  renderForm({ selected: { ...roomSelected, capacity: undefined } });
  await user.type(screen.getByLabelText("容量"), "20");
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));

  const dialog = await screen.findByRole("dialog", { name: "确认容量调整" });
  await within(dialog).findByText(/未来超容课次：2 节/);
  expect(post).toHaveBeenCalledTimes(1);
  await user.click(
    within(dialog).getByRole("button", {
      name: /确\s*认\s*调\s*整\s*并\s*保\s*存/,
    }),
  );
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[1][1].body).toMatchObject({
    expectedVersion: 4,
    capacity: 20,
    capacityImpactToken: "impact-first",
  });
});

const roomA = {
  id: "room-a",
  schoolId: "school-a",
  schoolName: "学校甲",
  kind: "ROOM" as const,
  name: "教室甲",
  code: "A-01",
  campusId: "campus-a",
  campusName: "东校区",
  capacity: 20,
  active: true,
  version: 1,
};
const roomB = {
  ...roomA,
  id: "room-b",
  schoolId: "school-b",
  schoolName: "学校乙",
  name: "教室乙",
  code: "B-01",
  campusId: "campus-b",
  version: 2,
};

it("切换学校时清空旧校区筛选和教室勾选", async () => {
  vi.clearAllMocks();
  get.mockImplementation(
    async (
      path: string,
      options: { params: { query?: { schoolId?: string } } },
    ) => {
      if (path === "/api/organization/resources/{kind}/capabilities")
        return {
          response: { ok: true },
          data: {
            readableSchoolIds: ["school-a", "school-b"],
            editableSchoolIds: ["school-a", "school-b"],
          },
        };
      if (path === "/api/organization/resources/ROOM/schools")
        return {
          response: { ok: true },
          data: [
            { id: "school-a", name: "学校甲" },
            { id: "school-b", name: "学校乙" },
          ],
        };
      if (path === "/api/organization/resources/ROOM/campuses")
        return {
          response: { ok: true },
          data:
            options.params.query?.schoolId === "school-a"
              ? [{ id: "campus-a", name: "东校区" }]
              : [{ id: "campus-b", name: "东校区" }],
        };
      if (path === "/api/organization/resources/{kind}")
        return {
          response: { ok: true },
          data: { items: [roomA, roomB], page: 0, size: 20, total: 2 },
        };
      throw new Error("unexpected " + path);
    },
  );

  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceWorkspace kind="ROOM" />
    </QueryClientProvider>,
  );
  await screen.findByRole("heading", { name: "教室" });
  await screen.findByText("教室甲");

  await user.click(screen.getByRole("combobox", { name: "按学校筛选" }));
  await user.click(
    await screen.findByText("学校甲", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(await screen.findByRole("combobox", { name: "按校区筛选" }));
  await user.click(
    await screen.findByText("东校区", {
      selector: ".ant-select-item-option-content",
    }),
  );
  const row = await screen.findByRole("row", { name: /教室甲/ });
  await user.click(within(row).getByRole("checkbox"));
  expect(
    (screen.getByRole("button", { name: /批量维护/ }) as HTMLButtonElement)
      .disabled,
  ).toBe(false);

  await user.click(screen.getByRole("combobox", { name: "按学校筛选" }));
  await user.click(
    await screen.findByText("学校乙", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await waitFor(() => {
    const calls = get.mock.calls.filter(
      ([path]) => path === "/api/organization/resources/{kind}",
    );
    const query = calls[calls.length - 1][1].params.query;
    expect(query.schoolId).toBe("school-b");
    expect(query.campusId).toBeUndefined();
  });
  await waitFor(() =>
    expect(
      (screen.getByRole("button", { name: /批量维护/ }) as HTMLButtonElement)
        .disabled,
    ).toBe(true),
  );
});

it("教室生命周期入口只对同校且可写学校的勾选启用", async () => {
  vi.clearAllMocks();
  get.mockImplementation(
    async (
      path: string,
      options: { params: { query?: { schoolId?: string } } },
    ) => {
      if (path === "/api/organization/resources/{kind}/capabilities")
        return {
          response: { ok: true },
          data: {
            readableSchoolIds: ["school-a", "school-b"],
            editableSchoolIds: ["school-a"],
          },
        };
      if (path === "/api/organization/resources/ROOM/schools")
        return {
          response: { ok: true },
          data: [
            { id: "school-a", name: "学校甲" },
            { id: "school-b", name: "学校乙" },
          ],
        };
      if (path === "/api/organization/resources/ROOM/campuses")
        return {
          response: { ok: true },
          data:
            options.params.query?.schoolId === "school-a"
              ? [{ id: "campus-a", name: "东校区" }]
              : [{ id: "campus-b", name: "东校区" }],
        };
      if (path === "/api/organization/resources/{kind}")
        return {
          response: { ok: true },
          data: { items: [roomA, roomB], page: 0, size: 20, total: 2 },
        };
      throw new Error("unexpected " + path);
    },
  );

  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceWorkspace kind="ROOM" />
    </QueryClientProvider>,
  );
  await screen.findByRole("heading", { name: "教室" });
  await screen.findByText("教室甲");

  const lifecycleButton = () =>
    screen.getByRole("button", {
      name: /生命周期维护/,
    }) as HTMLButtonElement;
  expect(lifecycleButton().disabled).toBe(true);

  const rowA = await screen.findByRole("row", { name: /教室甲/ });
  await user.click(within(rowA).getByRole("checkbox"));
  await waitFor(() => expect(lifecycleButton().disabled).toBe(false));

  // 加入另一所学校的教室后既跨校又不在可写范围，不能打开或提交。
  const rowB = await screen.findByRole("row", { name: /教室乙/ });
  await user.click(within(rowB).getByRole("checkbox"));
  await waitFor(() => expect(lifecycleButton().disabled).toBe(true));

  // 只保留不可写学校的教室同样禁用。
  await user.click(within(rowA).getByRole("checkbox"));
  await waitFor(() => expect(lifecycleButton().disabled).toBe(true));
});

it("教室行显示长期有效或含首尾日的有效期范围", async () => {
  vi.clearAllMocks();
  const periodRoom = {
    ...roomA,
    id: "room-period",
    name: "教室甲",
    effectiveFrom: "2026-01-01",
    effectiveTo: "2026-12-31",
    effectiveStatus: "PERIOD",
  };
  const permanentRoom = {
    ...roomA,
    id: "room-permanent",
    name: "教室丙",
    effectiveFrom: undefined,
    effectiveTo: undefined,
    effectiveStatus: "PERMANENT",
  };
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/resources/{kind}/capabilities")
      return {
        response: { ok: true },
        data: {
          readableSchoolIds: ["school-a"],
          editableSchoolIds: ["school-a"],
        },
      };
    if (path === "/api/organization/resources/ROOM/schools")
      return {
        response: { ok: true },
        data: [{ id: "school-a", name: "学校甲" }],
      };
    if (path === "/api/organization/resources/{kind}")
      return {
        response: { ok: true },
        data: {
          items: [periodRoom, permanentRoom],
          page: 0,
          size: 20,
          total: 2,
        },
      };
    throw new Error("unexpected " + path);
  });

  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceWorkspace kind="ROOM" />
    </QueryClientProvider>,
  );
  expect(
    await screen.findByText("2026-01-01 至 2026-12-31（含首尾日）"),
  ).toBeTruthy();
  expect(screen.getAllByText("长期有效").length).toBeGreaterThan(0);
});

const employeeA = {
  id: "employee-a",
  schoolId: "school-a",
  schoolName: "学校甲",
  kind: "EMPLOYEE" as const,
  name: "张老师",
  code: "E-01",
  jobNumber: "J-01",
  campusId: "campus-a",
  campusName: "东校区",
  departmentId: "department-a",
  type: "OFFICIAL",
  active: true,
  version: 0,
};
const employeeB = {
  ...employeeA,
  id: "employee-b",
  name: "李老师",
  code: "E-02",
  jobNumber: "J-02",
  version: 0,
};

function employeeGetMock(
  total = 45,
  editableSchoolIds: string[] = ["school-a"],
) {
  return async (
    path: string,
    options?: { params?: { query?: Record<string, unknown> } },
  ) => {
    if (path === "/api/organization/resources/{kind}/capabilities")
      return {
        response: { ok: true },
        data: {
          readableSchoolIds: ["school-a"],
          editableSchoolIds,
        },
      };
    if (path === "/api/organization/resources/{kind}/options") {
      const type = options?.params?.query?.type;
      if (type === "SCHOOL")
        return {
          response: { ok: true },
          data: [{ id: "school-a", name: "学校甲" }],
        };
      if (type === "CAMPUS")
        return {
          response: { ok: true },
          data: [
            { id: "campus-a", name: "东校区" },
            { id: "campus-b", name: "西校区" },
          ],
        };
      if (type === "DEPARTMENT")
        return {
          response: { ok: true },
          data: [
            { id: "department-a", name: "教学部" },
            { id: "department-b", name: "教务处" },
          ],
        };
      return { response: { ok: true }, data: [] };
    }
    if (path === "/api/organization/resources/{kind}")
      return {
        response: { ok: true },
        data: {
          items: [employeeA, employeeB],
          page: Number(options?.params?.query?.page ?? 0),
          size: 20,
          total,
        },
      };
    throw new Error("unexpected " + path);
  };
}

it("只对所选的在职未开户员工启用批量开户并先展示预览弹窗", async () => {
  vi.clearAllMocks();
  const employees = employeeGetMock(2);
  get.mockImplementation(async (path: string) => {
    if (path === "/api/authorization/roles")
      return {
        response: { ok: true },
        data: [{ id: "role-teacher", name: "教师", version: 2 }],
      };
    return employees(path);
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <MemoryRouter>
        <ResourceWorkspace kind="EMPLOYEE" />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  await screen.findByText("张老师");
  const row = await screen.findByRole("row", { name: /张老师/ });
  await user.click(within(row).getByRole("checkbox"));

  const batchButton = screen.getByRole("button", { name: /批量开户（1）/ });
  expect((batchButton as HTMLButtonElement).disabled).toBe(false);
  await user.click(batchButton);
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByText("批量开户（1 名员工）")).toBeTruthy();
  await waitFor(() =>
    expect(
      get.mock.calls.some(([path]) => path === "/api/authorization/roles"),
    ).toBe(true),
  );
  expect(post).not.toHaveBeenCalled();
});

it("员工批量启停只允许同校且状态相同的选择", async () => {
  vi.clearAllMocks();
  const base = employeeGetMock(2);
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/resources/{kind}")
      return {
        response: { ok: true },
        data: {
          items: [employeeA, { ...employeeB, active: false }],
          page: 0,
          size: 20,
          total: 2,
        },
      };
    return base(path);
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <MemoryRouter>
        <ResourceWorkspace kind="EMPLOYEE" />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  await screen.findByText("张老师");
  const rowA = await screen.findByRole("row", { name: /张老师/ });
  const rowB = await screen.findByRole("row", { name: /李老师/ });
  await user.click(within(rowA).getByRole("checkbox"));
  await user.click(within(rowB).getByRole("checkbox"));
  const mixed = screen.getByRole("button", { name: /批量启停（2）/ });
  expect((mixed as HTMLButtonElement).disabled).toBe(true);
  expect(mixed.getAttribute("title")).toBe(
    "请只选择状态相同的员工；启用与停用需要分开操作。",
  );

  await user.click(within(rowB).getByRole("checkbox"));
  const homogeneous = screen.getByRole("button", {
    name: /批量停用（1）/,
  });
  expect((homogeneous as HTMLButtonElement).disabled).toBe(false);
  await user.click(homogeneous);
  const dialog = await screen.findByRole("dialog", {
    name: "批量停用 1 名员工",
  });
  expect(within(dialog).getByText(/停用前会逐人检查启用账号/)).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
});

it("员工筛选由服务端组合参数驱动，并显示总数与正确翻页", async () => {
  vi.clearAllMocks();
  get.mockImplementation(employeeGetMock());
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <MemoryRouter>
        <ResourceWorkspace kind="EMPLOYEE" />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  await screen.findByRole("heading", { name: "员工" });
  await screen.findByText("张老师");
  expect(screen.getByText(/共 45 名员工/)).toBeTruthy();

  await user.type(
    screen.getByLabelText("搜索员工名称、编码或工号"),
    "张{Enter}",
  );
  await user.click(screen.getByRole("combobox", { name: "按学校筛选" }));
  await user.click(
    await screen.findByText("学校甲", {
      selector: ".ant-select-item-option-content",
    }),
  );
  // 学校确定后才会请求同校校区/部门；等选项查询返回再打开下拉，避免点击禁用态。
  await waitFor(() =>
    expect(
      get.mock.calls.some(
        ([path, options]) =>
          path === "/api/organization/resources/{kind}/options" &&
          options?.params?.query?.type === "DEPARTMENT",
      ),
    ).toBe(true),
  );
  await user.click(await screen.findByRole("combobox", { name: "按校区筛选" }));
  await user.click(
    await screen.findByText("东校区", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(await screen.findByRole("combobox", { name: "按部门筛选" }));
  await user.click(
    await screen.findByText("教学部", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(
    await screen.findByRole("combobox", { name: "按员工类型筛选" }),
  );
  await user.click(
    await screen.findByText("正式员工", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(
    await screen.findByRole("combobox", { name: "按员工状态筛选" }),
  );
  await user.click(
    await screen.findByText("启用", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(
    await screen.findByRole("combobox", { name: "按账号关联状态筛选" }),
  );
  await user.click(
    await screen.findByText("未开户", {
      selector: ".ant-select-item-option-content",
    }),
  );

  await waitFor(() => {
    const calls = get.mock.calls.filter(
      ([path]) => path === "/api/organization/resources/{kind}",
    );
    const query = calls[calls.length - 1][1].params.query;
    expect(query).toMatchObject({
      page: 0,
      size: 20,
      schoolId: "school-a",
      search: "张",
      campusId: "campus-a",
      departmentId: "department-a",
      type: "OFFICIAL",
      active: true,
      accountLinked: false,
    });
  });

  const pageTwo = document.querySelector<HTMLElement>(".ant-pagination-item-2");
  expect(pageTwo).toBeTruthy();
  await user.click(pageTwo!);
  await waitFor(() => {
    const calls = get.mock.calls.filter(
      ([path]) => path === "/api/organization/resources/{kind}",
    );
    expect(calls[calls.length - 1][1].params.query.page).toBe(1);
  });
});

it("EMPLOYEE_READ 只读账号可组合筛选员工，但勾选后不能批量改归属", async () => {
  vi.clearAllMocks();
  get.mockImplementation(employeeGetMock(45, []));
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <MemoryRouter>
        <ResourceWorkspace kind="EMPLOYEE" />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  await screen.findByRole("heading", { name: "员工" });
  await screen.findByText("张老师");

  // 只读账号仍可用名称/编码/工号搜索叠加学校、校区和部门筛选。
  await user.type(
    screen.getByLabelText("搜索员工名称、编码或工号"),
    "E-01{Enter}",
  );
  await user.click(screen.getByRole("combobox", { name: "按学校筛选" }));
  await user.click(
    await screen.findByText("学校甲", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await waitFor(() =>
    expect(
      get.mock.calls.some(
        ([path, options]) =>
          path === "/api/organization/resources/{kind}/options" &&
          options?.params?.query?.type === "DEPARTMENT",
      ),
    ).toBe(true),
  );
  await user.click(await screen.findByRole("combobox", { name: "按校区筛选" }));
  await user.click(
    await screen.findByText("东校区", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(await screen.findByRole("combobox", { name: "按部门筛选" }));
  await user.click(
    await screen.findByText("教学部", {
      selector: ".ant-select-item-option-content",
    }),
  );

  await waitFor(() => {
    const calls = get.mock.calls.filter(
      ([path]) => path === "/api/organization/resources/{kind}",
    );
    const query = calls[calls.length - 1][1].params.query;
    expect(query).toMatchObject({
      search: "E-01",
      schoolId: "school-a",
      campusId: "campus-a",
      departmentId: "department-a",
    });
  });

  // 服务端返回的可维护范围为空时，勾选同校员工也不能批量改归属。
  const row = await screen.findByRole("row", { name: /张老师/ });
  await user.click(within(row).getByRole("checkbox"));
  const batchButton = await screen.findByRole("button", {
    name: /批量改校区\/部门（1）/,
  });
  expect((batchButton as HTMLButtonElement).disabled).toBe(true);
  expect(
    (
      screen.getByRole("button", {
        name: /批量开户（1）/,
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(true);
});

it("员工批量归属展示人数和目标值，部分失败后原样重试只续办失败项", async () => {
  vi.clearAllMocks();
  get.mockImplementation(employeeGetMock(2));
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: {
      scopeCount: 2,
      succeeded: 1,
      failed: 1,
      items: [
        {
          employeeId: "employee-a",
          ok: true,
          code: null,
          version: 1,
          campusId: "campus-a",
          departmentId: "department-a",
        },
        {
          employeeId: "employee-b",
          ok: false,
          code: "VERSION_CONFLICT",
          version: null,
          campusId: null,
          departmentId: null,
        },
      ],
    },
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <MemoryRouter>
        <ResourceWorkspace kind="EMPLOYEE" />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  await screen.findByText("张老师");
  const rowA = await screen.findByRole("row", { name: /张老师/ });
  const rowB = await screen.findByRole("row", { name: /李老师/ });
  await user.click(within(rowA).getByRole("checkbox"));
  await user.click(within(rowB).getByRole("checkbox"));
  const open = screen.getByRole("button", { name: /批量改校区\/部门/ });
  expect((open as HTMLButtonElement).disabled).toBe(false);
  await user.click(open);

  const dialog = await screen.findByRole("dialog");
  await within(dialog).findByText("批量改校区/部门 2 名员工");
  await within(dialog).findByText(/本次将更新 2 名员工/);
  await user.click(within(dialog).getByText("修改部门"));
  await user.click(within(dialog).getByRole("combobox", { name: "目标部门" }));
  await user.click(
    await screen.findByText("教学部", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(
    within(dialog).getByRole("button", { name: /确认更新 2 名员工/ }),
  );

  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/resources/EMPLOYEE/batch-assignment",
  );
  const body = post.mock.calls[0][1].body;
  expect(body).toMatchObject({
    schoolId: "school-a",
    campusSelected: false,
    departmentSelected: true,
    departmentId: "department-a",
    expectedCount: 2,
  });
  expect(body.employees).toEqual([
    { employeeId: "employee-a", expectedVersion: 0 },
    { employeeId: "employee-b", expectedVersion: 0 },
  ]);
  await within(dialog).findByText(/成功 1 名，失败 1 名/);
  // 逐项结果直接来自可见表格：成功项与失败项的原因都要展示，续办入口只针对失败项。
  expect(within(dialog).getByText("未成功，可重试或重新选择")).toBeTruthy();
  expect(within(dialog).getByText("VERSION_CONFLICT")).toBeTruthy();
  await user.click(
    within(dialog).getByRole("button", {
      name: /重试相同请求（只续办失败项）/,
    }),
  );
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[1][1].body.requestId).toBe(body.requestId);
});

it("员工批量归属勾选字段但清空目标时提交显式空值", async () => {
  vi.clearAllMocks();
  get.mockImplementation(employeeGetMock(1));
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: {
      scopeCount: 1,
      succeeded: 1,
      failed: 0,
      items: [
        {
          employeeId: "employee-a",
          ok: true,
          code: null,
          version: 1,
          campusId: null,
          departmentId: "department-a",
        },
      ],
    },
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <MemoryRouter>
        <ResourceWorkspace kind="EMPLOYEE" />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  await screen.findByText("张老师");
  const row = await screen.findByRole("row", { name: /张老师/ });
  await user.click(within(row).getByRole("checkbox"));
  await user.click(
    screen.getByRole("button", { name: /批量改校区\/部门（1）/ }),
  );
  const dialog = await screen.findByRole("dialog");
  await within(dialog).findByText("批量改校区/部门 1 名员工");
  await user.click(within(dialog).getByText("修改校区"));
  await within(dialog).findByText(/校区 清空校区/);
  await user.click(
    within(dialog).getByRole("button", { name: /确认更新 1 名员工/ }),
  );
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  const body = post.mock.calls[0][1].body;
  expect(body).toMatchObject({
    campusSelected: true,
    departmentSelected: false,
    expectedCount: 1,
  });
  expect(body.campusId).toBeUndefined();
  expect(body.departmentId).toBeUndefined();
});

type OffboardingPreview = components["schemas"]["EmployeeOffboardingPreview"];

const offboardingEmployee = {
  id: "employee-offboarding",
  schoolId: "school-a",
  schoolName: "学校甲",
  kind: "EMPLOYEE" as const,
  name: "待离职员工",
  code: "E-99",
  jobNumber: "J-99",
  hireDate: "2024-01-01",
  campusId: "campus-a",
  campusName: "东校区",
  departmentId: "department-a",
  type: "OFFICIAL",
  active: true,
  version: 3,
};

const blockedOffboardingPreview: OffboardingPreview = {
  employeeId: offboardingEmployee.id,
  schoolId: "school-a",
  version: 3,
  currentActive: true,
  deactivatable: false,
  blockers: [
    {
      category: "ACCOUNT_ACTIVE",
      code: "ACCOUNT_MUST_BE_DISABLED",
      module: "ACCOUNT",
      summary: "员工仍关联启用中的登录账号",
      count: 1,
      direction: "先停用或解除该员工关联的登录账号后重试",
    },
    {
      category: "CUSTOMER_OWNED",
      code: "CUSTOMER_MUST_BE_REASSIGNED",
      module: "ADMISSIONS",
      summary: "仍负责未合并的在册客户，需先改派负责人或放回公海",
      count: 2,
      direction: "在招生客户中改派负责人或放回公海后重试",
    },
  ],
};

const clearOffboardingPreview: OffboardingPreview = {
  employeeId: offboardingEmployee.id,
  schoolId: "school-a",
  version: 3,
  currentActive: true,
  deactivatable: true,
  blockers: [],
};

function offboardingGetMock(preview: () => OffboardingPreview | Error) {
  return async (path: string) => {
    if (path === "/api/organization/resources/EMPLOYEE/{id}/offboarding") {
      const value = preview();
      if (value instanceof Error) throw value;
      return { response: { ok: true, status: 200 }, data: value };
    }
    if (path === "/api/organization/resources/{kind}/options")
      return { response: { ok: true, status: 200 }, data: [] };
    throw new Error("unexpected " + path);
  };
}

function renderOffboardingForm(selected = offboardingEmployee) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  const view = render(
    <QueryClientProvider client={client}>
      <MemoryRouter>
        <ResourceForm
          kind="EMPLOYEE"
          selected={selected}
          onBusy={vi.fn()}
          onLocked={vi.fn()}
          onSaved={vi.fn()}
          onCancel={vi.fn()}
        />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  return { client, view };
}

it("员工停用前显示各模块阻断与处理方向，阻断时保存受控，重新检查通过后可提交", async () => {
  vi.clearAllMocks();
  let preview: OffboardingPreview | Error = blockedOffboardingPreview;
  get.mockImplementation(offboardingGetMock(() => preview));
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: { ...offboardingEmployee, active: false, version: 4 },
  });
  const user = userEvent.setup();
  renderOffboardingForm();

  await user.click(screen.getByRole("switch"));
  await screen.findByText(/停用被阻断：2 类事项/);
  const blockers = await screen.findByRole("table");
  expect(within(blockers).getByText("账号")).toBeTruthy();
  expect(within(blockers).getByText("招生")).toBeTruthy();
  expect(
    within(blockers).getByText("先停用或解除该员工关联的登录账号后重试"),
  ).toBeTruthy();
  expect(
    within(blockers).getByText("在招生客户中改派负责人或放回公海后重试"),
  ).toBeTruthy();
  expect(within(blockers).getAllByText("1").length).toBeGreaterThan(0);
  expect(within(blockers).getAllByText("2").length).toBeGreaterThan(0);
  // 阻断摘要只允许数量和安全说明，页面不显示任何客户身份或联系方式。
  expect(screen.queryByText("客户甲")).toBeNull();
  expect(screen.queryByText("13800000000")).toBeNull();

  const save = screen.getByRole("button", { name: /保\s*存/ });
  expect((save as HTMLButtonElement).disabled).toBe(true);
  await user.click(save);
  expect(post).not.toHaveBeenCalled();

  preview = clearOffboardingPreview;
  await user.click(screen.getByRole("button", { name: "重新检查" }));
  await screen.findByText(/停用检查通过/);
  expect(
    (screen.getByRole("button", { name: /保\s*存/ }) as HTMLButtonElement)
      .disabled,
  ).toBe(false);
  fireEvent.change(screen.getByLabelText("离职日期"), {
    target: { value: "2026-06-30" },
  });
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.active).toBe(false);
});

it("停用提交收到服务端阻断后刷新摘要并保持保存受控", async () => {
  vi.clearAllMocks();
  let preview: OffboardingPreview | Error = clearOffboardingPreview;
  get.mockImplementation(offboardingGetMock(() => preview));
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({
    response: { ok: false, status: 409 },
    error: {
      code: "EMPLOYEE_DEACTIVATION_BLOCKED",
      blockers: blockedOffboardingPreview.blockers,
    },
  });
  const user = userEvent.setup();
  renderOffboardingForm();

  await user.click(screen.getByRole("switch"));
  await screen.findByText(/停用检查通过/);
  preview = blockedOffboardingPreview;
  fireEvent.change(screen.getByLabelText("离职日期"), {
    target: { value: "2026-06-30" },
  });
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));

  await screen.findByText(/停用被服务端阻断，已刷新最新检查摘要/);
  await screen.findByText(/服务端刚拒绝了这次停用/);
  await screen.findByText(/停用被阻断：2 类事项/);
  expect(
    (screen.getByRole("button", { name: /保\s*存/ }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
});

it("停用检查失败或员工版本变化时不能把旧结果显示为可直接停用", async () => {
  vi.clearAllMocks();
  let preview: OffboardingPreview | Error = new Error("offline");
  get.mockImplementation(offboardingGetMock(() => preview));
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const user = userEvent.setup();
  const { client, view } = renderOffboardingForm();

  await user.click(screen.getByRole("switch"));
  await screen.findByText(/停用检查失败，不能直接停用/);
  expect(
    (screen.getByRole("button", { name: /保\s*存/ }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);

  preview = clearOffboardingPreview;
  await user.click(screen.getByRole("button", { name: "重新检查" }));
  await screen.findByText(/停用检查通过/);

  // 父级刷新出更高员工版本后，旧预览不能继续指示可直接停用。
  view.rerender(
    <QueryClientProvider client={client}>
      <MemoryRouter>
        <ResourceForm
          kind="EMPLOYEE"
          selected={{ ...offboardingEmployee, version: 4 }}
          onBusy={vi.fn()}
          onLocked={vi.fn()}
          onSaved={vi.fn()}
          onCancel={vi.fn()}
        />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  await screen.findByText(/停用检查已过期或员工版本已变化/);
  expect(
    (screen.getByRole("button", { name: /保\s*存/ }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
});
