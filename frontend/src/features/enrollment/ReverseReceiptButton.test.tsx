import { it, expect, vi, beforeEach } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { ReverseReceiptButton } from "./EnrollmentForms";
const { get, post } = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf: async () => ({ headerName: "csrf", token: "test" }),
}));
const ok = { status: 200, ok: true };
beforeEach(() => {
  vi.clearAllMocks();
  post.mockResolvedValue({ response: ok });
});
async function open(canApprove = false) {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  render(
    <ReverseReceiptButton
      receipt={{
        id: "r1",
        method: "CASH",
        status: "CONFIRMED",
        amount: "100.00",
        occurredOn: "2026-01-01",
      }}
      canApprove={canApprove}
      onDone={vi.fn()}
      onError={vi.fn()}
      onUnauthorized={vi.fn()}
    />,
  );
  await user.click(screen.getByRole("button", { name: "现金冲正" }));
  await screen.findByLabelText("凭证编号");
  return user;
}
it("申请只保存原因与凭证，不执行冲正", async () => {
  get.mockResolvedValue({ response: ok });
  const user = await open();
  const submit = screen.getByRole("button", { name: "提交申请" });
  expect(submit.hasAttribute("disabled")).toBe(true);
  await user.type(screen.getByLabelText("凭证编号"), "p1");
  await user.type(screen.getByLabelText("冲正原因"), "重复");
  await user.click(submit);
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toMatch(/reversal-application$/);
  expect(post.mock.calls[0][1].body).toMatchObject({
    proof: "p1",
    reason: "重复",
  });
});
it("主管读取原申请且不能改写凭证", async () => {
  get.mockResolvedValue({
    response: ok,
    data: { requestId: "x", reason: "重复", proof: "p1" },
  });
  const user = await open(true);
  expect(screen.getByLabelText("凭证编号").hasAttribute("readonly")).toBe(true);
  await user.click(screen.getByRole("button", { name: "批准并冲正" }));
  await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  expect(post.mock.calls[0][0]).toMatch(/reverse$/);
  expect(post.mock.calls[0][1].body.reason).toBe("重复");
});
