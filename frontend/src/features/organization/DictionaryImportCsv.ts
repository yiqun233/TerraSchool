import { parseCsvMatrix } from "../../shared/csv";

export type DictionaryImportCsvRow = {
  itemCode: string;
  label: string;
  sortOrder: number;
};

function hasControlCharacters(value: string): boolean {
  return [...value].some((character) => {
    const code = character.charCodeAt(0);
    return code < 0x20 || code === 0x7f;
  });
}

/** 解析字典 CSV；固定三列，代码去重并逐行预校验后才允许确认导入。 */
export function parseDictionaryImportCsv(
  input: string,
): DictionaryImportCsvRow[] {
  const matrix = parseCsvMatrix(input);
  const [header, ...rows] = matrix;
  if (
    !header ||
    header.map((value) => value.trim()).join(",") !== "代码,名称,排序"
  )
    throw new Error("CSV 首行须为：代码,名称,排序。");
  if (rows.length < 1 || rows.length > 500)
    throw new Error("字典 CSV 须包含 1 至 500 行。");
  const codes = new Set<string>();
  return rows.map((values, index) => {
    const line = index + 2;
    if (values.length !== 3) throw new Error(`第 ${line} 行须有 3 列。`);
    const itemCode = values[0]!.trim().toUpperCase();
    const label = values[1]!.trim();
    const rawOrder = values[2]!.trim();
    if (!/^[A-Z][A-Z0-9_]{0,63}$/.test(itemCode))
      throw new Error(
        `第 ${line} 行代码须以字母开头，且仅包含字母、数字和下划线。`,
      );
    if (!label || label.length > 100 || hasControlCharacters(label))
      throw new Error(`第 ${line} 行名称须为 1 至 100 个字符且不含控制字符。`);
    if (!/^\d+$/.test(rawOrder) || Number(rawOrder) > 1_000_000)
      throw new Error(`第 ${line} 行排序须为 0 至 1000000 的整数。`);
    if (codes.has(itemCode))
      throw new Error(`第 ${line} 行代码重复：${itemCode}。`);
    codes.add(itemCode);
    return { itemCode, label, sortOrder: Number(rawOrder) };
  });
}
