import { beforeEach, expect, it, vi } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { AdmissionSourcesWorkspace } from "./AdmissionSourcesWorkspace";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

function setup() {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={client}>
      <AdmissionSourcesWorkspace
        accountKey="tenant:user"
        onUnauthorized={vi.fn()}
      />
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "test" });
  get.mockImplementation(async (path: string) =>
    path.endsWith("/capabilities")
      ? {
          response: { ok: true },
          data: {
            schools: [{ id: "school-1", name: "一校", maintainable: true }],
          },
        }
      : path === "/api/admissions/sources/{id}/move-impact"
        ? {
            response: { ok: true },
            data: {
              categoryId: "source-1",
              currentParentId: null,
              targetParentId: "source-2",
              currentLevel: 1,
              targetLevel: 2,
              subtreeCategoryCount: 2,
              affectedCustomerCount: 2,
              expectedVersion: 0,
            },
          }
        : path === "/api/admissions/sources/{id}/customer-reassignment-impact"
          ? {
              response: { ok: true },
              data: {
                affectedCustomerCount: 2,
                unavailableSchoolCustomerCount: 0,
                sourceCategoryVersion: 0,
                targetCategoryVersion: 0,
              },
            }
          : {
              response: { ok: true },
              data: {
                items: [
                  {
                    id: "source-1",
                    parentId: null,
                    level: 1,
                    code: "WEB",
                    name: "线上",
                    displayOrder: 0,
                    active: true,
                    availableInSchool: false,
                    version: 0,
                  },
                  {
                    id: "source-2",
                    parentId: null,
                    level: 1,
                    code: "TARGET",
                    name: "目标一级",
                    displayOrder: 1,
                    active: true,
                    availableInSchool: false,
                    version: 0,
                  },
                ],
                schoolConfigurationVersion: 0,
                canManageCatalog: true,
              },
            },
  );
  post.mockResolvedValue({ response: { ok: true, status: 200 }, data: 1 });
});

it("可为本校保存精确的来源可用项和配置版本", async () => {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  setup();
  await user.click(await screen.findByRole("switch", { name: "线上本校可用" }));
  await user.click(screen.getByRole("button", { name: "保存本校可用项" }));
  expect(await screen.findByText("本校来源可用项已保存。")).toBeTruthy();
  expect(post.mock.calls[0][0]).toBe("/api/admissions/sources/school-options");
  expect(post.mock.calls[0][1].body).toEqual({
    schoolId: "school-1",
    expectedVersion: 0,
    categoryIds: ["source-1"],
  });
});

it("全租户分类权限可创建稳定编码来源并保留重试身份", async () => {
  post.mockResolvedValueOnce({ response: { ok: false, status: 503 } });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  setup();
  await user.type(await screen.findByLabelText("来源分类编码"), "REFERRAL");
  await user.type(screen.getByLabelText("来源分类名称"), "转介绍");
  await user.click(screen.getByRole("button", { name: "新增分类" }));
  await screen.findByText("创建结果未确认，请保留输入并使用同一请求重试。");
  await user.click(screen.getByRole("button", { name: "重试创建" }));
  expect(await screen.findByText(/来源分类已创建/)).toBeTruthy();
  expect(post.mock.calls[0][0]).toBe("/api/admissions/sources");
  expect(post.mock.calls[0][1].body.requestId).toBe(
    post.mock.calls[1][1].body.requestId,
  );
  expect(post.mock.calls[0][1].body).toMatchObject({
    code: "REFERRAL",
    name: "转介绍",
    displayOrder: 0,
  });
  expect(post.mock.calls[0][1].body).not.toHaveProperty("parentId");
});

it("来源分类 CSV 先显示逐行预览，再按预览令牌确认整批导入", async () => {
  post.mockImplementation(async (path: string) =>
    path === "/api/admissions/sources/batch/preview"
      ? {
          response: { ok: true, status: 200 },
          data: {
            totalRows: 2,
            validRows: 2,
            invalidRows: 0,
            previewToken: "preview-token",
            rows: [
              {
                rowNumber: 1,
                code: "NEW-ROOT",
                parentCode: null,
                name: "新来源",
                displayOrder: 10,
                level: 1,
                issues: [],
              },
              {
                rowNumber: 2,
                code: "NEW-CHILD",
                parentCode: "NEW-ROOT",
                name: "新细分",
                displayOrder: 20,
                level: 2,
                issues: [],
              },
            ],
          },
        }
      : path === "/api/admissions/sources/batch"
        ? {
            response: { ok: true, status: 200 },
            data: { importedCount: 2, replayed: false },
          }
        : { response: { ok: true, status: 200 }, data: 1 },
  );
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  setup();
  await user.click(await screen.findByRole("button", { name: "批量导入预览" }));
  const file = new File(
    [
      "code,parentCode,name,displayOrder\nNEW-ROOT,,新来源,10\nNEW-CHILD,NEW-ROOT,新细分,20",
    ],
    "sources.csv",
    { type: "text/csv" },
  );
  await user.upload(screen.getByLabelText("来源分类 CSV 文件"), file);
  expect(
    await screen.findByText(/共 2 行，可导入 2 行，错误 0 行/),
  ).toBeTruthy();
  expect(screen.getByText("NEW-CHILD")).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "确认导入 2 条" }));
  expect(await screen.findByText("已导入 2 条来源分类。")).toBeTruthy();
  const preview = post.mock.calls.find(
    ([path]) => path === "/api/admissions/sources/batch/preview",
  );
  expect(preview?.[1].body.rows).toEqual([
    {
      code: "NEW-ROOT",
      name: "新来源",
      displayOrder: "10",
    },
    {
      code: "NEW-CHILD",
      parentCode: "NEW-ROOT",
      name: "新细分",
      displayOrder: "20",
    },
  ]);
  expect(post.mock.calls.at(-1)?.[0]).toBe("/api/admissions/sources/batch");
  expect(post.mock.calls.at(-1)?.[1].body).toMatchObject({
    requestId: expect.any(String),
    previewToken: "preview-token",
    confirmedRows: 2,
  });
});

it("局部学校范围可以管理本校选项但不能维护租户级分类", async () => {
  get.mockImplementation(async (path: string) =>
    path.endsWith("/capabilities")
      ? {
          response: { ok: true },
          data: {
            schools: [{ id: "school-1", name: "一校", maintainable: true }],
          },
        }
      : {
          response: { ok: true },
          data: {
            items: [],
            schoolConfigurationVersion: 0,
            canManageCatalog: false,
          },
        },
  );
  setup();
  expect(await screen.findByText(/租户级分类仅可由拥有全部学校/)).toBeTruthy();
  expect(screen.queryByRole("button", { name: "新增分类" })).toBeNull();
  expect(screen.queryByRole("button", { name: "保存本校可用项" })).toBeNull();
  expect(screen.getByText(/请联系有租户分类维护权限的管理员新增/)).toBeTruthy();
});

it("移动分类前预览受影响客户数并将确认数量提交给服务端", async () => {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  setup();
  const row = await screen.findByRole("row", { name: /线上/ });
  await user.click(within(row).getByRole("button", { name: "调整上级" }));
  await user.click(screen.getByRole("combobox", { name: "调整分类上级" }));
  await user.click(await screen.findByText("目标一级（TARGET）"));
  await user.click(screen.getByRole("button", { name: "计算客户影响" }));
  expect(
    await screen.findByText(/移动后将影响 2 条客户来源统计路径/),
  ).toBeTruthy();
  const preview = get.mock.calls.find(
    ([path]) => path === "/api/admissions/sources/{id}/move-impact",
  );
  expect(preview?.[1].params.query).toEqual({ targetParentId: "source-2" });

  await user.click(screen.getByRole("button", { name: "确认调整归属" }));
  expect(
    await screen.findByText(/分类归属已更新；2 条客户来源统计路径受到影响/),
  ).toBeTruthy();
  expect(post.mock.calls.at(-1)?.[0]).toBe("/api/admissions/sources/{id}/move");
  expect(post.mock.calls.at(-1)?.[1].body).toEqual({
    targetParentId: "source-2",
    expectedVersion: 0,
    confirmedAffectedCustomerCount: 2,
  });
});

it("批量改客户历史来源前确认影响数量，并用同一请求身份提交", async () => {
  post.mockResolvedValueOnce({
    response: { ok: true, status: 200 },
    data: {
      sourceCategoryId: "source-1",
      targetCategoryId: "source-2",
      reassignedCustomerCount: 2,
      replayed: false,
    },
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  setup();
  const row = await screen.findByRole("row", { name: /线上/ });
  await user.click(
    within(row).getByRole("button", { name: "批量调整客户来源" }),
  );
  await user.click(
    screen.getByRole("combobox", { name: "客户来源调整目标分类" }),
  );
  await user.click(await screen.findByText("目标一级（TARGET）"));
  await user.click(screen.getByRole("button", { name: "计算历史归因影响" }));
  expect(
    await screen.findByText(/将把 2 条客户历史来源归属改为所选分类/),
  ).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "确认调整客户来源" }));
  expect(
    await screen.findByText("2 条历史客户来源归属已调整，并逐条记录审计。"),
  ).toBeTruthy();
  expect(
    get.mock.calls.find(
      ([path]) =>
        path === "/api/admissions/sources/{id}/customer-reassignment-impact",
    )?.[1].params.query,
  ).toEqual({ targetCategoryId: "source-2" });
  expect(post.mock.calls.at(-1)?.[0]).toBe(
    "/api/admissions/sources/{id}/customer-reassignment",
  );
  expect(post.mock.calls.at(-1)?.[1].body).toMatchObject({
    targetCategoryId: "source-2",
    expectedSourceCategoryVersion: 0,
    expectedTargetCategoryVersion: 0,
    confirmedAffectedCustomerCount: 2,
  });
  expect(post.mock.calls.at(-1)?.[1].body.requestId).toEqual(
    expect.any(String),
  );
});
