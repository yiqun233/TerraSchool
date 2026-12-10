import { beforeEach, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { EmployeeAccountBatchDialog } from "./EmployeeAccountBatchDialog";
import type { components } from "../../shared/generated/api";

const { get, post, csrf, requestId } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
  requestId: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));
vi.mock("../../shared/ids", () => ({ newRequestId: requestId }));

type Employee = components["schemas"]["ResourceView"];
const employee: Employee = {
  id: "employee-a",
  name: "张三",
  schoolId: "school-a",
  schoolName: "甲校",
  active: true,
  version: 3,
  code: "E001",
  jobNumber: "J001",
};
const role = { id: "role-a", name: "班主任", version: 2 };
const emptyAccount: components["schemas"]["AccountAuthorization"] = {
  accountId: "account-a",
  login: "j001",
  active: true,
  version: 0,
  rules: [
    { action: "ORGANIZATION_READ", schoolId: "school-a", effect: "ALLOW" },
  ],
  assignments: [
    { roleId: "other-role", schoolId: "school-a", expectedRoleVersion: 4 },
  ],
};
const response = <T,>(data: T, status = 200) => ({
  data,
  response: {
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(),
  },
});

function link(
  accountId: string | null = null,
  accountLogin: string | null = null,
) {
  return {
    employeeId: "employee-a",
    schoolId: "school-a",
    accountId,
    accountLogin,
    version: accountId ? 4 : 3,
  };
}

function setup() {
  const onClose = vi.fn();
  const onSaved = vi.fn();
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  render(
    <QueryClientProvider client={client}>
      <EmployeeAccountBatchDialog
        open
        employees={[employee]}
        onClose={onClose}
        onSaved={onSaved}
      />
    </QueryClientProvider>,
  );
  return { onClose, onSaved };
}

beforeEach(() => {
  vi.clearAllMocks();
  requestId.mockReturnValue("request-a");
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test-token" });
  get.mockImplementation((path: string) => {
    if (path === "/api/authorization/roles")
      return Promise.resolve(response([role]));
    if (path === "/api/organization/employees/{id}/account-link")
      return Promise.resolve(response(link()));
    if (path === "/api/authorization/roles")
      return Promise.resolve(response([role]));
    if (path === "/api/authorization/accounts/{id}")
      return Promise.resolve(response(emptyAccount));
    return Promise.resolve(response(null, 404));
  });
  post.mockImplementation((path: string) => {
    if (path === "/api/organization/employees/{id}/account-onboarding")
      return Promise.resolve(
        response({ accountId: "account-a", accountLogin: "j001" }),
      );
    if (path === "/api/authorization/accounts/{id}/replace")
      return Promise.resolve(response(emptyAccount));
    return Promise.resolve(response(null, 404));
  });
});

it("预览员工绑定和角色后逐人开户，并保留当前授权集合", async () => {
  const user = userEvent.setup();
  const { onClose, onSaved } = setup();
  await user.type(
    screen.getByLabelText("张三初始密码"),
    "temporary-password-123",
  );
  await user.click(screen.getByRole("combobox", { name: "张三学校角色" }));
  await user.click(await screen.findByText("班主任"));
  await user.click(screen.getByRole("button", { name: "预览开户清单" }));
  await screen.findByText(/预览已核对当前员工绑定/);
  await user.click(screen.getByRole("button", { name: "开始批量开户" }));

  await screen.findByText("开户并分配角色完成");
  expect(post).toHaveBeenCalledTimes(2);
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/employees/{id}/account-onboarding",
  );
  expect(post.mock.calls[0][1].body).toEqual({
    requestId: "request-a",
    login: "J001",
    password: "temporary-password-123",
  });
  expect(post.mock.calls[1][0]).toBe(
    "/api/authorization/accounts/{id}/replace",
  );
  expect(post.mock.calls[1][1].body).toEqual({
    expectedVersion: 0,
    rules: emptyAccount.rules,
    assignments: [
      ...(emptyAccount.assignments ?? []),
      {
        roleId: "role-a",
        schoolId: "school-a",
        expectedRoleVersion: 2,
      },
    ],
  });
  expect(onSaved).toHaveBeenCalledTimes(1);
  await user.click(screen.getByRole("button", { name: /关\s*闭/ }));
  expect(
    (screen.getByLabelText("张三初始密码") as HTMLInputElement).value,
  ).toBe("");
  expect(onClose).toHaveBeenCalledTimes(1);
});

it("开户成功但角色响应冲突时可重读后续办，已完成的开户不会重复提交", async () => {
  const user = userEvent.setup();
  setup();
  let onboardingCreated = false;
  let authorizationRead = 0;
  let roleWrite = 0;
  await user.type(
    screen.getByLabelText("张三初始密码"),
    "temporary-password-123",
  );
  await user.click(screen.getByRole("combobox", { name: "张三学校角色" }));
  await user.click(await screen.findByText("班主任"));

  get.mockImplementation((path: string) => {
    if (path === "/api/authorization/roles")
      return Promise.resolve(response([role]));
    if (path === "/api/organization/employees/{id}/account-link")
      return Promise.resolve(
        response(onboardingCreated ? link("account-a", "j001") : link()),
      );
    if (path === "/api/authorization/accounts/{id}") {
      authorizationRead += 1;
      return Promise.resolve(response(emptyAccount));
    }
    return Promise.resolve(response(null, 404));
  });
  post.mockImplementation((path: string) => {
    if (path === "/api/organization/employees/{id}/account-onboarding") {
      onboardingCreated = true;
      return Promise.resolve(
        response({ accountId: "account-a", accountLogin: "j001" }),
      );
    }
    roleWrite += 1;
    return Promise.resolve(
      roleWrite === 1 ? response(null, 409) : response(emptyAccount),
    );
  });

  await user.click(screen.getByRole("button", { name: "预览开户清单" }));
  await screen.findByText(/预览已核对当前员工绑定/);
  await user.click(screen.getByRole("button", { name: "开始批量开户" }));
  await screen.findByText("账号已创建，角色待续办");
  expect(post).toHaveBeenCalledTimes(2);

  await user.click(screen.getByRole("button", { name: "预览开户清单" }));
  await screen.findByText(/预览已核对当前员工绑定/);
  await user.click(screen.getByRole("button", { name: "开始批量开户" }));
  await screen.findByText("开户并分配角色完成");
  expect(post).toHaveBeenCalledTimes(3);
  expect(
    post.mock.calls.filter(
      ([path]) =>
        path === "/api/organization/employees/{id}/account-onboarding",
    ),
  ).toHaveLength(1);
  expect(authorizationRead).toBe(2);
});

it("批次重复登录名或不合规初始密码时只阻止预览，不发送开户请求", async () => {
  const user = userEvent.setup();
  setup();
  await user.type(screen.getByLabelText("张三初始密码"), "short");
  await user.click(screen.getByRole("combobox", { name: "张三学校角色" }));
  await user.click(await screen.findByText("班主任"));
  await user.click(screen.getByRole("button", { name: "预览开户清单" }));
  await screen.findByText(/初始密码需为至少12个字符/);
  expect(post).not.toHaveBeenCalled();
});
