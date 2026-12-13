import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ResourceForm } from "./ResourceWorkspace";

const { get, post, csrfMock } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrfMock: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf: csrfMock,
}));

// 资源表单要读会话权限（教务读取范围），这里按统一约定替换会话模块。
const session = {
  session: {
    accountId: "account-1",
    tenantId: "tenant-1",
    tenantName: "测试租户",
    login: "tester",
    displayName: "测试员",
    tenantAdmin: true,
    passwordChangeRequired: false,
  },
  permissions: { grantedActions: [] as string[] },
  permissionsLoading: false,
  onUnauthorized: vi.fn(),
  reload: vi.fn(),
};
vi.mock("../../app/session", () => ({ useSession: () => session }));

it("停用教师前预览未来课次并阻断保存，展示有教务权限的课次明细", async () => {
  vi.clearAllMocks();
  csrfMock.mockResolvedValue({ headerName: "X-XSRF-TOKEN", token: "csrf" });
  get.mockResolvedValue({ response: { ok: true }, data: [] });
  post.mockImplementation(async (path: string) => {
    if (path.endsWith("/lifecycle/preview"))
      return {
        response: { ok: true },
        data: {
          teacherId: "teacher-a",
          schoolId: "school-a",
          version: 3,
          currentActive: true,
          targetActive: false,
          hasAffectedLessons: true,
          affectedLessonCount: 1,
          detailsVisible: true,
          truncated: false,
          lessons: [
            {
              lessonId: "lesson-a",
              teacherId: "teacher-a",
              teacherName: "教师甲",
              classId: "class-a",
              className: "七年级一班",
              curriculumId: "course-a",
              curriculumName: "数学",
              lessonDate: "2026-12-16",
              startsAt: "09:00",
              endsAt: "10:00",
              status: "DRAFT",
              version: 1,
            },
          ],
        },
      };
    return { response: { ok: true }, data: {} };
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <ResourceForm
        kind="TEACHER"
        selected={
          {
            id: "teacher-a",
            schoolId: "school-a",
            schoolName: "学校甲",
            kind: "TEACHER",
            name: "教师甲",
            active: true,
            version: 3,
            type: "FULL_TIME",
            code: "T-01",
          } as never
        }
        onBusy={vi.fn()}
        onLocked={vi.fn()}
        onSaved={vi.fn()}
        onCancel={vi.fn()}
      />
    </QueryClientProvider>,
  );

  await waitFor(() =>
    expect(screen.getByRole("switch")).toHaveProperty("disabled", false),
  );
  await user.click(screen.getByRole("switch"));
  await user.click(screen.getByRole("button", { name: /保\s*存/ }));

  expect(
    await screen.findByText(
      "2026-12-16 09:00–10:00 · 七年级一班 · 数学 · DRAFT",
    ),
  ).toBeTruthy();
  expect(post).toHaveBeenCalledWith(
    "/api/organization/teachers/{id}/lifecycle/preview",
    expect.objectContaining({
      params: { path: { id: "teacher-a" } },
      body: { expectedVersion: 3, targetActive: false },
    }),
  );
  expect(
    post.mock.calls.some(
      ([path]) => path === "/api/organization/resources/{kind}/{id}/update",
    ),
  ).toBe(false);
});
