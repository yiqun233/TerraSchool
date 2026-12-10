import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { DictionaryWorkspace } from "./DictionaryWorkspace";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

function renderPage() {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <DictionaryWorkspace identityKey="tenant:account" />
    </QueryClientProvider>,
  );
}

it("学校维护者可创建稳定代码字典项并刷新列表", async () => {
  const user = userEvent.setup();
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { editableSchoolIds: ["school-1"] },
      };
    if (path === "/api/organization/school-options")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "school-1", name: "测试学校" }],
      };
    if (path === "/api/organization/tenant/dictionary-capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { canManageTenantDefaults: false },
      };
    if (
      path ===
      "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items"
    )
      return { response: { ok: true, status: 200 }, data: [] };
    throw new Error(`unexpected GET ${path}`);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 201 }, data: {} });
  renderPage();

  await user.type(
    await screen.findByRole("textbox", { name: "新增代码" }),
    "active",
  );
  await user.type(screen.getByRole("textbox", { name: "新增名称" }), "有效");
  await user.click(screen.getByRole("button", { name: "新增学校补充项" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items",
  );
  expect(post.mock.calls[0][1]).toMatchObject({
    params: {
      path: { schoolId: "school-1", dictionaryCode: "CUSTOMER_STATUS" },
    },
    body: { itemCode: "ACTIVE", label: "有效", sortOrder: 0 },
  });
  expect(post.mock.calls[0][1].body.requestId).toMatch(/^[0-9a-f-]{36}$/i);
});

it("版本化停用字典项并保留停用状态", async () => {
  const user = userEvent.setup();
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { editableSchoolIds: ["school-1"] },
      };
    if (path === "/api/organization/school-options")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "school-1", name: "测试学校" }],
      };
    if (path === "/api/organization/tenant/dictionary-capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { canManageTenantDefaults: false },
      };
    if (
      path ===
      "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items"
    )
      return {
        response: { ok: true, status: 200 },
        data: [
          {
            id: "item-1",
            schoolId: "school-1",
            dictionaryCode: "CUSTOMER_STATUS",
            itemCode: "ACTIVE",
            label: "有效",
            sortOrder: 1,
            active: true,
            version: 3,
            tenantDefault: false,
          },
        ],
      };
    throw new Error(`unexpected GET ${path}`);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  renderPage();

  await waitFor(() =>
    expect(get.mock.calls.map(([path]) => path)).toContain(
      "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items",
    ),
  );
  await screen.findByText("ACTIVE");
  await user.click(await screen.findByRole("button", { name: /编\s*辑/ }));
  await user.click(screen.getAllByRole("checkbox").at(-1)!);
  await user.click(screen.getByRole("button", { name: "OK" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/dictionary-items/{id}/update",
  );
  expect(post.mock.calls[0][1]).toMatchObject({
    params: { path: { id: "item-1" } },
    body: { expectedVersion: 3, label: "有效", sortOrder: 1, active: false },
  });
});

it("全租户维护者可创建对学校默认可见的租户字典项", async () => {
  const user = userEvent.setup();
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { editableSchoolIds: ["school-1", "school-2"] },
      };
    if (path === "/api/organization/school-options")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "school-1", name: "测试学校" }],
      };
    if (path === "/api/organization/tenant/dictionary-capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { canManageTenantDefaults: true },
      };
    if (
      path ===
      "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items"
    )
      return {
        response: { ok: true, status: 200 },
        data: [
          {
            id: "tenant-item-1",
            schoolId: null,
            dictionaryCode: "CUSTOMER_STATUS",
            itemCode: "LEAD",
            label: "潜在客户",
            sortOrder: 1,
            active: true,
            version: 0,
            tenantDefault: true,
          },
        ],
      };
    if (path === "/api/organization/tenant/dictionaries/{dictionaryCode}/items")
      return { response: { ok: true, status: 200 }, data: [] };
    throw new Error(`unexpected GET ${path}`);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "token" });
  post.mockResolvedValue({ response: { ok: true, status: 201 }, data: {} });
  renderPage();

  expect(await screen.findByText("潜在客户")).toBeTruthy();
  expect(screen.getByText("租户默认")).toBeTruthy();
  await user.click(screen.getByRole("combobox", { name: "字典适用范围" }));
  await user.click(
    await screen.findByText("租户默认", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.type(
    await screen.findByRole("textbox", { name: "新增代码" }),
    "NEW",
  );
  await user.type(
    screen.getByRole("textbox", { name: "新增名称" }),
    "新租户项",
  );
  await user.click(screen.getByRole("button", { name: "新增租户默认项" }));

  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/tenant/dictionaries/{dictionaryCode}/items",
  );
  expect(post.mock.calls[0][1]).toMatchObject({
    params: { path: { dictionaryCode: "CUSTOMER_STATUS" } },
    body: { itemCode: "NEW", label: "新租户项", sortOrder: 0 },
  });
});

it("可按中文目录检索，并在确认前预览字典 CSV", async () => {
  const user = userEvent.setup();
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { editableSchoolIds: ["school-1"] },
      };
    if (path === "/api/organization/school-options")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "school-1", name: "测试学校" }],
      };
    if (path === "/api/organization/tenant/dictionary-capabilities")
      return {
        response: { ok: true, status: 200 },
        data: { canManageTenantDefaults: false },
      };
    if (
      path ===
      "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items"
    )
      return { response: { ok: true, status: 200 }, data: [] };
    throw new Error(`unexpected GET ${path}`);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "token" });
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: { importedCount: 2, replayed: false },
  });
  renderPage();

  const catalog = await screen.findByRole("combobox", { name: "常用中文目录" });
  await user.click(catalog);
  await user.type(catalog, "缺勤");
  await user.click(
    await screen.findByText("缺勤与请假原因（ATTENDANCE_REASON）"),
  );
  await user.click(screen.getByRole("button", { name: "批量导入 CSV" }));
  await user.upload(
    screen.getByLabelText("字典 CSV 文件"),
    new File(
      ["代码,名称,排序\r\nFAMILY,家庭原因,10\r\nSCHOOL,校务安排,20\r\n"],
      "reasons.csv",
      { type: "text/csv" },
    ),
  );

  expect(
    await screen.findByText(
      "已预览 2 条；目录代码重复或与现存项冲突时，整批将被拒绝。",
    ),
  ).toBeTruthy();
  await user.click(
    await screen.findByRole("button", { name: "确认导入 2 条" }),
  );
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items/import",
  );
  expect(post.mock.calls[0][1]).toMatchObject({
    params: {
      path: { schoolId: "school-1", dictionaryCode: "ATTENDANCE_REASON" },
    },
    body: {
      rows: [
        { itemCode: "FAMILY", label: "家庭原因", sortOrder: 10 },
        { itemCode: "SCHOOL", label: "校务安排", sortOrder: 20 },
      ],
    },
  });
  expect(post.mock.calls[0][1].body.requestId).toMatch(/^[0-9a-f-]{36}$/i);
});
