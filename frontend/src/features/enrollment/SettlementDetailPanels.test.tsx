import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { SettlementDetailPanels } from "./SettlementDetailPanels";
vi.mock("../../shared/http", () => ({
  csrf: async () => ({ headerName: "X-CSRF", token: "token" }),
}));

it("纠错申请绑定课程和金额，执行携带返回的审批编号", async () => {
  const sent: { path: string; body: unknown }[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (path: string, init?: RequestInit) => {
      if (init?.method === "POST")
        sent.push({ path, body: JSON.parse(String(init.body)) });
      return Response.json(init?.method === "POST" ? { id: "approval-1" } : []);
    }),
  );
  try {
    const user = userEvent.setup();
    render(
      <QueryClientProvider client={new QueryClient()}>
        <SettlementDetailPanels
          enrollmentId="enrollment-1"
          canCorrectPrice
          version={3}
          courses={[
            {
              curriculumId: "course-1",
              curriculumName: "英语",
              amount: "1000.00",
            },
          ]}
        />
      </QueryClientProvider>,
    );
    await user.click(screen.getByText("更正原售价"));
    await user.click(await screen.findByRole("combobox", { name: "课程" }));
    await user.click(await screen.findByText("英语（原价 1000.00）"));
    await user.type(screen.getByLabelText("更正后原价"), "900");
    await user.type(screen.getByLabelText(/更正后优惠/), "20");
    await user.type(screen.getByLabelText("纠错原因"), "合同");
    await user.click(screen.getByText("申请纠错审批"));
    await screen.findByDisplayValue("approval-1");
    expect(sent[0]).toMatchObject({
      path: "/api/approval/requests",
      body: {
        action: "ENROLLMENT_REDUCTION",
        amount: "120.00",
        correction: {
          curriculumId: "course-1",
          correctedAmount: "900",
          correctedDiscount: "20",
        },
      },
    });
    await user.click(screen.getByRole("button", { name: /提\s*交/ }));
    await waitFor(() =>
      expect(sent[1]).toMatchObject({
        path: "/api/enrollment/enrollments/enrollment-1/price-corrections",
        body: { approvalId: "approval-1", expectedVersion: 3, reason: "合同" },
      }),
    );
  } finally {
    vi.unstubAllGlobals();
  }
}, 40000);
