import { beforeEach, expect, it, vi } from "vitest";
import type { ReactElement, ReactNode } from "react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { RoleTemplateForm, StartingRoleCreator } from "./RoleTemplateManager";
import { RoleCurriculumScopeEditor } from "./RoleCurriculumScopeEditor";
const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));
/** 表单只接受服务端目录生成的分组选项，不在组件里维护动作清单。 */
const actions = [
  {
    label: "组织与身份",
    options: [{ value: "ORGANIZATION_READ", label: "组织查看" }],
  },
];
beforeEach(() => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/schools" ||
      path === "/api/authorization/accounts"
        ? []
        : startingTemplates,
  }));
});

/** 预设模板读取走 TanStack Query，测试需要独立 QueryClient。 */
function renderWithQuery(ui: ReactElement) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={client}>{children}</QueryClientProvider>
  );
  return render(ui, { wrapper });
}
it("创建响应不确定时锁定草稿，重试沿用原请求身份和参数", async () => {
  const user = userEvent.setup();
  const saved = vi.fn();
  post
    .mockResolvedValueOnce({
      response: { ok: false, status: 503, headers: new Headers() },
    })
    .mockResolvedValueOnce({ response: { ok: true, status: 201 } });
  renderWithQuery(
    <RoleTemplateForm actions={actions} onBusy={vi.fn()} onSaved={saved} />,
  );
  await user.type(screen.getByLabelText("角色代码"), "TEST_ROLE");
  await user.type(screen.getByLabelText("角色名称"), "测试模板");
  await user.click(screen.getByRole("button", { name: "创建角色模板" }));
  await screen.findByText(/创建结果尚未确认/);
  expect((screen.getByLabelText("角色代码") as HTMLInputElement).disabled).toBe(
    true,
  );
  await user.click(screen.getByRole("button", { name: "重试相同创建" }));
  await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body).toEqual(post.mock.calls[1][1].body);
  expect(post.mock.calls[0][1].body.requestId).toMatch(/^[0-9a-f-]{36}$/i);
});

it("创建角色时提交所选学校和显式团队成员范围", async () => {
  const user = userEvent.setup();
  const schoolId = "school-team";
  const memberId = "member-team";
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/schools"
        ? [{ id: schoolId, name: "第一学校" }]
        : path === "/api/authorization/accounts"
          ? [{ id: memberId, name: "团队成员甲" }]
          : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 201, headers: new Headers() },
  });
  renderWithQuery(
    <RoleTemplateForm actions={actions} onBusy={vi.fn()} onSaved={vi.fn()} />,
  );
  await user.type(screen.getByLabelText("角色代码"), "TEAM_CUSTOMER");
  await user.type(screen.getByLabelText("角色名称"), "客户协作组");
  await user.click(
    screen.getByRole("button", { name: "添加客户或学员团队范围" }),
  );
  await user.click(screen.getByRole("combobox", { name: "团队范围学校" }));
  await user.click(await screen.findByText("第一学校"));
  await user.click(
    screen.getByRole("combobox", { name: "额外可查看成员（留空仅本人）" }),
  );
  await user.click(await screen.findByText("团队成员甲"));
  await user.click(screen.getByRole("button", { name: "创建角色模板" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.teamScopes).toEqual([
    {
      resourceKind: "CUSTOMER",
      schoolId,
      readAccountIds: [memberId],
      maintainAccountIds: [],
    },
  ]);
});

it("角色表单提交客户来源分类读写范围与未归类规则", async () => {
  const user = userEvent.setup();
  const schoolId = "school-customer-source";
  const categoryId = "source-category-a";
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/schools"
        ? [{ id: schoolId, name: "第一学校" }]
        : path === "/api/admissions/sources/role-customer-options"
          ? [
              {
                id: categoryId,
                code: "SRC-A",
                name: "来源分类甲",
                level: 1,
              },
            ]
          : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 201, headers: new Headers() },
  });
  renderWithQuery(
    <RoleTemplateForm actions={actions} onBusy={vi.fn()} onSaved={vi.fn()} />,
  );
  await user.type(screen.getByLabelText("角色代码"), "CUSTOMER_SOURCE");
  await user.type(screen.getByLabelText("角色名称"), "来源分类角色");
  await user.click(screen.getByRole("button", { name: "添加客户来源范围" }));
  await user.click(screen.getByRole("combobox", { name: "客户来源范围学校" }));
  await user.click(await screen.findByText("第一学校"));
  await user.click(
    screen.getByRole("combobox", { name: "可查看客户来源分类" }),
  );
  const readOption = await screen.findByText("SRC-A 来源分类甲", {
    selector: ".ant-select-item-option-content",
  });
  await user.click(readOption);
  expect(
    screen.getByText("SRC-A 来源分类甲", {
      selector: ".ant-select-selection-item-content",
    }),
  ).toBeTruthy();
  await user.click(
    screen.getByRole("switch", { name: "查看范围包含未归类客户" }),
  );
  await user.click(
    screen.getByRole("combobox", { name: "可维护客户来源分类" }),
  );
  const sourceOptions = await screen.findAllByText("SRC-A 来源分类甲", {
    selector: ".ant-select-item-option-content",
  });
  await user.click(sourceOptions[sourceOptions.length - 1]);
  expect(
    screen.getAllByText("SRC-A 来源分类甲", {
      selector: ".ant-select-selection-item-content",
    }),
  ).toHaveLength(2);
  await user.click(screen.getByRole("button", { name: "创建角色模板" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.customerSourceScopes).toEqual([
    {
      schoolId,
      readMode: "SELECTED",
      readCategoryIds: [categoryId],
      readIncludeUncategorized: true,
      maintainMode: "SELECTED",
      maintainCategoryIds: [categoryId],
      maintainIncludeUncategorized: false,
    },
  ]);
});

it("角色表单支持为学员档案配置明确的查看团队", async () => {
  const user = userEvent.setup();
  const schoolId = "school-student-team";
  const memberId = "member-student-team";
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/schools"
        ? [{ id: schoolId, name: "第一学校" }]
        : path === "/api/authorization/accounts"
          ? [{ id: memberId, name: "学员团队成员" }]
          : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 201, headers: new Headers() },
  });
  renderWithQuery(
    <RoleTemplateForm actions={actions} onBusy={vi.fn()} onSaved={vi.fn()} />,
  );
  await user.type(screen.getByLabelText("角色代码"), "TEAM_STUDENT");
  await user.type(screen.getByLabelText("角色名称"), "学员团队");
  await user.click(
    screen.getByRole("button", { name: "添加客户或学员团队范围" }),
  );
  await user.click(screen.getByRole("combobox", { name: "团队范围资源" }));
  await user.click(await screen.findByText("学员档案"));
  await user.click(screen.getByRole("combobox", { name: "团队范围学校" }));
  await user.click(await screen.findByText("第一学校"));
  await user.click(
    screen.getByRole("combobox", { name: "额外可查看成员（留空仅本人）" }),
  );
  await user.click(await screen.findByText("学员团队成员"));
  await user.click(screen.getByRole("button", { name: "创建角色模板" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.teamScopes).toEqual([
    {
      resourceKind: "STUDENT",
      schoolId,
      readAccountIds: [memberId],
      maintainAccountIds: [],
    },
  ]);
});

it("角色表单提交收款金额类型查看和维护范围", async () => {
  const user = userEvent.setup();
  const schoolId = "school-amount-type";
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/schools"
        ? [{ id: schoolId, name: "第一学校" }]
        : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 201, headers: new Headers() },
  });
  renderWithQuery(
    <RoleTemplateForm actions={actions} onBusy={vi.fn()} onSaved={vi.fn()} />,
  );
  await user.type(screen.getByLabelText("角色代码"), "AMOUNT_TYPE_SCOPE");
  await user.type(screen.getByLabelText("角色名称"), "收款类型范围");
  await user.click(screen.getByRole("button", { name: "添加金额类型范围" }));
  await user.click(screen.getByRole("combobox", { name: "金额类型范围学校" }));
  await user.click(await screen.findByText("第一学校"));
  await user.click(
    screen.getByRole("combobox", { name: "可查看收款金额类型" }),
  );
  await user.click(
    await screen.findByText("学费", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(
    screen.getByRole("combobox", { name: "可维护收款金额类型" }),
  );
  const tuitionOptions = await screen.findAllByText("学费", {
    selector: ".ant-select-item-option-content",
  });
  await user.click(tuitionOptions[tuitionOptions.length - 1]);
  await user.click(screen.getByRole("button", { name: "创建角色模板" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.amountTypeScopes).toEqual([
    {
      schoolId,
      readMode: "SELECTED",
      readItemCodes: ["TUITION"],
      maintainMode: "SELECTED",
      maintainItemCodes: ["TUITION"],
    },
  ]);
});

it("角色表单支持留空团队成员以仅访问本人档案", async () => {
  const user = userEvent.setup();
  const schoolId = "school-student-self";
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/schools"
        ? [{ id: schoolId, name: "第一学校" }]
        : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 201, headers: new Headers() },
  });
  renderWithQuery(
    <RoleTemplateForm actions={actions} onBusy={vi.fn()} onSaved={vi.fn()} />,
  );
  await user.type(screen.getByLabelText("角色代码"), "STUDENT_SELF");
  await user.type(screen.getByLabelText("角色名称"), "学员本人范围");
  await user.click(
    screen.getByRole("button", { name: "添加客户或学员团队范围" }),
  );
  await user.click(screen.getByRole("combobox", { name: "团队范围资源" }));
  await user.click(await screen.findByText("学员档案"));
  await user.click(screen.getByRole("combobox", { name: "团队范围学校" }));
  await user.click(await screen.findByText("第一学校"));
  await user.click(screen.getByRole("button", { name: "创建角色模板" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.teamScopes).toEqual([
    {
      resourceKind: "STUDENT",
      schoolId,
      readAccountIds: [],
      maintainAccountIds: [],
    },
  ]);
});

it("角色影响预览显示团队范围的学校与成员名称", async () => {
  const user = userEvent.setup();
  const schoolId = "school-team-preview";
  const memberId = "member-team-preview";
  const teamScope = {
    resourceKind: "CUSTOMER",
    schoolId,
    readAccountIds: [memberId],
    maintainAccountIds: [],
  };
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/team-school-options"
        ? [{ id: schoolId, name: "北校" }]
        : path === "/api/authorization/team-member-options"
          ? [{ id: memberId, name: "招生顾问甲" }]
          : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: {
      impactToken: "team-scope-preview",
      version: 3,
      activeBefore: true,
      activeAfter: true,
      affectedAccounts: 1,
      actionsAdded: [],
      actionsRemoved: [],
      teamScopesBefore: [teamScope],
      teamScopesAfter: [teamScope],
    },
  });
  renderWithQuery(
    <RoleTemplateForm
      actions={actions}
      selected={{
        id: "role-team-preview",
        code: "CUSTOMER_TEAM",
        name: "客户团队",
        active: true,
        version: 3,
        assignedAccounts: 1,
        actions: [],
        teamScopes: [teamScope],
      }}
      onBusy={vi.fn()}
      onSaved={vi.fn()}
    />,
  );
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await screen.findByText("变更前");
  expect(
    await screen.findAllByText("招生客户 / 北校：查看 招生顾问甲；维护 仅本人"),
  ).toHaveLength(2);
  expect(screen.getByText("变更后")).toBeTruthy();
});

it("角色影响预览展示学员校区快照并提交范围变更", async () => {
  const user = userEvent.setup();
  const schoolId = "school-campus-preview";
  const campusId = "campus-preview";
  const campusScope = {
    resourceKind: "STUDENT",
    schoolId,
    readMode: "SELECTED",
    readCampusIds: [campusId],
    maintainMode: "ALL_CURRENT",
    maintainCampusIds: [campusId],
  };
  const employeeCampusScope = {
    resourceKind: "EMPLOYEE",
    schoolId,
    readMode: "ALL_CURRENT_AND_FUTURE",
    readCampusIds: [],
    maintainMode: "SELECTED",
    maintainCampusIds: [campusId],
  };
  const roomCampusScope = {
    resourceKind: "ROOM",
    schoolId,
    readMode: "SELECTED",
    readCampusIds: [campusId],
    maintainMode: "SELECTED",
    maintainCampusIds: [campusId],
  };
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/team-school-options"
        ? [{ id: schoolId, name: "南校" }]
        : path === "/api/authorization/campus-options"
          ? [{ id: campusId, schoolId, name: "南校区" }]
          : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: {
      impactToken: "campus-scope-preview",
      version: 5,
      activeBefore: true,
      activeAfter: true,
      affectedAccounts: 1,
      actionsAdded: [],
      actionsRemoved: [],
      teamScopesBefore: [],
      teamScopesAfter: [],
      campusScopesBefore: [campusScope, employeeCampusScope, roomCampusScope],
      campusScopesAfter: [campusScope, employeeCampusScope, roomCampusScope],
    },
  });
  renderWithQuery(
    <RoleTemplateForm
      actions={actions}
      selected={{
        id: "role-campus-preview",
        code: "STUDENT_CAMPUS",
        name: "校区角色",
        active: true,
        version: 5,
        assignedAccounts: 1,
        actions: [],
        campusScopes: [campusScope, employeeCampusScope, roomCampusScope],
      }}
      onBusy={vi.fn()}
      onSaved={vi.fn()}
    />,
  );
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await screen.findByText("变更前校区范围");
  expect(
    await screen.findAllByText(
      "学员档案 / 南校：查看 南校区；维护 保存时快照 1 个校区",
    ),
  ).toHaveLength(2);
  expect(
    await screen.findAllByText(
      "员工 / 南校：查看 当前及未来全部校区；维护 南校区",
    ),
  ).toHaveLength(2);
  expect(
    await screen.findAllByText("教室 / 南校：查看 南校区；维护 南校区"),
  ).toHaveLength(2);
  expect(post.mock.calls[0][1].body.campusScopes).toEqual([
    campusScope,
    employeeCampusScope,
    roomCampusScope,
  ]);
});

it("角色影响预览展示学员负责人部门层级和下级配置", async () => {
  const user = userEvent.setup();
  const schoolId = "school-department-preview";
  const parentId = "department-parent";
  const childId = "department-child";
  const departmentScope = {
    resourceKind: "STUDENT",
    schoolId,
    readMode: "SELECTED",
    readDepartmentIds: [parentId],
    readIncludeSubdepartments: true,
    maintainMode: "ALL_CURRENT_AND_FUTURE",
    maintainDepartmentIds: [],
  };
  const customerDepartmentScope = {
    ...departmentScope,
    resourceKind: "CUSTOMER",
    maintainMode: "SELECTED",
    maintainDepartmentIds: [childId],
    maintainIncludeSubdepartments: false,
  };
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/team-school-options"
        ? [{ id: schoolId, name: "东校" }]
        : path === "/api/authorization/department-options"
          ? [
              {
                id: parentId,
                schoolId,
                parentId: null,
                name: "教务部",
              },
              {
                id: childId,
                schoolId,
                parentId,
                name: "排课组",
              },
            ]
          : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: {
      impactToken: "department-scope-preview",
      version: 6,
      activeBefore: true,
      activeAfter: true,
      affectedAccounts: 1,
      actionsAdded: [],
      actionsRemoved: [],
      teamScopesBefore: [],
      teamScopesAfter: [],
      departmentScopesBefore: [departmentScope, customerDepartmentScope],
      departmentScopesAfter: [departmentScope, customerDepartmentScope],
    },
  });
  const saved = vi.fn();
  renderWithQuery(
    <RoleTemplateForm
      actions={actions}
      selected={{
        id: "role-owner-department",
        code: "OWNER_DEPARTMENT",
        name: "负责人部门角色",
        active: true,
        version: 6,
        assignedAccounts: 1,
        actions: [],
        departmentScopes: [departmentScope, customerDepartmentScope],
      }}
      onBusy={vi.fn()}
      onSaved={saved}
    />,
  );
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await screen.findByText("变更前员工/学员/客户部门范围");
  expect(
    screen.getAllByRole("combobox", { name: "部门范围资源" }),
  ).toHaveLength(2);
  expect(
    await screen.findAllByText(
      "学员负责人 / 东校：查看 教务部（含下级）；维护 当前及未来全部部门",
    ),
  ).toHaveLength(2);
  expect(
    await screen.findAllByText(
      "客户负责人 / 东校：查看 教务部（含下级）；维护 教务部 / 排课组",
    ),
  ).toHaveLength(2);
  expect(post.mock.calls[0][1].body.departmentScopes).toEqual([
    departmentScope,
    customerDepartmentScope,
  ]);
  await user.click(screen.getByRole("button", { name: "保存角色模板" }));
  await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[1][1].body.departmentScopes).toEqual([
    departmentScope,
    customerDepartmentScope,
  ]);
});

it("编辑固定原版本，CSRF等待时防重，影响范围冲突后不覆盖", async () => {
  const user = userEvent.setup();
  let finish!: (value: { headerName: string; token: string }) => void;
  csrf.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        impactToken: "preview-token",
        version: 4,
        activeBefore: true,
        activeAfter: true,
        affectedAccounts: 2,
        actionsAdded: [],
        actionsRemoved: [],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: false, status: 409, headers: new Headers() },
      error: { code: "ROLE_VERSION_CONFLICT" },
    });
  const props = {
    actions,
    selected: {
      id: "role",
      code: "legacy-code",
      name: "原模板",
      active: true,
      version: 4,
      assignedAccounts: 2,
      actions: [],
    },
    onBusy: vi.fn(),
    onSaved: vi.fn(),
  };
  const view = renderWithQuery(<RoleTemplateForm {...props} />);
  view.rerender(
    <RoleTemplateForm
      {...props}
      selected={{ ...props.selected, version: 99 }}
    />,
  );
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await waitFor(() => expect(csrf).toHaveBeenCalledTimes(1));
  finish({ headerName: "X-CSRF-TOKEN", token: "test" });
  await screen.findByText(/将启用角色，影响 2 个已分配账号/);
  const form = screen
    .getByRole("button", { name: "保存角色模板" })
    .closest("form")!;
  fireEvent.submit(form);
  fireEvent.submit(form);
  await screen.findByText("角色定义或分配范围已变化，请关闭后重新读取");
  expect(csrf).toHaveBeenCalledTimes(2);
  expect(post).toHaveBeenCalledTimes(2);
  expect(post.mock.calls[0][1].body.expectedVersion).toBe(4);
  expect(post.mock.calls[1][1].body.expectedVersion).toBe(4);
  expect(post.mock.calls[1][1].body.impactToken).toBe("preview-token");
  expect(
    (screen.getByRole("button", { name: "保存角色模板" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
});

it("角色表单提交按学校配置的招生渠道读写范围", async () => {
  const user = userEvent.setup();
  const schoolId = "school-channel-scope";
  const channelId = "channel-scope-a";
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/schools"
        ? [{ id: schoolId, name: "第一学校" }]
        : path === "/api/admissions/channels/role-scope-options"
          ? [
              {
                id: channelId,
                schoolId,
                name: "直营渠道",
                active: true,
              },
            ]
          : [],
  }));
  post.mockResolvedValue({
    response: { ok: true, status: 201, headers: new Headers() },
  });
  renderWithQuery(
    <RoleTemplateForm actions={actions} onBusy={vi.fn()} onSaved={vi.fn()} />,
  );
  await user.type(screen.getByLabelText("角色代码"), "CHANNEL_SCOPE");
  await user.type(screen.getByLabelText("角色名称"), "渠道受限角色");
  await user.click(screen.getByRole("button", { name: "添加招生渠道范围" }));
  await user.click(screen.getByRole("combobox", { name: "招生渠道范围学校" }));
  await user.click(await screen.findByText("第一学校"));
  await user.click(screen.getByRole("combobox", { name: "可查看招生渠道" }));
  await user.click(
    (
      await screen.findAllByText("直营渠道", {
        selector: ".ant-select-item-option-content",
      })
    ).at(-1)!,
  );
  await user.click(screen.getByRole("combobox", { name: "可维护招生渠道" }));
  await user.click(
    (
      await screen.findAllByText("直营渠道", {
        selector: ".ant-select-item-option-content",
      })
    ).at(-1)!,
  );
  await user.click(screen.getByRole("button", { name: "创建角色模板" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.channelEntityScopes).toEqual([
    {
      schoolId,
      readMode: "SELECTED",
      readChannelIds: [channelId],
      maintainMode: "SELECTED",
      maintainChannelIds: [channelId],
    },
  ]);
});

it("教学项目范围必须预览后保存，并绑定角色版本与影响令牌", async () => {
  const user = userEvent.setup();
  const schoolId = "school-curriculum-scope";
  const curriculumId = "curriculum-scope-a";
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/authorization/role-templates/{id}/curriculum-scopes"
        ? []
        : path === "/api/authorization/schools"
          ? [{ id: schoolId, name: "第一学校" }]
          : path === "/api/authorization/team-school-options"
            ? [{ id: schoolId, name: "第一学校" }]
            : path === "/api/product/curriculum-role-scope-options"
              ? [{ id: curriculumId, schoolId, name: "数学", active: true }]
              : [],
  }));
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        impactToken: "curriculum-impact-token",
        roleVersion: 4,
        affectedAccounts: 2,
        before: [],
        after: [
          {
            schoolId,
            readMode: "SELECTED",
            readCurriculumIds: [curriculumId],
            maintainMode: "ALL_AVAILABLE",
            maintainCurriculumIds: [],
          },
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: [],
    });
  const saved = vi.fn();
  renderWithQuery(
    <RoleCurriculumScopeEditor
      roleId="role-a"
      roleVersion={4}
      onSaved={saved}
    />,
  );
  await user.click(screen.getByRole("button", { name: "配置教学项目范围" }));
  await user.click(await screen.findByRole("button", { name: "添加学校范围" }));
  await user.click(screen.getByRole("combobox", { name: "教学项目范围学校" }));
  await user.click(await screen.findByText("第一学校"));
  await user.click(
    screen.getByRole("combobox", { name: "可查看教学项目范围模式" }),
  );
  await user.click(await screen.findByText("指定教学项目"));
  await user.click(screen.getByRole("combobox", { name: "可查看教学项目" }));
  await user.click(await screen.findByText("数学"));
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await screen.findByText(/影响 2 个已分配账号/);
  await user.click(screen.getByRole("button", { name: "保存范围" }));
  await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
  expect(post).toHaveBeenNthCalledWith(
    1,
    "/api/authorization/role-templates/{id}/curriculum-scopes/preview",
    expect.objectContaining({
      params: { path: { id: "role-a" } },
      body: {
        expectedRoleVersion: 4,
        scopes: [
          {
            schoolId,
            readMode: "SELECTED",
            readCurriculumIds: [curriculumId],
            maintainMode: "ALL_AVAILABLE",
            maintainCurriculumIds: [],
          },
        ],
      },
    }),
  );
  expect(post).toHaveBeenNthCalledWith(
    2,
    "/api/authorization/role-templates/{id}/curriculum-scopes/replace",
    expect.objectContaining({
      body: expect.objectContaining({
        expectedRoleVersion: 4,
        impactToken: "curriculum-impact-token",
      }),
    }),
  );
});

const startingTemplates = [
  {
    code: "START_FINANCE",
    name: "财务",
    purpose: "收款、分配、退款、锁月与对账",
    actionCount: 2,
    actions: ["ORGANIZATION_READ", "FUNDS_READ"],
  },
];
const permissionCatalog = [
  { code: "ORGANIZATION_READ", label: "组织查看", group: "组织与身份" },
  { code: "FUNDS_READ", label: "收款查看", group: "报名与收款" },
];
const generatedRole = {
  id: "role-1",
  code: "START_FINANCE",
  name: "财务",
  version: 0,
  active: true,
  actions: [],
  assignedAccounts: 0,
};

it("从模板生成时带出名称与代码，提交模板和稳定请求身份", async () => {
  const user = userEvent.setup();
  const generated = vi.fn();
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: startingTemplates,
  });
  post.mockResolvedValue({
    response: { ok: true, status: 201, headers: new Headers() },
    data: generatedRole,
  });
  renderWithQuery(
    <StartingRoleCreator
      catalog={permissionCatalog}
      onBusy={vi.fn()}
      onGenerated={generated}
      onCancel={vi.fn()}
    />,
  );
  await user.click(await screen.findByText("财务（START_FINANCE）· 2 个动作"));
  expect((screen.getByLabelText("角色名称") as HTMLInputElement).value).toBe(
    "财务",
  );
  expect((screen.getByLabelText("角色代码") as HTMLInputElement).value).toBe(
    "START_FINANCE",
  );
  expect(screen.getByText(/组织查看/)).toBeTruthy();
  expect(screen.getByText(/收款查看/)).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "按模板生成角色" }));
  await waitFor(() => expect(generated).toHaveBeenCalledTimes(1));
  const body = post.mock.calls[0][1].body;
  expect(body).toMatchObject({
    templateCode: "START_FINANCE",
    name: "财务",
    code: "START_FINANCE",
  });
  expect(body.requestId).toMatch(/^[0-9a-f-]{36}$/i);
});

it("代码冲突时就地提示，不覆盖已有角色", async () => {
  const user = userEvent.setup();
  const generated = vi.fn();
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: startingTemplates,
  });
  post.mockResolvedValue({
    response: { ok: false, status: 409, headers: new Headers() },
    error: { code: "ROLE_CODE_EXISTS" },
  });
  renderWithQuery(
    <StartingRoleCreator
      catalog={permissionCatalog}
      onBusy={vi.fn()}
      onGenerated={generated}
      onCancel={vi.fn()}
    />,
  );
  await user.click(await screen.findByText("财务（START_FINANCE）· 2 个动作"));
  await user.click(screen.getByRole("button", { name: "按模板生成角色" }));
  expect(await screen.findByText(/角色代码已存在/)).toBeTruthy();
  expect(generated).not.toHaveBeenCalled();
});

it("生成结果不确定时锁定参数，重试沿用同一请求身份", async () => {
  const user = userEvent.setup();
  const generated = vi.fn();
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: startingTemplates,
  });
  post
    .mockResolvedValueOnce({
      response: { ok: false, status: 503, headers: new Headers() },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 201, headers: new Headers() },
      data: generatedRole,
    });
  renderWithQuery(
    <StartingRoleCreator
      catalog={permissionCatalog}
      onBusy={vi.fn()}
      onGenerated={generated}
      onCancel={vi.fn()}
    />,
  );
  await user.click(await screen.findByText("财务（START_FINANCE）· 2 个动作"));
  await user.click(screen.getByRole("button", { name: "按模板生成角色" }));
  await screen.findByText(/生成结果尚未确认/);
  expect((screen.getByLabelText("角色名称") as HTMLInputElement).disabled).toBe(
    true,
  );
  await user.click(screen.getByRole("button", { name: "重试相同生成" }));
  await waitFor(() => expect(generated).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.requestId).toBe(
    post.mock.calls[1][1].body.requestId,
  );
});
