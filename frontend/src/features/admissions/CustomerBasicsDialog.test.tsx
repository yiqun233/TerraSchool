import { expect, it, vi } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { CustomerBasicsDialog } from "./CustomerBasicsDialog";
const put = vi.hoisted(() => vi.fn());
vi.mock("../../shared/http", () => ({
  api: { PUT: put },
  csrf: async () => ({ headerName: "X-CSRF", token: "ok" }),
}));
vi.mock("../../shared/ids", () => ({ newRequestId: () => "request-1" }));
it("仅改姓名不回传掩码；结果不明时锁定输入并原样重试", async () => {
  put
    .mockRejectedValueOnce(new Error())
    .mockResolvedValueOnce({ response: { ok: true } });
  const saved = vi.fn();
  render(
    <CustomerBasicsDialog
      customer={{ id: "c1", name: "原名", maskedPhone: "****1234", version: 0 }}
      onClose={vi.fn()}
      onSaved={saved}
      onUnauthorized={vi.fn()}
    />,
  );
  fireEvent.change(screen.getByLabelText("客户姓名"), {
    target: { value: "新姓名" },
  });
  fireEvent.click(screen.getByText("保存资料"));
  const retry = await screen.findByText("重试保存");
  expect(screen.getByLabelText("新联系电话").hasAttribute("disabled")).toBe(
    true,
  );
  expect(put.mock.calls[0][1].body.phone).toBeUndefined();
  fireEvent.click(retry);
  await waitFor(() => expect(saved).toHaveBeenCalledTimes(1));
  expect(put.mock.calls[1][1].body).toEqual(put.mock.calls[0][1].body);
});
