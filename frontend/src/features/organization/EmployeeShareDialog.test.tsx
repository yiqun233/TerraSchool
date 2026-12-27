import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import type { components } from "../../shared/generated/api";
import { EmployeeShareDialog } from "./EmployeeShareDialog";

const { get, post } = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf: async () => ({ headerName: "X-CSRF-TOKEN", token: "test-token" }),
}));

const employee: components["schemas"]["ResourceView"] = {
  id: "employee-a",
  schoolId: "school-a",
  kind: "EMPLOYEE",
  name: "共享员工甲",
  version: 3,
  active: true,
};

function renderDialog() {
  const onClose = vi.fn();
  const onSaved = vi.fn();
  render(
    <QueryClientProvider
      client={
        new QueryClient({
          defaultOptions: {
            queries: { retry: false },
            mutations: { retry: false },
          },
        })
      }
    >
      <EmployeeShareDialog
        open
        employees={[employee]}
        onClose={onClose}
        onSaved={onSaved}
      />
    </QueryClientProvider>,
  );
  return { onClose, onSaved };
}

afterEach(() => vi.clearAllMocks());

it("撤销前展示目标校交接计数并阻断确认", async () => {
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/shares/targets"))
      return {
        response: { ok: true },
        data: [{ id: "school-b", name: "乙校", active: true }],
      };
    if (path.endsWith("/shares"))
      return {
        response: { ok: true },
        data: {
          employeeId: employee.id,
          ownerSchoolId: "school-a",
          schools: [{ id: "school-b", name: "乙校" }],
        },
      };
    throw new Error(`未预期的 GET: ${path}`);
  });
  post.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: {
      employees: [
        {
          employeeId: employee.id,
          employeeName: employee.name,
          version: employee.version,
          alreadyShared: true,
          blockers: [
            {
              module: "ADMISSIONS",
              code: "EMPLOYEE_SHARE_HANDOVER_REQUIRED",
              summary: "招生仍有负责客户，需先完成交接",
              count: 2,
            },
          ],
        },
      ],
    },
  });
  const user = userEvent.setup();
  renderDialog();

  await user.click(await screen.findByLabelText("目标学校"));
  await user.click(
    await screen.findByText("乙校", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(screen.getByLabelText("共享操作"));
  await user.click(
    await screen.findByText("撤销共享", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(screen.getByRole("button", { name: "检查影响" }));

  expect(
    await screen.findByText("招生仍有负责客户，需先完成交接"),
  ).toBeTruthy();
  expect(screen.getByText("2", { selector: "td" })).toBeTruthy();
  expect(
    (screen.getByRole("button", { name: "确认撤销共享" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
  expect(post).toHaveBeenCalledWith(
    "/api/organization/employees/shares/preview",
    expect.objectContaining({
      body: {
        targetSchoolId: "school-b",
        employees: [
          { employeeId: employee.id, expectedVersion: employee.version },
        ],
      },
    }),
  );
});

it("共享经检查确认后原请求号批量提交并刷新父视图", async () => {
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/shares/targets"))
      return {
        response: { ok: true },
        data: [{ id: "school-b", name: "乙校", active: true }],
      };
    if (path.endsWith("/shares"))
      return {
        response: { ok: true },
        data: {
          employeeId: employee.id,
          ownerSchoolId: "school-a",
          schools: [],
        },
      };
    throw new Error(`未预期的 GET: ${path}`);
  });
  post.mockImplementation(async (path: string) =>
    path.endsWith("/preview")
      ? {
          response: { ok: true, status: 200 },
          data: {
            employees: [
              {
                employeeId: employee.id,
                employeeName: employee.name,
                version: employee.version,
                alreadyShared: false,
                blockers: [],
              },
            ],
          },
        }
      : {
          response: { ok: true, status: 200 },
          data: {
            sourceSchoolId: "school-a",
            targetSchoolId: "school-b",
            operation: "SHARE",
            succeeded: 1,
            employeeIds: [employee.id],
          },
        },
  );
  const user = userEvent.setup();
  const { onSaved } = renderDialog();

  await user.click(await screen.findByLabelText("目标学校"));
  await user.click(
    await screen.findByText("乙校", {
      selector: ".ant-select-item-option-content",
    }),
  );
  await user.click(screen.getByRole("button", { name: "检查影响" }));
  await screen.findByRole("button", { name: "确认添加共享" });
  await user.click(screen.getByRole("button", { name: "确认添加共享" }));

  await waitFor(() => expect(onSaved).toHaveBeenCalledOnce());
  expect(post.mock.calls.map(([, options]) => options.headers)).toEqual([
    { "X-CSRF-TOKEN": "test-token" },
    { "X-CSRF-TOKEN": "test-token" },
  ]);
  const batch = post.mock.calls.find(([path]) =>
    String(path).endsWith("/batch"),
  );
  expect(batch?.[1].body).toMatchObject({
    targetSchoolId: "school-b",
    operation: "SHARE",
    expectedCount: 1,
    employees: [{ employeeId: employee.id, expectedVersion: employee.version }],
  });
  expect(batch?.[1].body.requestId).toEqual(expect.any(String));
});
