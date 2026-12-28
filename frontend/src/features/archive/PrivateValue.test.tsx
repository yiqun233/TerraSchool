import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, it, vi } from "vitest";
import { PrivateValue } from "./PrivateValue";

const post = vi.hoisted(() => vi.fn());
vi.mock("../../shared/http", () => ({
  api: { POST: post },
  csrf: async () => ({ headerName: "X-CSRF-TOKEN", token: "test" }),
}));
vi.mock("../../app/session", () => ({
  usePageActions: () => ["STUDENT_SENSITIVE_COPY"],
}));
it("逐项查看，变更联系人和收回字段授权后重新遮蔽", async () => {
  post.mockResolvedValueOnce({
    response: { ok: true },
    data: { value: "13800000001" },
  });
  const phone = (value: string, masked = false) => (
    <PrivateValue
      studentId="id"
      fieldKey="CONTACT_PHONE"
      bindingId="b"
      label="家长电话"
      value={value}
      masked={masked}
    />
  );
  const view = render(phone("13800000001"));
  expect(screen.queryByText("13800000001")).toBeNull();
  await userEvent.click(screen.getByText("查看家长电话"));
  expect(await screen.findByText("13800000001")).toBeTruthy();
  post.mockResolvedValueOnce({ response: { ok: false, status: 403 } });
  await userEvent.click(screen.getByText("复制家长电话"));
  await screen.findByText(/未复制/);
  expect(screen.queryByText("13800000001")).toBeNull();
  expect(post.mock.calls[1][1].body).toMatchObject({
    operation: "COPY",
    fieldKey: "CONTACT_PHONE",
    bindingId: "b",
  });
  view.rerender(phone("13800000002"));
  expect(screen.queryByText("13800000002")).toBeNull();
  view.rerender(phone("138****0002", true));
  expect(screen.getByText("138****0002")).toBeTruthy();
  expect(screen.queryByRole("button")).toBeNull();
});
