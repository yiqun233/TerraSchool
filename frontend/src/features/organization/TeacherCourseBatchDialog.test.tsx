import { beforeEach, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { TeacherCourseBatchDialog } from "./TeacherCourseBatchDialog";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

const teachers = [
  {
    id: "teacher-a",
    schoolId: "school-a",
    kind: "TEACHER",
    name: "教师甲",
    version: 4,
    active: true,
  },
];

function view(onSaved = vi.fn()) {
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <TeacherCourseBatchDialog
        open
        schoolId="school-a"
        teachers={teachers}
        onClose={vi.fn()}
        onSaved={onSaved}
      />
    </QueryClientProvider>,
  );
  return onSaved;
}

beforeEach(() => {
  get.mockReset();
  post.mockReset();
  csrf.mockReset();
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "csrf-token" });
  get.mockResolvedValue({
    response: { ok: true },
    data: [{ id: "course-a", name: "数学", active: true }],
  });
});

it("移除课程遇到未来课次阻断后用同一请求续办失败项", async () => {
  post
    .mockResolvedValueOnce({
      response: { ok: true },
      data: {
        scopeCount: 1,
        succeeded: 0,
        failed: 1,
        items: [
          {
            teacherId: "teacher-a",
            ok: false,
            code: "TEACHER_COURSE_HAS_FUTURE_LESSONS",
            version: null,
            curriculumIds: [],
          },
        ],
      },
    })
    .mockResolvedValueOnce({
      response: { ok: true },
      data: {
        scopeCount: 1,
        succeeded: 1,
        failed: 0,
        items: [
          {
            teacherId: "teacher-a",
            ok: true,
            code: null,
            version: 5,
            curriculumIds: [],
          },
        ],
      },
    });
  const user = userEvent.setup();
  view();
  await user.click(await screen.findByLabelText("移除可授课程"));
  await user.click(screen.getByRole("combobox"));
  await user.click(
    await screen.findByText("数学", {
      selector: ".ant-select-item-option-content",
    }),
  );
  expect(screen.getByText(/移除：数学/)).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "确认移除" }));
  await screen.findByText("仍有未来课次使用该课程，先调整课次再重试");
  await user.click(
    screen.getByRole("button", { name: "重试相同请求（只续办失败项）" }),
  );
  await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
  expect(post.mock.calls[0][0]).toBe(
    "/api/organization/schools/{id}/teacher-courses/batch",
  );
  expect(post.mock.calls[0][1]).toMatchObject({
    params: { path: { id: "school-a" } },
    body: {
      teachers: [{ teacherId: "teacher-a", expectedVersion: 4 }],
      operation: "REMOVE",
      curriculumIds: ["course-a"],
      expectedCount: 1,
    },
  });
  expect(post.mock.calls[1][1].body).toEqual(post.mock.calls[0][1].body);
});

it("拒绝跨校勾选且不发起写请求", async () => {
  render(
    <QueryClientProvider
      client={
        new QueryClient({ defaultOptions: { queries: { retry: false } } })
      }
    >
      <TeacherCourseBatchDialog
        open
        schoolId="school-a"
        teachers={[
          ...teachers,
          { ...teachers[0], id: "teacher-b", schoolId: "school-b" },
        ]}
        onClose={vi.fn()}
        onSaved={vi.fn()}
      />
    </QueryClientProvider>,
  );
  expect(
    await screen.findByText("批量增减课程只能选择同一所学校的教师。"),
  ).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
});
