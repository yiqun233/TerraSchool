import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import {
  fillText,
  renderWorkspace,
  resetCustomerMocks,
  response,
} from "./customerWorkspace.testkit";

const { get, post, put, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post, PUT: put },
  csrf,
}));

beforeEach(() => resetCustomerMocks({ get, post, put, csrf }));
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it("取得校级回收规则管理权限后可以保存版本化规则", async () => {
  const user = userEvent.setup();
  const saved = {
    schoolId: "s1",
    enabled: true,
    inactivityDays: 7,
    assignmentAgeEnabled: false,
    assignmentAgeDays: 15,
    firstDayNoContactEnabled: false,
    firstDayCutoff: "23:59",
    reminderDays: 2,
    version: 1,
  };
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/capabilities"))
      return response({
        schools: [
          {
            id: "s1",
            name: "学校一",
            maintainable: true,
            canManageRecyclePolicy: true,
          },
        ],
      });
    if (path.endsWith("/recycle-policy"))
      return response({ ...saved, enabled: false, version: 0 });
    return response({ items: [], hasMore: false });
  });
  put.mockResolvedValue(response(saved));
  post.mockResolvedValue(response({ affectedCount: 0, examples: [] }));
  renderWorkspace();
  await user.click(await screen.findByRole("button", { name: "自动回收规则" }));
  expect(await screen.findByRole("dialog")).toBeTruthy();
  fillText(screen.getByLabelText("修改原因"), "负责人确认初版规则");
  await user.click(screen.getByRole("switch", { name: "启用自动回收" }));
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  expect(await screen.findByText(/立即满足回收条件的客户：0 条/)).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "确认保存规则" }));
  await waitFor(() => expect(put).toHaveBeenCalledTimes(1));
  expect(put.mock.calls[0]?.[0]).toBe(
    "/api/admissions/customers/recycle-policy",
  );
  expect(put.mock.calls[0]?.[1].body).toMatchObject({
    expectedVersion: 0,
    enabled: true,
    reason: "负责人确认初版规则",
    reminderDays: 2,
  });
  expect(await screen.findByText(/规则已保存/)).toBeTruthy();
});

it("仅有普通客户维护权限时隐藏自动回收设置", async () => {
  renderWorkspace();
  expect(await screen.findByText("学校一")).toBeTruthy();
  expect(screen.queryByRole("button", { name: "自动回收规则" })).toBeNull();
});

it("只在完整电话授权范围显示本人待回访提醒", async () => {
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/capabilities"))
      return response({
        schools: [
          { id: "s1", name: "学校一", maintainable: true, phoneReadable: true },
        ],
      });
    if (path.endsWith("/reminders"))
      return response({
        items: [
          {
            id: "followup-1",
            customerId: "p1",
            customerName: "本人客户",
            content: "今日回访",
            occurredOn: "2026-11-01",
            nextContactOn: "2026-11-04",
          },
        ],
        hasMore: false,
      });
    if (path.endsWith("/channels"))
      return response({ items: [], hasMore: false });
    return response({ items: [], hasMore: false });
  });
  renderWorkspace();
  expect(await screen.findByText("待回访提醒（本人客户）")).toBeTruthy();
  expect(await screen.findByText("今日回访")).toBeTruthy();
});

it("撤销客户查看权限后隐藏旧列表", async () => {
  const { client } = renderWorkspace();
  await screen.findByText("****1001");
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/capabilities"))
      return response({
        schools: [
          { id: "s1", name: "学校一", maintainable: true, phoneReadable: true },
        ],
      });
    if (path.endsWith("/channels"))
      return response({ items: [], hasMore: false });
    return response(null, 403);
  });
  await client.invalidateQueries({ queryKey: ["customers"] });
  expect(await screen.findByText("当前账号无权查看本人客户")).toBeTruthy();
  expect(screen.queryByText("****1001")).toBeNull();
  expect(
    within(screen.getByRole("region", { name: "本人客户列表" })).queryByRole(
      "button",
      { name: /重\s*试/ },
    ),
  ).toBeNull();
  expect(screen.queryByRole("button", { name: "录入客户" })).toBeNull();
});

it("渠道查询失败时不再展示旧选项，也不允许使用旧选择录入", async () => {
  const user = userEvent.setup();
  const { client } = renderWorkspace();
  await user.click(await screen.findByLabelText("客户渠道"));
  await user.click(await screen.findByText("原渠道"));
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/capabilities"))
      return response({
        schools: [
          { id: "s1", name: "学校一", maintainable: true, phoneReadable: true },
        ],
      });
    if (path.endsWith("/channels")) return response(null, 503);
    return response({ items: [], hasMore: false });
  });
  await client.invalidateQueries({ queryKey: ["customer-channel-options"] });
  await screen.findByText(/无法读取渠道/);
  expect(screen.queryByLabelText("客户渠道")).toBeNull();
  expect(
    (screen.getByRole("button", { name: "录入客户" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
  await user.click(screen.getByRole("button", { name: "不选择渠道" }));
  expect(
    (screen.getByRole("button", { name: "录入客户" }) as HTMLButtonElement)
      .disabled,
  ).toBe(false);
});

it("有效咨询筛选把布尔条件传给客户列表查询", async () => {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderWorkspace();
  await screen.findByText("****1001");
  await user.click(
    screen.getByRole("combobox", { name: "客户列表有效咨询筛选" }),
  );
  await user.click(await screen.findByText("已产生有效咨询"));
  await waitFor(() =>
    expect(
      get.mock.calls.some(
        ([path, options]) =>
          path === "/api/admissions/customers" &&
          options?.params?.query?.effectiveConsult === true,
      ),
    ).toBe(true),
  );
});

it("具备回收管理权限时可保存学校级有效咨询阈值", async () => {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/capabilities"))
      return response({
        schools: [
          {
            id: "s1",
            name: "学校一",
            maintainable: true,
            canManageRecyclePolicy: true,
          },
        ],
      });
    if (path.endsWith("/consult-policy"))
      return response({ schoolId: "s1", effectiveSeconds: 30, version: 0 });
    return response({ items: [], hasMore: false });
  });
  put.mockResolvedValue(
    response({ schoolId: "s1", effectiveSeconds: 60, version: 1 }),
  );
  renderWorkspace();
  await user.click(await screen.findByRole("button", { name: "有效咨询阈值" }));
  const dialog = await screen.findByRole("dialog");
  fillText(within(dialog).getByRole("spinbutton"), "60");
  await user.click(within(dialog).getByRole("button", { name: /保\s*存/ }));
  await waitFor(() => expect(put).toHaveBeenCalledTimes(1));
  expect(put.mock.calls[0]?.[0]).toBe(
    "/api/admissions/customers/consult-policy",
  );
  expect(put.mock.calls[0]?.[1].body).toMatchObject({
    expectedVersion: 0,
    effectiveSeconds: 60,
  });
  expect(await screen.findByText(/有效咨询阈值已保存/)).toBeTruthy();
});
