import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, it } from "vitest";
import { PrivateValue } from "./PrivateValue";

it("逐项查看，变更联系人和收回字段授权后重新遮蔽", async () => {
  const phone = (value: string, masked = false) => (
    <PrivateValue label="家长电话" value={value} masked={masked} />
  );
  const view = render(phone("13800000001"));
  expect(screen.queryByText("13800000001")).toBeNull();
  await userEvent.click(screen.getByText("查看家长电话"));
  expect(screen.getByText("13800000001")).toBeTruthy();
  view.rerender(phone("13800000002"));
  expect(screen.queryByText("13800000002")).toBeNull();
  view.rerender(phone("138****0002", true));
  expect(screen.getByText("138****0002")).toBeTruthy();
  expect(screen.queryByRole("button")).toBeNull();
});
