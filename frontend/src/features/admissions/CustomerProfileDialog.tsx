import { toLocalInput } from "./customerTime";
import { Alert, Button, Input, Modal, Select, Space, Typography } from "antd";
import { useEffect, useState } from "react";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";

type Profile = components["schemas"]["CustomerProfileView"];

/**
 * 客户类型与签约/在读状态维护。
 *
 * 状态 0（未签约）必须给未签约原因，这是旧系统里「客户为什么没签」的业务口径；
 * 版本号取打开弹窗时的快照，保存期间别人改过就报冲突而不是覆盖。
 */
export function CustomerProfileDialog({
  customerId,
  schoolId,
  customerName,
  onClose,
  onSaved,
}: {
  customerId: string;
  schoolId: string;
  customerName: string;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [profile, setProfile] = useState<Profile | null>(null);
  const [typeCode, setTypeCode] = useState<string | undefined>();
  const [status, setStatus] = useState<number | undefined>();
  const [noSignReason, setNoSignReason] = useState<string | undefined>();
  const [reason, setReason] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    let active = true;
    setLoading(true);
    void api
      .GET("/api/admissions/customers/{id}/profile", {
        params: { path: { id: customerId }, query: { schoolId } },
      })
      .then(({ data, response }) => {
        if (!active) return;
        if (!response.ok || !data) {
          setError("客户档案读取失败，请核对权限。");
          return;
        }
        setProfile(data);
        setTypeCode(data.customerTypeCode ?? undefined);
        setStatus(data.studentStatus ?? undefined);
        setNoSignReason(data.noSignReasonCode ?? undefined);
      })
      .catch(() => {
        if (active) setError("客户档案读取失败，请稍后重试。");
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
    };
  }, [customerId, schoolId]);

  async function save() {
    if (!profile) return;
    if (status === 0 && !noSignReason) {
      setError("未签约状态必须选择未签约原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.PUT(
        "/api/admissions/customers/{id}/profile",
        {
          params: { path: { id: customerId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: profile.version ?? 0,
            customerTypeCode: typeCode,
            studentStatus: status,
            noSignReasonCode: status === 0 ? noSignReason : undefined,
            reason: reason.trim() || undefined,
          },
        },
      );
      if (!response.ok || !data) {
        setError(
          response.status === 409
            ? "档案已被他人修改，请关闭后重新打开再保存。"
            : "保存失败，请核对填写内容。",
        );
        return;
      }
      setProfile(data);
      onSaved();
      onClose();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "保存失败");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={`客户档案 · ${customerName}`}
      onCancel={onClose}
      footer={[
        <Button key="cancel" onClick={onClose} disabled={busy}>
          取消
        </Button>,
        <Button
          key="save"
          type="primary"
          loading={busy}
          disabled={loading || !profile}
          onClick={() => void save()}
        >
          保存
        </Button>,
      ]}
    >
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Space orientation="vertical" style={{ width: "100%" }} size="middle">
        <div>
          <Typography.Text type="secondary">客户类型</Typography.Text>
          <Select
            aria-label="客户类型"
            style={{ width: "100%", marginTop: 4 }}
            allowClear
            loading={loading}
            value={typeCode}
            placeholder="未设置"
            notFoundContent="请在统一字典中配置客户类型"
            options={(profile?.types ?? []).map((item) => ({
              value: item.code!,
              label: item.label!,
            }))}
            onChange={setTypeCode}
          />
        </div>
        <div>
          <Typography.Text type="secondary">签约与在读状态</Typography.Text>
          <Select
            aria-label="签约与在读状态"
            style={{ width: "100%", marginTop: 4 }}
            loading={loading}
            value={status}
            placeholder="未设置"
            options={(profile?.statuses ?? []).map((item) => ({
              value: item.value!,
              label: item.label!,
            }))}
            onChange={(value: number) => {
              setStatus(value);
              if (value !== 0) setNoSignReason(undefined);
            }}
          />
        </div>
        {status === 0 ? (
          <div>
            <Typography.Text type="secondary">未签约原因</Typography.Text>
            <Select
              aria-label="未签约原因"
              style={{ width: "100%", marginTop: 4 }}
              loading={loading}
              value={noSignReason}
              placeholder="必须选择"
              notFoundContent="请在统一字典中配置未签约原因"
              options={(profile?.noSignReasons ?? []).map((item) => ({
                value: item.code!,
                label: item.label!,
              }))}
              onChange={setNoSignReason}
            />
          </div>
        ) : null}
        <div>
          <Typography.Text type="secondary">
            变更说明（进入审计）
          </Typography.Text>
          <Input.TextArea
            aria-label="变更说明"
            style={{ marginTop: 4 }}
            rows={2}
            maxLength={200}
            value={reason}
            onChange={(event) => setReason(event.target.value)}
          />
        </div>
        {profile?.changedAt ? (
          <Typography.Text type="secondary">
            上次变更：{toLocalInput(profile.changedAt).replace("T", " ")}
            {profile.changedByName ? ` · ${profile.changedByName}` : ""}
          </Typography.Text>
        ) : null}
      </Space>
    </Modal>
  );
}
