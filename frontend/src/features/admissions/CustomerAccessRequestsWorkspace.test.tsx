import { it, expect, vi } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { QueryClientProvider, QueryClient } from "@tanstack/react-query";
import { CustomerAccessRequestsWorkspace } from "./CustomerAccessRequestsWorkspace";
const { post, get } = vi.hoisted(() => ({ post: vi.fn(), get: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf: async () => ({ headerName: "X-CSRF", token: "test" }),
}));
vi.mock("../../app/session", () => ({
  useSession: () => ({ session: { accountId: "lead" } }),
}));
vi.mock("../../app/school", () => ({
  useSchoolId: () => ["s", vi.fn(), true],
}));
vi.mock("./customerSchools", () => ({
  useCustomerSchools: () => ({ schools: [{ id: "s" }] }),
}));
it("公转私返回大写 TRANSFER 时使用对应的审批、撤回接口并显示目标负责人", async () => {
  get.mockResolvedValue({
    response: { ok: true },
    data: {
      items: ["advisor", "lead"].map((applicantId) => ({
        id: applicantId,
        kind: "TRANSFER",
        status: "PENDING",
        applicantId,
        targetOwnerName: "顾问" + applicantId,
        version: 3,
      })),
    },
  });
  post.mockResolvedValue({ response: { ok: true } });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <CustomerAccessRequestsWorkspace onUnauthorized={vi.fn()} />
    </QueryClientProvider>,
  );
  await screen.findByText("顾问advisor");
  fireEvent.click(screen.getByRole("button", { name: /撤\s*回/ }));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/admissions/customers/transfer-requests/{id}/withdraw",
      expect.objectContaining({ params: { path: { id: "lead" } } }),
    ),
  );
  fireEvent.click(screen.getAllByRole("button", { name: /批\s*准/ })[0]);
  fireEvent.click(await screen.findByText("确认批准"));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/admissions/customers/transfer-requests/{id}/decision",
      expect.objectContaining({ params: { path: { id: "advisor" } } }),
    ),
  );
});
