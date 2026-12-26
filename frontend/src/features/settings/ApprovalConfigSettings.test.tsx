import { expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { App } from "antd";
import { ApprovalConfigSettings } from "./ApprovalConfigSettings";

const { get, post } = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock("../../shared/http", () => ({
  api: { GET: get, POST: post },
  csrf: async () => ({ headerName: "X-CSRF", token: "token" }),
}));
vi.mock("../../app/session", () => ({
  useSession: () => ({
    permissions: {
      grantedActions: ["APPROVAL_CONFIG_REVIEW", "APPROVAL_CONFIG_PUBLISH"],
    },
  }),
}));

it.each([true, false])(
  "按当前学校分离策略复核和发布授权 %s",
  async (publish) => {
    post.mockReset().mockResolvedValue({ response: { ok: true } });
    get.mockImplementation(async (path: string) => ({
      response: { ok: true },
      data: path.endsWith("/config-capabilities")
        ? {
            canRead: true,
            schools: [
              {
                id: "s",
                name: "学校",
                canReview: !publish,
                canPublish: publish,
              },
            ],
          }
        : path.endsWith("/policy-revisions")
          ? [
              {
                id: "r",
                action: "CASH_REFUND",
                author: "a",
                baseVersion: 1,
                status: publish ? "REVIEWED" : "PENDING",
                proposed: {
                  action: "CASH_REFUND",
                  active: true,
                  freeBelow: "0",
                },
              },
            ]
          : [],
    }));
    const user = userEvent.setup();
    render(
      <App>
        <QueryClientProvider client={new QueryClient()}>
          <ApprovalConfigSettings />
        </QueryClientProvider>
      </App>,
    );
    await user.click(await screen.findByText("查看变更"));
    if (publish) {
      expect(screen.queryByText("复核通过")).toBeNull();
      await user.click(await screen.findByText("发布此版本"));
    } else {
      expect(screen.queryByText("发布此版本")).toBeNull();
      await user.type(
        await screen.findByPlaceholderText("复核意见（必填）"),
        "已核对",
      );
      await user.click(screen.getByText("复核通过"));
    }
    await waitFor(() =>
      expect(post).toHaveBeenCalledWith(
        "/api/approval/policy-revisions/{id}/" +
          (publish ? "publish" : "review"),
        expect.objectContaining({ params: { path: { id: "r" } } }),
      ),
    );
  },
  30000,
);
