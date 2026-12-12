import { beforeEach, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ContractArchive } from "./ContractArchive";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf,
  SessionExpired: class SessionExpired extends Error {},
}));

function client() {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

function renderPage(ui: React.ReactElement) {
  return render(
    <QueryClientProvider client={client()}>{ui}</QueryClientProvider>,
  );
}

const capabilities = {
  canRead: true,
  canMaintain: true,
  canDiscount: true,
  canApprove: false,
  schools: [{ id: "school-1", name: "测试学校", maintainable: true }],
  canArchive: true,
  canPrecontract: true,
  archiveSchools: [{ id: "school-1", name: "测试学校", maintainable: true }],
};

const precontract = {
  id: "contract-1",
  number: "PRE-20260210-0123456789",
  kind: "PRE",
  status: "DRAFT",
  schoolId: "school-1",
  schoolName: "测试学校",
  studentId: "student-1",
  studentName: "学员甲",
  campusName: "测试校区",
  totalAmount: "1000.00",
  signedOn: null,
  layout: "STANDARD",
  printCount: 0,
  lastPrintedAt: null,
  convertedFrom: null,
  convertedContractId: null,
  createdAt: "2026-02-10T09:30:00Z",
  createdBy: "clerk",
  templateRevision: 1,
};

beforeEach(() => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "csrf-token" });
});

it("没有合同档案权限时提示需要单独授权", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/capabilities")
      return {
        response: { ok: true, status: 200 },
        data: {
          ...capabilities,
          canArchive: false,
          canPrecontract: false,
          archiveSchools: [],
        },
      };
    throw new Error("unexpected path " + path);
  });
  renderPage(<ContractArchive onUnauthorized={vi.fn()} />);
  expect(await screen.findByText("当前账号没有合同档案阅读权限")).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
});

it("预合同转正式后列表刷新为已转正式", async () => {
  let converted = false;
  get.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/capabilities")
      return { response: { ok: true, status: 200 }, data: capabilities };
    if (path === "/api/enrollment/contracts")
      return {
        response: { ok: true, status: 200 },
        data: {
          items: [
            converted
              ? {
                  ...precontract,
                  status: "CONVERTED",
                  convertedContractId: "contract-2",
                }
              : precontract,
          ],
          page: 0,
          size: 20,
          total: 1,
        },
      };
    throw new Error("unexpected path " + path);
  });
  post.mockImplementation(async (path: string) => {
    converted = true;
    return {
      response: { ok: true, status: 200 },
      data: {
        id: "contract-2",
        number: "HT-20260210-0001",
        kind: "FORMAL",
        status: "DRAFT",
        convertedFrom: "contract-1",
      },
    };
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderPage(<ContractArchive onUnauthorized={vi.fn()} />);
  expect(await screen.findByText("PRE-20260210-0123456789")).toBeTruthy();
  expect(screen.getByText("1000.00 元")).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "转正式" }));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/enrollment/contracts/{id}/convert",
      expect.objectContaining({
        params: { path: { id: "contract-1" } },
        headers: { "X-CSRF": "csrf-token" },
        body: { requestId: expect.any(String) },
      }),
    ),
  );
  expect(
    await screen.findByText("已转为正式合同 HT-20260210-0001"),
  ).toBeTruthy();
  await waitFor(() =>
    expect(screen.getAllByText("已转正式").length).toBeGreaterThan(0),
  );
});

it("筛选把合同类型与状态带给查询", async () => {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/enrollment/capabilities")
      return { response: { ok: true, status: 200 }, data: capabilities };
    if (path === "/api/enrollment/contracts")
      return {
        response: { ok: true, status: 200 },
        data: { items: [], page: 0, size: 20, total: 0 },
      };
    throw new Error("unexpected path " + path);
  });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  renderPage(<ContractArchive onUnauthorized={vi.fn()} />);
  expect(await screen.findByText("还没有合同档案")).toBeTruthy();
  await user.click(screen.getByRole("combobox", { name: "合同类型" }));
  await user.click(await screen.findByTitle("预合同"));
  await waitFor(() =>
    expect(get).toHaveBeenCalledWith(
      "/api/enrollment/contracts",
      expect.objectContaining({
        params: expect.objectContaining({
          query: expect.objectContaining({ kind: "PRE", page: 0, size: 20 }),
        }),
      }),
    ),
  );
});
