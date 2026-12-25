import { it, expect, vi } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { TransferPlans } from "./TransferPlans";
const { post, get } = vi.hoisted(() => ({ post: vi.fn(), get: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { POST: post, GET: get },
  csrf: async () => ({ headerName: "X-CSRF", token: "token" }),
}));
it("预约只提交计划并携带原班、日期和请求身份", async () => {
  post.mockResolvedValue({ response: { ok: true } });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <TransferPlans
        schoolId="s"
        source={{ classId: "a", to: "b", id: "enrollment" }}
      />
    </QueryClientProvider>,
  );
  fireEvent.click(screen.getByText("预约或权益转班"));
  fireEvent.change(await screen.findByLabelText("生效日期"), {
    target: { value: "2030-03-01" },
  });
  fireEvent.change(screen.getByLabelText("原因"), {
    target: { value: "申请调整" },
  });
  fireEvent.click(screen.getByText("提交计划"));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/teaching/enrollments/{id}/transfer-plans",
      expect.objectContaining({
        body: expect.objectContaining({
          strategy: "MOVE",
          effectiveOn: "2030-03-01",
          transfer: expect.objectContaining({
            requestId: expect.any(String),
            expectedFromClassId: "a",
            toClassId: "b",
          }),
        }),
      }),
    ),
  );
});
it("财务只看到复核与对账，不显示执行转班", async () => {
  get.mockResolvedValue({
    data: [
      { id: "one", state: "REVIEW", debt: 120, paidCredit: 80 },
      { id: "two", state: "POSTED", independent: true },
    ],
  });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <TransferPlans schoolId="s" finance />
    </QueryClientProvider>,
  );
  fireEvent.click(screen.getByText("转班财务复核"));
  expect(await screen.findByText("复核通过")).toBeTruthy();
  expect(screen.getByText("确认对账")).toBeTruthy();
  expect(screen.queryByText("执行转班")).toBeNull();
  expect(screen.getByText(/原欠费 ¥120/)).toBeTruthy();
});
