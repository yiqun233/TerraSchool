/** 课时费与服务费分别展示，净应收以服务端报名结果为准。 */
export function priceLabel({
  price,
  hours,
  serviceFee,
}: {
  price?: string;
  hours?: string;
  serviceFee?: string;
}) {
  const tuition = `${price ?? "—"} 元 / ${hours ?? "—"} 课时`;
  if (!serviceFee || Number(serviceFee) === 0) return tuition;
  if (price === "0.00" && hours === "0.00") return `仅服务费 ${serviceFee} 元`;
  return `${tuition}，另收服务费 ${serviceFee} 元`;
}
