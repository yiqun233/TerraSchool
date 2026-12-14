import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { App as AntApp } from "antd";
import {
  DepartmentManager,
  type DepartmentOption,
  type DepartmentView,
} from "./DepartmentManager";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const departments: DepartmentView[] = [
  {
    id: "dept-a",
    schoolId: "school-a",
    name: "教学部",
    code: "D-01",
    remark: "教学管理",
    active: true,
    version: 0,
    parentId: null,
    leaderEmployeeId: "emp-1",
    leaderEmployeeName: "新负责人",
    leaderName: "旧负责人",
    legacyLeaderCode: "L-01",
  },
  {
    id: "dept-b",
    schoolId: "school-a",
    name: "语文组",
    code: "D-02",
    active: true,
    version: 0,
    parentId: "dept-a",
    parentName: "教学部",
  },
  {
    id: "dept-c",
    schoolId: "school-a",
    name: "数学组",
    code: "D-03",
    active: false,
    version: 2,
    parentId: "dept-a",
    parentName: "教学部",
  },
  {
    id: "dept-d",
    schoolId: "school-a",
    name: "综合部",
    code: "D-04",
    active: true,
    version: 0,
    parentId: null,
  },
];

const options: DepartmentOption[] = departments.map((item) => ({
  id: item.id,
  name: item.name,
  code: item.code,
  parentId: item.parentId,
  active: item.active,
}));

type DepartmentQuery = {
  schoolId?: string;
  search?: string;
  rootOnly?: boolean;
  parentId?: string;
  active?: boolean;
  page?: number;
  size?: number;
};

type ApiGetOptions = {
  params?: {
    path?: { id?: string; kind?: string };
    query?: DepartmentQuery;
  };
};

function mockGet(
  blockers = {
    items: [
      {
        category: "DEPARTMENT_ACTIVE_CHILDREN",
        code: "DEPARTMENT_HAS_ACTIVE_CHILDREN",
        summary: "停用前需先停用或移走仍在用的下级部门",
        resourceId: "dept-b",
        reference: "部门 语文组（D-02）",
        status: "ACTIVE",
      },
    ],
    pendingSources: [
      {
        code: "A07_EMPLOYEE_OFFBOARDING",
        description:
          "员工审核/离职交接流程尚未接入本批；停用前仍需人工核对相关员工待办。",
      },
    ],
  },
  source?: (query: DepartmentQuery) => {
    items: DepartmentView[];
    page: number;
    size: number;
    total: number;
  },
) {
  get.mockImplementation(async (path: string, options?: ApiGetOptions) => {
    if (path === "/api/organization/departments") {
      const query: DepartmentQuery = options?.params?.query ?? {};
      const page = source?.(query) ?? {
        items: departments,
        page: query.page ?? 0,
        size: query.size ?? 200,
        total: departments.length,
      };
      return { response: { ok: true, status: 200 }, data: page };
    }
    if (path === "/api/organization/departments/{id}/blockers")
      return { response: { ok: true, status: 200 }, data: blockers };
    if (path === "/api/organization/resources/{kind}/options")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "emp-1", name: "新负责人" }],
      };
    throw new Error("unexpected " + path);
  });
}

function view(onChanged = vi.fn(), onOpenEmployees = vi.fn(), active = true) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  const rendered = render(
    <AntApp>
      <QueryClientProvider client={client}>
        <DepartmentManager
          schoolId="school-a"
          identityKey="account-1"
          active={active}
          canManage
          departments={options}
          onChanged={onChanged}
          onOpenEmployees={onOpenEmployees}
        />
      </QueryClientProvider>
    </AntApp>,
  );
  return { onChanged, onOpenEmployees, container: rendered.container };
}

beforeEach(() => {
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "token" });
});

afterEach(() => {
  vi.resetAllMocks();
});

describe("部门维护", () => {
  it("按同校上下级展示部门，并保留负责人旧姓名和旧负责人码", async () => {
    mockGet();
    view();
    await screen.findAllByText("教学部");
    expect(await screen.findByText("语文组")).toBeTruthy();
    expect(screen.getByText("新负责人")).toBeTruthy();
    expect(screen.getByText(/原姓名 旧负责人/)).toBeTruthy();
    expect(screen.getByText(/旧负责人码/)).toBeTruthy();
  });

  it("待加载时保持空列表稳定，数据到达后仍默认展开有子节点的行", async () => {
    let resolveGet: (value: unknown) => void = () => {};
    get.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolveGet = resolve;
        }),
    );
    view();
    await waitFor(() =>
      expect(screen.getByText(/当前筛选共 0 个部门/)).toBeTruthy(),
    );
    expect(screen.queryByText("部门列表加载失败")).toBeNull();
    await act(async () => {
      resolveGet({
        response: { ok: true, status: 200 },
        data: {
          items: departments,
          page: 0,
          size: 200,
          total: departments.length,
        },
      });
    });
    expect(await screen.findByRole("row", { name: /D-02/ })).toBeTruthy();
  });

  it("未激活时不请求部门列表，稳定返回空内容", () => {
    const { container } = view(vi.fn(), vi.fn(), false);
    expect(get).not.toHaveBeenCalled();
    expect(container.textContent).toBe("");
  });

  it("查询失败后稳定显示错误，不继续改写空列表", async () => {
    get.mockRejectedValueOnce(new Error("网络不可用"));
    view();
    expect(await screen.findByText("部门列表加载失败")).toBeTruthy();
    expect(screen.getByText("网络不可用")).toBeTruthy();
    expect(screen.queryByText("教学部")).toBeNull();
    await waitFor(() =>
      expect(screen.getByText(/当前筛选共 0 个部门/)).toBeTruthy(),
    );
  });

  it("停用检查列出活跃下级和未能接入的待联动来源，阻断时不能确认停用", async () => {
    mockGet();
    const user = userEvent.setup();
    view();
    await screen.findAllByText("教学部");
    const row = screen.getByRole("row", { name: /D-01/ });
    await user.click(within(row).getByRole("button", { name: "停用检查" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/停用检查 · 教学部/)).toBeTruthy();
    expect(
      within(dialog).getByText(/停用前需先停用或移走仍在用的下级部门/),
    ).toBeTruthy();
    expect(within(dialog).getByText(/部门 语文组/)).toBeTruthy();
    expect(within(dialog).getByText("待联动")).toBeTruthy();
    expect(
      within(dialog).getByText(/员工审核\/离职交接流程尚未接入本批/),
    ).toBeTruthy();
    expect(
      (
        within(dialog).getByRole("button", {
          name: "确认停用",
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(true);
  });

  it("新增结果未确认时重试复用同一请求身份", async () => {
    mockGet();
    post
      .mockResolvedValueOnce({
        response: { ok: false, status: 503 },
        data: null,
      })
      .mockResolvedValueOnce({
        response: { ok: true, status: 201 },
        data: departments[0],
      });
    const user = userEvent.setup();
    const { onChanged } = view();
    await screen.findAllByText("教学部");
    await user.click(screen.getByRole("button", { name: "新增部门" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("新增部门")).toBeTruthy();
    await user.type(within(dialog).getByLabelText("部门名称"), "新部门");
    await user.type(within(dialog).getByLabelText("部门编码"), "D-NEW");
    await user.click(within(dialog).getByRole("button", { name: /保\s*存/ }));
    await screen.findByText(/提交结果尚未确认/);
    await user.click(within(dialog).getByRole("button", { name: /保\s*存/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[0][0]).toBe("/api/organization/departments");
    expect(post.mock.calls[1][1].body.requestId).toBe(
      post.mock.calls[0][1].body.requestId,
    );
    await waitFor(() => expect(onChanged).toHaveBeenCalled());
  });

  it("编辑部门提交确认时的版本，冲突后提示刷新而不静默覆盖", async () => {
    mockGet();
    post.mockResolvedValueOnce({
      response: { ok: false, status: 409 },
      data: null,
      error: { code: "VERSION_CONFLICT" },
    });
    const user = userEvent.setup();
    view();
    await screen.findAllByText("教学部");
    const row = screen.getByRole("row", { name: /D-01/ });
    await user.click(within(row).getByRole("button", { name: "编辑资料" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("编辑部门资料")).toBeTruthy();
    await user.clear(within(dialog).getByLabelText("部门名称"));
    await user.type(within(dialog).getByLabelText("部门名称"), "教学与教研部");
    await user.click(within(dialog).getByRole("button", { name: /保\s*存/ }));
    await screen.findByText(/部门资料已变化/);
    expect(post.mock.calls[0][0]).toBe(
      "/api/organization/departments/{id}/update",
    );
    expect(post.mock.calls[0][1].body.expectedVersion).toBe(0);
    expect(post.mock.calls[0][1].body.name).toBe("教学与教研部");
  });

  it("批量停用逐项展示成功与失败，选中项各带自己的版本", async () => {
    mockGet();
    post.mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        total: 2,
        succeeded: 1,
        failed: 1,
        active: false,
        items: [
          { departmentId: "dept-a", ok: true, version: 1, active: false },
          {
            departmentId: "dept-b",
            ok: false,
            code: "VERSION_CONFLICT",
            active: null,
          },
        ],
      },
    });
    const user = userEvent.setup();
    view();
    await screen.findAllByText("教学部");
    await screen.findByText("语文组");
    const rootRow = screen.getByRole("row", { name: /D-01/ });
    const childRow = screen.getByRole("row", { name: /D-02/ });
    await user.click(within(rootRow).getByRole("checkbox"));
    await user.click(within(childRow).getByRole("checkbox"));
    await waitFor(() =>
      expect(
        (screen.getByRole("button", { name: "批量停用" }) as HTMLButtonElement)
          .disabled,
      ).toBe(false),
    );
    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await user.click(await screen.findByRole("button", { name: "确认停用" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][0]).toBe(
      "/api/organization/departments/batch-status",
    );
    expect(post.mock.calls[0][1].body.members).toEqual([
      { departmentId: "dept-a", expectedVersion: 0 },
      { departmentId: "dept-b", expectedVersion: 0 },
    ]);
    expect(await screen.findByText(/成功 1 个，失败 1 个/)).toBeTruthy();
    expect(screen.getByText(/部门资料已变化/)).toBeTruthy();
  });
  it("按受控分页请求并让第二页命中可达", async () => {
    mockGet(undefined, (query) => ({
      items:
        query.page === 1 ? [departments[3]] : [departments[0], departments[1]],
      page: query.page ?? 0,
      size: query.size ?? 200,
      total: 300,
    }));
    const user = userEvent.setup();
    const { container } = view();
    await screen.findByText("语文组");
    const firstQuery = get.mock.calls[0][1].params.query;
    expect(firstQuery).toMatchObject({ page: 0, size: 200 });
    const secondPage = container.querySelector(
      ".ant-pagination-item-2",
    ) as HTMLElement | null;
    expect(secondPage).toBeTruthy();
    await user.click(secondPage!);
    await waitFor(() =>
      expect(
        get.mock.calls.some(
          (call) =>
            call[0] === "/api/organization/departments" &&
            call[1].params.query.page === 1 &&
            call[1].params.query.size === 200,
        ),
      ).toBe(true),
    );
    expect(await screen.findByText("综合部")).toBeTruthy();
  });

  it("父节点不在本页时显示真实上级，不虚构学校直属", async () => {
    mockGet(undefined, (query) => ({
      items: [departments[1], departments[3]],
      page: query.page ?? 0,
      size: query.size ?? 200,
      total: 2,
    }));
    view();
    await screen.findByText("语文组");
    const row = screen.getByRole("row", { name: /D-02/ });
    expect(within(row).getByText(/教学部/)).toBeTruthy();
    expect(within(row).getByText(/上级不在本页/)).toBeTruthy();
    expect(within(row).queryByText("学校直属")).toBeNull();
    expect(screen.getByText("上级不在本页的部门")).toBeTruthy();
  });

  it("检索条件变化清除不再适用的选择", async () => {
    mockGet();
    const user = userEvent.setup();
    view();
    await screen.findAllByText("教学部");
    const row = screen.getByRole("row", { name: /D-01/ });
    await user.click(within(row).getByRole("checkbox"));
    await waitFor(() =>
      expect(
        (screen.getByRole("button", { name: "批量停用" }) as HTMLButtonElement)
          .disabled,
      ).toBe(false),
    );
    const search = screen.getByPlaceholderText("搜索部门名称或编码");
    await user.type(search, "教学");
    await user.keyboard("{Enter}");
    await waitFor(() =>
      expect(
        (screen.getByRole("button", { name: "批量停用" }) as HTMLButtonElement)
          .disabled,
      ).toBe(true),
    );
  });

  it("批量结果未知时重试同一请求身份，避免已成功项被误报冲突", async () => {
    mockGet();
    post
      .mockResolvedValueOnce({
        response: { ok: false, status: 503 },
        data: null,
      })
      .mockResolvedValueOnce({
        response: { ok: true, status: 200 },
        data: {
          total: 1,
          succeeded: 1,
          failed: 0,
          active: false,
          items: [
            { departmentId: "dept-a", ok: true, version: 1, active: false },
          ],
        },
      });
    const user = userEvent.setup();
    view();
    await screen.findAllByText("教学部");
    const row = screen.getByRole("row", { name: /D-01/ });
    await user.click(within(row).getByRole("checkbox"));
    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await user.click(await screen.findByRole("button", { name: "确认停用" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await user.click(await screen.findByRole("button", { name: "确认停用" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1][1].body.requestId).toBe(
      post.mock.calls[0][1].body.requestId,
    );
    // 整页部门表格在 jsdom 中单次渲染约 1 秒，两次批量确认叠加重试轮询实测 27–38 秒。
  }, 90000);

  it("部分失败后保留逐项结果，并用最新版本和新的请求身份重试失败项", async () => {
    let currentDepartments = departments;
    mockGet(undefined, (query) => ({
      items: currentDepartments,
      page: query.page ?? 0,
      size: query.size ?? 200,
      total: currentDepartments.length,
    }));
    post.mockImplementationOnce(async () => {
      currentDepartments = departments.map((item) =>
        item.id === "dept-b" ? { ...item, version: 1 } : item,
      );
      return {
        response: { ok: true, status: 200 },
        data: {
          total: 2,
          succeeded: 1,
          failed: 1,
          active: false,
          items: [
            { departmentId: "dept-a", ok: true, version: 1, active: false },
            {
              departmentId: "dept-b",
              ok: false,
              code: "VERSION_CONFLICT",
              active: null,
            },
          ],
        },
      };
    });
    post.mockImplementationOnce(async () => ({
      response: { ok: true, status: 200 },
      data: {
        total: 1,
        succeeded: 1,
        failed: 0,
        active: false,
        items: [
          { departmentId: "dept-b", ok: true, version: 2, active: false },
        ],
      },
    }));
    const user = userEvent.setup();
    view();
    await screen.findAllByText("教学部");
    const rootRow = screen.getByRole("row", { name: /D-01/ });
    const childRow = screen.getByRole("row", { name: /D-02/ });
    await user.click(within(rootRow).getByRole("checkbox"));
    await user.click(within(childRow).getByRole("checkbox"));
    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await user.click(await screen.findByRole("button", { name: "确认停用" }));
    expect(await screen.findByText(/成功 1 个，失败 1 个/)).toBeTruthy();
    const retry = await screen.findByRole("button", {
      name: "用最新版本重试失败项",
    });
    await waitFor(() =>
      expect((retry as HTMLButtonElement).disabled).toBe(false),
    );
    await user.click(retry);
    await waitFor(() =>
      expect(
        (screen.getByRole("button", { name: "批量停用" }) as HTMLButtonElement)
          .disabled,
      ).toBe(false),
    );
    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await user.click(await screen.findByRole("button", { name: "确认停用" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1][1].body.requestId).not.toBe(
      post.mock.calls[0][1].body.requestId,
    );
    expect(post.mock.calls[1][1].body.members).toEqual([
      { departmentId: "dept-b", expectedVersion: 1 },
    ]);
  }, 90000);

  it("批量调整上级结果未知时重试同一请求身份", async () => {
    mockGet();
    post
      .mockResolvedValueOnce({
        response: { ok: false, status: 503 },
        data: null,
      })
      .mockResolvedValueOnce({
        response: { ok: true, status: 200 },
        data: {
          total: 2,
          succeeded: 2,
          failed: 0,
          parentId: null,
          items: [
            { departmentId: "dept-a", ok: true, version: 1, active: true },
            { departmentId: "dept-b", ok: true, version: 1, active: true },
          ],
        },
      });
    const user = userEvent.setup();
    view();
    await screen.findAllByText("教学部");
    const rootRow = screen.getByRole("row", { name: /D-01/ });
    const childRow = screen.getByRole("row", { name: /D-02/ });
    await user.click(within(rootRow).getByRole("checkbox"));
    await user.click(within(childRow).getByRole("checkbox"));
    await user.click(screen.getByRole("button", { name: "批量调整上级" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("批量调整上级")).toBeTruthy();
    await user.click(within(dialog).getByRole("button", { name: "提交调整" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    await screen.findByText(/提交结果尚未确认/);
    await user.click(within(dialog).getByRole("button", { name: "提交调整" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1][1].body.requestId).toBe(
      post.mock.calls[0][1].body.requestId,
    );
  });
});
