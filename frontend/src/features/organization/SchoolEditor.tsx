import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Form, Input, Modal, Select, Space } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { GeographyManager } from "./GeographyManager";

type SchoolView = components["schemas"]["SchoolView"];
type Blocker = components["schemas"]["Blocker"];

/** 删除前检查返回的阻断明细；契约尚未生成，按服务端字段本地收窄。 */
type DeletionBlocker = {
  category?: string;
  code?: string;
  summary?: string;
  count?: number;
};
type DeletionPreview = {
  deletable?: boolean;
  version?: number;
  name?: string;
  blockers?: DeletionBlocker[];
};

type Draft = {
  name: string;
  code: string;
  shortName: string;
  fullName: string;
  cityCode?: string;
  schoolmaster: string;
  k12: "TRUE" | "FALSE" | "UNKNOWN";
  legacyCodeB: string;
};

function blockerText(blocker: Blocker) {
  const reference = blocker.reference || blocker.resourceId || "未提供定位";
  return `${blocker.summary || blocker.code || "阻断事项"}（${reference}）`;
}

export function SchoolEditor({
  school,
  onSaved,
  canManageCities = false,
  canDelete = false,
}: {
  school: components["schemas"]["OrganizationUnit"];
  onSaved: () => void;
  canManageCities?: boolean;
  canDelete?: boolean;
}) {
  const [open, setOpen] = useState(false),
    [busy, setBusy] = useState(false),
    [blocked, setBlocked] = useState(false),
    [error, setError] = useState(""),
    [statusTarget, setStatusTarget] = useState<boolean | null>(null),
    [statusBusy, setStatusBusy] = useState(false),
    [statusError, setStatusError] = useState(""),
    [statusBlockers, setStatusBlockers] = useState<Blocker[]>([]),
    [deleteOpen, setDeleteOpen] = useState(false),
    [deletePreview, setDeletePreview] = useState<DeletionPreview | null>(null),
    [deletePreviewError, setDeletePreviewError] = useState(""),
    [deleteReason, setDeleteReason] = useState(""),
    [deleteConfirmName, setDeleteConfirmName] = useState(""),
    [deleteError, setDeleteError] = useState(""),
    [deleteBusy, setDeleteBusy] = useState(false);
  const sending = useRef(false),
    statusSending = useRef(false),
    deleting = useRef(false),
    client = useQueryClient(),
    id = school.id!;
  const info = useQuery({
    queryKey: ["school-details", id],
    enabled: open,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const result = await api.GET("/api/organization/schools/{id}", {
        signal,
        params: { path: { id } },
      });
      if (!result.response.ok || !result.data)
        throw new Error("需要覆盖所有学校的权限管理员。");
      return result.data;
    },
  });
  const cities = useQuery({
    queryKey: ["organization-geo-cities"],
    enabled: open,
    retry: false,
    queryFn: async ({ signal }) => {
      const result = await api.GET("/api/organization/geography/cities", {
        signal,
        params: { query: { includeInactive: true } },
      });
      if (!result.response.ok || !result.data)
        throw new Error("无法读取城市字典");
      return result.data;
    },
  });
  function close() {
    if (!busy && !statusBusy) {
      setOpen(false);
      setBlocked(false);
      setError("");
      setStatusBlockers([]);
      setStatusError("");
      setDeleteOpen(false);
      setDeletePreview(null);
      setDeletePreviewError("");
      setDeleteError("");
      client.removeQueries({ queryKey: ["school-details", id], exact: true });
    }
  }
  function formValues(data: SchoolView): Draft {
    return {
      name: data.name ?? "",
      code: data.code ?? "",
      shortName: data.shortName ?? "",
      fullName: data.fullName ?? "",
      cityCode: data.cityCode ?? undefined,
      schoolmaster: data.schoolmaster ?? "",
      k12:
        data.k12 === true ? "TRUE" : data.k12 === false ? "FALSE" : "UNKNOWN",
      legacyCodeB: data.legacyCodeB ?? "",
    };
  }
  async function save(values: Draft) {
    if (sending.current || blocked || !info.data) return;
    sending.current = true;
    setBusy(true);
    setError("");
    let sent = false;
    try {
      const token = await csrf();
      sent = true;
      // 未维护的城市原值不能被一次普通保存清空：没选字典城市就沿用原值，只有显式清空才传空串。
      const clearCity = !values.cityCode && info.data.cityMaintained;
      const body: components["schemas"]["UpdateSchool"] = {
        expectedVersion: info.data.version,
        name: values.name,
        active: info.data.active,
        code: values.code,
        shortName: values.shortName,
        fullName: values.fullName,
        cityCode: values.cityCode ?? (clearCity ? "" : undefined),
        city: clearCity ? "" : undefined,
        schoolmaster: values.schoolmaster,
        k12: values.k12,
        legacyCodeB: values.legacyCodeB,
      };
      const { response } = await api.POST(
        "/api/organization/schools/{id}/update",
        {
          params: { path: { id } },
          headers: { [token.headerName!]: token.token! },
          body,
        },
      );
      if (!response.ok) {
        if (
          response.status === 403 ||
          response.status === 409 ||
          response.status >= 500 ||
          response.status === 408
        )
          setBlocked(true);
        setError(
          response.status === 409
            ? "学校资料已被修改或编码重复，请关闭后重新读取。"
            : response.status === 403
              ? "当前权限不足。"
              : response.status >= 500
                ? "结果尚未确认，请关闭后重新核对。"
                : "保存失败，请核对学校资料。",
        );
        return;
      }
      setOpen(false);
      client.removeQueries({ queryKey: ["school-details", id], exact: true });
      onSaved();
    } catch {
      if (sent) setBlocked(true);
      setError(
        sent
          ? "结果尚未确认，请关闭后重新核对。"
          : "无法获取安全令牌，请重试。",
      );
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }
  async function beginStatus(active: boolean) {
    if (!info.data || statusBusy) return;
    setStatusTarget(active);
    setStatusError("");
    setStatusBlockers([]);
    if (active) return;
    try {
      const { data, response } = await api.GET(
        "/api/organization/schools/{id}/blockers",
        { params: { path: { id } } },
      );
      if (!response.ok || !data) {
        setStatusError("无法读取停用前检查，请稍后重试。");
        return;
      }
      setStatusBlockers(
        (data.items ?? []).filter((item): item is Blocker => !!item),
      );
    } catch {
      setStatusError("无法读取停用前检查，请稍后重试。");
    }
  }
  async function submitStatus() {
    if (statusTarget === null || statusSending.current || !info.data) return;
    if (!statusTarget && statusBlockers.length > 0) return;
    statusSending.current = true;
    setStatusBusy(true);
    setStatusError("");
    try {
      const token = await csrf();
      const result = await api.POST("/api/organization/schools/{id}/status", {
        params: { path: { id } },
        headers: { [token.headerName!]: token.token! },
        body: { expectedVersion: info.data.version, active: statusTarget },
      });
      if (!result.response.ok) {
        const problem = result.error as
          | { code?: string; blockers?: Blocker[] }
          | undefined;
        if (result.response.status === 409 && problem?.blockers?.length) {
          setStatusBlockers(problem.blockers);
          setStatusError("存在未结事项，处理后才能停用。");
        } else if (result.response.status === 409) {
          setStatusError("学校已被修改，请关闭后重新读取。");
        } else if (result.response.status === 403) {
          setStatusError("当前权限不足。");
        } else {
          setStatusError("操作结果尚未确认，请关闭后重新核对。");
        }
        return;
      }
      setStatusTarget(null);
      setOpen(false);
      client.removeQueries({ queryKey: ["school-details", id], exact: true });
      onSaved();
    } catch {
      setStatusError("操作结果尚未确认，请关闭后重新核对。");
    } finally {
      statusSending.current = false;
      setStatusBusy(false);
    }
  }
  /** 打开删除确认前先取服务端阻断计数，避免只靠前端判断“空学校”。 */
  async function beginDelete() {
    setDeleteOpen(true);
    setDeletePreview(null);
    setDeletePreviewError("");
    setDeleteError("");
    setDeleteReason("");
    setDeleteConfirmName("");
    try {
      const response = await fetch(
        `/api/organization/schools/${id}/delete-blockers`,
        { credentials: "same-origin" },
      );
      if (!response.ok) {
        setDeletePreviewError(
          response.status === 403
            ? "需要覆盖所有学校的权限管理员。"
            : "无法读取删除前检查，请稍后重试。",
        );
        return;
      }
      setDeletePreview((await response.json()) as DeletionPreview);
    } catch {
      setDeletePreviewError("无法读取删除前检查，请稍后重试。");
    }
  }
  async function submitDelete() {
    if (deleting.current || !info.data || !deletePreview?.deletable) return;
    if (deleteConfirmName.trim() !== info.data.name) {
      setDeleteError("请完整输入学校名称以确认删除。");
      return;
    }
    if (!deleteReason.trim()) {
      setDeleteError("请填写删除原因。");
      return;
    }
    deleting.current = true;
    setDeleteBusy(true);
    setDeleteError("");
    try {
      const token = await csrf();
      const response = await fetch(`/api/organization/schools/${id}/delete`, {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify({
          expectedVersion: info.data.version,
          reason: deleteReason.trim(),
        }),
      });
      if (!response.ok) {
        const problem = (await response.json().catch(() => null)) as {
          code?: string;
          blockers?: Blocker[];
        } | null;
        if (response.status === 409 && problem?.blockers?.length) {
          setDeletePreview((current) => ({
            deletable: false,
            version: current?.version,
            name: current?.name,
            blockers: problem.blockers,
          }));
          setDeleteError("存在业务数据，已禁止删除。");
        } else if (response.status === 409) {
          setDeleteError("学校已被修改，请关闭后重新读取。");
        } else if (response.status === 403) {
          setDeleteError("当前权限不足。");
        } else {
          setDeleteError("删除结果尚未确认，请关闭后重新核对。");
        }
        return;
      }
      setDeleteOpen(false);
      setOpen(false);
      client.removeQueries({ queryKey: ["school-details", id], exact: true });
      onSaved();
    } catch {
      setDeleteError("删除结果尚未确认，请关闭后重新核对。");
    } finally {
      deleting.current = false;
      setDeleteBusy(false);
    }
  }
  return (
    <>
      <Button
        size="small"
        onClick={() => {
          setOpen(true);
          setError("");
          setStatusBlockers([]);
          void info.refetch();
        }}
      >
        管理学校
      </Button>
      <Modal
        title="管理学校"
        open={open}
        onCancel={close}
        closable={!busy && !statusBusy}
        mask={{ closable: !busy && !statusBusy }}
        footer={null}
        width={680}
        destroyOnHidden
      >
        {info.isFetching ? (
          <p>正在读取…</p>
        ) : info.error ? (
          <Alert type="error" title={info.error.message} />
        ) : info.data ? (
          <>
            <p>
              学校编码在租户内唯一；简称、全称、城市、校长和 K12 可后补。K12
              未维护与“否”分开保存，不会默认成否。
            </p>
            {error ? <Alert type="error" title={error} /> : null}
            <p>
              最近修改：{info.data.updatedBy || "未记录"}
              {info.data.updatedAt ? ` · ${info.data.updatedAt}` : ""}
            </p>
            <Form
              key={info.data.version}
              layout="vertical"
              initialValues={formValues(info.data)}
              onFinish={save}
              disabled={busy || blocked}
            >
              <Form.Item
                name="name"
                label="学校名称"
                rules={[{ required: true, whitespace: true }]}
              >
                <Input maxLength={100} />
              </Form.Item>
              <Space wrap size="middle">
                <Form.Item name="code" label="学校编码">
                  <Input maxLength={50} placeholder="可后补，租户内唯一" />
                </Form.Item>
                <Form.Item name="shortName" label="学校简称">
                  <Input maxLength={20} />
                </Form.Item>
                <Form.Item name="legacyCodeB" label="旧系统编码">
                  <Input maxLength={50} placeholder="迁移原值，可保留" />
                </Form.Item>
              </Space>
              <Form.Item name="fullName" label="学校全称">
                <Input maxLength={200} />
              </Form.Item>
              <Form.Item name="cityCode" label="城市（大区随城市展示）">
                <Select
                  allowClear
                  showSearch={{ optionFilterProp: "label" }}
                  placeholder="未关联城市字典"
                  loading={cities.isFetching}
                  options={[
                    ...(info.data.cityMaintained
                      ? []
                      : info.data.city
                        ? [
                            {
                              value: "__raw__",
                              label: `${info.data.city}（未关联，保存时保留原值）`,
                              disabled: true,
                            },
                          ]
                        : []),
                    ...(cities.data ?? []).map((city) => ({
                      value: city.code!,
                      label: city.largeZoneName
                        ? `${city.name} · ${city.largeZoneName}${city.active ? "" : "（已停用）"}`
                        : `${city.name}${city.active ? "" : "（已停用）"}`,
                      disabled:
                        !city.active && city.code !== info.data.cityCode,
                    })),
                  ]}
                />
              </Form.Item>
              {!info.data.cityMaintained && info.data.city ? (
                <Alert
                  type="warning"
                  showIcon
                  title={`当前保留旧城市原值“${info.data.city}”，尚未关联城市字典，大区未维护。`}
                />
              ) : null}
              {info.data.cityMaintained ? (
                <p>
                  大区：{info.data.largeZoneName || "未维护"}
                  {info.data.cityActive === false
                    ? "（城市已停用，仅历史展示）"
                    : ""}
                </p>
              ) : null}
              <Space wrap size="middle">
                <Form.Item name="schoolmaster" label="校长">
                  <Input maxLength={100} placeholder="旧数据缺值保持未维护" />
                </Form.Item>
                <Form.Item name="k12" label="K12 标识">
                  <Select
                    options={[
                      { value: "UNKNOWN", label: "未维护" },
                      { value: "TRUE", label: "是" },
                      { value: "FALSE", label: "否" },
                    ]}
                  />
                </Form.Item>
              </Space>
              <Space>
                <Button type="primary" htmlType="submit" loading={busy}>
                  保存资料
                </Button>
                {canManageCities ? (
                  <GeographyManager onChanged={() => void info.refetch()} />
                ) : null}
                <Button onClick={close}>关闭</Button>
              </Space>
            </Form>
            <div
              style={{
                marginTop: 20,
                borderTop: "1px solid var(--ts-line)",
                paddingTop: 16,
              }}
            >
              <Space wrap>
                {info.data.active ? (
                  <Button danger onClick={() => void beginStatus(false)}>
                    停用学校
                  </Button>
                ) : (
                  <Button onClick={() => void beginStatus(true)}>
                    恢复学校
                  </Button>
                )}
                <span>
                  停用不改校区和账号的独立状态；恢复也不会复活原已停用的校区。
                </span>
              </Space>
              {canDelete ? (
                <Space wrap style={{ marginTop: 12 }}>
                  <Button danger onClick={() => void beginDelete()}>
                    删除学校
                  </Button>
                  <span>
                    只允许删除误建且没有任何校区、员工、学员、报名、班级、课次和收退款记录的学校。
                  </span>
                </Space>
              ) : null}
            </div>
          </>
        ) : null}
      </Modal>
      <Modal
        title={statusTarget ? "恢复学校" : "停用学校"}
        open={statusTarget !== null}
        // 状态确认与父编辑弹窗是同级 Portal，DOM 顺序会随重渲染变化；显式抬高一层，
        // 保证阻断明细和确认按钮始终在编辑弹窗之上，而不是被看不见的元素拦截点击。
        zIndex={1100}
        onCancel={() => {
          if (!statusBusy) setStatusTarget(null);
        }}
        closable={!statusBusy}
        mask={{ closable: !statusBusy }}
        onOk={() => void submitStatus()}
        okText={statusTarget ? "确认恢复" : "确认停用"}
        okButtonProps={{
          danger: statusTarget === false,
          loading: statusBusy,
          disabled: statusTarget === false && statusBlockers.length > 0,
        }}
        cancelText="取消"
      >
        {statusError ? <Alert type="error" title={statusError} /> : null}
        {statusTarget === false ? (
          statusBlockers.length > 0 ? (
            <Alert
              type="error"
              showIcon
              title={`存在 ${statusBlockers.length} 项未结事项，请先处理后再停用：`}
              description={
                <ul style={{ margin: 0, paddingLeft: 18 }}>
                  {statusBlockers.map((item, index) => (
                    <li key={`${item.category}-${item.resourceId}-${index}`}>
                      {blockerText(item)}
                    </li>
                  ))}
                </ul>
              }
            />
          ) : (
            <p>
              停用前会再次在服务端检查待付退款和未关闭课次；有阻断时不会修改学校状态。
            </p>
          )
        ) : (
          <p>恢复只改变学校状态，原已停用的校区和账号不会被重新启用。</p>
        )}
      </Modal>
      <Modal
        title="删除学校"
        open={deleteOpen}
        // 与状态确认同级 Portal：同样抬到父编辑弹窗之上，避免确认输入框被遮挡。
        zIndex={1100}
        onCancel={() => {
          if (!deleteBusy) setDeleteOpen(false);
        }}
        closable={!deleteBusy}
        mask={{ closable: !deleteBusy }}
        footer={
          deletePreview?.deletable ? (
            <Space>
              <Button
                onClick={() => setDeleteOpen(false)}
                disabled={deleteBusy}
              >
                取消
              </Button>
              <Button
                danger
                loading={deleteBusy}
                disabled={
                  deleteConfirmName.trim() !==
                    (info.data?.name ?? school.name) || !deleteReason.trim()
                }
                onClick={() => void submitDelete()}
              >
                确认删除
              </Button>
            </Space>
          ) : (
            <Button onClick={() => setDeleteOpen(false)}>关闭</Button>
          )
        }
      >
        {deletePreviewError ? (
          <Alert type="error" title={deletePreviewError} />
        ) : null}
        {deleteError ? <Alert type="error" title={deleteError} /> : null}
        {!deletePreview && !deletePreviewError ? (
          <p>正在检查这所学校是否还有业务数据…</p>
        ) : null}
        {deletePreview && !deletePreview.deletable ? (
          <Alert
            type="error"
            showIcon
            title={`该学校仍有 ${(deletePreview.blockers ?? []).length} 类业务数据，不能删除：`}
            description={
              <ul style={{ margin: 0, paddingLeft: 18 }}>
                {(deletePreview.blockers ?? []).map((item, index) => (
                  <li key={`${item.code}-${index}`}>
                    {item.summary || item.code || "存在业务数据"}
                  </li>
                ))}
              </ul>
            }
          />
        ) : null}
        {deletePreview?.deletable ? (
          <>
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 12 }}
              title="删除后学校会从所有列表和下拉中消失；需要恢复时到本页“已删除”筛选项里找回。"
            />
            <p>删除原因（必填，200 字以内）</p>
            <Input.TextArea
              rows={2}
              maxLength={200}
              value={deleteReason}
              onChange={(event) => setDeleteReason(event.target.value)}
              placeholder="例如：误建学校"
            />
            <p style={{ marginTop: 12 }}>
              请输入学校名称 <strong>{info.data?.name ?? school.name}</strong>{" "}
              以确认
            </p>
            <Input
              value={deleteConfirmName}
              onChange={(event) => setDeleteConfirmName(event.target.value)}
              placeholder="输入完整学校名称"
            />
          </>
        ) : null}
      </Modal>
    </>
  );
}
