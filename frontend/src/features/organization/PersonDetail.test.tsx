import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import type { components } from "../../shared/generated/api";
import { PersonDetail } from "./PersonDetail";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const LINK = "/api/organization/employees/{id}/account-link";
const ONBOARD = "/api/organization/employees/{id}/account-onboarding";
const REPLACE = "/api/authorization/accounts/{id}/replace";

type Resource = components["schemas"]["ResourceView"];
type LinkState = {
  employeeId: string;
  schoolId: string;
  accountId?: string;
  accountLogin?: string;
  version: number;
};
type AuthorizationState = {
  accountId?: string;
  login?: string;
  active?: boolean;
  version: number;
  rules: { action: string; schoolId?: string; effect: string }[];
  assignments: {
    roleId: string;
    schoolId: string;
    expectedRoleVersion: number;
  }[];
  roleLabels: { id: string; name: string; version: number }[];
  schoolLabels: { id: string; name: string }[];
};
type PostRequest = { path: string; body: Record<string, unknown> };
type MockOptions = {
  params?: { query?: { search?: string }; path?: { id?: string } };
  body?: Record<string, unknown>;
  signal?: AbortSignal;
};
type OnboardingMode = "ok" | "throw-once" | "commit-then-throw" | "conflict";
type TestServer = {
  link: LinkState;
  authorization: AuthorizationState;
  schools: { id: string; name: string }[];
  roles: { id: string; name: string; version: number }[];
  linkMode: "ok" | "forbidden";
  onboardingMode: OnboardingMode;
  replaceMode: "ok" | "reject";
  onboardingCalls: number;
  replaceCalls: number;
  posts: PostRequest[];
  onAuthorizationRead?: (count: number) => void;
};

const ok = (data: unknown, status = 200) => ({
  response: { ok: true, status },
  data,
});
const fail = (status: number, code?: string) => ({
  response: { ok: false, status },
  error: code ? { code } : undefined,
});

function makeServer(overrides: Partial<TestServer> = {}): TestServer {
  return {
    link: { employeeId: "e", schoolId: "school-a", version: 5 },
    authorization: {
      accountId: "account-new",
      login: "zhang",
      active: true,
      version: 1,
      rules: [],
      assignments: [],
      roleLabels: [
        { id: "role-a", name: "教师", version: 3 },
        { id: "role-b", name: "班主任", version: 2 },
      ],
      schoolLabels: [{ id: "school-a", name: "学校甲" }],
    },
    schools: [{ id: "school-a", name: "学校甲" }],
    roles: [
      { id: "role-a", name: "教师", version: 3 },
      { id: "role-b", name: "班主任", version: 2 },
    ],
    linkMode: "ok",
    onboardingMode: "ok",
    replaceMode: "ok",
    onboardingCalls: 0,
    replaceCalls: 0,
    posts: [],
    ...overrides,
  };
}

function install(server: TestServer) {
  let authorizationReads = 0;
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/employees/{id}/personnel") return ok(null);
    if (path === LINK) {
      if (server.linkMode === "forbidden") return fail(403);
      return ok({ ...server.link });
    }
    if (path === "/api/authorization/schools") return ok(server.schools);
    if (path === "/api/authorization/roles") return ok(server.roles);
    if (path === "/api/authorization/accounts/{id}") {
      authorizationReads += 1;
      server.onAuthorizationRead?.(authorizationReads);
      return ok({ ...server.authorization });
    }
    throw new Error("unexpected GET " + path);
  });
  post.mockImplementation(async (path: string, options?: MockOptions) => {
    const body = (options?.body ?? {}) as Record<string, unknown>;
    server.posts.push({ path, body });
    if (path === ONBOARD) {
      server.onboardingCalls += 1;
      if (server.onboardingMode === "throw-once") {
        server.onboardingMode = "ok";
        throw new Error("response lost before commit");
      }
      if (server.onboardingMode === "commit-then-throw") {
        server.link = {
          ...server.link,
          accountId: "account-new",
          accountLogin: String(body.login),
          version: server.link.version + 1,
        };
        server.authorization = {
          ...server.authorization,
          accountId: "account-new",
          login: String(body.login),
        };
        throw new Error("response lost after commit");
      }
      if (server.onboardingMode === "conflict") {
        return fail(409, "EMPLOYEE_ACCOUNT_ALREADY_LINKED");
      }
      server.link = {
        ...server.link,
        accountId: "account-new",
        accountLogin: String(body.login),
        version: server.link.version + 1,
      };
      server.authorization = {
        ...server.authorization,
        accountId: "account-new",
        login: String(body.login),
      };
      return ok({ ...server.link });
    }
    if (path === REPLACE) {
      server.replaceCalls += 1;
      if (server.replaceMode === "reject") return fail(409);
      server.authorization = {
        ...server.authorization,
        version: server.authorization.version + 1,
        rules: (body.rules ?? []) as AuthorizationState["rules"],
        assignments: (body.assignments ??
          []) as AuthorizationState["assignments"],
      };
      return ok({ ...server.authorization });
    }
    throw new Error("unexpected POST " + path);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "token" });
}

function renderDetail(row: Partial<Resource> = {}, onSaved = vi.fn()) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter>
        <PersonDetail
          row={{
            id: "e",
            schoolId: "school-a",
            schoolName: "学校甲",
            kind: "EMPLOYEE",
            name: "张老师",
            active: true,
            version: 1,
            ...row,
          }}
          onSaved={onSaved}
        />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  return { user, onSaved };
}

type User = ReturnType<typeof userEvent.setup>;

async function openDetail(user: User) {
  await user.click(screen.getByRole("button", { name: "人员详情" }));
  await screen.findByRole("list", { name: "账号开通进度" });
}

async function selectOption(user: User, label: string, option: string) {
  await user.click(screen.getByRole("combobox", { name: label }));
  await user.click(
    await screen.findByText(option, {
      selector: ".ant-select-item-option-content",
    }),
  );
}

async function fillNewAccount(user: User, login = "zhang") {
  await user.type(await screen.findByLabelText("登录名"), login);
  await user.type(screen.getByLabelText("初始密码"), "password12345");
  await selectOption(user, "角色生效学校", "学校甲");
  await selectOption(user, "角色模板", "教师");
}

const byPath = (server: TestServer, path: string) =>
  server.posts.filter((item) => item.path === path);

it("原子创建并绑定后合并并验证学校角色", async () => {
  vi.clearAllMocks();
  const server = makeServer();
  server.onAuthorizationRead = (count) => {
    // 开户后另一位管理员先加了班主任角色；本次提交必须保留它。
    if (count === 1) {
      server.authorization = {
        ...server.authorization,
        version: 4,
        rules: [
          {
            action: "ORGANIZATION_READ",
            schoolId: "school-a",
            effect: "ALLOW",
          },
        ],
        assignments: [
          { roleId: "role-b", schoolId: "school-a", expectedRoleVersion: 2 },
        ],
      };
    }
  };
  install(server);
  const { user, onSaved } = renderDetail();
  await openDetail(user);
  await fillNewAccount(user);
  await user.click(screen.getByRole("button", { name: "创建账号并绑定" }));

  await screen.findByText(/账号 zhang 已开通/);
  expect(server.onboardingCalls).toBe(1);
  expect(server.replaceCalls).toBe(1);
  expect(byPath(server, ONBOARD)).toHaveLength(1);
  expect(server.posts.map((item) => item.path)).not.toContain(LINK);
  expect(byPath(server, ONBOARD)[0].body).toMatchObject({
    login: "zhang",
    password: "password12345",
  });
  expect(byPath(server, ONBOARD)[0].body.requestId).toMatch(/^[0-9a-f-]{36}$/i);
  const replacement = byPath(server, REPLACE)[0];
  expect(replacement.body.expectedVersion).toBe(4);
  expect(replacement.body.rules).toEqual([
    { action: "ORGANIZATION_READ", schoolId: "school-a", effect: "ALLOW" },
  ]);
  expect(replacement.body.assignments).toEqual([
    { roleId: "role-b", schoolId: "school-a", expectedRoleVersion: 2 },
    { roleId: "role-a", schoolId: "school-a", expectedRoleVersion: 3 },
  ]);
  expect(screen.getByLabelText("创建账号：已完成")).toBeTruthy();
  expect(screen.getByLabelText("绑定员工：已完成")).toBeTruthy();
  expect(screen.getByLabelText("分配学校角色：已完成")).toBeTruthy();
  expect(screen.queryByLabelText("初始密码")).toBeNull();
  await waitFor(() => expect(onSaved).toHaveBeenCalled());
});

it("未知响应后未绑定时用相同请求号安全续办", async () => {
  vi.clearAllMocks();
  const server = makeServer({ onboardingMode: "throw-once" });
  install(server);
  const { user } = renderDetail();
  await openDetail(user);
  await fillNewAccount(user);
  await user.click(screen.getByRole("button", { name: "创建账号并绑定" }));
  await screen.findByText(/开户结果尚未确认/);

  expect(server.onboardingCalls).toBe(1);
  expect(server.replaceCalls).toBe(0);
  expect(screen.getByRole("button", { name: "核对状态" })).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "核对状态" }));
  await screen.findByText(/沿用原请求号安全续办/);
  expect((screen.getByLabelText("初始密码") as HTMLInputElement).value).toBe(
    "",
  );

  await user.type(screen.getByLabelText("初始密码"), "password12345");
  await user.click(screen.getByRole("button", { name: "创建账号并绑定" }));
  await screen.findByText(/账号 zhang 已开通/);
  expect(server.onboardingCalls).toBe(2);
  expect(byPath(server, ONBOARD)[0].body.requestId).toBe(
    byPath(server, ONBOARD)[1].body.requestId,
  );
  expect(server.link.accountId).toBe("account-new");
  expect(server.replaceCalls).toBe(1);
});

it("未知响应后已绑定时按服务端事实继续分配角色，不重复开户", async () => {
  vi.clearAllMocks();
  const server = makeServer({ onboardingMode: "commit-then-throw" });
  install(server);
  const { user } = renderDetail();
  await openDetail(user);
  await fillNewAccount(user);
  await user.click(screen.getByRole("button", { name: "创建账号并绑定" }));
  await screen.findByText(/开户结果尚未确认/);

  await user.click(screen.getByRole("button", { name: "核对状态" }));
  await screen.findByText("已核对：账号已绑定，可继续分配学校角色。");
  expect(screen.queryByLabelText("初始密码")).toBeNull();
  await user.click(screen.getByRole("button", { name: "分配角色" }));
  await screen.findByText(/账号 zhang 已开通/);
  expect(server.onboardingCalls).toBe(1);
  expect(server.replaceCalls).toBe(1);
});

it("员工被其他管理员先绑定时停止并要求重新核对", async () => {
  vi.clearAllMocks();
  const server = makeServer({ onboardingMode: "conflict" });
  install(server);
  const { user } = renderDetail();
  await openDetail(user);
  await fillNewAccount(user);
  await user.click(screen.getByRole("button", { name: "创建账号并绑定" }));

  await screen.findByText(/员工已被其他管理员绑定账号/);
  expect(server.onboardingCalls).toBe(1);
  expect(server.replaceCalls).toBe(0);
});

it("已绑定账号可补配角色并保留并发新增授权", async () => {
  vi.clearAllMocks();
  const server = makeServer({
    link: {
      employeeId: "e",
      schoolId: "school-a",
      accountId: "account-new",
      accountLogin: "zhang",
      version: 6,
    },
  });
  install(server);
  const { user } = renderDetail();
  await openDetail(user);

  await screen.findByText(/下一步：为已绑定账号分配至少一条学校角色/);
  await selectOption(user, "角色生效学校", "学校甲");
  await selectOption(user, "角色模板", "教师");
  await user.click(screen.getByRole("button", { name: "分配角色" }));
  await screen.findByText(/账号 zhang 已开通/);
  expect(server.onboardingCalls).toBe(0);
  expect(server.replaceCalls).toBe(1);
  expect(byPath(server, REPLACE)[0].body.expectedVersion).toBe(1);
});

it("停用员工时不提交开户", async () => {
  vi.clearAllMocks();
  const inactive = makeServer();
  install(inactive);
  const stopped = renderDetail({ active: false });
  await openDetail(stopped.user);
  expect(
    await screen.findByText("该员工已停用，启用后才能开通登录。"),
  ).toBeTruthy();
  expect(inactive.onboardingCalls).toBe(0);
});

it("缺少员工维护权限时不提交开户", async () => {
  vi.clearAllMocks();
  const forbidden = makeServer({ linkMode: "forbidden" });
  install(forbidden);
  const denied = renderDetail();
  await openDetail(denied.user);
  expect(
    await screen.findByText("需要员工维护及账号授权管理权限。"),
  ).toBeTruthy();
  expect(forbidden.onboardingCalls).toBe(0);
});
