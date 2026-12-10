import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { TeacherShareDialog } from "./TeacherShareDialog";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf,
}));

function renderDialog() {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <TeacherShareDialog
        open
        teacher={{
          id: "teacher-a",
          schoolId: "school-a",
          version: 3,
          name: "林老师",
          active: true,
        }}
        onClose={vi.fn()}
        onSaved={vi.fn()}
      />
    </QueryClientProvider>,
  );
}

it("撤销共享前显示未来课次阻断且不能确认", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "csrf" });
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/shares/targets"))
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
          schools: [{ id: "school-b", name: "学校乙", version: 1 }],
        },
      };
    if (path.endsWith("/share-courses"))
      return {
        response: { ok: true },
        data: {
          teacherId: "teacher-a",
          targetSchoolId: "school-b",
          shareVersion: 1,
          courseCheck: true,
          curriculumIds: [],
          options: [],
        },
      };
    if (path.endsWith("/shares/preview"))
      return {
        response: { ok: true },
        data: {
          teacherId: "teacher-a",
          ownerSchoolId: "school-a",
          targetSchoolId: "school-b",
          shared: true,
          teacherVersion: 3,
          blockers: [
            { code: "FUTURE_LESSONS", summary: "目标校仍有未来课次", count: 2 },
          ],
        },
      };
    return { response: { ok: true }, data: {} };
  });

  const user = userEvent.setup();
  renderDialog();
  await user.click(await screen.findByLabelText("目标学校"));
  const firstTarget = await screen.findAllByText("学校乙");
  await user.click(firstTarget.at(-1)!);
  await user.click(screen.getByRole("button", { name: "检查影响" }));

  expect(await screen.findByText(/目标校仍有未来课次（2）/)).toBeTruthy();
  expect(screen.getByRole("button", { name: "确认撤销共享" })).toHaveProperty(
    "disabled",
    true,
  );
  expect(post).not.toHaveBeenCalled();
});

it("添加共享前检查目标学校并用 CSRF 提交", async () => {
  vi.clearAllMocks();
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "csrf" });
  let shared = false;
  get.mockImplementation(async (path: string) => {
    if (path.endsWith("/shares/targets"))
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
          schools: shared
            ? [{ id: "school-b", name: "学校乙", version: 0 }]
            : [],
        },
      };
    if (path.endsWith("/shares/preview"))
      return {
        response: { ok: true },
        data: {
          teacherId: "teacher-a",
          ownerSchoolId: "school-a",
          targetSchoolId: "school-b",
          shared: false,
          teacherVersion: 3,
          blockers: [],
        },
      };
    if (path.endsWith("/share-courses"))
      return {
        response: { ok: true },
        data: {
          teacherId: "teacher-a",
          targetSchoolId: "school-b",
          shareVersion: 0,
          courseCheck: false,
          curriculumIds: [],
          options: [],
        },
      };
    return { response: { ok: true }, data: {} };
  });
  post.mockImplementation(
    async (
      _path: string,
      options: { headers: Record<string, string>; body: { operation: string } },
    ) => {
      shared = true;
      expect(options.headers["X-CSRF-TOKEN"]).toBe("csrf");
      expect(options.body.operation).toBe("SHARE");
      return { response: { ok: true }, data: {} };
    },
  );

  const user = userEvent.setup();
  renderDialog();
  await user.click(await screen.findByLabelText("目标学校"));
  await user.click(await screen.findByText("学校乙"));
  await user.click(screen.getByRole("button", { name: "检查影响" }));
  await user.click(await screen.findByRole("button", { name: "确认共享" }));

  await waitFor(() => expect(post).toHaveBeenCalledOnce());
  expect(csrf).toHaveBeenCalledOnce();
});
