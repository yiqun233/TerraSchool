import { expect, it } from "vitest";
import { period } from "./TeachingCalendarPanel";
it("按本地日期处理跨年周、闰月和单日", () => {
  expect(period("2027-01-01", "周")).toEqual({
    from: "2026-12-28",
    to: "2027-01-03",
  });
  expect(period("2028-02-29", "月")).toEqual({
    from: "2028-02-01",
    to: "2028-02-29",
  });
  expect(period("2027-01-13", "日")).toEqual({
    from: "2027-01-13",
    to: "2027-01-13",
  });
});
