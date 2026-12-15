import { it, expect, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { StudentReviewDialog } from "./StudentReviewDialog";
const { post } = vi.hoisted(() => ({ post: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { POST: post },
  csrf: async () => ({ headerName: "X-CSRF", token: "token" }),
}));
it("驳回必填原因，服务端结果未确认时锁定内容并复用同一请求", async () => {
  const user = userEvent.setup();
  const saved = vi.fn();
  post
    .mockResolvedValueOnce({ response: { status: 503, ok: false } })
    .mockResolvedValueOnce({ response: { status: 200, ok: true } });
  render(
    <StudentReviewDialog
      student={{ id: "student", name: "学员甲", reviewVersion: 3 }}
      onClose={vi.fn()}
      onReviewed={saved}
      onUnauthorized={vi.fn()}
    />,
  );
  await user.click(screen.getByText("驳回（需原因）"));
  await user.click(screen.getByText("提交审核"));
  expect(await screen.findByText("驳回必须填写原因。")).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
  const reason = screen.getByLabelText("审核意见") as HTMLTextAreaElement;
  await user.type(reason, "资料缺失");
  await user.click(screen.getByText("提交审核"));
  const retry = await screen.findByText("重试审核");
  expect(reason.disabled).toBe(true);
  expect(post.mock.calls[0][1].body).toMatchObject({
    requestId: expect.any(String),
    expectedVersion: 3,
    decision: "REJECT",
    reason: "资料缺失",
  });
  await user.click(retry);
  await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[1][1].body).toEqual(post.mock.calls[0][1].body);
});
