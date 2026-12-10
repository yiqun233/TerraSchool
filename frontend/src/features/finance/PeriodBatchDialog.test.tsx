import { expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { PeriodBatchDialog } from "./PeriodBatchDialog";

const { post, csrf } = vi.hoisted(() => ({ post: vi.fn(), csrf: vi.fn() }));
vi.mock("../../shared/http", () => ({ api: { POST: post }, csrf }));

it("先逐校逐月预览，再显示批量锁月的独立结果", async () => {
  post.mockImplementation(async (path: string) => {
    if (path === "/api/finance/periods/batch-preview")
      return {
        response: { ok: true, status: 200 },
        data: [
          {
            period: {
              schoolId: "school-1",
              period: "2031-04",
              status: "OPEN",
              version: 0,
            },
            pendingWork: [
              {
                code: "UNSETTLED_LESSONS",
                label: "尚未关课的课次",
                count: 2,
              },
            ],
          },
        ],
      };
    if (path === "/api/finance/periods/batch-lock")
      return {
        response: { ok: true, status: 200 },
        data: {
          succeeded: 1,
          failed: 0,
          items: [
            {
              schoolId: "school-1",
              period: "2031-04",
              success: true,
              result: { status: "LOCKED" },
            },
          ],
        },
      };
    throw new Error(`unexpected path ${path}`);
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  const onDone = vi.fn();
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  render(
    <PeriodBatchDialog
      schools={
        [
          { id: "school-1", name: "甲校", canLock: true, canUnlock: true },
        ] as never
      }
      initialSchoolId="school-1"
      onUnauthorized={vi.fn()}
      onClose={vi.fn()}
      onDone={onDone}
    />,
  );

  fireEvent.change(screen.getByLabelText("批量处理年份"), {
    target: { value: "2031" },
  });
  await user.click(screen.getByLabelText("批量处理月份"));
  await user.click(await screen.findByText("2031-04"));
  await user.click(screen.getByRole("button", { name: "生成预览" }));
  expect(await screen.findByText("尚未关课的课次 2 项")).toBeTruthy();
  await user.type(screen.getByLabelText("批量操作原因"), "月末结账");
  await user.click(screen.getByRole("button", { name: "确认批量锁定" }));

  await waitFor(() => expect(onDone).toHaveBeenCalledTimes(1));
  expect(screen.getByText("已完成 1 项，失败 0 项")).toBeTruthy();
  expect(screen.getByText("已完成")).toBeTruthy();
  expect(post.mock.calls[0][1].body).toEqual({
    schoolIds: ["school-1"],
    periods: ["2031-04"],
  });
  expect(post.mock.calls[1][1].body).toMatchObject({
    reason: "月末结账",
    items: [{ schoolId: "school-1", period: "2031-04", expectedVersion: 0 }],
  });
});
