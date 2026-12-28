import { it, expect, vi, beforeEach } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { AuthorizationForm } from "./AuthorizationManager";
import type { components } from "../../shared/generated/api";
const { post, csrf } = vi.hoisted(() => ({ post: vi.fn(), csrf: vi.fn() }));
vi.mock("../../shared/http", () => ({ api: { POST: post }, csrf }));
/** 动作选项来自服务端目录；表单本身不再内置清单。 */
const actions = [
  {
    label: "组织与身份",
    options: [{ value: "ORGANIZATION_READ", label: "组织查看" }],
  },
];
const account: components["schemas"]["AccountAuthorization"] = {
  accountId: "account-a",
  login: "管理测试账号",
  active: true,
  version: 4,
  rules: [{ action: "ORGANIZATION_READ", effect: "ALLOW" }],
  assignments: [],
};
const preview: components["schemas"]["AuthorizationImpactPreview"] = {
  expectedVersion: 4,
  accountActive: true,
  tenantAdmin: false,
  actions: [
    {
      action: "ORGANIZATION_READ",
      group: "组织与身份",
      label: "组织查看",
      description: "查看组织",
      scope: "SCHOOL",
      granted: true,
      tenantAdminOverride: false,
      functionalOnly: false,
      schools: [{ id: "school-a", name: "甲校" }],
      sources: [
        {
          type: "ROLE",
          name: "课程顾问",
          roleId: "role-a",
          effect: "ALLOW",
          functionalOnly: false,
          schools: [{ id: "school-a", name: "甲校" }],
        },
        {
          type: "DIRECT",
          name: "账号直接权限",
          effect: "DENY",
          functionalOnly: false,
          schools: [{ id: "school-b", name: "乙校" }],
        },
      ],
    },
  ],
};
function successfulPreview() {
  return {
    response: { ok: true, status: 200, headers: new Headers() },
    data: preview,
  };
}
beforeEach(() => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test-token" });
});
function editor(saved = vi.fn()) {
  const props = {
    account,
    actions,
    schools: [],
    roles: [],
    onSchoolSearch: vi.fn(),
    onRoleSearch: vi.fn(),
    onBusy: vi.fn(),
    onSaved: saved,
  };
  return { props, ...render(<AuthorizationForm {...props} />) };
}

it("预览请求等待 CSRF 时拦截重复请求并固定账号版本", async () => {
  const user = userEvent.setup();
  let finish!: (value: { headerName: string; token: string }) => void;
  csrf.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  post.mockResolvedValue({
    response: { ok: false, status: 409, headers: new Headers() },
    error: { code: "AUTHORIZATION_VERSION_CONFLICT" },
  });
  const { props, rerender } = editor();
  rerender(
    <AuthorizationForm {...props} account={{ ...account, version: 99 }} />,
  );

  await user.click(screen.getByRole("button", { name: "预览保存后权限" }));
  await waitFor(() => expect(csrf).toHaveBeenCalledTimes(1));
  expect(post).not.toHaveBeenCalled();
  finish({ headerName: "X-CSRF-TOKEN", token: "test-token" });

  await screen.findByText("授权或角色定义已变化，请关闭后重新读取");
  expect(post).toHaveBeenCalledTimes(1);
  expect(post.mock.calls[0][0]).toBe(
    "/api/authorization/accounts/{id}/preview",
  );
  expect(post.mock.calls[0][1].body).toEqual({
    expectedVersion: 4,
    rules: [
      { action: "ORGANIZATION_READ", effect: "ALLOW", schoolId: undefined },
    ],
    assignments: [],
  });
  expect(
    (screen.getByRole("button", { name: "保存整套授权" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
});

it("显示角色与直接权限来源及最终学校效果，编辑后使预览失效", async () => {
  const user = userEvent.setup();
  post.mockResolvedValueOnce(successfulPreview());
  editor();

  await user.click(screen.getByRole("button", { name: "预览保存后权限" }));
  await user.click(await screen.findByRole("button", { name: "组织与身份" }));
  expect(await screen.findByText("最终效果：甲校")).toBeTruthy();
  expect(screen.getByText(/角色「课程顾问」/)).toBeTruthy();
  expect(screen.getByText(/账号直接权限/)).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "移除规则" }));
  expect(
    (screen.getByRole("button", { name: "保存整套授权" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
  expect(screen.queryByText("保存后有效权限与来源")).toBeNull();
});

it("最后管理员拒绝明确提示；未知写入结果不自动重试", async () => {
  const user = userEvent.setup();
  post.mockResolvedValueOnce(successfulPreview()).mockResolvedValueOnce({
    response: { ok: false, status: 409, headers: new Headers() },
    error: { code: "LAST_AUTHORIZATION_ADMINISTRATOR" },
  });
  const first = editor();
  await user.click(screen.getByRole("button", { name: "预览保存后权限" }));
  await screen.findByText("保存后有效权限与来源");
  await user.click(screen.getByRole("button", { name: "保存整套授权" }));
  await screen.findByText("不能移除最后一位有效权限管理员");
  first.unmount();

  post
    .mockResolvedValueOnce(successfulPreview())
    .mockRejectedValueOnce(new Error("connection lost"));
  const second = editor();
  await user.click(screen.getByRole("button", { name: "预览保存后权限" }));
  await screen.findByText("保存后有效权限与来源");
  await user.click(screen.getByRole("button", { name: "保存整套授权" }));
  await screen.findByText(
    /保存结果尚未确认，请关闭后重新读取核对，勿直接重复提交/,
  );
  expect(
    (screen.getByRole("button", { name: "保存整套授权" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
  expect(second.props.onSaved).not.toHaveBeenCalled();
  expect(post).toHaveBeenCalledTimes(4);
});

it("角色选项刷新后保留草稿版本并由预览拒绝陈旧角色", async () => {
  const user = userEvent.setup();
  post.mockResolvedValueOnce({
    response: { ok: false, status: 409, headers: new Headers() },
    error: { code: "ROLE_VERSION_CONFLICT" },
  });
  const props = {
    account: {
      ...account,
      assignments: [
        { roleId: "role-a", schoolId: "school-a", expectedRoleVersion: 7 },
      ],
    },
    actions,
    schools: [{ value: "school-a", label: "学校甲" }],
    roles: [{ value: "role-a", label: "只读角色", version: 7 }],
    onSchoolSearch: vi.fn(),
    onRoleSearch: vi.fn(),
    onBusy: vi.fn(),
    onSaved: vi.fn(),
  };
  const view = render(<AuthorizationForm {...props} />);
  view.rerender(
    <AuthorizationForm
      {...props}
      roles={[{ value: "role-a", label: "已更新角色", version: 9 }]}
    />,
  );

  await user.click(screen.getByRole("button", { name: "预览保存后权限" }));
  await screen.findByText("授权或角色定义已变化，请关闭后重新读取");
  expect(post.mock.calls[0][1].body.assignments[0].expectedRoleVersion).toBe(7);
  expect(
    (screen.getByRole("button", { name: "保存整套授权" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
});

it("把支援截止时间按本地时区转换并连同授权原因提交预览", async () => {
  const user = userEvent.setup();
  post.mockResolvedValueOnce(successfulPreview());
  editor();
  fireEvent.change(screen.getByLabelText("支援截止"), {
    target: { value: "2031-08-07T18:05:00" },
  });
  await user.type(screen.getByLabelText("授权原因"), "校区代班");
  await user.click(screen.getByRole("button", { name: "预览保存后权限" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][1].body.rules[0]).toMatchObject({
    expiresAt: new Date("2031-08-07T18:05:00").toISOString(),
    reason: "校区代班",
  });
});

it("字段例外参与预览，移除例外后重新核对才能保存", async () => {
  const user = userEvent.setup();
  const rule = {
    schoolId: "school-a",
    fieldKey: "CONTACT_PHONE",
    effect: "DENY",
  };
  post.mockResolvedValueOnce(successfulPreview());
  const { props, rerender } = editor();
  expect(screen.queryByText("添加字段例外")).toBeNull();
  rerender(
    <AuthorizationForm
      key="fields"
      {...props}
      canEditFields
      schools={[{ value: "school-a", label: "甲校" }]}
      account={{ ...account, studentFields: [rule] }}
    />,
  );
  await user.click(screen.getByRole("button", { name: "预览保存后权限" }));
  await screen.findByText("保存后的字段例外");
  expect(post.mock.calls[0][1].body.studentFields).toEqual([rule]);
  await user.click(screen.getByText("移除字段例外"));
  expect(screen.queryByText("保存后的字段例外")).toBeNull();
  expect(
    (screen.getByText("保存整套授权").closest("button") as HTMLButtonElement)
      .disabled,
  ).toBe(true);
});
