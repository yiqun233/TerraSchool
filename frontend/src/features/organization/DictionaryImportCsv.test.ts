import { describe, expect, it } from "vitest";
import { parseDictionaryImportCsv } from "./DictionaryImportCsv";

describe("parseDictionaryImportCsv", () => {
  it("解析中文表头、BOM 和带逗号的名称", () => {
    expect(
      parseDictionaryImportCsv(
        '\uFEFF代码,名称,排序\r\nCASH,"现金,柜台",10\r\n',
      ),
    ).toEqual([{ itemCode: "CASH", label: "现金,柜台", sortOrder: 10 }]);
  });

  it("拒绝重复代码、非法排序和错误列数", () => {
    expect(() =>
      parseDictionaryImportCsv("代码,名称,排序\nA,甲,0\na,乙,1"),
    ).toThrow("代码重复");
    expect(() => parseDictionaryImportCsv("代码,名称,排序\nA,甲,-1")).toThrow(
      "排序须为",
    );
    expect(() => parseDictionaryImportCsv("代码,名称,排序\nA,甲")).toThrow(
      "须有 3 列",
    );
    expect(() =>
      parseDictionaryImportCsv("代码,名称,排序\nA,甲\u0000乙,0"),
    ).toThrow("不含控制字符");
  });
});
