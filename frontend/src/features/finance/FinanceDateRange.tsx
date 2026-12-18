import { Input, Space } from "antd";
type Range = { from: string; to: string };
export function FinanceDateRange({
  range,
  onChange,
}: {
  range: Range;
  onChange: (range: Range) => void;
}) {
  return (
    <Space wrap size={6}>
      <Input
        aria-label="开始日期"
        type="date"
        value={range.from}
        style={{ width: 145 }}
        onChange={(e) => onChange({ ...range, from: e.target.value })}
      />
      <span>至</span>
      <Input
        aria-label="结束日期"
        type="date"
        value={range.to}
        style={{ width: 145 }}
        onChange={(e) => onChange({ ...range, to: e.target.value })}
      />
    </Space>
  );
}
