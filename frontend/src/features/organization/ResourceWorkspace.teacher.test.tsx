import { expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ResourceWorkspace } from "./ResourceWorkspace";

const { get } = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock("../../shared/http", () => ({ api: { GET: get }, csrf: vi.fn() }));

it("教师目录组合学校、名称编码、类型和启停筛选", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/capabilities"))
      return {
        response: { ok: true },
        data: {
          readableSchoolIds: ["school-a"],
          editableSchoolIds: ["school-a"],
        },
      };
    if (path.endsWith("/options"))
      return {
        response: { ok: true },
        data: [{ id: "school-a", name: "学校甲" }],
      };
    return {
      response: { ok: true },
      data: { items: [], page: 0, size: 20, total: 0 },
    };
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceWorkspace kind="TEACHER" />
    </QueryClientProvider>,
  );

  const search = await screen.findByLabelText("搜索教师名称或编码");
  await waitFor(() => expect(search).toHaveProperty("disabled", false));
  await user.type(search, "T-10");
  await user.click(screen.getByRole("button", { name: "search" }));
  await waitFor(() => {
    const firstSearch = get.mock.calls
      .filter(([path]) => String(path).endsWith("/resources/{kind}"))
      .at(-1);
    expect(firstSearch?.[1].params.query.search).toBe("T-10");
  });
  const school = screen.getByLabelText("按学校筛选教师");
  await user.click(school);
  await user.click(await screen.findByText("学校甲"));
  await user.click(screen.getByLabelText("按教师类型筛选"));
  await user.click(await screen.findByText("兼职"));
  await user.click(screen.getByLabelText("按教师状态筛选"));
  await user.click(await screen.findByText("停用"));

  await waitFor(() => {
    const teacherLists = get.mock.calls.filter(([path]) =>
      String(path).endsWith("/resources/{kind}"),
    );
    expect(teacherLists.at(-1)?.[1].params.query).toMatchObject({
      search: "T-10",
      schoolId: "school-a",
      type: "PART_TIME",
      active: false,
    });
  });
});

it("教师目录只对当前页同校可写勾选提供批量课程入口", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/capabilities"))
      return {
        response: { ok: true },
        data: {
          readableSchoolIds: ["school-a"],
          editableSchoolIds: ["school-a"],
        },
      };
    if (path.endsWith("/options"))
      return {
        response: { ok: true },
        data: [{ id: "school-a", name: "学校甲" }],
      };
    if (path.endsWith("/resources/{kind}"))
      return {
        response: { ok: true },
        data: {
          items: [
            {
              id: "teacher-a",
              schoolId: "school-a",
              kind: "TEACHER",
              name: "教师甲",
              version: 2,
              active: true,
            },
          ],
          page: 0,
          size: 20,
          total: 1,
        },
      };
    if (path.endsWith("/teacher-courses"))
      return {
        response: { ok: true },
        data: [{ id: "course-a", name: "数学", active: true }],
      };
    return {
      response: { ok: true },
      data: { items: [], page: 0, size: 20, total: 0 },
    };
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceWorkspace kind="TEACHER" />
    </QueryClientProvider>,
  );

  const row = await screen.findByRole("row", { name: /教师甲/ });
  await user.click(within(row).getByRole("checkbox"));
  await user.click(
    screen.getByRole("button", { name: "批量增减可授课程（1）" }),
  );
  await screen.findByText(
    "已选择 1 名教师。每位教师逐项保存；部分失败可原样续办。",
  );
  expect(
    get.mock.calls.some(([path]) => String(path).endsWith("/teacher-courses")),
  ).toBe(true);
});

it("教师目录单选后可打开跨校共享维护", async () => {
  vi.clearAllMocks();
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/capabilities"))
      return {
        response: { ok: true },
        data: {
          readableSchoolIds: ["school-a"],
          editableSchoolIds: ["school-a"],
        },
      };
    if (path.endsWith("/options"))
      return {
        response: { ok: true },
        data: [{ id: "school-a", name: "学校甲" }],
      };
    if (path.endsWith("/resources/{kind}"))
      return {
        response: { ok: true },
        data: {
          items: [
            {
              id: "teacher-a",
              schoolId: "school-a",
              kind: "TEACHER",
              name: "教师甲",
              version: 2,
              active: true,
            },
          ],
          page: 0,
          size: 20,
          total: 1,
        },
      };
    if (path.endsWith("/teachers/shares/targets"))
      return {
        response: { ok: true },
        data: [{ id: "school-b", name: "学校乙", active: true }],
      };
    if (path.endsWith("/teachers/{id}/shares"))
      return {
        response: { ok: true },
        data: {
          teacherId: "teacher-a",
          ownerSchoolId: "school-a",
          schools: [],
        },
      };
    return {
      response: { ok: true },
      data: { items: [], page: 0, size: 20, total: 0 },
    };
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceWorkspace kind="TEACHER" />
    </QueryClientProvider>,
  );

  const row = await screen.findByRole("row", { name: /教师甲/ });
  await user.click(within(row).getByRole("checkbox"));
  await user.click(screen.getByRole("button", { name: "跨校共享（1）" }));

  expect(await screen.findByText("跨校共享教师")).toBeTruthy();
  expect(await screen.findByText("教师甲")).toBeTruthy();
  expect(
    get.mock.calls.some(([path]) =>
      String(path).endsWith("/teachers/shares/targets"),
    ),
  ).toBe(true);
});
