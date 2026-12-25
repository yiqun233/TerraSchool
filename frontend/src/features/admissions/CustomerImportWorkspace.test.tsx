import { expect, it, vi } from "vitest";
import { render, screen, cleanup, fireEvent } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { CustomerImportWorkspace } from "./CustomerImportWorkspace";
const post = vi.hoisted(() => vi.fn());
vi.mock("../../shared/http", () => ({
  api: { POST: post },
  csrf: async () => ({ headerName: "X-CSRF", token: "test" }),
}));
vi.mock("../../app/session", () => ({
  useSession: () => ({
    permissions: { grantedActions: ["CUSTOMER_DUPLICATE_OVERRIDE"] },
  }),
}));
vi.mock("../../app/school", () => ({
  useSchoolId: () => ["s1", vi.fn(), true],
}));
vi.mock("./customerSchools", () => ({
  useCustomerSchools: () => ({ schools: [{ id: "s1" }] }),
}));
vi.mock("../../shared/ids", () => ({ newRequestId: () => "request" }));
it("只为校内已有号码申请，文件内重复跳过，待审批行不计入建档", async () => {
  const user = userEvent.setup();
  const rows = [
    { rowNo: 1, outcome: "DUPLICATE", errorCode: "DUPLICATE_EXISTING" },
    { rowNo: 2, outcome: "CREATABLE" },
    { rowNo: 3, outcome: "DUPLICATE", errorCode: "DUPLICATE_IN_FILE" },
  ];
  post
    .mockResolvedValueOnce({ response: { ok: true }, data: { rows } })
    .mockResolvedValueOnce({
      response: { ok: true },
      data: {
        id: "b1",
        fileName: "客户.csv",
        duplicateRows: 2,
        createdRows: 1,
        rows: [{ ...rows[0], message: "待主管审批" }],
      },
    });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <CustomerImportWorkspace onUnauthorized={vi.fn()} />
    </QueryClientProvider>,
  );
  fireEvent.change(screen.getByLabelText("选择客户 CSV 文件"), {
    target: {
      files: [
        {
          name: "客户.csv",
          text: async () => "甲,13800000001\n乙,13800000002\n丙,13800000002",
        },
      ],
    },
  });
  await user.click(await screen.findByText(/预览（3 行）/));
  await user.click(screen.getByRole("switch"));
  await screen.findByText("申请审批");
  screen.getByText("重复跳过");
  await user.click(screen.getByText("确认导入"));
  expect(post).toHaveBeenCalledTimes(1);
  fireEvent.change(screen.getByLabelText("重复客户例外原因"), {
    target: { value: "亲属共用号码" },
  });
  await user.click(screen.getByText("确认导入"));
  await screen.findByText("待主管审批");
  expect(post.mock.calls[1][1].body).toMatchObject({
    allowDuplicate: true,
    duplicateReason: "亲属共用号码",
  });
  cleanup();
});
