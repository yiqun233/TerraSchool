import type { ComponentProps, ReactNode } from "react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { App as AntApp } from "antd";
import {
  CampusGroupAssign,
  CampusGroupManager,
  type CampusGroupView,
} from "./CampusGroups";
import { OrganizationDirectory } from "./OrganizationDirectory";

const { get, post, csrf, permissionsState } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
  permissionsState: {
    canManageAuthorizations: true,
    maintainableSchoolIds: ["school-a"] as string[],
  },
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));
vi.mock("../../app/session", () => ({
  useSession: () => ({
    session: {
      accountId: "account-1",
      tenantId: "tenant-1",
      tenantAdmin: true,
    },
    permissions: {
      accountId: "account-1",
      tenantId: "tenant-1",
      canReadOrganizations: true,
      canMaintainOrganizations: true,
      readableSchoolIds: ["school-a", "school-b"],
      maintainableSchoolIds: permissionsState.maintainableSchoolIds,
      canManageAuthorizations: permissionsState.canManageAuthorizations,
      manageableSchoolIds: ["school-a"],
      tenantAdmin: true,
      passwordChangeRequired: false,
      canWriteBranding: true,
      grantedActions: ["ORGANIZATION_READ", "ORGANIZATION_MAINTAIN"],
    },
    permissionsLoading: false,
    onUnauthorized: vi.fn(),
    reload: vi.fn(),
  }),
}));

const groups: CampusGroupView[] = [
  {
    id: "group-east",
    schoolId: "school-a",
    name: "东区",
    active: true,
    version: 0,
    campusIds: ["campus-a"],
  },
  {
    id: "group-west",
    schoolId: "school-a",
    name: "西区",
    active: false,
    version: 2,
    campusIds: ["campus-b"],
  },
];

const overview = {
  schools: [
    {
      id: "school-a",
      name: "学校甲",
      code: "SCH-A",
      active: true,
      version: 0,
      campuses: [
        {
          id: "campus-a",
          schoolId: "school-a",
          kind: "CAMPUS",
          name: "东校区",
          code: "C-A",
          active: true,
          version: 0,
        },
        {
          id: "campus-b",
          schoolId: "school-a",
          kind: "CAMPUS",
          name: "西校区",
          code: "C-B",
          active: true,
          version: 0,
        },
        {
          id: "campus-c",
          schoolId: "school-a",
          kind: "CAMPUS",
          name: "南校区",
          code: "C-C",
          active: true,
          version: 0,
        },
      ],
      departments: [],
      employees: 0,
      teachers: 0,
      rooms: 0,
      campusGroups: groups,
    },
    {
      id: "school-b",
      name: "学校乙",
      code: "SCH-B",
      active: true,
      version: 0,
      campuses: [
        {
          id: "campus-d",
          schoolId: "school-b",
          kind: "CAMPUS",
          name: "北校区",
          code: "C-D",
          active: true,
          version: 0,
        },
      ],
      departments: [],
      employees: 0,
      teachers: 0,
      rooms: 0,
      campusGroups: [],
    },
  ],
};

function view(node: ReactNode) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <AntApp>
      <QueryClientProvider client={client}>{node}</QueryClientProvider>
    </AntApp>,
  );
}

beforeEach(() => {
  permissionsState.canManageAuthorizations = true;
  permissionsState.maintainableSchoolIds = ["school-a"];
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "token" });
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/overview")
      return { response: { ok: true }, data: overview };
    throw new Error("unexpected " + path);
  });
});

describe("校区分组维护", () => {
  it("创建分组并明确停用不会改变校区状态", async () => {
    const changed = vi.fn();
    post
      .mockResolvedValueOnce({
        response: { ok: true, status: 201 },
        data: {
          id: "group-new",
          schoolId: "school-a",
          name: "新组",
          active: true,
          version: 0,
          campusIds: [],
        },
      })
      .mockResolvedValueOnce({
        response: { ok: true, status: 200 },
        data: { ...groups[0], active: false, version: 1 },
      });
    const user = userEvent.setup();
    view(
      <CampusGroupManager
        schoolId="school-a"
        groups={groups}
        canManage
        onChanged={changed}
      />,
    );
    await user.click(screen.getByRole("button", { name: "分组管理" }));
    const dialog = await screen.findByRole("dialog", { name: "校区分组" });
    expect(within(dialog).getByText("东区")).toBeTruthy();
    expect(within(dialog).getByText("西区")).toBeTruthy();
    await user.type(screen.getByLabelText("新分组名称"), "新组");
    await user.click(screen.getByRole("button", { name: "新建分组" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][0]).toBe(
      "/api/organization/schools/{schoolId}/campus-groups",
    );
    expect(post.mock.calls[0][1].params.path.schoolId).toBe("school-a");
    expect(post.mock.calls[0][1].body).toMatchObject({ name: "新组" });
    expect(typeof post.mock.calls[0][1].body.requestId).toBe("string");
    await waitFor(() => expect(changed).toHaveBeenCalledTimes(1));

    await user.click(screen.getByRole("button", { name: /停\s*用/ }));
    await screen.findByText(/不会改变校区自身启停状态/);
    await user.click(screen.getByRole("button", { name: /确认停\s*用/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1][0]).toBe(
      "/api/organization/campus-groups/{id}/status",
    );
    expect(post.mock.calls[1][1].body).toEqual({
      expectedVersion: 0,
      active: false,
    });
    await waitFor(() => expect(changed).toHaveBeenCalledTimes(2));
  });

  it("创建结果未确认时重试复用同一请求身份", async () => {
    post
      .mockResolvedValueOnce({
        response: { ok: false, status: 503 },
        data: null,
      })
      .mockResolvedValueOnce({
        response: { ok: true, status: 201 },
        data: {
          id: "group-new",
          schoolId: "school-a",
          name: "新组",
          active: true,
          version: 0,
          campusIds: [],
        },
      });
    const user = userEvent.setup();
    view(
      <CampusGroupManager
        schoolId="school-a"
        groups={groups}
        canManage
        onChanged={vi.fn()}
      />,
    );
    await user.click(screen.getByRole("button", { name: "分组管理" }));
    await screen.findByRole("dialog", { name: "校区分组" });
    await user.type(screen.getByLabelText("新分组名称"), "新组");
    await user.click(screen.getByRole("button", { name: "新建分组" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(screen.getByText(/提交结果尚未确认/)).toBeTruthy();
    // 5xx 不能证明事务未提交：再次点击必须复用同一 requestId，不能多建一个分组。
    await user.click(screen.getByRole("button", { name: "新建分组" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1][1].body.requestId).toBe(
      post.mock.calls[0][1].body.requestId,
    );
  });

  it("批量归组逐项展示失败，版本冲突要求刷新重新选择而不快捷重试", async () => {
    const changed = vi.fn();
    post.mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        total: 2,
        succeeded: 1,
        failed: 1,
        groupId: "group-east",
        items: [
          {
            campusId: "campus-a",
            ok: true,
            version: 1,
            groupId: "group-east",
          },
          { campusId: "campus-c", ok: false, code: "VERSION_CONFLICT" },
        ],
      },
    });
    const user = userEvent.setup();
    view(
      <CampusGroupAssign
        open
        schoolId="school-a"
        groups={groups}
        members={[
          { id: "campus-a", name: "东校区", version: 0, groupId: "group-east" },
          { id: "campus-c", name: "南校区", version: 0, groupId: null },
        ]}
        onClose={vi.fn()}
        onChanged={changed}
      />,
    );
    const dialog = await screen.findByRole("dialog");
    await user.click(
      within(dialog).getByRole("combobox", { name: "目标分组" }),
    );
    await user.click(await screen.findByTitle("东区（可用）"));
    await user.click(within(dialog).getByRole("button", { name: "调整分组" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][0]).toBe(
      "/api/organization/schools/{schoolId}/campus-groups/assign",
    );
    expect(post.mock.calls[0][1].body).toMatchObject({
      action: "ADJUST",
      groupId: "group-east",
      members: [
        { campusId: "campus-a", expectedVersion: 0 },
        { campusId: "campus-c", expectedVersion: 0 },
      ],
    });
    await screen.findByText(/成功 1 个，失败 1 个/);
    expect(screen.getByText(/系统不会用旧确认自动覆盖并发修改/)).toBeTruthy();
    expect(screen.getByText(/重新选择校区和目标/)).toBeTruthy();
    // 版本冲突不能用父页刷新后的新版本静默覆盖，页面不提供快捷重试。
    expect(screen.queryByRole("button", { name: "重试失败项" })).toBeNull();
    expect(changed).toHaveBeenCalledTimes(1);
    expect(post).toHaveBeenCalledTimes(1);
  });

  it("按分组筛选只显示目标成员并保留未分组选项", async () => {
    const user = userEvent.setup();
    view(<OrganizationDirectory />);
    await screen.findByRole("heading", { name: "学校甲" });
    await user.click(screen.getByRole("combobox", { name: "按分组筛选校区" }));
    await user.click(await screen.findByTitle("东区"));
    expect(screen.getByText("东校区")).toBeTruthy();
    expect(screen.queryByText("西校区")).toBeNull();
    expect(screen.queryByText("南校区")).toBeNull();
  });

  it("跨学校切换重置分组筛选和校区勾选，第二校校区列表可见", async () => {
    // 学校乙也授予维护权限，确保“设置分组”的禁用只可能来自勾选被清空。
    permissionsState.maintainableSchoolIds = ["school-a", "school-b"];
    const user = userEvent.setup();
    view(<OrganizationDirectory />);
    await screen.findByRole("heading", { name: "学校甲" });

    // 在学校甲选择只属于它的“东区”分组，并勾选该组内的东校区。
    await user.click(screen.getByRole("combobox", { name: "按分组筛选校区" }));
    await user.click(await screen.findByTitle("东区"));
    const eastRow = screen.getByRole("row", { name: /东校区/ });
    await user.click(within(eastRow).getByRole("checkbox"));
    expect(
      (screen.getByRole("button", { name: "设置分组" }) as HTMLButtonElement)
        .disabled,
    ).toBe(false);

    // 切到不含“东区”的学校乙：分组筛选若残留，列表会被过滤成空。
    await user.click(screen.getByText("学校乙"));
    await screen.findByRole("heading", { name: "学校乙" });
    expect(screen.getByText("北校区")).toBeTruthy();
    expect(screen.queryByText("东校区")).toBeNull();
    // 学校乙的分组筛选选中项应为“全部分组”；若沿用学校甲的“东区”，列表会是空的。
    const groupFilter = screen.getByRole("combobox", {
      name: "按分组筛选校区",
    });
    expect(groupFilter.closest(".ant-select")?.textContent).toContain(
      "全部分组",
    );
    // 旧勾选同样属于学校甲；清空后按钮回到空范围禁用态，不会发起空批量。
    expect(
      (screen.getByRole("button", { name: "设置分组" }) as HTMLButtonElement)
        .disabled,
    ).toBe(true);

    // 切回学校甲后旧校区仍在，但不再处于勾选状态。
    await user.click(screen.getByText("学校甲"));
    await screen.findByRole("heading", { name: "学校甲" });
    const eastRowAgain = screen.getByRole("row", { name: /东校区/ });
    expect(
      (within(eastRowAgain).getByRole("checkbox") as HTMLInputElement).checked,
    ).toBe(false);
  });

  it("重试失败项沿用首次确认的版本和目标，不跟随父页刷新", async () => {
    const changed = vi.fn();
    post
      .mockResolvedValueOnce({
        response: { ok: true, status: 200 },
        data: {
          total: 2,
          succeeded: 1,
          failed: 1,
          groupId: "group-east",
          items: [
            {
              campusId: "campus-a",
              ok: true,
              version: 1,
              groupId: "group-east",
            },
            { campusId: "campus-c", ok: false, code: "GROUP_INACTIVE" },
          ],
        },
      })
      .mockResolvedValueOnce({
        response: { ok: true, status: 200 },
        data: {
          total: 1,
          succeeded: 1,
          failed: 0,
          groupId: "group-east",
          items: [{ campusId: "campus-c", ok: true, version: 1 }],
        },
      });
    const client = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    const tree = (
      members: ComponentProps<typeof CampusGroupAssign>["members"],
    ) => (
      <AntApp>
        <QueryClientProvider client={client}>
          <CampusGroupAssign
            open
            schoolId="school-a"
            groups={groups}
            members={members}
            onClose={vi.fn()}
            onChanged={changed}
          />
        </QueryClientProvider>
      </AntApp>
    );
    const user = userEvent.setup();
    const { rerender } = render(
      tree([
        { id: "campus-a", name: "东校区", version: 0, groupId: "group-east" },
        { id: "campus-c", name: "南校区", version: 0, groupId: "group-west" },
      ]),
    );
    const dialog = await screen.findByRole("dialog");
    await user.click(
      within(dialog).getByRole("combobox", { name: "目标分组" }),
    );
    await user.click(await screen.findByTitle("东区（可用）"));
    await user.click(within(dialog).getByRole("button", { name: "调整分组" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][1].body).toMatchObject({
      action: "ADJUST",
      groupId: "group-east",
      members: [
        { campusId: "campus-a", expectedVersion: 0 },
        { campusId: "campus-c", expectedVersion: 0 },
      ],
    });
    await screen.findByText(/成功 1 个，失败 1 个/);

    // 模拟父页 refetch：同 id 校区版本与分组都变化；弹窗仍须使用首次确认值。
    rerender(
      tree([
        { id: "campus-a", name: "东校区", version: 9, groupId: "group-east" },
        { id: "campus-c", name: "南校区", version: 9, groupId: "group-west" },
      ]),
    );
    const targetSelect = screen.getByRole("combobox", {
      name: "目标分组",
    }) as HTMLInputElement;
    expect(targetSelect.disabled).toBe(true);
    await user.click(screen.getByRole("button", { name: "重试失败项" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1][1].body).toMatchObject({
      action: "ADJUST",
      groupId: "group-east",
      members: [{ campusId: "campus-c", expectedVersion: 0 }],
    });
  });

  it("校区版本缺失时拒绝提交，不默认成 0", async () => {
    const user = userEvent.setup();
    view(
      <CampusGroupAssign
        open
        schoolId="school-a"
        groups={groups}
        members={[
          { id: "campus-a", name: "东校区", groupId: null },
          { id: "campus-c", name: "南校区", version: 0, groupId: null },
        ]}
        onClose={vi.fn()}
        onChanged={vi.fn()}
      />,
    );
    const dialog = await screen.findByRole("dialog");
    await user.click(
      within(dialog).getByRole("combobox", { name: "目标分组" }),
    );
    await user.click(await screen.findByTitle("东区（可用）"));
    await user.click(within(dialog).getByRole("button", { name: "加入分组" }));
    expect(await screen.findByText(/版本尚未加载/)).toBeTruthy();
    expect(post).not.toHaveBeenCalled();
  });

  it("普通组织维护角色可管理分组和批量启停，学校档案入口仍按更严权限隐藏", async () => {
    permissionsState.canManageAuthorizations = false;
    permissionsState.maintainableSchoolIds = ["school-a"];
    view(<OrganizationDirectory />);
    await screen.findByRole("heading", { name: "学校甲" });
    expect(screen.getByRole("button", { name: "分组管理" })).toBeTruthy();
    expect(
      (screen.getByRole("button", { name: "批量停用" }) as HTMLButtonElement)
        .disabled,
    ).toBe(false);
    // 学校档案入口保留原更严权限，不因组织维护权限放开。
    expect(screen.queryByRole("button", { name: "管理学校" })).toBeNull();
  });

  it("没有本校组织维护权时分组和批量入口只读", async () => {
    permissionsState.canManageAuthorizations = true;
    permissionsState.maintainableSchoolIds = [];
    view(<OrganizationDirectory />);
    await screen.findByRole("heading", { name: "学校甲" });
    expect(screen.getByRole("button", { name: "查看分组" })).toBeTruthy();
    expect(
      (screen.getByRole("button", { name: "批量停用" }) as HTMLButtonElement)
        .disabled,
    ).toBe(true);
    expect(
      (screen.getByRole("button", { name: "批量恢复" }) as HTMLButtonElement)
        .disabled,
    ).toBe(true);
    // 档案入口仍由授权管理权限决定，不使用 maintainableSchoolIds。
    expect(screen.getByRole("button", { name: "管理学校" })).toBeTruthy();
  });
});
