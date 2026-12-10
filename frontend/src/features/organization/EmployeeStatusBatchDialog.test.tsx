import { beforeEach, expect, it, vi } from "vitest";
import { fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { EmployeeStatusBatchDialog } from "./EmployeeStatusBatchDialog";
import type { components } from "../../shared/generated/api";

const { post, csrf, requestId } = vi.hoisted(() => ({
  post: vi.fn(),
  csrf: vi.fn(),
  requestId: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { POST: post }, csrf }));
vi.mock("../../shared/ids", () => ({ newRequestId: requestId }));

type Employee = components["schemas"]["ResourceView"];
type Preview = components["schemas"]["EmployeeStatusBatchPreview"];
type Result = components["schemas"]["EmployeeStatusBatchResult"];
const response = <T,>(data: T, status = 200) => ({
  data,
  response: {
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(),
  },
});

const blockedByAccount = {
  category: "ACCOUNT_ACTIVE",
  code: "ACCOUNT_MUST_BE_DISABLED",
  module: "账号",
  summary: "请先停用关联账号",
  count: 1,
  direction: "前往账号管理处理",
};
const employees: Employee[] = [
  {
    id: "employee-a",
    name: "张三",
    schoolId: "school-a",
    active: true,
    version: 3,
  },
  {
    id: "employee-b",
    name: "李四",
    schoolId: "school-a",
    active: true,
    version: 5,
  },
];

function setup(scope = employees) {
  const onClose = vi.fn();
  const onSaved = vi.fn();
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  render(
    <QueryClientProvider client={client}>
      <EmployeeStatusBatchDialog
        open
        employees={scope}
        onClose={onClose}
        onSaved={onSaved}
      />
    </QueryClientProvider>,
  );
  return { onClose, onSaved };
}

beforeEach(() => {
  vi.clearAllMocks();
  requestId.mockReturnValue("status-request-a");
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test-token" });
});

it("逐人展示停用阻断，成功项先提交，原样重试只续办失败项", async () => {
  const user = userEvent.setup();
  const preview: Preview = {
    scopeCount: 2,
    eligible: 1,
    blocked: 1,
    items: [
      {
        employeeId: "employee-a",
        expectedVersion: 3,
        currentVersion: 3,
        currentActive: true,
        eligible: false,
        code: "EMPLOYEE_DEACTIVATION_BLOCKED",
        blockers: [blockedByAccount],
      },
      {
        employeeId: "employee-b",
        expectedVersion: 5,
        currentVersion: 5,
        currentActive: true,
        eligible: true,
        blockers: [],
      },
    ],
  };
  const first: Result = {
    scopeCount: 2,
    succeeded: 1,
    failed: 1,
    items: [
      {
        employeeId: "employee-a",
        ok: false,
        code: "EMPLOYEE_DEACTIVATION_BLOCKED",
        blockers: [blockedByAccount],
      },
      {
        employeeId: "employee-b",
        ok: true,
        active: false,
        version: 6,
        terminationDate: "2026-06-30",
      },
    ],
  };
  const second: Result = {
    scopeCount: 2,
    succeeded: 2,
    failed: 0,
    items: [
      {
        employeeId: "employee-a",
        ok: true,
        active: false,
        version: 4,
        terminationDate: "2026-06-30",
      },
      first.items![1],
    ],
  };
  post.mockImplementation((path: string) => {
    if (path.endsWith("/batch-status/preview"))
      return Promise.resolve(response(preview));
    if (path.endsWith("/batch-status"))
      return Promise.resolve(
        response(
          post.mock.calls.filter(([called]) => called === path).length === 1
            ? first
            : second,
        ),
      );
    return Promise.resolve(response(null, 404));
  });
  const { onSaved } = setup();

  expect(
    screen.getByText(/不会自动恢复登录账号|名下有效招生客户/),
  ).toBeTruthy();
  const date = screen.getByLabelText("统一离职日期");
  fireEvent.change(date, { target: { value: "2026-06-30" } });
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  expect(await screen.findByText(/1 人可执行，1 人需先处理/)).toBeTruthy();
  expect(screen.getByText(/请先停用关联账号/)).toBeTruthy();

  await user.click(
    screen.getByRole("button", { name: "停用可执行的 1 名员工" }),
  );
  expect(
    await screen.findByText(/批量结果：成功 1 人，失败 1 人/),
  ).toBeTruthy();
  expect(onSaved).toHaveBeenCalledTimes(1);
  const firstApply = post.mock.calls.find(([path]) =>
    (path as string).endsWith("/batch-status"),
  )?.[1].body;
  expect(firstApply).toMatchObject({
    requestId: "status-request-a",
    schoolId: "school-a",
    targetActive: false,
    effectiveDate: "2026-06-30",
    expectedCount: 2,
    employees: [
      { employeeId: "employee-a", expectedVersion: 3 },
      { employeeId: "employee-b", expectedVersion: 5 },
    ],
  });

  await user.click(
    screen.getByRole("button", { name: "重试相同请求（只续办失败项）" }),
  );
  expect(
    await screen.findByText(/批量结果：成功 2 人，失败 0 人/),
  ).toBeTruthy();
  const applyCalls = post.mock.calls.filter(([path]) =>
    (path as string).endsWith("/batch-status"),
  );
  expect(applyCalls).toHaveLength(2);
  expect(applyCalls[1][1].body).toEqual(firstApply);
  expect(onSaved).toHaveBeenCalledTimes(2);
});

it("复聘日期不晚于上次离职时阻断，修正后重新预览且不自动恢复账号", async () => {
  const user = userEvent.setup();
  const inactive: Employee[] = [
    {
      id: "employee-r",
      name: "王五",
      schoolId: "school-a",
      active: false,
      version: 7,
      hireDate: "2026-01-01",
      terminationDate: "2026-06-30",
    },
  ];
  let previewCount = 0;
  post.mockImplementation((path: string) => {
    if (path.endsWith("/batch-status/preview")) {
      previewCount += 1;
      const preview: Preview = {
        scopeCount: 1,
        eligible: previewCount === 1 ? 0 : 1,
        blocked: previewCount === 1 ? 1 : 0,
        items: [
          {
            employeeId: "employee-r",
            expectedVersion: 7,
            currentVersion: 7,
            currentActive: false,
            eligible: previewCount !== 1,
            code: previewCount === 1 ? "EMPLOYMENT_DATE_INVALID" : undefined,
            blockers: [],
          },
        ],
      };
      return Promise.resolve(response(preview));
    }
    if (path.endsWith("/batch-status")) {
      const result: Result = {
        scopeCount: 1,
        succeeded: 1,
        failed: 0,
        items: [
          {
            employeeId: "employee-r",
            ok: true,
            active: true,
            version: 8,
            hireDate: "2026-07-01",
          },
        ],
      };
      return Promise.resolve(response(result));
    }
    return Promise.resolve(response(null, 404));
  });
  const { onSaved } = setup(inactive);
  expect(screen.getByText(/不会自动恢复登录账号、教师状态或权限/)).toBeTruthy();
  const date = screen.getByLabelText("统一复聘日期");
  fireEvent.change(date, { target: { value: "2026-06-30" } });
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  expect(
    await screen.findByText("生效日期与该员工最近的任职日期不符。"),
  ).toBeTruthy();
  expect(
    (
      screen.getByRole("button", {
        name: "启用可执行的 0 名员工",
      }) as HTMLButtonElement
    ).disabled,
  ).toBe(true);

  fireEvent.change(date, { target: { value: "2026-07-01" } });
  await user.click(screen.getByRole("button", { name: "预览影响" }));
  expect(await screen.findByText(/1 人可执行，0 人需先处理/)).toBeTruthy();
  await user.click(
    screen.getByRole("button", { name: "启用可执行的 1 名员工" }),
  );
  expect(
    await screen.findByText(/批量结果：成功 1 人，失败 0 人/),
  ).toBeTruthy();
  expect(onSaved).toHaveBeenCalledTimes(1);
  expect(post.mock.calls.at(-1)?.[1].body).toMatchObject({
    targetActive: true,
    effectiveDate: "2026-07-01",
  });
});
