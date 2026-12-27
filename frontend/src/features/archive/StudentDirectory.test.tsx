import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { SessionContext } from "../../app/session";
import { SessionProvider } from "../../app/session";
import { StudentCreator, StudentDirectory } from "./StudentDirectory";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf,
  SessionExpired: class SessionExpired extends Error {},
}));

beforeEach(() => {
  vi.clearAllMocks();
});

afterEach(() => {
  vi.unstubAllGlobals();
});

const capabilities = {
  canRead: true,
  canMaintain: true,
  canReadSensitive: false,
  canAssign: true,
  maintainableSchools: [{ id: "school-1", name: "测试学校" }],
};

const profilePolicy = {
  schoolId: "school-1",
  version: 0,
  tenantVersion: 0,
  schoolOverride: false,
  canManageTenantDefaults: false,
  fields: [
    "nameEnglish",
    "birthday",
    "certCode",
    "phone",
    "email",
    "guardianName",
    "guardianPhone",
  ].map((key) => ({ key, label: key, visible: true, required: false })),
};
const defaultListPreference = {
  columns: [
    "student",
    "sex",
    "phone",
    "school",
    "owner",
    "contacts",
    "status",
  ].map((key, order) => ({
    key,
    visible: true,
    order,
    width: 140,
  })),
  sort: { field: "studentNo", direction: "ASC" },
  filters: { status: "", schoolId: "" },
};
const listPreferenceView = {
  viewKey: "archive.students",
  defaults: defaultListPreference,
  effective: defaultListPreference,
  personal: null,
  personalOverride: false,
  personalVersion: 0,
  selectedRoleId: null,
  roleDefault: null,
  roleVersion: 0,
  columns: [],
  assignedRoles: [],
  manageableRoles: [],
  canManageRoleDefaults: false,
};
const exportPreference = {
  columns: ["studentNo", "name", "sex"].map((key, order) => ({
    key,
    visible: true,
    order,
    width: 160,
  })),
  sort: { field: "studentNo", direction: "ASC" },
  filters: {},
};
const exportColumnSettings = {
  exportType: "STUDENT",
  columns: [
    { key: "studentNo", label: "学员号", kind: "TEXT", sensitiveField: null },
    { key: "name", label: "姓名", kind: "TEXT", sensitiveField: null },
    { key: "sex", label: "性别", kind: "TEXT", sensitiveField: null },
  ],
  availableColumns: ["studentNo", "name", "sex"],
  preferences: {
    ...listPreferenceView,
    viewKey: "export.STUDENT",
    defaults: exportPreference,
    effective: exportPreference,
  },
  defaultFrom: null,
  defaultTo: null,
};

function client() {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

/** 学员详情抽屉内嵌服务记录面板，它们要读会话权限，测试必须提供与真实页面一致的会话。 */
const session: SessionContext = {
  accountId: "account-1",
  tenantId: "tenant-1",
  tenantName: "测试租户",
  login: "tester",
  displayName: "测试员",
  tenantAdmin: true,
  passwordChangeRequired: false,
};

const permissions = {
  grantedActions: [],
  readableSchoolIds: ["school-1"],
  maintainableSchoolIds: ["school-1"],
  manageableSchoolIds: ["school-1"],
  canReadOrganizations: true,
};

/** 服务记录面板用原始 fetch 取数，未命中时返回空列表，避免测试关心它们的业务数据。 */
function serviceRecordResponse(input: RequestInfo | URL) {
  const url = String(input);
  if (url.startsWith("/api/session/permissions"))
    return Response.json(permissions, { status: 200 });
  if (url.startsWith("/api/service-records/interviews"))
    return Response.json(
      { items: [], page: 0, size: 20, total: 0 },
      { status: 200 },
    );
  if (url.startsWith("/api/service-records/renewals"))
    return Response.json(
      { items: [], page: 0, size: 20, total: 0 },
      { status: 200 },
    );
  return null;
}

function renderPage(ui: React.ReactElement) {
  return render(
    <QueryClientProvider client={client()}>
      <SessionProvider session={session}>{ui}</SessionProvider>
    </QueryClientProvider>,
  );
}

it("无敏感字段权限时隐藏电话列，详情提示当前为脱敏值", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/archive/capabilities")
      return { response: { ok: true, status: 200 }, data: capabilities };
    if (path === "/api/archive/students/counts")
      return {
        response: { ok: true, status: 200 },
        data: { total: 1, active: 1, inactive: 0, thisMonth: 1 },
      };
    if (path === "/api/archive/students")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            {
              id: "student-1",
              studentNo: "S000001",
              name: "学员甲",
              sex: "FEMALE",
              phone: "138****5678",
              schoolId: "school-1",
              schoolName: "测试学校",
              ownerAccountId: "account-owner",
              status: "ACTIVE",
              version: 0,
              contactCount: 1,
              sensitiveFieldsMasked: true,
            },
          ],
          page: 0,
          size: 20,
          total: 1,
        },
      };
    if (path === "/api/archive/students/assignees")
      return {
        response: { ok: true, status: 200 },
        data: [{ accountId: "account-owner", name: "负责人甲" }],
      };
    if (path === "/api/archive/students/{id}")
      return {
        response: { ok: true, status: 200 },
        data: {
          id: "student-1",
          studentNo: "S000001",
          name: "学员甲",
          sex: "FEMALE",
          phone: "138****5678",
          certCode: "****1234",
          birthday: "2011-11",
          schoolId: "school-1",
          schoolName: "测试学校",
          ownerAccountId: null,
          status: "ACTIVE",
          version: 0,
          contacts: [
            {
              id: "c1",
              name: "家长甲",
              relation: "MOTHER",
              primary: true,
              phone: "137****3333",
            },
          ],
          sensitiveFieldsMasked: true,
        },
      };
    if (path === "/api/archive/student-profile-form")
      return { response: { ok: true, status: 200 }, data: profilePolicy };
    throw new Error("unexpected path " + path);
  });
  const fetchMock = vi.fn(
    async (input: RequestInfo | URL, init?: RequestInit) => {
      const serviceRecord = serviceRecordResponse(input);
      if (serviceRecord) return serviceRecord;
      if (
        String(input) ===
          "/api/list-view-preferences/archive.students/personal" &&
        init?.method === "PUT"
      ) {
        const body = JSON.parse(String(init.body)) as {
          preference: typeof defaultListPreference;
        };
        return Response.json(
          {
            ...listPreferenceView,
            personal: body.preference,
            effective: body.preference,
            personalOverride: true,
            personalVersion: 1,
          },
          { status: 200 },
        );
      }
      if (String(input) === "/api/list-view-preferences/archive.students") {
        return Response.json(listPreferenceView, { status: 200 });
      }
      throw new Error("unexpected fetch " + String(input));
    },
  );
  vi.stubGlobal("fetch", fetchMock);
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderPage(<StudentDirectory onUnauthorized={vi.fn()} />);
  expect(await screen.findByText("S000001")).toBeTruthy();
  expect(screen.queryByText("138****5678")).toBeNull();
  expect(screen.getByText("已分派")).toBeTruthy();
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "csrf-token" });
  await user.click(screen.getByRole("button", { name: "列表设置" }));
  expect(await screen.findByText("列显示与顺序")).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "保存个人偏好" }));
  await waitFor(() =>
    expect(fetchMock).toHaveBeenCalledWith(
      "/api/list-view-preferences/archive.students/personal",
      expect.objectContaining({ method: "PUT" }),
    ),
  );
  expect(await screen.findByText("个人列表偏好已保存。")).toBeTruthy();
  await user.click(screen.getByText("学员甲"));
  expect(await screen.findByText("当前显示脱敏值")).toBeTruthy();
  expect(screen.getByText("138****5678")).toBeTruthy();
  expect(screen.getByText("家长甲")).toBeTruthy();
  expect(
    fetchMock.mock.calls.some(([path]) =>
      /\/(portal|followups)(?:\?|$)/.test(String(path)),
    ),
  ).toBe(false);
  vi.spyOn(window, "prompt").mockReturnValue("招生负责人分派");
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "csrf-token" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  await user.click(screen.getByRole("combobox", { name: "学员负责人" }));
  await user.click(await screen.findByText("负责人甲"));
  await user.click(screen.getByRole("button", { name: "分派负责人" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post).toHaveBeenCalledWith(
    "/api/archive/students/{id}/owner",
    expect.objectContaining({
      params: { path: { id: "student-1" } },
      body: expect.objectContaining({
        ownerAccountId: "account-owner",
        expectedVersion: 0,
        reason: "招生负责人分派",
        requestId: expect.any(String),
      }),
    }),
  );
});

// 导出流程要连续走预览、建任务与下载三轮请求；jsdom 下整套并行时单轮渲染约 1 秒，实测会超过 20 秒，故按实测放宽。
it("预览导出范围、创建持久任务并下载", { timeout: 90_000 }, async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/archive/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: {
          ...capabilities,
          canExport: true,
          exportableSchools: [{ id: "school-1", name: "测试学校" }],
        },
      };
    if (path === "/api/archive/students/counts")
      return {
        response: { ok: true, status: 200 },
        data: { total: 0, active: 0, inactive: 0, thisMonth: 0 },
      };
    if (path === "/api/archive/students")
      return {
        response: { ok: true, status: 200 },
        data: { items: [], page: 0, size: 20, total: 0 },
      };
    throw new Error("unexpected path " + path);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "csrf-token" });
  const requestIds = vi
    .fn()
    .mockReturnValueOnce("request-export-1")
    .mockReturnValueOnce("request-export-2");
  vi.stubGlobal("crypto", { randomUUID: requestIds });
  const task = {
    id: "export-task-1",
    schoolId: "school-1",
    format: "CSV",
    status: "COMPLETED",
    attemptCount: 1,
    rowCount: 4,
    errorCode: null,
    createdAt: "2026-11-05T00:00:00Z",
    startedAt: null,
    finishedAt: null,
  };
  const completed = task;
  const fetchMock = vi.fn(
    async (input: RequestInfo | URL, init?: RequestInit) => {
      if (String(input).startsWith("/api/session/permissions"))
        return Response.json({
          ...permissions,
          grantedActions: ["EXPORT_DOWNLOAD"],
        });
      const serviceRecord = serviceRecordResponse(input);
      if (serviceRecord) return serviceRecord;
      const url = String(input);
      if (url === "/api/list-view-preferences/archive.students")
        return Response.json(listPreferenceView, { status: 200 });
      if (url.startsWith("/api/exports/columns?"))
        return Response.json(exportColumnSettings, { status: 200 });
      if (url === "/api/exports/preview")
        return Response.json(
          { rowCount: 4, columnCount: 3, maxRows: 5000, overLimit: false },
          { status: 200 },
        );
      if (url.startsWith("/api/exports?"))
        return Response.json([], { status: 200 });
      if (url === "/api/exports" && init?.method === "POST") {
        const body = JSON.parse(String(init.body)) as { format: string };
        return Response.json({ ...task, format: body.format }, { status: 202 });
      }
      if (url === "/api/exports/export-task-1/download")
        return new Response(new Blob(["test"]), { status: 200 });
      if (url.startsWith("/api/exports/"))
        return Response.json(completed, { status: 200 });
      throw new Error(`unexpected fetch ${url}`);
    },
  );
  vi.stubGlobal("fetch", fetchMock);
  vi.stubGlobal("URL", {
    createObjectURL: () => "blob:test",
    revokeObjectURL: () => {},
  });
  vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderPage(<StudentDirectory onUnauthorized={vi.fn()} />);

  // 按钮 aria-label 带导出学校名（导出（测试学校）），用前缀匹配可见文案「导出」。
  await user.click(await screen.findByRole("button", { name: /^导出/ }));
  await user.click(
    await screen.findByRole("button", { name: "预览范围和列数" }),
  );
  await user.click(await screen.findByRole("button", { name: "生成 CSV" }));
  expect(await screen.findByText("CSV · 已完成 · 4 行")).toBeTruthy();
  await user.click(screen.getByRole("button", { name: /下\s*载/ }));
  expect(fetchMock).toHaveBeenCalledWith(
    "/api/exports/export-task-1/download",
    { credentials: "same-origin" },
  );
  expect(fetchMock).toHaveBeenCalledWith(
    "/api/exports",
    expect.objectContaining({ method: "POST" }),
  );
  const createBodies = fetchMock.mock.calls
    .filter(([url, init]) => url === "/api/exports" && init?.method === "POST")
    .map(([, init]) => JSON.parse(String(init?.body)) as { format: string });
  expect(createBodies.map(({ format }) => format)).toEqual(["CSV"]);
});

it("重新打开学员目录时恢复最近的持久导出任务", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/archive/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: {
          ...capabilities,
          canExport: true,
          exportableSchools: [{ id: "school-1", name: "测试学校" }],
        },
      };
    if (path === "/api/archive/students/counts")
      return {
        response: { ok: true, status: 200 },
        data: { total: 0, active: 0, inactive: 0, thisMonth: 0 },
      };
    if (path === "/api/archive/students")
      return {
        response: { ok: true, status: 200 },
        data: { items: [], page: 0, size: 20, total: 0 },
      };
    throw new Error("unexpected path " + path);
  });
  const recentTask = {
    id: "export-history-1",
    schoolId: "school-1",
    format: "XLSX",
    status: "COMPLETED",
    attemptCount: 1,
    rowCount: 8,
    errorCode: null,
    createdAt: "2026-11-06T00:00:00Z",
    startedAt: "2026-11-06T00:00:01Z",
    finishedAt: "2026-11-06T00:00:02Z",
  };
  vi.stubGlobal(
    "fetch",
    vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url === "/api/list-view-preferences/archive.students")
        return Response.json(listPreferenceView, { status: 200 });
      if (url.startsWith("/api/exports/columns?"))
        return Response.json(exportColumnSettings, { status: 200 });
      if (url.startsWith("/api/exports?"))
        return Response.json([recentTask], { status: 200 });
      throw new Error("unexpected fetch " + url);
    }),
  );
  renderPage(<StudentDirectory onUnauthorized={vi.fn()} />);

  const user = userEvent.setup({ pointerEventsCheck: 0 });
  await user.click(await screen.findByRole("button", { name: /^导出/ }));
  expect(await screen.findByText("XLSX · 已完成 · 8 行")).toBeTruthy();
  expect(screen.getByText(/当前学校未授予导出文件下载权限/)).toBeTruthy();
  expect(screen.queryByRole("button", { name: /下载 XLSX/ })).toBeNull();
});

it("新建成功后展示重复提示且不再自动合并", { timeout: 15000 }, async () => {
  get.mockImplementation(async (path: string) => ({
    response: { ok: true, status: 200 },
    data:
      path === "/api/archive/student-profile-form"
        ? profilePolicy
        : capabilities,
  }));
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  post.mockResolvedValue({
    response: { ok: true, status: 201 },
    data: {
      profile: { id: "student-2", studentNo: "S000002", name: "学员乙" },
      possibleDuplicates: [
        {
          studentId: "student-1",
          studentNo: "S000001",
          name: "学员甲",
          reason: "SAME_NAME_AND_BIRTHDAY",
        },
      ],
      reusedContactIds: [],
    },
  });
  const created = vi.fn(),
    user = userEvent.setup({ pointerEventsCheck: 0 });
  renderPage(
    <StudentCreator
      schools={capabilities.maintainableSchools}
      onCancel={vi.fn()}
      onCreated={created}
      onUnauthorized={vi.fn()}
    />,
  );
  await user.click(screen.getByRole("combobox", { name: "归属学校" }));
  await user.click(await screen.findByText(/测试学校/));
  await user.type(screen.getByLabelText("学员姓名"), "学员乙");
  await user.type(screen.getByLabelText("出生日期"), "2013-07-08");
  await user.click(screen.getByRole("button", { name: "创建档案" }));
  await waitFor(() => expect(created).toHaveBeenCalledTimes(1));
  expect(created.mock.calls[0][1]).toHaveLength(1);
  expect(created.mock.calls[0][1][0].reason).toBe("SAME_NAME_AND_BIRTHDAY");
  expect(post.mock.calls[0][1].body.confirmDuplicate).toBe(false);
});

it(
  "结果不确定时提示保留内容重试，不清空已填信息",
  { timeout: 15000 },
  async () => {
    get.mockImplementation(async (path: string) => ({
      response: { ok: true, status: 200 },
      data:
        path === "/api/archive/student-profile-form"
          ? profilePolicy
          : capabilities,
    }));
    csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
    post.mockResolvedValue({ response: { ok: false, status: 503 } });
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    renderPage(
      <StudentCreator
        schools={capabilities.maintainableSchools}
        onCancel={vi.fn()}
        onCreated={vi.fn()}
        onUnauthorized={vi.fn()}
      />,
    );
    await user.click(screen.getByRole("combobox", { name: "归属学校" }));
    await user.click(await screen.findByText(/测试学校/));
    await user.type(screen.getByLabelText("学员姓名"), "学员丙");
    await user.click(screen.getByRole("button", { name: "创建档案" }));
    await screen.findByText(/结果尚未确认/);
    expect((screen.getByLabelText("学员姓名") as HTMLInputElement).value).toBe(
      "学员丙",
    );
    expect(
      (screen.getByRole("button", { name: "创建档案" }) as HTMLButtonElement)
        .disabled,
    ).toBe(false);
    expect(post.mock.calls[0][1].body.requestId).toBeTruthy();
  },
);
