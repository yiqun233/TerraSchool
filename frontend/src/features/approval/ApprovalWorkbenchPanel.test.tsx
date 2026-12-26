import { expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ApprovalWorkbenchPanel } from "./ApprovalWorkbenchPanel";

it.each([false, true])(
  "审计读取与导出分开授权，原单链接受报名权限控制 %s",
  async (allowed) => {
    const user = userEvent.setup();
    const request = {
      id: "request",
      schoolId: "school",
      enrollmentId: "enrollment",
      action: "CASH_REFUND",
      status: "APPROVED",
      paymentStatus: "UNKNOWN",
      payments: [{ refundId: "refund", status: "UNKNOWN" }],
      amount: "10",
      stageCount: 1,
      currentStage: 1,
    };
    vi.stubGlobal(
      "fetch",
      vi.fn(async (path: string) =>
        Response.json(
          path.includes("/timeline")
            ? { request, events: [], stages: [] }
            : { items: path.includes("workbench") ? [request] : [], total: 1 },
        ),
      ),
    );
    try {
      render(
        <QueryClientProvider client={new QueryClient()}>
          <ApprovalWorkbenchPanel
            school={{ id: "school", name: "学校" }}
            canAudit
            canManage={false}
            canDecide={false}
            canOpenEnrollment={allowed}
            canExport={allowed}
            onUnauthorized={vi.fn()}
          />
        </QueryClientProvider>,
      );
      await user.click(await screen.findByText("全量查询"));
      await screen.findByText(/结果未知，请先核实/);
      expect(!!screen.queryByText("导出当前筛选")).toBe(allowed);
      expect(!!screen.queryByText("导出事件")).toBe(allowed);
      await user.click(screen.getByText("查看轨迹"));
      await screen.findByText(/退款单 refund/);
      expect(!!screen.queryByText("查看原报名单")).toBe(allowed);
    } finally {
      vi.unstubAllGlobals();
    }
  },
  30000,
);
