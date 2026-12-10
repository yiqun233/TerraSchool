import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, it, vi } from "vitest";
import { StudentConversionPolicyEditor } from "./StudentConversionPolicyEditor";

const { get, post, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({ api: { GET: get, POST: post }, csrf }));

it("转学员继承设置只保存到当前学校并携带读取版本", async () => {
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: { inheritOwner: false, version: 3 },
  });
  csrf.mockResolvedValue({ headerName: "X-CSRF", token: "test" });
  post.mockResolvedValue({ response: { ok: true, status: 200 } });
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  render(
    <QueryClientProvider client={new QueryClient()}>
      <StudentConversionPolicyEditor
        schoolId="school-1"
        onClose={vi.fn()}
        onSaved={vi.fn()}
        onUnauthorized={vi.fn()}
      />
    </QueryClientProvider>,
  );
  await user.click(
    await screen.findByRole("switch", { name: /继承原客户负责人/ }),
  );
  await user.click(screen.getByRole("button", { name: "保存规则" }));
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      "/api/admissions/customers/conversion-policy",
      expect.objectContaining({
        params: { query: { schoolId: "school-1" } },
        body: expect.objectContaining({
          inheritOwner: true,
          expectedVersion: 3,
        }),
      }),
    ),
  );
});
