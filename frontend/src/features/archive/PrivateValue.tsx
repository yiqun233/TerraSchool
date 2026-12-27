import { Button } from "antd";
import { useState } from "react";

/** 服务端决定可读内容。已脱敏字段不能通过页面操作还原。 */
export function PrivateValue({
  label,
  value,
  masked,
}: {
  label: string;
  value?: string | null;
  masked?: boolean;
}) {
  if (!value) return <>—</>;
  if (masked || value.includes("*")) return <>{value}</>;
  return <Reveal key={value} label={label} value={value} />;
}

function Reveal({ label, value }: { label: string; value: string }) {
  const [open, setOpen] = useState(false);
  return (
    <>
      {open ? value : "••••••"}
      <Button
        type="link"
        size="small"
        aria-pressed={open}
        onClick={() => setOpen(!open)}
      >
        {open ? "隐藏" : "查看"}
        {label}
      </Button>
    </>
  );
}
