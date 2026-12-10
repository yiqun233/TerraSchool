import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, it, vi } from "vitest";
import { BusinessAttachmentButton } from "./BusinessAttachmentPanel";

vi.mock("../../shared/http", () => ({
  csrf: vi.fn(async () => ({ headerName: "X-Test-CSRF", token: "test-token" })),
  SessionExpired: class extends Error {},
}));

it("为多文件附件逐项上传，并在失败后用原请求号重试", async () => {
  const uploaded: Array<{ id: string; slotId: string; version: number }> = [];
  const requestIds: string[] = [];
  let failedOnce = false;
  const fetchMock = vi
    .fn<typeof fetch>()
    .mockImplementation(async (input, init) => {
      if (init?.method === "POST") {
        const form = init.body as FormData;
        requestIds.push(String(form.get("requestId")));
        if (!failedOnce) {
          failedOnce = true;
          return new Response(null, { status: 503 });
        }
        const item = {
          id: "attachment-1",
          slotId: "slot-1",
          version: 1,
          name: "凭证.pdf",
          contentType: "application/pdf",
          size: 8,
          status: "ACTIVE" as const,
          createdAt: "2026-12-09T00:00:00Z",
        };
        uploaded.push(item);
        return Response.json(item, { status: 201 });
      }
      return Response.json(uploaded);
    });
  vi.stubGlobal("fetch", fetchMock);
  const user = userEvent.setup();
  render(
    <BusinessAttachmentButton
      kind="RECEIPT"
      ownerId="receipt-1"
      onUnauthorized={vi.fn()}
    />,
  );

  await user.click(screen.getByRole("button", { name: /附\s*件/ }));
  expect(await screen.findByText("暂时没有附件")).toBeTruthy();
  const input = document.querySelector('input[type="file"][multiple]');
  if (!(input instanceof HTMLInputElement)) throw new Error("缺少多文件输入框");
  fireEvent.change(input, {
    target: {
      files: [new File(["%PDF-1.7"], "凭证.pdf", { type: "application/pdf" })],
    },
  });
  await user.click(screen.getByRole("button", { name: "逐项上传 / 重试" }));
  expect(await screen.findByText("上传失败，请重试。")).toBeTruthy();

  await user.click(screen.getByRole("button", { name: "逐项上传 / 重试" }));
  expect((await screen.findAllByText("凭证.pdf")).length).toBeGreaterThan(0);
  await waitFor(() => expect(requestIds).toHaveLength(2));
  expect(requestIds[1]).toBe(requestIds[0]);
  expect(fetchMock).toHaveBeenCalledWith(
    "/api/business-attachments/RECEIPT/receipt-1",
    expect.objectContaining({ method: "POST" }),
  );
});
