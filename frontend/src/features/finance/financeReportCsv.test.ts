import { expect, it } from "vitest";
import { financeReportCsv } from "./financeReportCsv";

it("生成 Excel 可读 CSV 并转义公式前缀、逗号和引号", () => {
  expect(
    financeReportCsv(["班级", "金额"], [['=HYPERLINK("x")', "1,200.00"]]),
  ).toBe('\uFEFF"班级","金额"\r\n"\'=HYPERLINK(""x"")","1,200.00"');
});
