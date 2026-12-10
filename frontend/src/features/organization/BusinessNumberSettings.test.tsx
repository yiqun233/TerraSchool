import { expect, it, vi } from "vitest";
import {
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { BusinessNumberSettings } from "./BusinessNumberSettings";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const rules = [
  {
    kind: "STUDENT",
    label: "学员号",
    prefix: "S",
    yearDigits: 0,
    serialWidth: 6,
    counterScope: "TENANT",
    version: 1,
    sourceScope: "TENANT",
    sourceVersion: 1,
    inherited: false,
    canManageTenantDefaults: true,
  },
  {
    kind: "ENROLLMENT",
    label: "报名号",
    prefix: "EN",
    yearDigits: 4,
    serialWidth: 6,
    counterScope: "TENANT",
    version: 1,
    sourceScope: "TENANT",
    sourceVersion: 1,
    inherited: false,
    canManageTenantDefaults: true,
  },
];

function renderPage() {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <BusinessNumberSettings identityKey="tenant:account" tenantAdmin />
    </QueryClientProvider>,
  );
}

it("编号规则先预览影响，再按版本保存", async () => {
  const user = userEvent.setup();
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: {
          editableSchoolIds: ["school-1"],
          canManageTenantDefaults: true,
        },
      };
    if (path === "/api/organization/school-options")
      return {
        response: { ok: true, status: 200 },
        data: [{ id: "school-1", name: "测试学校" }],
      };
    if (path === "/api/organization/business-number-rules")
      return { response: { ok: true, status: 200 }, data: rules };
    if (path === "/api/organization/business-number-legacy-conflicts")
      return {
        response: { ok: true, status: 200 },
        data: { conflicts: [], totalConflicts: 0, omittedConflicts: 0 },
      };
    throw new Error(`unexpected GET ${path}`);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "token" });
  post.mockImplementation(async (path: string) => {
    if (path.endsWith("impact-preview"))
      return {
        response: { ok: true, status: 200 },
        data: {
          current: rules[1],
          examples: [{ schoolName: "测试学校", number: "ENX-2026-000001" }],
          omittedExamples: 0,
          effectBoundary: "只影响后续正式编号。",
          existingNumbersChanged: false,
        },
      };
    return { response: { ok: true, status: 200 }, data: {} };
  });

  renderPage();
  const enrollmentRow = await screen.findByRole("row", { name: /报名号/ });
  fireEvent.click(
    within(enrollmentRow).getByRole("button", { name: /配\s*置/ }),
  );
  const prefix = await screen.findByRole("textbox", { name: "编号前缀" });
  await user.clear(prefix);
  await user.type(prefix, "ENX");
  await user.click(screen.getByRole("button", { name: "预览并继续" }));
  expect(await screen.findByText("ENX-2026-000001")).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "确认保存规则" }));

  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/business-number-rules/{kind}/impact-preview",
  );
  expect(post.mock.calls[1][0]).toBe(
    "/api/organization/business-number-rules/{kind}",
  );
  expect(post.mock.calls[1][1]).toMatchObject({
    params: { path: { kind: "ENROLLMENT" }, query: {} },
    body: {
      expectedVersion: 1,
      prefix: "ENX",
      yearDigits: 4,
      serialWidth: 6,
      counterScope: "TENANT",
    },
  });
});
