import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { App as AntApp } from "antd";
import type { components } from "../../shared/generated/api";
import { OrganizationDirectory } from "./OrganizationDirectory";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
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
      readableSchoolIds: ["school-a"],
      maintainableSchoolIds: ["school-a"],
      canManageAuthorizations: true,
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

type BatchResult = components["schemas"]["BatchResult"];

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
          managerName: "负责人甲",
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
      campusGroups: [
        {
          id: "group-east",
          schoolId: "school-a",
          name: "东区",
          active: true,
          version: 0,
          campusIds: ["campus-a"],
        },
      ],
      employees: 0,
      teachers: 0,
      rooms: 0,
    },
  ],
};

const firstResult: BatchResult = {
  scopeCount: 3,
  succeeded: 2,
  failed: 1,
  scopeLabel: "当前筛选 3 个校区",
  items: [
    { campusId: "campus-a", ok: true, active: false, version: 1 },
    { campusId: "campus-b", ok: true, active: false, version: 1 },
    {
      campusId: "campus-c",
      ok: false,
      code: "CAMPUS_HAS_BLOCKERS",
      active: true,
      blockers: [
        {
          category: "LESSON_OPEN",
          summary: "课次尚未关闭，需先关闭或取消",
          resourceId: "lesson-1",
          reference: "测试班 · 2026-12-08 09:00",
        },
      ],
    },
  ],
};

function view() {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <AntApp>
      <QueryClientProvider client={client}>
        <OrganizationDirectory />
      </QueryClientProvider>
    </AntApp>,
  );
}

beforeEach(() => {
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

describe("校区按筛选批量停用", () => {
  it("确认范围与数量，逐项展示失败并可只重试失败项", async () => {
    post
      .mockResolvedValueOnce({
        response: { ok: true, status: 200 },
        data: firstResult,
      })
      .mockResolvedValueOnce({
        response: { ok: true, status: 200 },
        data: {
          scopeCount: 1,
          succeeded: 1,
          failed: 0,
          scopeLabel: "所选 1 个校区",
          items: [
            { campusId: "campus-c", ok: true, active: false, version: 2 },
          ],
        },
      });
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });
    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await screen.findByText(/数量：3；目标：停用/);
    await user.click(screen.getByRole("button", { name: /确\s*认\s*执\s*行/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][0]).toBe(
      "/api/organization/campuses/status/batch",
    );
    expect(post.mock.calls[0][1].body).toMatchObject({
      mode: "FILTERED",
      schoolId: "school-a",
      search: "",
      campusIds: ["campus-a", "campus-b", "campus-c"],
      targetActive: false,
      expectedCount: 3,
    });
    await screen.findByText(/成功 2 个，失败 1 个/);
    await screen.findByText(/课次尚未关闭，需先关闭或取消/);
    await user.click(screen.getByRole("button", { name: "重试失败项" }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1][1].body).toMatchObject({
      mode: "SELECTED",
      campusIds: ["campus-c"],
      targetActive: false,
      expectedCount: 1,
    });
  });

  it("按编码筛选不区分大小写，并把可见成员集合交给服务端复核", async () => {
    post.mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 1,
        succeeded: 1,
        failed: 0,
        scopeLabel: "当前筛选 1 个校区",
        items: [{ campusId: "campus-a", ok: true, active: false, version: 1 }],
      },
    });
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });
    const search = screen.getByPlaceholderText("按校区名称或编码筛选当前学校");
    // 数据里编码为 C-A，输入小写仍应命中；前后端使用同一字面子串口径。
    await user.type(search, "c-a");
    expect(await screen.findByText("当前范围 1 个")).toBeTruthy();
    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await screen.findByText(/数量：1；目标：停用/);
    await user.click(screen.getByRole("button", { name: /确\s*认\s*执\s*行/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][1].body).toMatchObject({
      mode: "FILTERED",
      search: "c-a",
      campusIds: ["campus-a"],
      expectedCount: 1,
    });
  });

  it("分组与状态筛选联合后只提交组内可见成员", async () => {
    post.mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 1,
        succeeded: 1,
        failed: 0,
        scopeLabel: "当前筛选 1 个校区",
        items: [{ campusId: "campus-a", ok: true, active: false, version: 1 }],
      },
    });
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });
    // 状态筛选为“只看可用”时，3 个校区都可用；必须再叠加分组，不能被状态分支绕过。
    await user.click(screen.getByRole("combobox", { name: "按校区状态筛选" }));
    await user.click(await screen.findByTitle("只看可用"));
    await user.click(screen.getByRole("combobox", { name: "按分组筛选校区" }));
    await user.click(await screen.findByTitle("东区"));
    expect(await screen.findByText("当前范围 1 个")).toBeTruthy();
    expect(screen.getByText("东校区")).toBeTruthy();
    expect(screen.queryByText("西校区")).toBeNull();
    expect(screen.queryByText("南校区")).toBeNull();

    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await screen.findByText(/数量：1；目标：停用/);
    await user.click(screen.getByRole("button", { name: /确\s*认\s*执\s*行/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const body = post.mock.calls[0][1].body;
    expect(body).toMatchObject({
      mode: "FILTERED",
      currentActive: true,
      campusGroupId: "group-east",
      campusIds: ["campus-a"],
      expectedCount: 1,
    });
    expect(body.ungrouped).toBeUndefined();
  });

  it("未分组筛选作为明确条件提交，不与指定分组混用", async () => {
    post.mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        scopeCount: 2,
        succeeded: 2,
        failed: 0,
        scopeLabel: "当前筛选 2 个校区",
        items: [
          { campusId: "campus-b", ok: true, active: false, version: 1 },
          { campusId: "campus-c", ok: true, active: false, version: 1 },
        ],
      },
    });
    const user = userEvent.setup();
    view();
    await screen.findByRole("heading", { name: "学校甲" });
    await user.click(screen.getByRole("combobox", { name: "按分组筛选校区" }));
    await user.click(await screen.findByTitle("未分组"));
    expect(await screen.findByText("当前范围 2 个")).toBeTruthy();
    await user.click(screen.getByRole("button", { name: "批量停用" }));
    await screen.findByText(/数量：2；目标：停用/);
    await user.click(screen.getByRole("button", { name: /确\s*认\s*执\s*行/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const body = post.mock.calls[0][1].body;
    expect(body).toMatchObject({
      mode: "FILTERED",
      ungrouped: true,
      campusIds: ["campus-b", "campus-c"],
      expectedCount: 2,
    });
    expect(body.campusGroupId).toBeUndefined();
  });
});
