import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Form, Modal, Select, Space, Typography } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";

type Scope = components["schemas"]["CurriculumScope"];
type ScopePreview = components["schemas"]["CurriculumScopePreview"];

type Draft = {
  scopes: Scope[];
};

const modes = [
  { value: "SELECTED", label: "指定教学项目" },
  { value: "ALL_AVAILABLE", label: "本校当前及未来全部教学项目" },
];

function describe(
  scope: Scope,
  schools: Map<string, string>,
  curricula: Map<string, string>,
) {
  const schoolId = scope.schoolId ?? "";
  const school = schools.get(schoolId) ?? `学校 ${schoolId.slice(0, 8)}`;
  const names = (mode?: string, ids?: string[]) =>
    mode === "ALL_AVAILABLE"
      ? "当前及未来全部教学项目"
      : ids?.length
        ? ids
            .map((id) => curricula.get(id) ?? `项目 ${id.slice(0, 8)}`)
            .join("、")
        : "无教学项目";
  return `${school}：查看 ${names(scope.readMode, scope.readCurriculumIds)}；维护 ${names(scope.maintainMode, scope.maintainCurriculumIds)}`;
}

export function RoleCurriculumScopeEditor({
  roleId,
  roleVersion,
  onSaved,
}: {
  roleId: string;
  roleVersion: number;
  onSaved: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [preview, setPreview] = useState<ScopePreview>();
  const [form] = Form.useForm<Draft>();
  const [schoolSearch, setSchoolSearch] = useState("");
  const scopes = useQuery({
    queryKey: ["role-curriculum-scopes", roleId],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/role-templates/{id}/curriculum-scopes",
        { signal, params: { path: { id: roleId } } },
      );
      if (!response.ok || !data) throw new Error("无法读取角色教学项目范围");
      return data;
    },
  });
  const schools = useQuery({
    queryKey: ["authorization-schools", schoolSearch],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/schools", {
        signal,
        params: { query: { search: schoolSearch } },
      });
      if (!response.ok || !data) throw new Error("无法读取可管理学校");
      return data;
    },
  });
  const values = Form.useWatch("scopes", form) ?? scopes.data ?? [];
  const lookupScopes = [
    ...values,
    ...(preview?.before ?? []),
    ...(preview?.after ?? []),
  ];
  const schoolIds = [
    ...new Set(lookupScopes.map((scope) => scope.schoolId).filter(Boolean)),
  ].slice(0, 200) as string[];
  const selectedSchools = useQuery({
    queryKey: ["authorization-team-school-options", schoolIds],
    enabled: open && schoolIds.length > 0,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/team-school-options",
        { signal, params: { query: { schoolIds } } },
      );
      if (!response.ok || !data)
        throw new Error("无法读取已配置范围的学校名称");
      return data;
    },
  });
  const curricula = useQuery({
    queryKey: ["authorization-curriculum-options", schoolIds],
    enabled: open && schoolIds.length > 0,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/product/curriculum-role-scope-options",
        { signal, params: { query: { schoolIds } } },
      );
      if (!response.ok || !data) throw new Error("无法读取教学项目选项");
      return data;
    },
  });

  useEffect(() => {
    if (scopes.data) {
      form.setFieldsValue({ scopes: scopes.data });
      setPreview(undefined);
    }
  }, [form, scopes.data]);

  const schoolOptions = [
    ...(schools.data ?? []).map((school) => ({
      value: school.id!,
      label: school.name!,
    })),
    ...(selectedSchools.data ?? []).map((school) => ({
      value: school.id!,
      label: school.name!,
    })),
  ].filter(
    (option, index, all) =>
      all.findIndex((candidate) => candidate.value === option.value) === index,
  );
  const courseOptions = (schoolId?: string) =>
    (curricula.data ?? [])
      .filter((item) => item.schoolId === schoolId)
      .map((item) => ({
        value: item.id!,
        label: `${item.name}${item.active ? "" : "（已停用）"}`,
      }));
  const schoolNames = new Map(
    schoolOptions.map((option) => [option.value, option.label]),
  );
  const curriculumNames = new Map(
    (curricula.data ?? []).map((item) => [
      item.id ?? "",
      item.name ?? "教学项目",
    ]),
  );

  async function previewScopes() {
    setBusy(true);
    setError("");
    setPreview(undefined);
    try {
      const values = await form.validateFields();
      const normalizedScopes = (values.scopes ?? []).map((scope) => ({
        ...scope,
        readCurriculumIds:
          scope.readMode === "SELECTED" ? (scope.readCurriculumIds ?? []) : [],
        maintainCurriculumIds:
          scope.maintainMode === "SELECTED"
            ? (scope.maintainCurriculumIds ?? [])
            : [],
      }));
      const token = await csrf();
      const result = await api.POST(
        "/api/authorization/role-templates/{id}/curriculum-scopes/preview",
        {
          params: { path: { id: roleId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedRoleVersion: roleVersion,
            scopes: normalizedScopes,
          },
        },
      );
      if (!result.response.ok || !result.data) {
        const code = (result.error as { code?: string } | undefined)?.code;
        setError(
          code === "ROLE_VERSION_CONFLICT"
            ? "角色定义已变化，请关闭后重新读取"
            : "范围影响预览失败，请检查学校和教学项目",
        );
        return;
      }
      setPreview(result.data);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "范围影响预览失败");
    } finally {
      setBusy(false);
    }
  }

  async function saveScopes() {
    if (!preview) return;
    setBusy(true);
    setError("");
    try {
      const values = await form.validateFields();
      const normalizedScopes = (values.scopes ?? []).map((scope) => ({
        ...scope,
        readCurriculumIds:
          scope.readMode === "SELECTED" ? (scope.readCurriculumIds ?? []) : [],
        maintainCurriculumIds:
          scope.maintainMode === "SELECTED"
            ? (scope.maintainCurriculumIds ?? [])
            : [],
      }));
      const token = await csrf();
      const result = await api.POST(
        "/api/authorization/role-templates/{id}/curriculum-scopes/replace",
        {
          params: { path: { id: roleId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedRoleVersion: roleVersion,
            scopes: normalizedScopes,
            impactToken: preview.impactToken,
          },
        },
      );
      if (!result.response.ok || !result.data) {
        const code = (result.error as { code?: string } | undefined)?.code;
        setError(
          code === "ROLE_IMPACT_CHANGED"
            ? "角色范围或已分配账号已变化，请重新预览"
            : code === "ROLE_VERSION_CONFLICT"
              ? "角色定义已变化，请关闭后重新读取"
              : "教学项目范围保存失败，请核对委派范围后重试",
        );
        setPreview(undefined);
        return;
      }
      setOpen(false);
      setPreview(undefined);
      onSaved();
    } catch (reason) {
      setError(
        reason instanceof Error ? reason.message : "教学项目范围保存失败",
      );
    } finally {
      setBusy(false);
    }
  }

  function close() {
    if (busy) return;
    setOpen(false);
    setPreview(undefined);
    setError("");
  }

  return (
    <>
      <Button
        onClick={() => {
          setError("");
          setOpen(true);
        }}
      >
        配置教学项目范围
      </Button>
      <Modal
        title="角色教学项目范围"
        width={760}
        open={open}
        onCancel={close}
        mask={{ closable: !busy }}
        closable={!busy}
        keyboard={!busy}
        footer={
          <Space>
            <Button disabled={busy} onClick={close}>
              取消
            </Button>
            <Button
              disabled={busy || scopes.isLoading}
              onClick={() => void previewScopes()}
            >
              预览影响
            </Button>
            <Button
              type="primary"
              disabled={busy || !preview}
              onClick={() => void saveScopes()}
            >
              保存范围
            </Button>
          </Space>
        }
      >
        <Typography.Paragraph>
          每所学校可分别设置查看和维护的教学项目。未配置的学校沿用学校级权限；指定范围留空表示无项目。维护范围会与查看范围求交。
        </Typography.Paragraph>
        {error ? <Alert type="error" showIcon title={error} /> : null}
        {scopes.error ||
        schools.error ||
        selectedSchools.error ||
        curricula.error ? (
          <Alert
            type="error"
            showIcon
            title={
              scopes.error?.message ??
              schools.error?.message ??
              selectedSchools.error?.message ??
              curricula.error?.message
            }
          />
        ) : null}
        {scopes.isLoading ? <p role="status">正在读取角色范围…</p> : null}
        {preview ? (
          <Alert
            type="info"
            showIcon
            title={`预览已绑定角色版本 ${preview.roleVersion}，影响 ${preview.affectedAccounts} 个已分配账号。`}
            description={
              <>
                <Typography.Text strong>变更前</Typography.Text>
                <ul>
                  {(preview.before ?? []).map((scope) => (
                    <li key={`before-${scope.schoolId}`}>
                      {describe(scope, schoolNames, curriculumNames)}
                    </li>
                  ))}
                  {!preview.before?.length ? (
                    <li>无教学项目范围配置（沿用学校级权限）</li>
                  ) : null}
                </ul>
                <Typography.Text strong>变更后</Typography.Text>
                <ul>
                  {(preview.after ?? []).map((scope) => (
                    <li key={`after-${scope.schoolId}`}>
                      {describe(scope, schoolNames, curriculumNames)}
                    </li>
                  ))}
                  {!preview.after?.length ? (
                    <li>无教学项目范围配置（沿用学校级权限）</li>
                  ) : null}
                </ul>
              </>
            }
          />
        ) : null}
        <Form<Draft>
          form={form}
          layout="vertical"
          disabled={busy || scopes.isLoading}
          initialValues={{ scopes: [] }}
          onValuesChange={() => setPreview(undefined)}
        >
          <Form.List name="scopes">
            {(fields, { add, remove }) => (
              <Space orientation="vertical" style={{ width: "100%" }}>
                {fields.map((field) => {
                  const scope = values[field.name];
                  const options = courseOptions(scope?.schoolId);
                  return (
                    <div
                      key={field.key}
                      style={{
                        border: "1px solid #d9d9d9",
                        padding: 12,
                        borderRadius: 6,
                      }}
                    >
                      <Form.Item
                        name={[field.name, "schoolId"]}
                        label="范围学校"
                        rules={[{ required: true, message: "请选择学校" }]}
                      >
                        <Select
                          aria-label="教学项目范围学校"
                          showSearch={{
                            filterOption: false,
                            onSearch: setSchoolSearch,
                          }}
                          options={schoolOptions}
                          loading={schools.isFetching}
                          onChange={() => {
                            form.setFieldValue(
                              ["scopes", field.name, "readCurriculumIds"],
                              [],
                            );
                            form.setFieldValue(
                              ["scopes", field.name, "maintainCurriculumIds"],
                              [],
                            );
                          }}
                        />
                      </Form.Item>
                      <Form.Item
                        name={[field.name, "readMode"]}
                        label="可查看教学项目范围"
                        rules={[{ required: true, message: "请选择查看范围" }]}
                      >
                        <Select
                          aria-label="可查看教学项目范围模式"
                          options={modes}
                          onChange={() =>
                            form.setFieldValue(
                              ["scopes", field.name, "readCurriculumIds"],
                              [],
                            )
                          }
                        />
                      </Form.Item>
                      {scope?.readMode === "SELECTED" ? (
                        <Form.Item
                          name={[field.name, "readCurriculumIds"]}
                          label="可查看教学项目"
                        >
                          <Select
                            aria-label="可查看教学项目"
                            mode="multiple"
                            options={options}
                            loading={curricula.isFetching}
                            placeholder="选择项目；留空表示无项目数据"
                          />
                        </Form.Item>
                      ) : null}
                      <Form.Item
                        name={[field.name, "maintainMode"]}
                        label="可维护教学项目范围"
                        rules={[{ required: true, message: "请选择维护范围" }]}
                      >
                        <Select
                          aria-label="可维护教学项目范围模式"
                          options={modes}
                          onChange={() =>
                            form.setFieldValue(
                              ["scopes", field.name, "maintainCurriculumIds"],
                              [],
                            )
                          }
                        />
                      </Form.Item>
                      {scope?.maintainMode === "SELECTED" ? (
                        <Form.Item
                          name={[field.name, "maintainCurriculumIds"]}
                          label="可维护教学项目"
                        >
                          <Select
                            aria-label="可维护教学项目"
                            mode="multiple"
                            options={options}
                            loading={curricula.isFetching}
                            placeholder="选择项目；留空表示不能维护项目数据"
                          />
                        </Form.Item>
                      ) : null}
                      <Button onClick={() => remove(field.name)}>
                        移除学校范围
                      </Button>
                    </div>
                  );
                })}
                <Button
                  onClick={() =>
                    add({
                      schoolId: undefined,
                      readMode: "ALL_AVAILABLE",
                      readCurriculumIds: [],
                      maintainMode: "ALL_AVAILABLE",
                      maintainCurriculumIds: [],
                    })
                  }
                >
                  添加学校范围
                </Button>
              </Space>
            )}
          </Form.List>
        </Form>
      </Modal>
    </>
  );
}
