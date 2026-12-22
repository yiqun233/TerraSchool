import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, it, vi } from "vitest";
import { ServiceFeeRefundDialog } from "./ServiceFeeRefundDialog";

const { post, csrf } = vi.hoisted(() => ({ post: vi.fn(), csrf: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { POST: post },
  csrf,
  SessionExpired: class extends Error {},
}));

it("退服务费时提交原项目、金额和请求标识", async () => {
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "token" });
  post.mockResolvedValue({
    response: { ok: true },
    data: { refundId: "refund" },
  });
  const saved = vi.fn();
  const user = userEvent.setup();
  render(
    <ServiceFeeRefundDialog
      enrollmentId="enrollment"
      items={[
        {
          id: "material",
          name: "材料费",
          amount: "50.00",
          refundable: "30.00",
        },
      ]}
      onCancel={vi.fn()}
      onSaved={saved}
      onUnauthorized={vi.fn()}
    />,
  );
  expect(await screen.findByText("材料费 · 可退 30.00 元")).toBeTruthy();
  await user.type(screen.getByLabelText("退费金额（元）"), "20.00");
  await user.click(screen.getByRole("button", { name: "确认退费" }));
  expect(await screen.findByText("项目退费须逐笔审批")).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
  await user.type(screen.getByLabelText("已批准的审批单编号"), "a1");
  await user.click(screen.getByRole("button", { name: "确认退费" }));
  await waitFor(() => expect(saved).toHaveBeenCalledOnce());
  expect(post).toHaveBeenCalledWith(
    "/api/funds/enrollments/{id}/refund-service-fee",
    expect.objectContaining({
      params: { path: { id: "enrollment" } },
      body: expect.objectContaining({
        itemId: "material",
        amount: "20.00",
        requestId: expect.any(String),
      }),
    }),
  );
});
