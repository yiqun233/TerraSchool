import { parseCsvMatrix } from "../../shared/csv";

export type SourceCategoryImportCsvRow = {
  code: string;
  parentCode?: string;
  name: string;
  displayOrder: string;
};

export function parseSourceCategoryImportCsv(
  input: string,
): SourceCategoryImportCsvRow[] {
  const matrix = parseCsvMatrix(input);
  const [header, ...data] = matrix;
  if (
    !header ||
    header.map((value) => value.trim()).join(",") !==
      "code,parentCode,name,displayOrder"
  )
    throw new Error("CSV 首行须为 code,parentCode,name,displayOrder。");
  const rows = data.map((values, index) => {
    if (values.length !== 4) throw new Error(`第 ${index + 2} 行须有 4 列。`);
    const parentCode = values[1]!.trim();
    return {
      code: values[0]!.trim(),
      ...(parentCode ? { parentCode } : {}),
      name: values[2]!.trim(),
      displayOrder: values[3]!.trim(),
    };
  });
  if (!rows.length) throw new Error("CSV 中没有可导入的数据行。");
  if (rows.length > 500) throw new Error("一次最多预览 500 行来源分类。");
  return rows;
}
