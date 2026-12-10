import { beforeEach, expect, it, vi } from "vitest";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { RoleAssignmentBatchDialog } from "./RoleAssignmentBatchDialog";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

beforeEach(() => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  get.mockImplementation((path: string) =>
    Promise.resolve({
      response: { ok: true, status: 200 },
      data:
        path === "/api/authorization/schools"
          ? [{ id: "school-1", name: "东校区" }]
          : path === "/api/authorization/role-templates"
            ? [
                {
                  id: "role-1",
                  code: "SCHEDULER",
                  name: "排课角色",
                  active: true,
                  version: 3,
                },
              ]
            : [{ id: "account-1", name: "teacher01" }],
    }),
  );
});

function renderDialog(onChanged = vi.fn()) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  render(
    <QueryClientProvider client={client}>
      <RoleAssignmentBatchDialog onChanged={onChanged} />
    </QueryClientProvider>,
  );
  return onChanged;
}

it("预览所选账号后批量增加角色并提交同一影响快照", async () => {
  const user = userEvent.setup();
  const onChanged = renderDialog();
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        roleId: "role-1",
        roleName: "排课角色",
        roleVersion: 3,
        schoolId: "school-1",
        operation: "ADD",
        impactToken: "impact-token",
        changedCount: 1,
        unchangedCount: 0,
        targets: [
          {
            accountId: "account-1",
            login: "teacher01",
            assigned: false,
            willChange: true,
            authorizationVersion: 2,
          },
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        roleId: "role-1",
        schoolId: "school-1",
        operation: "ADD",
        changedCount: 1,
        unchangedCount: 0,
        accounts: [
          { accountId: "account-1", login: "teacher01", changed: true },
        ],
      },
    });

  await user.click(screen.getByRole("button", { name: "批量分配角色" }));
  await user.click(screen.getByLabelText("批量分配学校"));
  await user.click(await screen.findByText("东校区"));
  await user.click(screen.getByLabelText("批量分配角色模板"));
  await user.click(await screen.findByText("排课角色（版本 3）"));
  await user.click(screen.getByLabelText("批量分配账号"));
  await user.click(await screen.findByText("teacher01"));
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await screen.findByText(/1 个账号会变化/);
  await user.click(screen.getByRole("button", { name: "确认批量变更" }));
  await screen.findByText(/批量处理完成：变更 1 个/);

  expect(post).toHaveBeenCalledTimes(2);
  expect(post.mock.calls[0][0]).toBe(
    "/api/authorization/role-assignments/preview",
  );
  expect(post.mock.calls[0][1].body).toMatchObject({
    roleId: "role-1",
    schoolId: "school-1",
    operation: "ADD",
    expectedRoleVersion: 3,
    accountIds: ["account-1"],
  });
  expect(post.mock.calls[1][0]).toBe(
    "/api/authorization/role-assignments/batch",
  );
  expect(post.mock.calls[1][1].body).toMatchObject({
    requestId: expect.stringMatching(/^[0-9a-f-]{36}$/i),
    impactToken: "impact-token",
    roleId: "role-1",
    schoolId: "school-1",
    operation: "ADD",
  });
  expect(onChanged).toHaveBeenCalledTimes(1);
});

it("影响预览过期时清空确认快照并提示重新预览", async () => {
  const user = userEvent.setup();
  renderDialog();
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        roleId: "role-1",
        roleName: "排课角色",
        roleVersion: 3,
        schoolId: "school-1",
        operation: "ADD",
        impactToken: "impact-token",
        changedCount: 1,
        unchangedCount: 0,
        targets: [
          {
            accountId: "account-1",
            login: "teacher01",
            assigned: false,
            willChange: true,
            authorizationVersion: 2,
          },
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: false, status: 409 },
    });
  await user.click(screen.getByRole("button", { name: "批量分配角色" }));
  await user.click(screen.getByLabelText("批量分配学校"));
  await user.click(await screen.findByText("东校区"));
  await user.click(screen.getByLabelText("批量分配角色模板"));
  await user.click(await screen.findByText("排课角色（版本 3）"));
  await user.click(screen.getByLabelText("批量分配账号"));
  await user.click(await screen.findByText("teacher01"));
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await screen.findByText(/1 个账号会变化/);
  await user.click(screen.getByRole("button", { name: "确认批量变更" }));
  await screen.findByText("角色或账号授权已变化，请重新读取并预览");
  expect(screen.queryByRole("button", { name: "确认批量变更" })).toBeNull();
});

it("提交结果不确定时锁定所选项，重试使用相同请求身份", async () => {
  const user = userEvent.setup();
  renderDialog();
  post
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        roleId: "role-1",
        roleName: "排课角色",
        roleVersion: 3,
        schoolId: "school-1",
        operation: "ADD",
        impactToken: "impact-token",
        changedCount: 1,
        unchangedCount: 0,
        targets: [
          {
            accountId: "account-1",
            login: "teacher01",
            assigned: false,
            willChange: true,
            authorizationVersion: 2,
          },
        ],
      },
    })
    .mockResolvedValueOnce({ response: { ok: false, status: 503 } })
    .mockResolvedValueOnce({
      response: { ok: true, status: 200 },
      data: {
        roleId: "role-1",
        schoolId: "school-1",
        operation: "ADD",
        changedCount: 1,
        unchangedCount: 0,
        accounts: [
          { accountId: "account-1", login: "teacher01", changed: true },
        ],
      },
    });

  await user.click(screen.getByRole("button", { name: "批量分配角色" }));
  await user.click(screen.getByLabelText("批量分配学校"));
  await user.click(await screen.findByText("东校区"));
  await user.click(screen.getByLabelText("批量分配角色模板"));
  await user.click(await screen.findByText("排课角色（版本 3）"));
  await user.click(screen.getByLabelText("批量分配账号"));
  await user.click(await screen.findByText("teacher01"));
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  await screen.findByText(/1 个账号会变化/);
  await user.click(screen.getByRole("button", { name: "确认批量变更" }));
  await screen.findByText(/提交结果尚未确认/);
  expect(
    (screen.getByLabelText("批量分配学校") as HTMLInputElement).disabled,
  ).toBe(true);
  await user.click(screen.getByText("重试相同请求"));
  await screen.findByText(/批量处理完成/);
  expect(post.mock.calls[1][1].body).toEqual(post.mock.calls[2][1].body);
});
