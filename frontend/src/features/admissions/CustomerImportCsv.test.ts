import { it, expect } from "vitest";
import { parseCustomerCsv } from "./CustomerImportCsv";
it("完整解析引号和逗号，不把姓名中的 Name 当作表头", () => {
  expect(
    parseCustomerCsv(
      '\uFEFF姓名,电话,备注\r\n甲,13900000000,"回访,确认""时间"""',
    )[0]?.note,
  ).toBe('回访,确认"时间"');
  expect(parseCustomerCsv("Nameless,13900000000")).toHaveLength(1);
  expect(() => parseCustomerCsv("甲,13900000000,一,二")).toThrow(/2 或 3/);
  expect(() => parseCustomerCsv('甲,13900000000,"缺少引号')).toThrow(/引号/);
});
it("超限整批拒绝，不截断尾行", () => {
  const rows = "客户,13900000000\n".repeat(500);
  expect(parseCustomerCsv(rows)).toHaveLength(500);
  expect(() => parseCustomerCsv(rows + rows)).toThrow(/1000 行/);
});
