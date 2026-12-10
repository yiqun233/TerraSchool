import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Modal, Space, Switch, Typography } from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";

export function StudentConversionPolicyEditor({
  schoolId,
  onClose,
  onSaved,
  onUnauthorized,
}: {
  schoolId: string;
  onClose: () => void;
  onSaved: () => void;
  onUnauthorized: () => void;
}) {
  const [draft, setDraft] = useState<boolean>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const policy = useQuery({
    queryKey: ["student-conversion-policy", schoolId],
    queryFn: async ({ signal }) => {
      const { response, data } = await api.GET(
        "/api/admissions/customers/conversion-policy",
        {
          params: { query: { schoolId } },
          signal,
        },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("无法读取本校转学员规则。");
      return data;
    },
  });
  const changed = draft !== undefined && draft !== policy.data?.inheritOwner;

  async function save() {
    if (!policy.data || !changed || busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/customers/conversion-policy",
        {
          params: { query: { schoolId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: newRequestId(),
            expectedVersion: policy.data.version,
            inheritOwner: draft,
          },
        },
      );
      if (response.status === 401) onUnauthorized();
      else if (response.ok) onSaved();
      else if (response.status === 409) {
        setDraft(undefined);
        setError("学校规则已变化，请核对最新设置。");
        await policy.refetch();
      } else setError("保存失败，请核对本校客户维护及学员分派权限。");
    } catch {
      setDraft(undefined);
      setError("保存结果待确认，请核对当前设置。");
      await policy.refetch();
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title="客户转学员规则"
      onCancel={onClose}
      onOk={() => void save()}
      okText="保存规则"
      okButtonProps={{ disabled: !changed || !policy.data || policy.isError }}
      confirmLoading={busy}
      closable={!busy}
      mask={{ closable: !busy }}
    >
      {error || policy.error ? (
        <Alert type="error" title={error || policy.error?.message} />
      ) : null}
      {policy.isPending ? (
        <Typography.Text>正在读取本校规则。</Typography.Text>
      ) : null}
      {policy.data ? (
        <Space orientation="vertical">
          <label>
            转学员时继承原客户负责人{" "}
            <Switch
              checked={draft ?? policy.data.inheritOwner ?? false}
              onChange={setDraft}
              disabled={busy || policy.isFetching}
            />
          </label>
          <Typography.Text type="secondary">
            仅继承本校仍有效的负责人。直接新建学员默认未分派。
          </Typography.Text>
        </Space>
      ) : null}
    </Modal>
  );
}
