import { expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { PersonnelAttachments } from "./PersonnelAttachments";
const actions = vi.hoisted(() => vi.fn<() => string[]>(() => []));
vi.mock("../../app/session", () => ({ usePageActions: actions }));
vi.mock("../../shared/http", () => ({
  csrf: vi.fn(async () => ({ headerName: "X-CSRF", token: "test" })),
  SessionExpired: class extends Error {},
}));
it.each([true, false])("下载入口按人事附件授权显示 %s", async (allowed) => {
  actions.mockReturnValue(allowed ? ["PERSONNEL_ATTACHMENT_DOWNLOAD"] : []);
  const send = vi
    .spyOn(globalThis, "fetch")
    .mockResolvedValueOnce(
      Response.json([
        { id: "doc", name: "资料.txt", status: "ACTIVE", version: 1, size: 12 },
      ]),
    );
  try {
    render(
      <PersonnelAttachments row={{ id: "e", schoolId: "s", name: "员工甲" }} />,
    );
    await userEvent.click(screen.getByRole("button", { name: "档案附件" }));
    await screen.findByText("资料.txt");
    expect(!!screen.queryByText("预览 / 下载")).toBe(allowed);
    expect(!!screen.queryByText("无预览及下载权限")).toBe(!allowed);
  } finally {
    send.mockRestore();
    actions.mockReturnValue([]);
  }
});
it("员工附件复用通用多文件入口并使用人事归属路由", async () => {
  const requests: string[] = [];
  const send = vi
    .spyOn(globalThis, "fetch")
    .mockImplementation(async (input, init) => {
      requests.push(String(input));
      if (init?.method === "POST")
        return Response.json(
          {
            id: "attachment-1",
            fileId: "file-1",
            slotId: "slot-1",
            version: 1,
            name: "员工合同.pdf",
            contentType: "application/pdf",
            size: 7,
            status: "ACTIVE",
            createdAt: "2026-12-09T00:00:00Z",
          },
          { status: 201 },
        );
      return Response.json([]);
    });
  const user = userEvent.setup();
  render(
    <PersonnelAttachments
      row={{
        id: "e",
        schoolId: "s",
        kind: "EMPLOYEE",
        name: "员工甲",
        active: true,
        version: 0,
      }}
    />,
  );
  await user.click(screen.getByRole("button", { name: "档案附件" }));
  expect(await screen.findByText("暂时没有附件")).toBeTruthy();
  expect(screen.getByText("档案附件：员工甲")).toBeTruthy();
  const picker = document.querySelector('input[type="file"][multiple]');
  if (!(picker instanceof HTMLInputElement))
    throw new Error("缺少多文件输入框");
  fireEvent.change(picker, {
    target: { files: [new File(["content"], "员工合同.pdf")] },
  });
  await user.click(screen.getByRole("button", { name: "逐项上传 / 重试" }));
  await waitFor(() => expect(send).toHaveBeenCalledTimes(3));
  expect(requests[0]).toBe("/api/business-attachments/PERSONNEL/e");
  expect(requests[1]).toBe("/api/business-attachments/PERSONNEL/e");
  send.mockRestore();
}, 10000);
