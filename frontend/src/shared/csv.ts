/** 通用 CSV 单元格解析；业务导入器负责列头、行数及字段规则。 */
export function parseCsvMatrix(input: string, maxCharacters = 1_000_000) {
  if (input.length > maxCharacters) throw new Error("CSV 文件不能超过 1 MB。");
  const source = input.replace(/^\uFEFF/, "");
  const matrix: string[][] = [];
  let row: string[] = [];
  let field = "";
  let quoted = false;
  let quoteClosed = false;

  const finishField = () => {
    row.push(field);
    field = "";
    quoteClosed = false;
  };
  const finishRow = () => {
    finishField();
    if (row.some((item) => item.trim())) matrix.push(row);
    row = [];
  };

  for (let index = 0; index < source.length; index += 1) {
    const char = source[index]!;
    if (quoted) {
      if (char === '"') {
        if (source[index + 1] === '"') {
          field += '"';
          index += 1;
        } else {
          quoted = false;
          quoteClosed = true;
        }
      } else {
        field += char;
      }
      continue;
    }
    if (char === '"') {
      if (field.length || quoteClosed) throw new Error("CSV 引号格式错误。");
      quoted = true;
    } else if (char === ",") {
      finishField();
    } else if (char === "\n" || char === "\r") {
      finishRow();
      if (char === "\r" && source[index + 1] === "\n") index += 1;
    } else if (quoteClosed) {
      if (!/\s/.test(char)) throw new Error("CSV 引号后只能接逗号或换行。");
    } else {
      field += char;
    }
  }
  if (quoted) throw new Error("CSV 文件有未闭合的引号。");
  if (field.length || row.length) finishRow();
  return matrix;
}
