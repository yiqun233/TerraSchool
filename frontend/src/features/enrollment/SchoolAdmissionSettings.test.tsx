import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { SchoolAdmissionSettings } from "./SchoolAdmissionSettings";

const { get, put, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  put: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, PUT: put, POST: post },
  csrf,
}));

let createObjectUrlDescriptor: PropertyDescriptor | undefined;
let revokeObjectUrlDescriptor: PropertyDescriptor | undefined;
let canManage = false;

beforeEach(() => {
  canManage = false;
  vi.clearAllMocks();
  createObjectUrlDescriptor = Object.getOwnPropertyDescriptor(
    URL,
    "createObjectURL",
  );
  revokeObjectUrlDescriptor = Object.getOwnPropertyDescriptor(
    URL,
    "revokeObjectURL",
  );
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  get.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/schools/{school}/admission-policy")
      return {
        response: { ok: true, status: 200 },
        data: {
          version: 1,
          canManage,
          gates: [],
          depositBeforeSign: false,
          tuitionRequiresSigned: false,
          receiptRequiresReview: false,
          blockConsumedServiceFeeRefund: false,
          policySource: "系统默认",
          paymentGateSource: "系统默认",
          serviceFeeRefundSource: "系统默认",
          tenantVersion: 0,
          canManageTenantDefaults: canManage,
        },
      };
    if (path === "/api/enrollment/tenant/admission-policy")
      return {
        response: { ok: true, status: 200 },
        data: {
          version: 0,
          canManage: canManage,
          canManageTenantDefaults: canManage,
          gates: [],
          depositBeforeSign: true,
          tuitionRequiresSigned: false,
          receiptRequiresReview: false,
          blockConsumedServiceFeeRefund: false,
          policySource: "系统默认",
          paymentGateSource: "系统默认",
          serviceFeeRefundSource: "系统默认",
          tenantVersion: 0,
        },
      };
    if (path.endsWith("/admission-policy/history"))
      return { response: { ok: true, status: 200 }, data: [] };
    if (path === "/api/enrollment/schools/{school}/contract-templates")
      return {
        response: { ok: true, status: 200 },
        data: {
          canEdit: true,
          canPreview: true,
          canPublish: true,
          templates: [
            {
              templateId: "template-1",
              schoolId: "school-1",
              name: "标准合同",
              revision: 3,
              title: "培训服务合同",
              terms: "学员 {{student.name}}",
              allCampuses: true,
              campusIds: [],
              allProducts: true,
              productIds: [],
              status: "PUBLISHED",
              active: true,
            },
          ],
          campuses: [],
          products: [],
          signingParties: [],
        },
      };
    if (path === "/api/enrollment/enrollments")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            {
              id: "enrollment-1",
              studentName: "学员甲",
              productName: "英语课程",
              createdAt: "2026-12-01",
            },
          ],
          page: 0,
          size: 100,
          total: 1,
        },
      };
    if (path === "/api/funds/schools/{school}/receipt-templates")
      return {
        response: { ok: true, status: 200 },
        data: {
          school: {
            unitId: "school-1",
            unitName: "甲学校",
            unitKind: "SCHOOL",
            revision: 1,
            title: "学校收据",
            contact: "400-100-1000",
            footer: "学校说明",
            inheritSchoolTemplate: false,
            inheritContractParty: true,
            signingParty: null,
          },
          campuses: [
            {
              unitId: "campus-1",
              unitName: "甲校区",
              unitKind: "CAMPUS",
              revision: 0,
              title: "学校收据",
              contact: "400-100-1000",
              footer: "学校说明",
              inheritSchoolTemplate: true,
              inheritContractParty: true,
              signingParty: null,
            },
          ],
        },
      };
    throw new Error("unexpected GET " + path);
  });
  put.mockResolvedValue({ response: { ok: true, status: 200 }, data: {} });
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: { affectedSchools: [], changedSettings: [], effectBoundary: "" },
  });
  vi.stubGlobal(
    "fetch",
    vi.fn().mockResolvedValue({
      ok: true,
      status: 200,
      blob: async () => new Blob(["%PDF-1.4"], { type: "application/pdf" }),
    }),
  );
  Object.defineProperty(URL, "createObjectURL", {
    configurable: true,
    value: vi.fn(() => "blob:contract-preview"),
  });
  Object.defineProperty(URL, "revokeObjectURL", {
    configurable: true,
    value: vi.fn(),
  });
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  if (createObjectUrlDescriptor)
    Object.defineProperty(URL, "createObjectURL", createObjectUrlDescriptor);
  else Reflect.deleteProperty(URL, "createObjectURL");
  if (revokeObjectUrlDescriptor)
    Object.defineProperty(URL, "revokeObjectURL", revokeObjectUrlDescriptor);
  else Reflect.deleteProperty(URL, "revokeObjectURL");
});

it("使用真实报名记录预览学校合同模板 PDF", async () => {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  render(
    <QueryClientProvider client={client}>
      <SchoolAdmissionSettings
        school="school-1"
        onClose={vi.fn()}
        onUnauthorized={vi.fn()}
      />
    </QueryClientProvider>,
  );

  await user.click(await screen.findByRole("combobox", { name: "预览报名" }));
  await user.click(await screen.findByText("学员甲 · 英语课程 · 2026-12-01"));
  await user.click(screen.getByRole("button", { name: "生成预览 PDF" }));

  await waitFor(() => expect(fetch).toHaveBeenCalledOnce());
  expect(fetch).toHaveBeenCalledWith(
    "/api/enrollment/schools/school-1/contract-templates/preview",
    expect.objectContaining({
      method: "POST",
      credentials: "same-origin",
      body: JSON.stringify({
        templateId: "template-1",
        revision: 3,
        enrollmentId: "enrollment-1",
        enrollmentIds: ["enrollment-1"],
      }),
    }),
  );
  expect(await screen.findByTitle("真实报名数据合同预览")).toBeTruthy();
});

it("为覆盖租户全部学校的管理员展示租户默认规则", async () => {
  canManage = true;
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  render(
    <QueryClientProvider client={client}>
      <SchoolAdmissionSettings
        school="school-1"
        onClose={vi.fn()}
        onUnauthorized={vi.fn()}
      />
    </QueryClientProvider>,
  );

  await user.click(await screen.findByRole("tab", { name: "租户默认" }));
  expect(await screen.findByText(/租户默认规则版本 0/)).toBeTruthy();
  expect(
    screen.getAllByPlaceholderText("搜索规则名称、业务作用或生效范围"),
  ).toHaveLength(2);
});

it("为校区继承学校收据版式生成 PDF 预览", async () => {
  canManage = true;
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  render(
    <QueryClientProvider client={client}>
      <SchoolAdmissionSettings
        school="school-1"
        onClose={vi.fn()}
        onUnauthorized={vi.fn()}
      />
    </QueryClientProvider>,
  );

  await user.click(await screen.findByRole("tab", { name: "收据模板" }));
  const scope = await screen.findByRole("combobox", { name: "收据适用范围" });
  await user.click(scope);
  await user.click(await screen.findByText("甲校区（继承默认）"));
  expect(
    (
      screen.getByRole("checkbox", {
        name: "沿用学校默认版式与内容",
      }) as HTMLInputElement
    ).checked,
  ).toBe(true);
  await user.click(screen.getByRole("button", { name: "预览 PDF" }));

  await waitFor(() => expect(fetch).toHaveBeenCalledOnce());
  expect(fetch).toHaveBeenCalledWith(
    "/api/funds/schools/school-1/receipt-templates/campus-1/preview",
    expect.objectContaining({
      method: "POST",
      credentials: "same-origin",
    }),
  );
  const request = vi.mocked(fetch).mock.calls[0]?.[1] as RequestInit;
  expect(JSON.parse(request.body as string)).toEqual({
    inheritSchoolTemplate: true,
    title: "学校收据",
    contact: "400-100-1000",
    footer: "学校说明",
    inheritContractParty: true,
  });
  expect(await screen.findByTitle("收据模板预览")).toBeTruthy();
});
