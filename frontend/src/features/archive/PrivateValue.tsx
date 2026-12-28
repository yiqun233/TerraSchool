import { Button } from "antd";
import { useEffect, useState } from "react";
import { usePageActions } from "../../app/session";
import { api, csrf } from "../../shared/http";

type Field = {
  studentId: string;
  fieldKey:
    | "STUDENT_PHONE"
    | "STUDENT_BIRTHDAY"
    | "STUDENT_CERT"
    | "STUDENT_EMAIL"
    | "CONTACT_PHONE";
  contactId?: string;
  bindingId?: string;
  label: string;
};

/** 详情快照只决定是否有入口。展示及复制都重新核验归属、字段和当前权限。 */
export function PrivateValue({
  value,
  masked,
  ...field
}: Field & { value?: string | null; masked?: boolean }) {
  if (!value) return <>—</>;
  if (masked || value.includes("*")) return <>{value}</>;
  return (
    <Reveal
      key={[
        field.studentId,
        field.fieldKey,
        field.bindingId,
        field.contactId,
        value,
      ].join(":")}
      {...field}
    />
  );
}

function Reveal({ label, studentId, fieldKey, bindingId, contactId }: Field) {
  const actions = usePageActions();
  const [shown, setShown] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  useEffect(() => {
    if (!shown) return;
    const timer = window.setTimeout(() => {
      setShown(undefined);
      setNotice("");
    }, 30000);
    return () => window.clearTimeout(timer);
  }, [shown]);
  async function request(operation: "COPY" | "VIEW") {
    if (busy) return;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response, data } = await api.POST(
        "/api/archive/students/{id}/field",
        {
          params: { path: { id: studentId } },
          headers: { [token.headerName!]: token.token! },
          body: { fieldKey, bindingId, contactId, operation },
        },
      );
      if (!response.ok || !data?.value) throw new Error();
      if (operation === "VIEW") setShown(data.value);
      else {
        await navigator.clipboard.writeText(data.value);
        setNotice("已复制");
      }
    } catch {
      setShown(undefined);
      setNotice(
        operation === "VIEW"
          ? "无法查看，请刷新档案核对权限"
          : "未复制，请检查授权和剪贴板权限",
      );
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <span
        style={{ userSelect: "none" }}
        onCopy={(event) => event.preventDefault()}
      >
        {shown ?? "••••••"}
      </span>
      <Button
        type="link"
        size="small"
        disabled={busy}
        aria-pressed={!!shown}
        onClick={() => {
          if (shown) {
            setShown(undefined);
            setNotice("");
          } else void request("VIEW");
        }}
      >
        {shown ? "隐藏" : "查看"}
        {label}
      </Button>
      {shown && actions?.includes("STUDENT_SENSITIVE_COPY") && (
        <Button
          type="link"
          size="small"
          disabled={busy}
          onClick={() => void request("COPY")}
        >
          复制{label}
        </Button>
      )}
      {notice && <span role="status">{notice}</span>}
    </>
  );
}
