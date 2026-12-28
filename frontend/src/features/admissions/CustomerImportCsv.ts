import { parseCsvMatrix } from "../../shared/csv";

export function parseCustomerCsv(text: string) {
  const matrix = parseCsvMatrix(text);
  const header = matrix[0]?.map((cell) => cell.trim().toLowerCase());
  const hasHeader =
    header &&
    ["姓名", "客户姓名", "name"].includes(header[0] ?? "") &&
    ["电话", "联系电话", "手机号", "手机号码", "phone"].includes(
      header[1] ?? "",
    );
  if (hasHeader && header.length > 3)
    throw new Error("表头只能包含姓名、电话和可选备注。");
  const rows = hasHeader ? matrix.slice(1) : matrix;
  if (!rows.length) throw new Error("没有可导入的客户，请填写姓名、电话。");
  if (rows.length > 500)
    throw new Error(
      "一次最多导入 500 行客户，当前文件共 " +
        rows.length +
        " 行，请拆分后重新选择。",
    );
  return rows.map((cells, i) => {
    if (cells.length < 2 || cells.length > 3)
      throw new Error(
        "第 " +
          (i + (hasHeader ? 2 : 1)) +
          " 行须有 2 或 3 列，含逗号的内容请用英文双引号包裹。",
      );
    return {
      name: cells[0]!.trim(),
      phone: cells[1]!.trim(),
      note: cells[2]?.trim() || undefined,
    };
  });
}
