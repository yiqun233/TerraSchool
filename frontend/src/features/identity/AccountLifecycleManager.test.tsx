import { beforeEach, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import userEvent from "@testing-library/user-event";
import {
  AccountCreateForm,
  AccountEditForm,
  AccountStatusBatchForm,
} from "./AccountLifecycleManager";
import type { components } from "../../shared/generated/api";
const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));
beforeEach(() => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
});
function renderWithQuery(ui: React.ReactNode) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  function Wrapper({ children }: { children: React.ReactNode }) {
    return (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    );
  }
  return render(ui, { wrapper: Wrapper });
}
it("撤销账号需要核对登录名，取消时不提交", async () => {
  const user = userEvent.setup();
  post.mockResolvedValueOnce({ response: { ok: true } });
  renderWithQuery(
    <AccountEditForm
      account={{ id: "account", login: "qa-user", active: true, version: 4 }}
      onBusy={vi.fn()}
      onSaved={vi.fn()}
    />,
  );
  const revoke = screen.getByRole("button", { name: "撤销账号" });
  await user.click(revoke);
  await screen.findByText("确认撤销账号“qa-user”？");
  await user.click(screen.getByRole("button", { name: /取\s*消/ }));
  expect(post).not.toHaveBeenCalled();
  await user.click(revoke);
  await user.click(await screen.findByRole("button", { name: "确认撤销" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/authorization/account-lifecycle/{id}/revoke",
  );
});
it("账号创建结果不确定时清空密码并禁止直接重复创建", async () => {
  const user = userEvent.setup();
  post.mockRejectedValue(new Error("network"));
  render(<AccountCreateForm onBusy={vi.fn()} onSaved={vi.fn()} />);
  await user.type(screen.getByLabelText("登录名"), "new-user");
  await user.type(screen.getByLabelText("初始密码"), "long-secret-password");
  await user.click(screen.getByRole("button", { name: "创建账号" }));
  await screen.findByText(/创建结果尚未确认/);
  expect((screen.getByLabelText("初始密码") as HTMLInputElement).value).toBe(
    "",
  );
  expect(
    (screen.getByRole("button", { name: "创建账号" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
  expect(post).toHaveBeenCalledTimes(1);
});
it("账号停用固定读取版本，等待CSRF时防重，最后管理员拒绝后锁定", async () => {
  let finish!: (value: { headerName: string; token: string }) => void;
  csrf.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  post.mockResolvedValue({
    response: { ok: false, status: 409 },
    error: { code: "LAST_AUTHORIZATION_ADMINISTRATOR" },
  });
  const props = {
    account: { id: "account", login: "root", active: true, version: 4 },
    onBusy: vi.fn(),
    onSaved: vi.fn(),
  };
  const view = renderWithQuery(<AccountEditForm {...props} />);
  view.rerender(
    <AccountEditForm {...props} account={{ ...props.account, version: 99 }} />,
  );
  const button = screen.getByRole("button", { name: "停用账号" });
  fireEvent.click(button);
  fireEvent.click(button);
  await waitFor(() => expect(csrf).toHaveBeenCalledTimes(1));
  finish({ headerName: "X-CSRF-TOKEN", token: "test" });
  await screen.findByText("不能停用最后一位有效权限管理员。");
  expect(post).toHaveBeenCalledTimes(1);
  expect(post.mock.calls[0][1].body).toEqual({
    expectedVersion: 4,
    active: false,
  });
  expect((button as HTMLButtonElement).disabled).toBe(true);
  expect(props.onSaved).not.toHaveBeenCalled();
});

it("修改登录名提交已读取版本，成功后刷新账号", async () => {
  const user = userEvent.setup();
  const props = {
    account: { id: "account", login: "old-login", active: true, version: 7 },
    onBusy: vi.fn(),
    onSaved: vi.fn(),
  };
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  renderWithQuery(<AccountEditForm {...props} />);
  const input = screen.getByLabelText("新登录名");
  await user.clear(input);
  await user.type(input, "new-login");
  await user.click(screen.getByRole("button", { name: "修改登录名" }));

  await waitFor(() => expect(props.onSaved).toHaveBeenCalledTimes(1));
  expect(post).toHaveBeenCalledWith(
    "/api/authorization/account-lifecycle/{id}/rename-login",
    {
      params: { path: { id: "account" } },
      headers: { "X-CSRF-TOKEN": "test" },
      body: { expectedVersion: 7, login: "new-login" },
    },
  );
});

it("登录名冲突后允许换名重试", async () => {
  const user = userEvent.setup();
  const props = {
    account: { id: "account", login: "old-login", active: true, version: 7 },
    onBusy: vi.fn(),
    onSaved: vi.fn(),
  };
  post
    .mockResolvedValueOnce({
      response: { ok: false, status: 409 },
      error: { code: "ACCOUNT_LOGIN_UNAVAILABLE" },
    })
    .mockResolvedValueOnce({ response: { ok: true, status: 200 } });
  renderWithQuery(<AccountEditForm {...props} />);
  const input = screen.getByLabelText("新登录名");
  await user.clear(input);
  await user.type(input, "reserved-login");
  await user.click(screen.getByRole("button", { name: "修改登录名" }));
  await screen.findByText(/历史登录名占用/);
  expect((input as HTMLInputElement).disabled).toBe(false);

  await user.clear(input);
  await user.type(input, "available-login");
  await user.click(screen.getByRole("button", { name: "修改登录名" }));
  await waitFor(() => expect(props.onSaved).toHaveBeenCalledTimes(1));
  expect(post).toHaveBeenCalledTimes(2);
});

it("启用单账号前展示角色范围并提交授权预览版本", async () => {
  const user = userEvent.setup();
  const authorization: components["schemas"]["AccountAuthorization"] = {
    accountId: "account",
    login: "disabled-user",
    active: false,
    version: 9,
    rules: [],
    assignments: [
      { roleId: "role-a", schoolId: "school-a", expectedRoleVersion: 1 },
    ],
    roleLabels: [{ id: "role-a", name: "课程顾问", version: 1 }],
    schoolLabels: [{ id: "school-a", name: "甲校" }],
    effective: { tenantAdmin: false },
  };
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: authorization,
  });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const onSaved = vi.fn();
  renderWithQuery(
    <AccountEditForm
      account={{
        id: "account",
        login: "disabled-user",
        active: false,
        version: 12,
      }}
      onBusy={vi.fn()}
      onSaved={onSaved}
    />,
  );

  await screen.findByText("角色：课程顾问 · 学校：甲校");
  await user.click(screen.getByRole("button", { name: "启用账号" }));
  await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body).toEqual({
    expectedVersion: 12,
    active: true,
    expectedAuthorizationVersion: 9,
  });
});

it("批量启用前展示所有范围并用预览版本一次提交", async () => {
  const user = userEvent.setup();
  const preview: components["schemas"]["AccountStatusPreview"] = {
    active: true,
    accounts: [
      {
        account: {
          id: "account-a",
          login: "teacher-a",
          active: false,
          version: 4,
        },
        authorization: {
          accountId: "account-a",
          login: "teacher-a",
          active: false,
          version: 7,
          rules: [],
          assignments: [
            { roleId: "role-a", schoolId: "school-a", expectedRoleVersion: 2 },
          ],
          roleLabels: [{ id: "role-a", name: "课程顾问", version: 2 }],
          schoolLabels: [{ id: "school-a", name: "甲校" }],
          effective: { tenantAdmin: false },
        },
      },
    ],
  };
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: preview,
    })
    .mockResolvedValueOnce({ response: { ok: true, status: 200 } });
  const onSaved = vi.fn();
  render(
    <AccountStatusBatchForm
      accounts={[{ id: "account-a", name: "teacher-a" }]}
      onSearch={vi.fn()}
      onBusy={vi.fn()}
      onSaved={onSaved}
    />,
  );
  const select = screen.getByRole("combobox", { name: "选择批量账号" });
  await user.click(select);
  await user.click(
    await screen.findByText("teacher-a", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(screen.getByRole("button", { name: "预览启用范围" }));
  await screen.findByText("角色：课程顾问 · 学校：甲校");
  await user.click(screen.getByRole("button", { name: "确认批量启用" }));

  await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
  expect(post).toHaveBeenCalledTimes(2);
  expect(post.mock.calls[0][0]).toBe(
    "/api/authorization/account-lifecycle/status/preview",
  );
  expect(post.mock.calls[0][1].body).toEqual({
    active: true,
    accountIds: ["account-a"],
  });
  expect(post.mock.calls[1][0]).toBe(
    "/api/authorization/account-lifecycle/status/batch",
  );
  expect(post.mock.calls[1][1].body).toEqual({
    active: true,
    accounts: [
      {
        accountId: "account-a",
        expectedVersion: 4,
        expectedAuthorizationVersion: 7,
      },
    ],
  });
});
