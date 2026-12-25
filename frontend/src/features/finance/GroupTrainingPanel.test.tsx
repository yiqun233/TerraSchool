import { it, expect, vi } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { GroupTrainingPanel } from "./GroupTrainingPanel";
const { read, post, classes } = vi.hoisted(() => ({
  read: vi.fn(),
  post: vi.fn(),
  classes: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: classes },
  SessionExpired: class extends Error {},
}));
vi.mock("./financeReportApi", () => ({
  getJson: read,
  postJson: post,
  requestId: () => "request",
}));
it("财务重算要展示已消保留金额，并提交本次预览凭据", async () => {
  classes.mockResolvedValue({
    data: [{ id: "room", name: "团培班", groupTraining: true }],
    response: { ok: true },
  });
  read.mockImplementation(async (path: string) =>
    path.endsWith("/group-payments")
      ? [
          {
            id: "pay",
            classId: "room",
            status: "CONFIRMED",
            payerName: "单位",
            memberCount: 1,
            allocations: [{ method: "HEADCOUNT" }],
          },
        ]
      : {
          previewToken: "reviewed",
          members: [
            {
              enrollmentId: "member",
              studentName: "原学员",
              lockedAmount: "1600.00",
              currentAmount: "4000.00",
              nextAmount: "1600.00",
              left: true,
            },
          ],
        },
  );
  post.mockResolvedValue({});
  render(
    <QueryClientProvider client={new QueryClient()}>
      <GroupTrainingPanel
        schoolId="school"
        canMaintain
        onUnauthorized={vi.fn()}
      />
    </QueryClientProvider>,
  );
  fireEvent.click(await screen.findByText("重算分摊"));
  expect(await screen.findByText("已消保留", { selector: "th" })).toBeTruthy();
  await screen.findByText(/原学员/);
  fireEvent.click(screen.getByText("确认重算"));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/enrollment/group-payments/pay/reallocate",
      expect.objectContaining({
        previewToken: "reviewed",
        allocationMethod: "HEADCOUNT",
      }),
    ),
  );
});

it("团培混合退款按核定来源提交审批，不直接付款", async () => {
  classes.mockResolvedValue({
    data: [{ id: "room", name: "团培班", groupTraining: true }],
    response: { ok: true },
  });
  read.mockImplementation(async (path: string) =>
    path.endsWith("/group-payments")
      ? [
          {
            id: "pay",
            classId: "room",
            status: "CONFIRMED",
            payerName: "单位",
            memberCount: 1,
            allocations: [
              {
                id: "a",
                enrollmentId: "member",
                studentName: "学员甲",
                method: "HEADCOUNT",
                amount: "4000",
              },
            ],
          },
        ]
      : [
          {
            paymentId: "a",
            payerName: "单位",
            available: "1600",
            maximum: "1600",
            proposed: "1600.00",
            paid: "0",
            frozen: "0",
          },
          {
            paymentId: "b",
            payerName: "个人",
            receiptId: "original",
            available: "400",
            maximum: "400",
            proposed: "400.00",
            paid: "0",
            frozen: "0",
          },
        ],
  );
  post.mockResolvedValue({ id: "approval-123" });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <GroupTrainingPanel
        schoolId="school"
        canMaintain={false}
        canApply
        onUnauthorized={vi.fn()}
      />
    </QueryClientProvider>,
  );
  fireEvent.click(await screen.findByText("分摊明细"));
  fireEvent.change(await screen.findByLabelText("拟退金额"), {
    target: { value: "2000" },
  });
  fireEvent.click(screen.getByText("预览退款来源"));
  fireEvent.change(await screen.findByLabelText("团培退款原因"), {
    target: { value: "合同解除" },
  });
  fireEvent.click(screen.getByText("提交原路退款审批"));
  await screen.findByText(/approval-123/);
  expect(post).toHaveBeenCalledWith(
    "/api/approval/requests",
    expect.objectContaining({
      action: "CASH_REFUND",
      enrollmentId: "member",
      amount: "2000",
      refundSources: [
        { groupPaymentId: "a", amount: "1600.00" },
        { groupPaymentId: "b", receiptId: "original", amount: "400.00" },
      ],
    }),
  );
});
