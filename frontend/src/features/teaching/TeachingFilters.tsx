import { Alert, Button, Input, Space } from "antd";

export function TeachingDates({
  from,
  to,
  onFrom,
  onTo,
}: {
  from: string;
  to: string;
  onFrom: (value: string) => void;
  onTo: (value: string) => void;
}) {
  return (
    <Space wrap size={4}>
      <Input
        aria-label="开始日期"
        type="date"
        value={from}
        onChange={(e) => onFrom(e.target.value)}
        style={{ width: 145 }}
      />
      <span>至</span>
      <Input
        aria-label="结束日期"
        type="date"
        value={to}
        onChange={(e) => onTo(e.target.value)}
        style={{ width: 145 }}
      />
    </Space>
  );
}

export function FilterErrors({
  queries,
}: {
  queries: Record<string, { isError: boolean; refetch: () => unknown }>;
}) {
  const failed = Object.entries(queries).filter(([, query]) => query.isError);
  if (!failed.length) return null;
  return (
    <Alert
      type="warning"
      showIcon
      title={failed.map(([name]) => name).join("、") + "选项加载失败"}
      action={
        <Button
          onClick={() => failed.forEach(([, query]) => void query.refetch())}
        >
          重试
        </Button>
      }
    />
  );
}
