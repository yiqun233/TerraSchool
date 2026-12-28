import { useSchoolId } from "../../app/school";
import { useRef, useState } from "react";
import {
  Alert,
  Button,
  Checkbox,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  StatusTag,
  Toolbar,
} from "../../shared/ui/Page";
import { newRequestId } from "../../shared/ids";
import {
  parseDictionaryImportCsv,
  type DictionaryImportCsvRow,
} from "./DictionaryImportCsv";

type Item = components["schemas"]["Item"];
type CreateItem = components["schemas"]["CreateItem"];
type Scope = "SCHOOL" | "TENANT";

const dictionaryCatalog = [
  { code: "CUSTOMER_TYPE", label: "客户类型" },
  { code: "CUSTOMER_NO_SIGN_REASON", label: "未签约原因" },
  { code: "CUSTOMER_STATUS", label: "客户状态" },
  { code: "ATTENDANCE_REASON", label: "缺勤与请假原因" },
  { code: "ENROLLMENT_REASON", label: "报名与退班原因" },
  { code: "PAYMENT_METHOD", label: "收款方式显示名称" },
  { code: "AMOUNT_TYPE", label: "金额类型显示名称" },
];

export function DictionaryWorkspace({ identityKey }: { identityKey: string }) {
  const cache = useQueryClient();
  const [scope, setScope] = useState<Scope>("SCHOOL");
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [dictionaryCode, setDictionaryCode] = useState("CUSTOMER_STATUS");
  const [searchText, setSearchText] = useState("");
  const [includeInactive, setIncludeInactive] = useState(false);
  const [error, setError] = useState("");
  const [importError, setImportError] = useState("");
  const [importNotice, setImportNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const [editing, setEditing] = useState<Item>();
  const [importOpen, setImportOpen] = useState(false);
  const [importRows, setImportRows] = useState<DictionaryImportCsvRow[]>([]);
  const [importRequestId, setImportRequestId] = useState<string>();
  const importFile = useRef<HTMLInputElement>(null);
  const [createForm] = Form.useForm<CreateItem>();
  const [editForm] = Form.useForm<{
    label: string;
    sortOrder: number;
    active: boolean;
  }>();
  const pendingCreate = useRef<
    | {
        payload: CreateItem;
        key: string;
        requestId: string;
      }
    | undefined
  >(undefined);
  const inFlight = useRef(false);

  const capabilities = useQuery({
    queryKey: ["organization-capabilities", identityKey],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/capabilities",
        { signal },
      );
      if (!response.ok) throw new Error("当前账号没有组织维护权限");
      return data;
    },
  });
  const schools = useQuery({
    queryKey: ["dictionary-schools", identityKey],
    enabled: !!capabilities.data,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/school-options",
        { signal, params: { query: { search: "" } } },
      );
      if (!response.ok) throw new Error("无法读取学校选项");
      const allowed = new Set(capabilities.data?.editableSchoolIds ?? []);
      return (data ?? []).filter((school) => allowed.has(school.id ?? ""));
    },
  });
  const tenantCapabilities = useQuery({
    queryKey: ["organization-tenant-dictionary-capabilities", identityKey],
    enabled: !!capabilities.data,
    retry: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/tenant/dictionary-capabilities",
        { signal },
      );
      if (!response.ok) throw new Error("无法读取租户字典维护权限");
      return data;
    },
  });
  const availableSchools = schools.data ?? [];
  const effectiveSchoolId = schoolId || availableSchools[0]?.id || "";
  const validDictionaryCode = /^[A-Z][A-Z0-9_]{0,63}$/.test(dictionaryCode);
  const items = useQuery({
    queryKey: [
      "organization-dictionary-items",
      identityKey,
      effectiveSchoolId,
      dictionaryCode,
      includeInactive,
      scope,
    ],
    enabled: (scope === "TENANT" || !!effectiveSchoolId) && validDictionaryCode,
    queryFn: async ({ signal }) => {
      const { data, response } =
        scope === "TENANT"
          ? await api.GET(
              "/api/organization/tenant/dictionaries/{dictionaryCode}/items",
              {
                signal,
                params: {
                  path: { dictionaryCode },
                  query: { includeInactive },
                },
              },
            )
          : await api.GET(
              "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items",
              {
                signal,
                params: {
                  path: { schoolId: effectiveSchoolId, dictionaryCode },
                  query: { includeInactive },
                },
              },
            );
      if (!response.ok) throw new Error("无法读取字典项，请核对学校权限");
      return data ?? [];
    },
  });
  const visibleItems = (items.error ? [] : (items.data ?? [])).filter(
    (item) => {
      const search = searchText.trim().toLocaleLowerCase();
      return (
        !search ||
        item.itemCode?.toLocaleLowerCase().includes(search) ||
        item.label?.toLocaleLowerCase().includes(search)
      );
    },
  );

  async function create(values: CreateItem) {
    if (
      inFlight.current ||
      (scope === "SCHOOL" && !effectiveSchoolId) ||
      (scope === "TENANT" &&
        !tenantCapabilities.data?.canManageTenantDefaults) ||
      !validDictionaryCode
    )
      return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      const payload = {
        itemCode: values.itemCode?.trim().toUpperCase(),
        label: values.label?.trim(),
        sortOrder: values.sortOrder ?? 0,
      };
      const key = JSON.stringify([
        scope,
        effectiveSchoolId,
        dictionaryCode,
        payload,
      ]);
      if (pendingCreate.current?.key !== key)
        pendingCreate.current = {
          key,
          payload,
          requestId: newRequestId(),
        };
      const token = await csrf();
      const body = {
        ...pendingCreate.current.payload,
        requestId: pendingCreate.current.requestId,
      };
      const result =
        scope === "TENANT"
          ? await api.POST(
              "/api/organization/tenant/dictionaries/{dictionaryCode}/items",
              {
                params: { path: { dictionaryCode } },
                headers: { [token.headerName!]: token.token! },
                body,
              },
            )
          : await api.POST(
              "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items",
              {
                params: {
                  path: { schoolId: effectiveSchoolId, dictionaryCode },
                },
                headers: { [token.headerName!]: token.token! },
                body,
              },
            );
      if (!result.response.ok) {
        if (result.response.status >= 500 || result.response.status === 408)
          throw new Error("提交结果未确认；请保留输入并重试同一条请求");
        pendingCreate.current = undefined;
        throw new Error(
          result.response.status === 409
            ? "字典代码已存在或请求身份与原提交不符"
            : "新增被拒绝，请检查权限和输入",
        );
      }
      pendingCreate.current = undefined;
      createForm.resetFields();
      await cache.invalidateQueries({
        queryKey: ["organization-dictionary-items"],
      });
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  function beginEdit(item: Item) {
    setEditing(item);
    editForm.setFieldsValue({
      label: item.label ?? "",
      sortOrder: item.sortOrder ?? 0,
      active: item.active ?? true,
    });
  }

  async function update(values: {
    label: string;
    sortOrder: number;
    active: boolean;
  }) {
    if (!editing || inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await api.POST(
        "/api/organization/dictionary-items/{id}/update",
        {
          params: { path: { id: editing.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: editing.version,
            label: values.label.trim(),
            sortOrder: values.sortOrder ?? 0,
            active: values.active,
          },
        },
      );
      if (!result.response.ok)
        throw new Error(
          result.response.status === 409
            ? "字典项已被其他人修改，请刷新后重新编辑"
            : "保存被拒绝，请检查权限和输入",
        );
      setEditing(undefined);
      await cache.invalidateQueries({
        queryKey: ["organization-dictionary-items"],
      });
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  async function readImportFile(file?: File) {
    if (!file) return;
    setImportError("");
    setImportNotice("");
    setImportRows([]);
    setImportRequestId(undefined);
    try {
      if (file.size > 1_000_000) throw new Error("CSV 文件不能超过 1 MB。");
      const csv = await new Promise<string>((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () =>
          typeof reader.result === "string"
            ? resolve(reader.result)
            : reject(new Error("无法读取 CSV 文件内容。"));
        reader.onerror = () => reject(new Error("无法读取 CSV 文件内容。"));
        reader.readAsText(file, "UTF-8");
      });
      setImportRows(parseDictionaryImportCsv(csv));
      setImportRequestId(newRequestId());
    } catch (cause) {
      setImportError(
        cause instanceof Error ? cause.message : "无法读取 CSV 文件。",
      );
    } finally {
      if (importFile.current) importFile.current.value = "";
    }
  }

  function downloadImportTemplate() {
    const blob = new Blob(
      ["\uFEFF代码,名称,排序\r\nCASH,现金,10\r\nBANK,银行转账,20\r\n"],
      { type: "text/csv;charset=utf-8" },
    );
    const href = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = href;
    link.download = "字典项导入模板.csv";
    link.click();
    URL.revokeObjectURL(href);
  }

  async function importDictionaryItems() {
    if (
      !importRows.length ||
      !importRequestId ||
      inFlight.current ||
      (scope === "SCHOOL" && !effectiveSchoolId) ||
      (scope === "TENANT" && !tenantCapabilities.data?.canManageTenantDefaults)
    )
      return;
    inFlight.current = true;
    setBusy(true);
    setImportError("");
    try {
      const token = await csrf();
      const result =
        scope === "TENANT"
          ? await api.POST(
              "/api/organization/tenant/dictionaries/{dictionaryCode}/items/import",
              {
                params: { path: { dictionaryCode } },
                headers: { [token.headerName!]: token.token! },
                body: { requestId: importRequestId, rows: importRows },
              },
            )
          : await api.POST(
              "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items/import",
              {
                params: {
                  path: { schoolId: effectiveSchoolId, dictionaryCode },
                },
                headers: { [token.headerName!]: token.token! },
                body: { requestId: importRequestId, rows: importRows },
              },
            );
      if (!result.response.ok || !result.data) {
        setImportError(
          result.response.status === 409
            ? "目录已有同代码，整批未写入。请调整 CSV 后重新选择文件。"
            : "导入结果未确认。保留当前文件并重试同一请求。",
        );
        if (result.response.status === 409) setImportRequestId(undefined);
        return;
      }
      setImportNotice(
        `已导入 ${result.data.importedCount ?? 0} 条字典项${result.data.replayed ? "（重复提交已安全识别）" : ""}。`,
      );
      setImportOpen(false);
      setImportRows([]);
      setImportRequestId(undefined);
      await cache.invalidateQueries({
        queryKey: ["organization-dictionary-items"],
      });
    } catch {
      setImportError(
        "导入结果未确认。保留当前文件并重试同一请求，系统会避免重复写入。",
      );
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  if (
    capabilities.isPending ||
    schools.isPending ||
    (!!capabilities.data && tenantCapabilities.isPending)
  )
    return (
      <PageState
        title="统一字典"
        description="正在确认当前账号的字典维护范围…"
        loading
      />
    );
  if (capabilities.error || schools.error)
    return (
      <PageState
        title="统一字典"
        stateTitle="无法读取字典维护权限"
        stateHint={(capabilities.error ?? schools.error)?.message}
        action={
          <Button
            onClick={() => {
              void capabilities.refetch();
              void schools.refetch();
            }}
          >
            重试
          </Button>
        }
      />
    );
  if (
    availableSchools.length === 0 &&
    !tenantCapabilities.data?.canManageTenantDefaults
  )
    return (
      <PageState
        title="统一字典"
        stateTitle="当前范围内没有可维护的学校"
        stateHint="需要组织维护权限与学校范围；请联系机构管理员开通。"
      />
    );

  return (
    <Page>
      <PageHeader
        title="统一字典"
        description="维护租户默认字典和学校补充项。代码创建后不可改名或复用；停用保留历史引用。"
      />
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {importNotice ? (
        <Alert title={importNotice} type="success" showIcon />
      ) : null}
      <Toolbar>
        {tenantCapabilities.data?.canManageTenantDefaults ? (
          <Select
            aria-label="字典适用范围"
            style={{ width: 160 }}
            value={scope}
            options={[
              { value: "SCHOOL", label: "学校补充" },
              { value: "TENANT", label: "租户默认" },
            ]}
            onChange={(value: Scope) => setScope(value)}
          />
        ) : null}
        {scope === "SCHOOL"
          ? !globalSchool && (
              <Select
                aria-label="学校"
                style={{ width: 240 }}
                value={effectiveSchoolId || undefined}
                loading={schools.isFetching}
                placeholder="选择学校"
                options={availableSchools.map((school) => ({
                  value: school.id,
                  label: school.name,
                }))}
                onChange={(value) => setSchoolId(value)}
              />
            )
          : null}
        <Input
          aria-label="字典代码"
          style={{ width: 220 }}
          value={dictionaryCode}
          maxLength={64}
          onChange={(event) =>
            setDictionaryCode(event.target.value.toUpperCase())
          }
        />
        <Select
          aria-label="常用中文目录"
          allowClear
          showSearch
          optionFilterProp="label"
          style={{ width: 220 }}
          placeholder="选择常用中文目录"
          value={
            dictionaryCatalog.some((item) => item.code === dictionaryCode)
              ? dictionaryCode
              : undefined
          }
          options={dictionaryCatalog.map((item) => ({
            value: item.code,
            label: `${item.label}（${item.code}）`,
          }))}
          onChange={(value?: string) => {
            if (value) setDictionaryCode(value);
          }}
        />
        <Input
          aria-label="搜索字典项"
          style={{ width: 220 }}
          value={searchText}
          placeholder="搜索代码或名称"
          onChange={(event) => setSearchText(event.target.value)}
        />
        <Checkbox
          checked={includeInactive}
          onChange={(event) => setIncludeInactive(event.target.checked)}
        >
          包含已停用
        </Checkbox>
      </Toolbar>
      <Typography.Text type="secondary">
        {scope === "TENANT"
          ? "租户默认项对所有学校生效；学校可补充不同代码的本地项。租户范围变更须具备覆盖全部学校的维护权限。"
          : "本校列表同时显示租户默认项；可新增学校补充项，不能重复租户默认代码。字典项停用后退出新选项并保留历史引用。"}
      </Typography.Text>
      {!validDictionaryCode ? (
        <Alert
          title="字典代码须为大写字母、数字和下划线，且以字母开头"
          type="warning"
        />
      ) : null}
      <Panel ariaLabel="字典项列表">
        <div
          style={{
            display: "flex",
            justifyContent: "flex-end",
            padding: "12px 16px 0",
          }}
        >
          <Button
            disabled={
              !validDictionaryCode ||
              (scope === "SCHOOL" && !effectiveSchoolId) ||
              (scope === "TENANT" &&
                !tenantCapabilities.data?.canManageTenantDefaults)
            }
            onClick={() => {
              setImportRows([]);
              setImportRequestId(undefined);
              setImportError("");
              setImportOpen(true);
            }}
          >
            批量导入 CSV
          </Button>
        </div>
        <div style={{ padding: 16, borderBottom: "1px solid var(--ts-line)" }}>
          <Form
            form={createForm}
            layout="inline"
            onFinish={create}
            disabled={busy}
          >
            <Form.Item
              name="itemCode"
              rules={[
                { required: true, message: "请输入稳定代码" },
                {
                  pattern: /^[A-Za-z][A-Za-z0-9_]{0,63}$/,
                  message: "代码须以字母开头",
                },
              ]}
            >
              <Input
                aria-label="新增代码"
                placeholder="稳定代码"
                maxLength={64}
              />
            </Form.Item>
            <Form.Item
              name="label"
              rules={[
                { required: true, whitespace: true, message: "请输入显示名称" },
              ]}
            >
              <Input
                aria-label="新增名称"
                placeholder="显示名称"
                maxLength={100}
              />
            </Form.Item>
            <Form.Item name="sortOrder" initialValue={0}>
              <InputNumber aria-label="新增排序" min={0} max={1_000_000} />
            </Form.Item>
            <Button
              htmlType="submit"
              type="primary"
              loading={busy}
              disabled={
                !validDictionaryCode ||
                (scope === "SCHOOL" && !effectiveSchoolId) ||
                (scope === "TENANT" &&
                  !tenantCapabilities.data?.canManageTenantDefaults)
              }
            >
              {scope === "TENANT" ? "新增租户默认项" : "新增学校补充项"}
            </Button>
          </Form>
        </div>
        {items.error ? (
          <Alert
            type="error"
            showIcon
            title={items.error.message}
            action={<Button onClick={() => void items.refetch()}>重试</Button>}
          />
        ) : (
          <Table<Item>
            scroll={{ x: 800 }}
            rowKey={(item) => item.id ?? ""}
            size="small"
            loading={items.isFetching}
            dataSource={visibleItems}
            columns={[
              { title: "代码", dataIndex: "itemCode" },
              { title: "名称", dataIndex: "label" },
              {
                title: "来源",
                render: (_: unknown, item: Item) =>
                  item.tenantDefault ? "租户默认" : "学校补充",
              },
              { title: "排序", dataIndex: "sortOrder" },
              {
                title: "状态",
                dataIndex: "active",
                render: (active: boolean) =>
                  active ? (
                    <StatusTag tone="ok">启用</StatusTag>
                  ) : (
                    <StatusTag tone="neutral">停用</StatusTag>
                  ),
              },
              {
                title: "版本",
                dataIndex: "version",
              },
              {
                title: "操作",
                render: (_: unknown, item: Item) => (
                  <Button
                    disabled={scope === "SCHOOL" && !!item.tenantDefault}
                    onClick={() => beginEdit(item)}
                  >
                    编辑
                  </Button>
                ),
              },
            ]}
            locale={{
              emptyText: searchText
                ? "没有匹配的字典项"
                : "当前字典代码暂无字典项",
            }}
          />
        )}
      </Panel>
      <Modal
        title={`编辑字典项 ${editing?.itemCode ?? ""}`}
        open={!!editing}
        onCancel={() => setEditing(undefined)}
        onOk={() => void editForm.submit()}
        confirmLoading={busy}
      >
        <Form
          form={editForm}
          layout="vertical"
          onFinish={update}
          disabled={busy}
        >
          <Form.Item
            label="显示名称"
            name="label"
            rules={[{ required: true, whitespace: true }]}
          >
            <Input maxLength={100} />
          </Form.Item>
          <Form.Item label="排序" name="sortOrder" rules={[{ required: true }]}>
            <InputNumber min={0} max={1_000_000} style={{ width: "100%" }} />
          </Form.Item>
          <Form.Item label="状态" name="active" valuePropName="checked">
            <Checkbox>启用</Checkbox>
          </Form.Item>
        </Form>
      </Modal>
      <Modal
        title={`批量导入：${dictionaryCode}`}
        open={importOpen}
        width={720}
        onCancel={() => {
          if (busy) return;
          setImportOpen(false);
          setImportRows([]);
          setImportRequestId(undefined);
          setImportError("");
        }}
        onOk={() => void importDictionaryItems()}
        okText={`确认导入 ${importRows.length} 条`}
        okButtonProps={{
          disabled: busy || !importRows.length || !importRequestId,
        }}
        confirmLoading={busy}
      >
        <Space orientation="vertical" style={{ width: "100%" }}>
          <Alert
            type="info"
            showIcon
            title="CSV 列为“代码、名称、排序”，最多 500 行。确认前只预览；服务端会重新校验，发生冲突时整批不写入。"
          />
          <Space wrap>
            <Button disabled={busy} onClick={() => importFile.current?.click()}>
              选择 CSV 文件
            </Button>
            <Button disabled={busy} onClick={downloadImportTemplate}>
              下载 CSV 模板
            </Button>
          </Space>
          <input
            ref={importFile}
            type="file"
            accept=".csv,text/csv"
            aria-label="字典 CSV 文件"
            hidden
            onChange={(event) =>
              void readImportFile(event.currentTarget.files?.[0])
            }
          />
          {importError ? (
            <Alert type="error" showIcon title={importError} />
          ) : null}
          {importRows.length ? (
            <>
              <Typography.Text type="secondary">
                已预览 {importRows.length}{" "}
                条；目录代码重复或与现存项冲突时，整批将被拒绝。
              </Typography.Text>
              <Table<DictionaryImportCsvRow>
                scroll={{ x: 680 }}
                size="small"
                rowKey="itemCode"
                dataSource={importRows}
                pagination={{ pageSize: 10, showSizeChanger: false }}
                columns={[
                  { title: "代码", dataIndex: "itemCode" },
                  { title: "名称", dataIndex: "label" },
                  { title: "排序", dataIndex: "sortOrder" },
                ]}
              />
            </>
          ) : null}
        </Space>
      </Modal>
    </Page>
  );
}
