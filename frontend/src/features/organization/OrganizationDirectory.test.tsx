import { afterEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { App as AntApp } from "antd";
import type { components } from "../../shared/generated/api";
import { OrganizationDirectory } from "./OrganizationDirectory";

const { get } = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { GET: get },
  csrf: vi.fn(),
}));

// 学校创建本身的幂等重试由 SchoolCreator.test.tsx 覆盖；这里只关心建校成功后
// 组织目录是否同时刷新权限快照和目录缓存。
vi.mock("./SchoolCreator", () => ({
  SchoolCreator: ({ onClosed }: { onClosed: () => void }) => (
    <button type="button" onClick={onClosed}>
      开通学校
    </button>
  ),
}));

type Permissions = components["schemas"]["CurrentPermissions"];

const basePermissions: Permissions = {
  accountId: "account-1",
  tenantId: "tenant-1",
  canReadOrganizations: true,
  canMaintainOrganizations: false,
  readableSchoolIds: ["school-a"],
  maintainableSchoolIds: [],
  canManageAuthorizations: false,
  manageableSchoolIds: [],
  tenantAdmin: false,
  passwordChangeRequired: false,
  canWriteBranding: false,
  grantedActions: ["ORGANIZATION_READ"],
};

let session: {
  session: { accountId: string; tenantId: string };
  permissions: Permissions | null;
  permissionsLoading: boolean;
  onUnauthorized: ReturnType<typeof vi.fn>;
  reload: ReturnType<typeof vi.fn>;
};

vi.mock("../../app/session", () => ({ useSession: () => session }));

function resetSession(overrides: Partial<typeof session> = {}) {
  session = {
    session: { accountId: "account-1", tenantId: "tenant-1" },
    permissions: basePermissions,
    permissionsLoading: false,
    onUnauthorized: vi.fn(),
    reload: vi.fn(),
    ...overrides,
  };
}

const school = {
  id: "school-a",
  name: "学校甲",
  active: true,
  version: 0,
  campuses: [
    {
      id: "campus-a",
      schoolId: "school-a",
      kind: "CAMPUS",
      name: "东校区",
      version: 0,
      active: true,
    },
  ],
  departments: [
    {
      id: "department-a",
      schoolId: "school-a",
      kind: "DEPARTMENT",
      name: "教学部",
      version: 0,
      active: false,
    },
  ],
  employees: 2,
  teachers: -1,
  rooms: -1,
};

function directoryHit(
  overrides: Partial<components["schemas"]["DirectoryHit"]> = {},
): components["schemas"]["DirectoryHit"] {
  return {
    id: "campus-a",
    schoolId: "school-a",
    schoolName: "学校甲",
    kind: "CAMPUS",
    name: "东校区",
    active: true,
    version: 0,
    ...overrides,
  };
}

function mockApi(
  options: {
    searchResults?: components["schemas"]["DirectoryHit"][];
    /** 首次搜索失败；用于验证错误态与重试。 */
    searchErrorOnce?: boolean;
    /** 首轮搜索成功后，第二次同 key 刷新失败；第三次恢复。 */
    searchErrorAfterSuccess?: boolean;
    /** 首轮总览成功后，第二次刷新失败；第三次恢复。 */
    overviewErrorAfterSuccess?: boolean;
  } = {},
) {
  let searchCalls = 0;
  let overviewCalls = 0;
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/overview") {
      overviewCalls += 1;
      if (options.overviewErrorAfterSuccess && overviewCalls === 2)
        return { response: { ok: false, status: 500 } };
      return { response: { ok: true }, data: { schools: [school] } };
    }
    if (path === "/api/organization/directory/search") {
      searchCalls += 1;
      if (options.searchErrorOnce && searchCalls === 1)
        return { response: { ok: false, status: 500 } };
      if (options.searchErrorAfterSuccess && searchCalls === 2)
        return { response: { ok: false, status: 403 } };
      const items = options.searchResults ?? [directoryHit()];
      return {
        response: { ok: true },
        data: { items, page: 0, size: 20, total: items.length },
      };
    }
    throw new Error("unexpected " + path);
  });
}

function view() {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  const view = () => (
    <AntApp>
      <QueryClientProvider client={client}>
        <OrganizationDirectory />
      </QueryClientProvider>
    </AntApp>
  );
  const rendered = render(view());
  return {
    ...rendered,
    client,
    // 每次构造新的 React element，确保切换会话后组件真正重渲染。
    rerenderDirectory: () => rendered.rerender(view()),
  };
}

afterEach(() => {
  vi.clearAllMocks();
  session = {
    session: { accountId: "account-1", tenantId: "tenant-1" },
    permissions: null,
    permissionsLoading: true,
    onUnauthorized: vi.fn(),
    reload: vi.fn(),
  };
});

describe("OrganizationDirectory 分支切换", () => {
  it("权限加载、无权限、首次引导和正式目录之间切换不改变 Hook 顺序", async () => {
    resetSession({ permissionsLoading: true, permissions: null });
    mockApi();
    const rendered = view();
    expect(screen.getByText("正在确认当前账号的组织范围…")).toBeTruthy();

    // 1) 无权限分支：不能因为上一次渲染没有目录 Hook 而报 Hook 数量错误。
    session = {
      ...session,
      permissionsLoading: false,
      permissions: { ...basePermissions, canReadOrganizations: false },
    };
    rendered.rerenderDirectory();
    expect(screen.getByText("没有查看组织目录的权限")).toBeTruthy();

    // 2) 空租户首次建校分支。
    session = {
      ...session,
      permissionsLoading: false,
      permissions: {
        ...basePermissions,
        readableSchoolIds: [],
        canMaintainOrganizations: true,
      },
    };
    rendered.rerenderDirectory();
    expect((await screen.findAllByText("先建一所学校")).length).toBeGreaterThan(
      0,
    );
    expect(screen.getByText(/第 2、3 步要等学校建好后才能进行/)).toBeTruthy();

    // 3) 正式目录分支。旧实现走到这里才调用 useState，React 会直接抛错。
    session = {
      ...session,
      permissionsLoading: false,
      permissions: { ...basePermissions },
    };
    rendered.rerenderDirectory();
    expect(await screen.findByRole("heading", { name: "学校甲" })).toBeTruthy();
    expect(screen.getAllByText("东校区").length).toBeGreaterThan(0);
    for (const name of ["批量停用", "批量恢复", "设置分组"]) {
      expect(screen.queryByRole("button", { name })).toBeNull();
    }
    expect(screen.queryByText(/已删除的学校可在/)).toBeNull();
  });

  it("空租户首次引导建校后刷新权限与目录", async () => {
    resetSession({
      permissions: {
        ...basePermissions,
        readableSchoolIds: [],
        canMaintainOrganizations: true,
      },
    });
    mockApi();
    const user = userEvent.setup();
    const rendered = view();
    expect((await screen.findAllByText("先建一所学校")).length).toBeGreaterThan(
      0,
    );
    const invalidate = vi.spyOn(rendered.client, "invalidateQueries");

    // OnboardingGuide 内部真实的 SchoolCreator 回调必须接到同一刷新动作；
    // 该分支下总览查询被禁用，不能用 overview 重取次数代替回调断言。
    await user.click(await screen.findByRole("button", { name: "开通学校" }));
    await waitFor(() => expect(session.reload).toHaveBeenCalledTimes(1));
    await waitFor(() =>
      expect(invalidate).toHaveBeenCalledWith({
        queryKey: ["organization-overview"],
      }),
    );
    expect(invalidate).toHaveBeenCalledWith({
      queryKey: ["organization-directory"],
    });
  });

  it("已有学校后继续建校刷新权限与目录", async () => {
    resetSession();
    mockApi();
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });
    expect(screen.queryByText("先建一所学校")).toBeNull();
    const before = get.mock.calls.filter(
      ([path]) => path === "/api/organization/overview",
    ).length;

    await user.click(await screen.findByRole("button", { name: "开通学校" }));
    await waitFor(() => expect(session.reload).toHaveBeenCalledTimes(1));
    await waitFor(() =>
      expect(
        get.mock.calls.filter(([path]) => path === "/api/organization/overview")
          .length,
      ).toBeGreaterThan(before),
    );
  });
});

describe("OrganizationDirectory 搜索与筛选", () => {
  it("名称搜索命中校区时显示所属学校，并可定位到父级学校页", async () => {
    resetSession();
    mockApi();
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });

    const search = screen.getByLabelText("搜索学校、校区、部门名称");
    await user.type(search, "东校{Enter}");
    expect(await screen.findByText("所属学校：学校甲")).toBeTruthy();
    expect(screen.getByText("搜索结果 1")).toBeTruthy();
    const searchCall = get.mock.calls.find(
      ([path]) => path === "/api/organization/directory/search",
    );
    expect(searchCall?.[1].params.query.search).toBe("东校");

    await user.click(screen.getByRole("button", { name: /定\s*位/ }));
    // 右侧学校页锚定到命中节点所属的学校，而不是留在上一个选中项。
    expect(
      screen.getByRole("tab", { name: "校区 1", selected: true }),
    ).toBeTruthy();
  });

  it("组织类型和启停状态组合筛选传给服务端，结果按服务端总数展示", async () => {
    resetSession();
    mockApi({
      searchResults: [
        directoryHit({
          id: "department-a",
          kind: "DEPARTMENT",
          name: "教学部",
        }),
      ],
    });
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });

    // 选项文字可能与树/表重复，限定在下拉选项内容节点上点击。
    await user.click(screen.getByRole("combobox", { name: "按组织类型筛选" }));
    await user.click(
      await screen.findByText("校区", {
        selector: ".ant-select-item-option-content",
      }),
    );
    await user.click(screen.getByRole("combobox", { name: "按启停状态筛选" }));
    await user.click(
      await screen.findByText("可用", {
        selector: ".ant-select-item-option-content",
      }),
    );
    await user.click(screen.getByRole("combobox", { name: "按学校筛选" }));
    await user.click(
      await screen.findByText("学校甲", {
        selector: ".ant-select-item-option-content",
      }),
    );

    await waitFor(() => {
      const calls = get.mock.calls.filter(
        ([path]) => path === "/api/organization/directory/search",
      );
      expect(calls.length).toBeGreaterThanOrEqual(3);
      const query = calls[calls.length - 1][1].params.query;
      expect(query.kind).toBe("CAMPUS");
      expect(query.active).toBe(true);
      expect(query.schoolId).toBe("school-a");
    });
    expect(await screen.findByText("搜索结果 1")).toBeTruthy();
  });

  it("搜索为空时显示空态，失败时可重试且不展示旧结果", async () => {
    resetSession();
    mockApi({ searchResults: [], searchErrorOnce: true });
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });

    await user.type(
      screen.getByLabelText("搜索学校、校区、部门名称"),
      "不存在{Enter}",
    );
    expect(await screen.findByText("组织搜索失败")).toBeTruthy();
    expect(screen.queryByText("所属学校：学校甲")).toBeNull();

    await user.click(screen.getByRole("button", { name: /重\s*试/ }));
    expect(await screen.findByText("没有匹配的学校、校区或部门")).toBeTruthy();
  });

  it("同 key 刷新失败时不保留旧条目和总数，重试可恢复", async () => {
    resetSession();
    mockApi({ searchErrorAfterSuccess: true });
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });

    await user.type(
      screen.getByLabelText("搜索学校、校区、部门名称"),
      "东校{Enter}",
    );
    expect(await screen.findByText("搜索结果 1")).toBeTruthy();
    expect(await screen.findByText("所属学校：学校甲")).toBeTruthy();

    // 同一查询 key 再取失败：TanStack Query 会保留旧 data，页面必须主动隐藏。
    await user.click(screen.getByRole("button", { name: /刷\s*新/ }));
    expect(await screen.findByText("组织搜索失败")).toBeTruthy();
    expect(screen.queryByText("搜索结果 1")).toBeNull();
    expect(screen.getByText("搜索结果 0")).toBeTruthy();
    expect(screen.queryByText("所属学校：学校甲")).toBeNull();

    await user.click(screen.getByRole("button", { name: /重\s*试/ }));
    expect(await screen.findByText("搜索结果 1")).toBeTruthy();
    expect(await screen.findByText("所属学校：学校甲")).toBeTruthy();
  });

  it("总览刷新失败时隐藏旧树、计数、详情和学校选项，重试可恢复", async () => {
    resetSession();
    mockApi({ overviewErrorAfterSuccess: true });
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });
    expect(screen.getByText("学校 1")).toBeTruthy();
    expect(screen.getByLabelText("按学校筛选")).toBeTruthy();

    await user.click(screen.getByRole("button", { name: /刷\s*新/ }));
    expect(await screen.findByText("组织目录加载失败")).toBeTruthy();
    // 左树、学校标题、计数、详情和依赖 schools 的筛选选项都不能继续显示旧缓存。
    expect(screen.queryByRole("heading", { name: "学校甲" })).toBeNull();
    expect(screen.queryByText("学校 1")).toBeNull();
    expect(screen.queryByText(/员工 2/)).toBeNull();
    expect(screen.queryByLabelText("按学校筛选")).toBeNull();

    await user.click(screen.getByRole("button", { name: /重\s*试/ }));
    expect(await screen.findByRole("heading", { name: "学校甲" })).toBeTruthy();
    expect(screen.getByLabelText("按学校筛选")).toBeTruthy();
  });
});
