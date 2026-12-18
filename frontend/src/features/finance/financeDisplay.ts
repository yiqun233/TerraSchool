// 只格式化服务端十进制文本，不用浮点数转换或舍入账面金额。
export function financeAmount(value: string | number | null | undefined) {
  if (value == null || value === "") return "—";
  const text = String(value);
  const matches = /^(-?)([0-9]+)(?:[.]([0-9]+))?$/.exec(text);
  if (!matches) return text;
  const [, sign, integer, fraction = ""] = matches;
  return (
    sign +
    integer.replace(/\B(?=(?:\d{3})+(?!\d))/g, ",") +
    "." +
    fraction.padEnd(2, "0")
  );
}
