import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, waitFor, fireEvent } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { OrganizationEditor } from "./OrganizationEditor";

const { post, csrf } = vi.hoisted(() => ({ post: vi.fn(), csrf: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: {
    GET: vi.fn(async (path: string) => ({
      response: { ok: true },
      data: path.endsWith("school-options")
        ? [{ id: "school-a", name: "学校甲" }]
        : path.endsWith("/options")
          ? [{ id: "employee-a", name: "员工甲" }]
          : { editableSchoolIds: ["school-a"] },
    })),
    POST: post,
  },
  csrf,
}));
beforeEach(() => {
  post.mockReset();
  csrf.mockReset();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "token" });
});
function wrapper(children: React.ReactNode) {
  return (
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      {children}
    </QueryClientProvider>
  );
}

describe("组织维护提交保护", () => {
  it("502后禁用关闭与编辑，重试沿用相同请求身份", async () => {
    const user = userEvent.setup();
    const saved = vi.fn();
    post
      .mockResolvedValueOnce({
        response: {
          ok: false,
          status: 502,
          headers: new Headers({
            "X-Trace-Id": "11111111-1111-4111-8111-111111111111",
          }),
        },
      })
      .mockResolvedValueOnce({ response: { ok: true, status: 201 } });
    render(wrapper(<OrganizationEditor identityKey="a" onSaved={saved} />));
    await user.click(
      await screen.findByRole("button", { name: "新增校区 / 部门" }),
    );
    await user.click(screen.getByRole("combobox", { name: "所属学校" }));
    await user.click(await screen.findByText("学校甲"));
    await user.type(screen.getByRole("textbox", { name: "名称" }), "测试部门");
    await user.click(screen.getByRole("button", { name: /保\s*存/ }));
    await screen.findByText(/提交结果尚未确认/);
    await screen.findByText(/追踪编号：11111111-1111-4111-8111-111111111111/);
    expect(
      (screen.getByRole("textbox", { name: "名称" }) as HTMLInputElement)
        .disabled,
    ).toBe(true);
    await user.keyboard("{Escape}");
    expect(screen.getByRole("dialog")).toBeTruthy();
    await user.click(screen.getByRole("button", { name: /保\s*存/ }));
    await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][1].body).toEqual(post.mock.calls[1][1].body);
  }, 20000);
  it("列表刷新后仍提交打开编辑时的版本", async () => {
    const user = userEvent.setup();
    const saved = vi.fn();
    post.mockResolvedValue({
      response: {
        ok: false,
        status: 409,
        headers: new Headers({
          "X-Trace-Id": "22222222-2222-4222-8222-222222222222",
        }),
      },
    });
    const client = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    const initial = {
      id: "unit-a",
      schoolId: "school-a",
      kind: "CAMPUS",
      name: "旧名称",
      version: 0,
    };
    const view = (version: number) => (
      <QueryClientProvider client={client}>
        <OrganizationEditor
          selected={{ ...initial, version }}
          identityKey="a"
          onSaved={saved}
        />
      </QueryClientProvider>
    );
    const result = render(view(0));
    await user.click(
      await screen.findByRole("button", { name: /编辑校区资料/ }),
    );
    result.rerender(view(1));
    await user.clear(screen.getByRole("textbox", { name: "名称" }));
    await user.type(screen.getByRole("textbox", { name: "名称" }), "编辑草稿");
    await user.click(screen.getByRole("button", { name: /保\s*存/ }));
    await screen.findByText(/版本已变更/);
    await screen.findByText(/追踪编号：22222222-2222-4222-8222-222222222222/);
    expect(post.mock.calls[0][1].body.expectedVersion).toBe(0);
    expect(saved).not.toHaveBeenCalled();
  });
  it("CSRF尚未返回时连续提交也只发起一次修改", { timeout: 15000 }, async () => {
    const user = userEvent.setup();
    const saved = vi.fn();
    let release!: (value: { headerName: string; token: string }) => void;
    csrf.mockImplementation(
      () =>
        new Promise((resolve) => {
          release = resolve;
        }),
    );
    post.mockResolvedValue({ response: { ok: true, status: 201 } });
    render(wrapper(<OrganizationEditor identityKey="a" onSaved={saved} />));
    await user.click(
      await screen.findByRole("button", { name: "新增校区 / 部门" }),
    );
    await user.click(screen.getByRole("combobox", { name: "所属学校" }));
    await user.click(await screen.findByText("学校甲"));
    const input = screen.getByRole("textbox", { name: "名称" });
    await user.type(input, "连续提交");
    const form = input.closest("form")!;
    fireEvent.submit(form);
    fireEvent.submit(form);
    await waitFor(() => expect(csrf).toHaveBeenCalledTimes(1));
    release({ headerName: "X-CSRF-TOKEN", token: "token" });
    await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
    expect(post).toHaveBeenCalledTimes(1);
  });
  it(
    "编辑校区资料时提交并集的全部资料与名称（同一版本）",
    // 校区表单补齐证照、合同模板与负责人关联后字段数翻倍，交互式输入在慢盘上更慢。
    { timeout: 90000 },
    async () => {
      const user = userEvent.setup();
      const saved = vi.fn();
      post.mockResolvedValue({ response: { ok: true, status: 200 } });
      render(
        wrapper(
          <OrganizationEditor
            selected={{
              id: "campus-a",
              schoolId: "school-a",
              kind: "CAMPUS",
              name: "校区甲",
              version: 4,
              shortName: "甲校区",
              address: "旧地址",
              postalCode: "100000",
              busRoutes: "1路",
              managerName: "原负责人",
              longitude: "121.473701",
              latitude: "31.230416",
              schoolLicenseNumber: "TEST-001",
            }}
            identityKey="a"
            onSaved={saved}
          />,
        ),
      );
      await user.click(
        await screen.findByRole("button", { name: /编辑校区资料/ }),
      );
      await user.clear(screen.getByRole("textbox", { name: "地址" }));
      await user.type(screen.getByRole("textbox", { name: "地址" }), "新地址");
      await user.clear(
        screen.getByRole("textbox", { name: "负责人原姓名（未匹配时保留）" }),
      );
      await user.type(
        screen.getByRole("textbox", { name: "负责人原姓名（未匹配时保留）" }),
        "新负责人",
      );
      // 旧库补齐的证照字段：纳税人主体、电话、区县、许可证起始日期。
      await user.type(
        screen.getByRole("textbox", { name: "纳税人主体" }),
        "新主体",
      );
      await user.type(
        screen.getByRole("textbox", { name: "电话" }),
        "021-1234",
      );
      await user.type(
        screen.getByRole("textbox", { name: "区/县" }),
        "浦东新区",
      );
      await user.type(
        screen.getByRole("textbox", { name: "办学许可证有效期（起）" }),
        "2025-01-01",
      );
      // origin 侧的校区联系电话。
      await user.type(
        screen.getByRole("textbox", { name: "联系电话" }),
        "13800000000",
      );
      // HEAD 侧的合同模板类型。
      await user.click(screen.getByRole("combobox", { name: "合同模板类型" }));
      await user.click(await screen.findByText("4 班课"));
      await user.clear(screen.getByRole("textbox", { name: "经度" }));
      await user.click(screen.getByRole("button", { name: /保\s*存/ }));
      expect(
        await screen.findByText("请同时填写或清空经度和纬度"),
      ).toBeTruthy();
      expect(post).not.toHaveBeenCalled();
      await user.type(screen.getByRole("textbox", { name: "经度" }), "120.25");
      await user.click(screen.getByRole("button", { name: /保\s*存/ }));
      await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
      expect(post.mock.calls[0][1]).toMatchObject({
        params: { path: { id: "campus-a" } },
        body: {
          expectedVersion: 4,
          name: "校区甲",
          shortName: "甲校区",
          address: "新地址",
          postalCode: "100000",
          busRoutes: "1路",
          managerName: "新负责人",
          longitude: "120.25",
          latitude: "31.230416",
          schoolLicenseNumber: "TEST-001",
          taxpayerName: "新主体",
          phone: "021-1234",
          district: "浦东新区",
          schoolLicenseValidFrom: "2025-01-01",
          contactPhone: "13800000000",
          contractTemplateType: "4",
        },
      });
    },
  );
  it("关联负责人员工时提交员工 ID 并同步姓名快照", async () => {
    const user = userEvent.setup();
    const saved = vi.fn();
    post.mockResolvedValue({ response: { ok: true, status: 200 } });
    render(
      wrapper(
        <OrganizationEditor
          selected={{
            id: "campus-b",
            schoolId: "school-a",
            kind: "CAMPUS",
            name: "校区乙",
            version: 7,
            managerName: "原负责人",
          }}
          identityKey="a"
          onSaved={saved}
        />,
      ),
    );
    await user.click(
      await screen.findByRole("button", { name: /编辑校区资料/ }),
    );
    await user.click(screen.getByRole("combobox", { name: "负责人员工关联" }));
    await user.click(await screen.findByText("员工甲"));
    expect(
      (
        screen.getByRole("textbox", {
          name: "负责人原姓名（未匹配时保留）",
        }) as HTMLInputElement
      ).value,
    ).toBe("员工甲");
    await user.click(screen.getByRole("button", { name: /保\s*存/ }));
    await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][1].body).toMatchObject({
      managerEmployeeId: "employee-a",
      managerName: "员工甲",
      clearManagerEmployee: false,
    });
  }, 60000);
  it("清空负责人员工关联时提交 clearManagerEmployee", async () => {
    const user = userEvent.setup();
    const saved = vi.fn();
    post.mockResolvedValue({ response: { ok: true, status: 200 } });
    render(
      wrapper(
        <OrganizationEditor
          selected={{
            id: "campus-c",
            schoolId: "school-a",
            kind: "CAMPUS",
            name: "校区丙",
            version: 8,
            managerName: "原负责人",
            managerEmployeeId: "employee-a",
          }}
          identityKey="a"
          onSaved={saved}
        />,
      ),
    );
    await user.click(
      await screen.findByRole("button", { name: /编辑校区资料/ }),
    );
    // antd v6 的清除按钮是 button，清空动作绑定在 click 上（mousedown 只负责保持焦点）。
    const clear =
      document.querySelector<HTMLButtonElement>(".ant-select-clear");
    expect(clear).toBeTruthy();
    fireEvent.click(clear!);
    await user.click(screen.getByRole("button", { name: /保\s*存/ }));
    await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][1].body).toMatchObject({
      managerEmployeeId: undefined,
      clearManagerEmployee: true,
    });
  }, 60000);
  it("清空展示色时提交空串而不是省略字段", async () => {
    const user = userEvent.setup();
    const saved = vi.fn();
    post.mockResolvedValue({ response: { ok: true, status: 200 } });
    render(
      wrapper(
        <OrganizationEditor
          selected={{
            id: "campus-d",
            schoolId: "school-a",
            kind: "CAMPUS",
            name: "校区丁",
            version: 3,
            displayColor: "#2F80ED",
          }}
          identityKey="a"
          onSaved={saved}
        />,
      ),
    );
    await user.click(
      await screen.findByRole("button", { name: /编辑校区资料/ }),
    );
    const color = screen.getByRole("textbox", { name: "展示色" });
    await user.clear(color);
    await user.click(screen.getByRole("button", { name: /保\s*存/ }));
    await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0][1].body).toMatchObject({ displayColor: "" });
  }, 60000);
});
