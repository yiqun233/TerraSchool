import { useRef, useState } from "react";
import { Alert, Button, Form, Input, Modal, Select, Space } from "antd";
import { useQuery } from "@tanstack/react-query";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

type Unit = components["schemas"]["OrganizationUnit"];
type Create = components["schemas"]["CreateOrganizationUnit"];
type Draft = {
  schoolId: string;
  kind: string;
  name: string;
  shortName: string;
  address: string;
  postalCode: string;
  busRoutes: string;
  managerName: string;
  longitude: string;
  latitude: string;
  schoolLicenseNumber: string;
  code: string;
  contactPhone: string;
  managerEmployeeId?: string;
};

function coordinateRule(limit: number) {
  return {
    validator: async (_rule: unknown, value: string | undefined) => {
      const text = value?.trim();
      if (
        text &&
        (!/^[+-]?\d{1,3}(?:\.\d{1,8})?$/.test(text) ||
          Math.abs(Number(text)) > limit)
      )
        throw new Error(`请输入 -${limit} 到 ${limit} 的坐标，最多 8 位小数`);
    },
  };
}

function traceReference(response: Response) {
  const trace = response.headers?.get("X-Trace-Id");
  return trace &&
    /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(
      trace,
    )
    ? `（追踪编号：${trace}）`
    : "";
}

/** 修改通过完整业务动作提交，不使用查询重试或乐观名称覆盖。 */
/**
 * 新增或修改校区 / 部门。
 *
 * <p>传 schoolId 与 kind 时两者固定：挂在学校页的某个 tab 上用时，所属学校与类型由上下文决定，
 * 不再让人每次重选；不传则沿用原来的“先选学校再选类型”。
 */
export function OrganizationEditor({
  selected,
  onSaved,
  identityKey,
  schoolId,
  kind,
  label,
}: {
  selected?: Unit;
  onSaved: () => void;
  identityKey: string;
  schoolId?: string;
  kind?: "CAMPUS" | "DEPARTMENT";
  label?: string;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [schoolSearch, setSchoolSearch] = useState("");
  const [managerSearch, setManagerSearch] = useState("");
  const [locked, setLocked] = useState(false);
  const [form] = Form.useForm<Draft>();
  const pending = useRef<Create | null>(null);
  const inFlight = useRef(false);
  const renameSnapshot = useRef<{
    id: string;
    version: number | undefined;
  } | null>(null);
  const grants = useQuery({
    queryKey: ["organization-capabilities", identityKey],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/capabilities",
        { signal },
      );
      if (!response.ok) throw new Error("无法读取维护权限");
      return data;
    },
  });
  const schools = grants.data?.editableSchoolIds ?? [];
  const editorKind = selected?.kind ?? kind;
  const editorSchoolId = selected?.schoolId ?? schoolId;
  const managerOptions = useQuery({
    queryKey: [
      "campus-manager-options",
      identityKey,
      editorSchoolId,
      managerSearch,
    ],
    enabled: open && editorKind === "CAMPUS" && !!editorSchoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}/options",
        {
          signal,
          params: {
            path: { kind: "EMPLOYEE" },
            query: {
              type: "EMPLOYEE",
              schoolId: editorSchoolId,
              search: managerSearch,
            },
          },
        },
      );
      // 没有员工读取权限时仍允许保留/填写原负责人姓名，不因选项失败挡住校区资料。
      if (!response.ok) return [];
      return data ?? [];
    },
  });
  const schoolOptions = useQuery({
    queryKey: ["organization-school-options", identityKey, schoolSearch],
    enabled: open && !selected && !schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/school-options",
        { signal, params: { query: { search: schoolSearch } } },
      );
      if (!response.ok) throw new Error("无法读取学校选项");
      return data;
    },
  });
  const allowed = selected
    ? selected.kind !== "SCHOOL" && schools.includes(selected.schoolId ?? "")
    : schoolId
      ? schools.includes(schoolId)
      : schools.length > 0;
  if (!allowed || grants.error) return null;
  function begin() {
    setError("");
    setLocked(false);
    pending.current = null;
    renameSnapshot.current = selected
      ? { id: selected.id!, version: selected.version }
      : null;
    form.setFieldsValue({
      schoolId: selected?.schoolId ?? schoolId,
      kind: selected?.kind ?? kind ?? "CAMPUS",
      name: selected?.name ?? "",
      shortName: selected?.shortName ?? "",
      address: selected?.address ?? "",
      postalCode: selected?.postalCode ?? "",
      busRoutes: selected?.busRoutes ?? "",
      managerName: selected?.managerName ?? "",
      longitude: selected?.longitude ?? "",
      latitude: selected?.latitude ?? "",
      schoolLicenseNumber: selected?.schoolLicenseNumber ?? "",
      code: selected?.code ?? "",
      contactPhone: selected?.contactPhone ?? "",
      managerEmployeeId: selected?.managerEmployeeId,
    });
    setOpen(true);
  }
  async function save(values: Draft) {
    if (inFlight.current) return;
    if (
      selected?.kind === "CAMPUS" &&
      Boolean(values.longitude?.trim()) !== Boolean(values.latitude?.trim())
    ) {
      setError("请同时填写或清空经度和纬度");
      return;
    }
    inFlight.current = true;
    setBusy(true);
    setError("");
    let reference = "";
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      if (selected) {
        const snapshot = renameSnapshot.current!;
        const result = await api.POST("/api/organization/units/{id}/rename", {
          params: { path: { id: snapshot.id } },
          headers,
          body: {
            expectedVersion: snapshot.version,
            name: values.name,
            ...(selected.kind === "CAMPUS"
              ? {
                  shortName: values.shortName,
                  address: values.address,
                  postalCode: values.postalCode,
                  busRoutes: values.busRoutes,
                  managerName: values.managerName,
                  longitude: values.longitude,
                  latitude: values.latitude,
                  schoolLicenseNumber: values.schoolLicenseNumber,
                  code: values.code,
                  contactPhone: values.contactPhone,
                  managerEmployeeId: values.managerEmployeeId || undefined,
                  clearManagerEmployee:
                    !values.managerEmployeeId && !!selected.managerEmployeeId,
                }
              : {}),
          },
        });
        reference = traceReference(result.response);
        if (!result.response.ok)
          throw new Error(
            result.response.status === 409
              ? "版本已变更，请关闭窗口并刷新后核对资料"
              : "保存被拒绝，请核对权限和输入",
          );
      } else {
        pending.current ??= {
          requestId: newRequestId(),
          schoolId: values.schoolId,
          kind: values.kind,
          name: values.name,
        };
        setLocked(true);
        const result = await api.POST("/api/organization/units", {
          headers,
          body: pending.current,
        });
        reference = traceReference(result.response);
        if (!result.response.ok) {
          // 网关错误或服务器响应失败不能证明事务未提交，必须保留同一请求身份。
          if (result.response.status >= 500 || result.response.status === 408)
            throw new Error("提交结果尚未确认");
          pending.current = null;
          setLocked(false);
          throw new Error(
            result.response.status === 409
              ? "请求身份与原提交不一致"
              : "新增被拒绝，请核对权限和输入",
          );
        }
      }
      setOpen(false);
      pending.current = null;
      setLocked(false);
      onSaved();
    } catch (e) {
      setError(
        (pending.current
          ? "提交结果尚未确认，输入已保留，请点击保存重试同一请求。"
          : (e as Error).message) + reference,
      );
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }
  return (
    <>
      <Button
        size={selected ? "small" : undefined}
        onClick={begin}
        disabled={open || busy}
      >
        {selected
          ? selected.kind === "CAMPUS"
            ? "编辑校区资料"
            : "改名"
          : (label ?? "新增校区 / 部门")}
      </Button>
      <Modal
        title={
          selected
            ? selected.kind === "CAMPUS"
              ? "校区资料"
              : "组织改名"
            : "新增校区 / 部门"
        }
        open={open}
        onCancel={() => {
          if (!locked && !busy) setOpen(false);
        }}
        closable={!locked && !busy}
        keyboard={!locked && !busy}
        mask={{ closable: false }}
        footer={
          <Space>
            <Button disabled={locked || busy} onClick={() => setOpen(false)}>
              取消
            </Button>
            <Button type="primary" loading={busy} onClick={() => form.submit()}>
              保存
            </Button>
          </Space>
        }
      >
        {error ? <Alert title={error} type="error" showIcon /> : null}
        <Form
          form={form}
          layout="vertical"
          onFinish={save}
          disabled={busy || locked}
        >
          {!selected && !schoolId ? (
            <Form.Item
              name="schoolId"
              label="所属学校"
              rules={[{ required: true, message: "请选择学校" }]}
            >
              <Select
                disabled={locked || busy}
                showSearch={{
                  filterOption: false,
                  onSearch: setSchoolSearch,
                }}
                placeholder="输入学校名称查找"
                loading={schoolOptions.isFetching}
                options={(schoolOptions.data ?? []).map((unit) => ({
                  value: unit.id,
                  label: unit.name,
                }))}
              />
            </Form.Item>
          ) : (
            <Form.Item name="schoolId" hidden>
              <Input type="hidden" />
            </Form.Item>
          )}
          {!selected && !kind ? (
            <Form.Item name="kind" label="类型" rules={[{ required: true }]}>
              <Select
                disabled={locked || busy}
                options={[
                  { value: "CAMPUS", label: "校区" },
                  { value: "DEPARTMENT", label: "部门" },
                ]}
              />
            </Form.Item>
          ) : (
            <Form.Item name="kind" hidden>
              <Input type="hidden" />
            </Form.Item>
          )}
          <Form.Item
            name="name"
            label="名称"
            rules={[
              { required: true, whitespace: true, message: "请输入名称" },
              { max: 100, message: "名称最多100字符" },
            ]}
          >
            <Input disabled={locked || busy} maxLength={100} />
          </Form.Item>
          {selected?.kind === "CAMPUS" ? (
            <>
              <Form.Item
                name="shortName"
                label="校区简称"
                rules={[{ max: 20 }]}
              >
                <Input maxLength={20} />
              </Form.Item>
              <Form.Item name="code" label="校区编码" rules={[{ max: 50 }]}>
                <Input maxLength={50} placeholder="同校校区内唯一，可后补" />
              </Form.Item>
              <Form.Item
                name="contactPhone"
                label="联系电话"
                rules={[{ max: 50 }]}
              >
                <Input maxLength={50} />
              </Form.Item>
              <Form.Item name="address" label="地址" rules={[{ max: 200 }]}>
                <Input maxLength={200} />
              </Form.Item>
              <Form.Item name="managerEmployeeId" label="负责人员工关联">
                <Select
                  allowClear
                  showSearch={{
                    filterOption: false,
                    onSearch: setManagerSearch,
                  }}
                  placeholder="选择同校在职员工；未匹配可只保留原姓名"
                  loading={managerOptions.isFetching}
                  options={(managerOptions.data ?? []).map((item) => ({
                    value: item.id,
                    label: item.name,
                  }))}
                  onChange={(value) => {
                    const employee = (managerOptions.data ?? []).find(
                      (item) => item.id === value,
                    );
                    if (employee)
                      form.setFieldValue("managerName", employee.name);
                  }}
                />
              </Form.Item>
              <Form.Item
                name="managerName"
                label="负责人原姓名（未匹配时保留）"
                rules={[{ max: 100 }]}
              >
                <Input maxLength={100} />
              </Form.Item>
              <Form.Item
                name="longitude"
                label="经度"
                rules={[coordinateRule(180)]}
              >
                <Input inputMode="decimal" />
              </Form.Item>
              <Form.Item
                name="latitude"
                label="纬度"
                rules={[coordinateRule(90)]}
              >
                <Input inputMode="decimal" />
              </Form.Item>
              <Form.Item
                name="schoolLicenseNumber"
                label="办学许可证编号"
                rules={[{ max: 50 }]}
              >
                <Input maxLength={50} />
              </Form.Item>
              <Form.Item name="postalCode" label="邮编" rules={[{ max: 50 }]}>
                <Input maxLength={50} />
              </Form.Item>
              <Form.Item
                name="busRoutes"
                label="公交线路"
                rules={[{ max: 300 }]}
              >
                <Input maxLength={300} />
              </Form.Item>
            </>
          ) : null}
        </Form>
      </Modal>
    </>
  );
}
