import { expect, it, vi, afterEach } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { App } from "antd";
import { SchoolContext } from "../../app/school";
import { MigrationConsole } from "../migration/MigrationConsole";
import { NotificationTemplatesSettings } from "./NotificationTemplatesSettings";

afterEach(() => {
  vi.unstubAllGlobals();
});

const get = vi.hoisted(() => vi.fn());
vi.mock("../../shared/http", () => ({ api: { GET: get }, csrf: vi.fn() }));
vi.mock("../../app/session", () => ({
  useSession: () => ({
    permissions: { grantedActions: ["NOTIFICATION_TEMPLATE_MANAGE"] },
    onUnauthorized: vi.fn(),
  }),
}));
function show(page: React.ReactNode) {
  render(
    <App>
      <QueryClientProvider
        client={
          new QueryClient({ defaultOptions: { queries: { retry: false } } })
        }
      >
        <SchoolContext.Provider value={["current", vi.fn()]}>
          {page}
        </SchoolContext.Provider>
      </QueryClientProvider>
    </App>,
  );
}
it("其他学校的维护权限不能启用当前学校的迁移操作", async () => {
  get.mockResolvedValue({
    response: { ok: true },
    data: { maintainableSchools: [{ id: "other" }] },
  });
  show(<MigrationConsole onUnauthorized={vi.fn()} />);
  await screen.findByText("当前账号只能查看");
  for (const name of ["装载并干跑", "导入期初", "按批次对账", "确认导入"])
    expect(screen.getByText(name).closest("button")?.disabled).toBe(true);
});
it("模板详情失败时隐藏保存，重试后显示服务端内容", async () => {
  let failed = true;
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/settings"))
      return {
        response: { ok: !failed },
        data: failed
          ? undefined
          : {
              titleTemplate: "服务端模板",
              bodyTemplate: "正文",
              recipients: [],
            },
      };
    return {
      response: { ok: true },
      data: path.endsWith("capabilities")
        ? { schools: [{ id: "current" }] }
        : path.endsWith("/types")
          ? [{ kind: "TEST", label: "测试模板", active: true }]
          : [],
    };
  });
  show(<NotificationTemplatesSettings />);
  fireEvent.click(await screen.findByRole("button", { name: /配\s*置$/ }));
  await screen.findByText("无法读取该校该类型的现有配置。");
  expect(screen.queryByText("保存模板")).toBeNull();
  failed = false;
  fireEvent.click(screen.getByText(/重\s*试/));
  await waitFor(() =>
    expect(screen.getByDisplayValue("服务端模板")).toBeTruthy(),
  );
  expect(screen.getByText("保存模板")).toBeTruthy();
});
