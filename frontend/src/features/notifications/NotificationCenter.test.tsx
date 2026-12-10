import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, useLocation } from "react-router-dom";
import { NotificationCenter } from "./NotificationCenter";

const { get, post, put, remove, csrf } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  remove: vi.fn(),
  csrf: vi.fn(),
}));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post, PUT: put, DELETE: remove },
  csrf,
}));

function LocationProbe() {
  const location = useLocation();
  return (
    <output aria-label="current-route">
      {location.pathname + location.search}
    </output>
  );
}

it("将个人通知标记已读并打开对应业务入口", async () => {
  get.mockResolvedValue({
    response: { ok: true, status: 200 },
    data: [
      {
        id: "notice-1",
        kind: "APPROVAL_REQUESTED",
        title: "审批待办",
        body: "退款 · 200.00",
        createdAt: "2026-12-09T10:00:00Z",
        read: false,
        businessUrl: "/approval?schoolId=school-1&requestId=request-1",
        todoStatus: "OPEN",
      },
    ],
  });
  post.mockResolvedValue({ response: { ok: true, status: 204 } });
  csrf.mockResolvedValue({ headerName: "X-CSRF-TOKEN", token: "test" });
  const user = userEvent.setup({ pointerEventsCheck: 0 });

  render(
    <MemoryRouter initialEntries={["/start"]}>
      <QueryClientProvider
        client={
          new QueryClient({
            defaultOptions: { queries: { retry: false } },
          })
        }
      >
        <NotificationCenter permissions={null} />
        <LocationProbe />
      </QueryClientProvider>
    </MemoryRouter>,
  );

  await user.click(screen.getByRole("button", { name: "通知" }));
  await user.click(await screen.findByText("审批待办"));

  await waitFor(() => {
    expect(post).toHaveBeenCalledWith(
      "/api/teaching/notifications/{id}/read",
      expect.objectContaining({ params: { path: { id: "notice-1" } } }),
    );
    expect(screen.getByLabelText("current-route").textContent).toBe(
      "/approval?schoolId=school-1&requestId=request-1",
    );
  });
});
