import { describe, expect, it } from "vitest";
import { parseSourceCategoryImportCsv } from "./AdmissionSourceImportCsv";

describe("parseSourceCategoryImportCsv", () => {
  it("parses UTF-8 BOM, quoted commas and escaped quotes", () => {
    expect(
      parseSourceCategoryImportCsv(
        '\uFEFFcode,parentCode,name,displayOrder\r\nweb,,"线上,活动",10\r\nsearch,web,"自然""搜索",20\r\n',
      ),
    ).toEqual([
      { code: "web", name: "线上,活动", displayOrder: "10" },
      {
        code: "search",
        parentCode: "web",
        name: '自然"搜索',
        displayOrder: "20",
      },
    ]);
  });

  it("rejects unexpected columns and malformed quote endings", () => {
    expect(() =>
      parseSourceCategoryImportCsv("code,parentCode,name\na,,b"),
    ).toThrow("首行须为");
    expect(() =>
      parseSourceCategoryImportCsv(
        'code,parentCode,name,displayOrder\na,,"b"oops,0',
      ),
    ).toThrow("引号后只能接逗号或换行");
  });
});
