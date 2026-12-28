import { expect, it } from "vitest";
import { toLocalInput } from "./customerTime";

it("客户状态与跟进统一按北京时间展示，跨日不丢失日期", () => {
  expect(toLocalInput("2026-12-28T02:21:42Z")).toBe("2026-12-28T10:21");
  expect(toLocalInput("2026-12-28T16:05:00Z")).toBe("2026-12-29T00:05");
});
