import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { SchoolEditor } from "./SchoolEditor";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const school = {
  id: "s",
  kind: "SCHOOL",
  name: "学校甲",
  schoolId: "s",
  version: 7,
  active: true,
};

function detail(overrides: Record<string, unknown> = {}) {
  return {
    id: "s",
    name: "学校甲",
    active: true,
    version: 7,
    code: "SCH-A",
    shortName: "甲校",
    fullName: "学校甲全称",
    city: "上海",
    cityCode: "310000",
    cityMaintained: true,
    cityName: "上海",
    largeZoneCode: "310000",
    largeZoneName: "华东",
    cityActive: true,
    schoolmaster: "校长甲",
    k12: true,
    legacyCodeB: "OLD-A",
    ...overrides,
  };
}

function mockApi(overrides: Record<string, unknown> = {}) {
  get.mockImplementation(async (path: string) => {
    if (path === "/api/organization/schools/{id}")
      return { response: { ok: true }, data: detail(overrides) };
    if (path === "/api/organization/geography/cities")
      return {
        response: { ok: true },
        data: [
          {
            code: "310000",
            name: "上海",
            largeZoneName: "华东",
            active: true,
            version: 0,
          },
        ],
      };
    if (path === "/api/organization/schools/{id}/blockers")
      return {
        response: { ok: true },
        data: {
          items: [
            {
              category: "CASH_REFUND_PREPARED",
              code: "CASH_REFUND_PREPARED",
              summary: "待付现金退款尚未支付或取消",
              resourceId: "refund-1",
              reference: "退款单 refund-1",
              status: "PREPARED",
            },
          ],
        },
      };
    throw new Error("unexpected " + path);
  });
}

function view(canManageCities = false) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={client}>
      <SchoolEditor
        school={school}
        onSaved={vi.fn()}
        canManageCities={canManageCities}
      />
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "token" });
});

describe("学校档案与停恢复", () => {
  it("保存资料时提交编码、城市、K12三态和读取版本", async () => {
    mockApi();
    post.mockResolvedValue({ response: { ok: true, status: 200 } });
    const user = userEvent.setup();
    view();
    await user.click(screen.getByRole("button", { name: "管理学校" }));
    await screen.findByDisplayValue("SCH-A");
    await user.click(screen.getByRole("button", { name: /保\s*存\s*资\s*料/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][1].body).toMatchObject({
      expectedVersion: 7,
      name: "学校甲",
      active: true,
      code: "SCH-A",
      shortName: "甲校",
      fullName: "学校甲全称",
      cityCode: "310000",
      schoolmaster: "校长甲",
      k12: "TRUE",
      legacyCodeB: "OLD-A",
    });
  });

  it("未维护城市和K12保存时不被清空或默认成否", async () => {
    mockApi({
      city: "旧城原值",
      cityCode: null,
      cityMaintained: false,
      cityName: null,
      largeZoneName: null,
      cityActive: false,
      k12: null,
      schoolmaster: null,
    });
    post.mockResolvedValue({ response: { ok: true, status: 200 } });
    const user = userEvent.setup();
    view();
    await user.click(screen.getByRole("button", { name: "管理学校" }));
    await screen.findByText(/当前保留旧城市原值/);
    await user.click(screen.getByRole("button", { name: /保\s*存\s*资\s*料/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const body = post.mock.calls[0][1].body;
    expect(body.city).toBeUndefined();
    expect(body.cityCode).toBeUndefined();
    expect(body.k12).toBe("UNKNOWN");
    expect(body.schoolmaster).toBe("");
  });

  it("停用前展示阻断明细且不提交状态", async () => {
    mockApi();
    const user = userEvent.setup();
    view();
    await user.click(screen.getByRole("button", { name: "管理学校" }));
    await screen.findByDisplayValue("SCH-A");
    await user.click(screen.getByRole("button", { name: "停用学校" }));
    await screen.findByText(/待付现金退款尚未支付或取消/);
    // 状态确认弹窗与编辑弹窗同为 Portal；显式 z-index 防止父弹窗在重渲染后盖住阻断明细。
    expect(
      [...document.querySelectorAll<HTMLElement>(".ant-modal-wrap")].some(
        (element) => element.style.zIndex === "1100",
      ),
    ).toBe(true);
    expect(
      (
        screen.getByRole("button", {
          name: /确\s*认\s*停\s*用/,
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(true);
    expect(post).not.toHaveBeenCalled();
  });

  it("无阻断时提交独立状态动作并保留版本", async () => {
    mockApi();
    get.mockImplementation(async (path: string) => {
      if (path === "/api/organization/schools/{id}")
        return { response: { ok: true }, data: detail() };
      if (path === "/api/organization/geography/cities")
        return { response: { ok: true }, data: [] };
      if (path === "/api/organization/schools/{id}/blockers")
        return { response: { ok: true }, data: { items: [] } };
      throw new Error("unexpected " + path);
    });
    post.mockResolvedValue({ response: { ok: true, status: 200 } });
    const user = userEvent.setup();
    view();
    await user.click(screen.getByRole("button", { name: "管理学校" }));
    await screen.findByDisplayValue("SCH-A");
    await user.click(screen.getByRole("button", { name: "停用学校" }));
    await screen.findByRole("button", { name: /确\s*认\s*停\s*用/ });
    await user.click(screen.getByRole("button", { name: /确\s*认\s*停\s*用/ }));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][0]).toBe("/api/organization/schools/{id}/status");
    expect(post.mock.calls[0][1].body).toEqual({
      expectedVersion: 7,
      active: false,
    });
  });

  it("档案顶部显示最近修改人与本地时间", async () => {
    mockApi({ updatedBy: "admin-a", updatedAt: "2026-12-13 20:15" });
    const user = userEvent.setup();
    view();
    await user.click(screen.getByRole("button", { name: "管理学校" }));
    await screen.findByText("最近修改：admin-a · 2026-12-13 20:15");
  });

  it("档案从未记录修改人时显示未记录", async () => {
    mockApi({ updatedBy: null, updatedAt: null });
    const user = userEvent.setup();
    view();
    await user.click(screen.getByRole("button", { name: "管理学校" }));
    await screen.findByText("最近修改：未记录");
  });
});
