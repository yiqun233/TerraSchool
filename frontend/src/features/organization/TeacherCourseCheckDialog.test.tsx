import { beforeEach, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { TeacherCourseCheckDialog } from "./TeacherCourseCheckDialog";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const state = { schoolId: "school-a", enabled: false, version: 3 };
const noImpact = {
  schoolId: "school-a",
  currentEnabled: false,
  targetEnabled: false,
  version: 3,
  affectedLessonCount: 0,
  detailsVisible: true,
  truncated: false,
  lessons: [],
  impactToken: "token-off",
};
const impacted = {
  ...noImpact,
  targetEnabled: true,
  affectedLessonCount: 1,
  lessons: [
    {
      lessonId: "lesson-a",
      teacherId: "teacher-a",
      teacherName: "教师甲",
      classId: "class-a",
      className: "数学班",
      curriculumId: "course-a",
      curriculumName: "数学",
      lessonDate: "2026-12-20",
      startsAt: "09:00:00",
      endsAt: "10:00:00",
      status: "DRAFT",
      version: 0,
    },
  ],
  impactToken: "token-on",
};

function view() {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <TeacherCourseCheckDialog
        open
        schoolId="school-a"
        onClose={vi.fn()}
        onSaved={vi.fn()}
      />
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "csrf-token" });
  get.mockImplementation(
    async (
      path: string,
      options: { params?: { query?: { enabled?: boolean } } },
    ) => {
      if (path.endsWith("/teacher-course-check"))
        return { response: { ok: true }, data: state };
      if (path.endsWith("/preview"))
        return {
          response: { ok: true },
          data: options.params?.query?.enabled ? impacted : noImpact,
        };
      throw new Error(`unexpected GET ${path}`);
    },
  );
});

it("资质校验开启前读取影响并提交预览令牌", async () => {
  post.mockResolvedValue({
    response: { ok: true },
    data: { schoolId: "school-a", enabled: true, version: 4 },
  });
  const user = userEvent.setup();
  view();
  await screen.findByText(
    "关闭校验只影响之后的排课校验，不修改现有教师课程关系。",
  );
  await user.click(screen.getByRole("switch", { name: "开启教师资质校验" }));
  await screen.findByText(/开启会影响 1 个未来课次/);
  expect(
    (screen.getByRole("button", { name: "保存设置" }) as HTMLButtonElement)
      .disabled,
  ).toBe(true);
  expect(post).not.toHaveBeenCalled();
});

it("无影响时只按当前版本和预览令牌显式开启", async () => {
  get.mockImplementation(
    async (
      path: string,
      options: { params?: { query?: { enabled?: boolean } } },
    ) => {
      if (path.endsWith("/teacher-course-check"))
        return { response: { ok: true }, data: state };
      if (path.endsWith("/preview"))
        return {
          response: { ok: true },
          data: {
            ...noImpact,
            targetEnabled: options.params?.query?.enabled,
            impactToken: options.params?.query?.enabled
              ? "token-on"
              : "token-off",
          },
        };
      throw new Error(`unexpected GET ${path}`);
    },
  );
  post.mockResolvedValue({
    response: { ok: true },
    data: { schoolId: "school-a", enabled: true, version: 4 },
  });
  const user = userEvent.setup();
  view();
  await screen.findByText(
    "关闭校验只影响之后的排课校验，不修改现有教师课程关系。",
  );
  await user.click(screen.getByRole("switch", { name: "开启教师资质校验" }));
  await screen.findByText("未发现会因开启校验而失效的未来课次。");
  await waitFor(() =>
    expect(
      (screen.getByRole("button", { name: "保存设置" }) as HTMLButtonElement)
        .disabled,
    ).toBe(false),
  );
  await user.click(screen.getByRole("button", { name: "保存设置" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/schools/{id}/teacher-course-check",
  );
  expect(post.mock.calls[0][1]).toMatchObject({
    params: { path: { id: "school-a" } },
    body: { expectedVersion: 3, enabled: true, impactToken: "token-on" },
  });
});
