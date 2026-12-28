import { useSchoolId } from "../../app/school";
import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Switch,
  Table,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import {
  Page,
  PageHeader,
  PageState,
  Panel,
  StatusTag,
} from "../../shared/ui/Page";
import { newRequestId } from "../../shared/ids";
import {
  parseSourceCategoryImportCsv,
  type SourceCategoryImportCsvRow,
} from "./AdmissionSourceImportCsv";

type Category = components["schemas"]["AdmissionSourceCategoryView"];
type MoveImpact = components["schemas"]["CategoryMoveImpact"];
type ReassignmentImpact =
  components["schemas"]["CustomerSourceReassignmentImpact"];
type ImportPreview = components["schemas"]["SourceCategoryImportPreview"];
type ImportRowResult = components["schemas"]["SourceCategoryImportRowResult"];
type Draft = {
  id: string;
  name: string;
  active: boolean;
  displayOrder: number;
  version: number;
};
type MoveDraft = {
  id: string;
  name: string;
  targetParentId?: string;
  version: number;
};
type ReassignmentDraft = {
  sourceId: string;
  name: string;
  targetCategoryId?: string;
  requestId: string;
};

/** 租户来源分类与学校招生渠道实体分开维护。 */
export function AdmissionSourcesWorkspace({
  accountKey,
  onUnauthorized,
}: {
  accountKey: string;
  onUnauthorized: () => void;
}) {
  const client = useQueryClient();
  const guard = useRef(false);
  const importFile = useRef<HTMLInputElement>(null);
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const [configurationVersion, setConfigurationVersion] = useState(0);
  const [createParentId, setCreateParentId] = useState<string>();
  const [createCode, setCreateCode] = useState("");
  const [createName, setCreateName] = useState("");
  const [createOrder, setCreateOrder] = useState(0);
  const [createRequestId, setCreateRequestId] = useState<string>();
  const [draft, setDraft] = useState<Draft>();
  const [moveDraft, setMoveDraft] = useState<MoveDraft>();
  const [moveImpact, setMoveImpact] = useState<MoveImpact>();
  const [reassignmentDraft, setReassignmentDraft] =
    useState<ReassignmentDraft>();
  const [reassignmentImpact, setReassignmentImpact] =
    useState<ReassignmentImpact>();
  const [importOpen, setImportOpen] = useState(false);
  const [importRows, setImportRows] = useState<SourceCategoryImportCsvRow[]>(
    [],
  );
  const [importPreview, setImportPreview] = useState<ImportPreview>();
  const [importRequestId, setImportRequestId] = useState<string>();
  const [importError, setImportError] = useState("");
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");

  const capabilities = useQuery({
    queryKey: ["channel-schools", accountKey],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/channels/capabilities",
        { signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取学校渠道权限，请联系管理员授权。");
      return data.schools ?? [];
    },
  });
  const schools = capabilities.error ? [] : (capabilities.data ?? []);
  const current = schoolId ?? schools[0]?.id;
  const school = schools.find((item) => item.id === current);
  const tree = useQuery({
    queryKey: ["admission-source-tree", accountKey, current],
    enabled: !!current,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/admissions/sources", {
        params: { query: { schoolId: current! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取来源分类，请检查学校范围或刷新重试。");
      return data;
    },
  });

  useEffect(() => {
    if (!tree.data) return;
    setSelectedIds(
      new Set(
        (tree.data.items ?? [])
          .filter((item) => item.availableInSchool)
          .map((item) => item.id!),
      ),
    );
    setConfigurationVersion(tree.data.schoolConfigurationVersion ?? 0);
  }, [current, tree.data?.schoolConfigurationVersion]);

  const categories = tree.data?.items ?? [];
  const canEditSchool = !!school?.maintainable && !!tree.data && !tree.error;
  const canManageCatalog = !!tree.data?.canManageCatalog && !tree.error;
  const orderedCategories = [...categories].sort(
    (a, b) =>
      (a.level ?? 0) - (b.level ?? 0) ||
      (a.displayOrder ?? 0) - (b.displayOrder ?? 0) ||
      (a.name ?? "").localeCompare(b.name ?? "", "zh-CN"),
  );
  const moveSubtree = new Set<string>(moveDraft ? [moveDraft.id] : []);
  for (const item of orderedCategories) {
    if (item.id && item.parentId && moveSubtree.has(item.parentId))
      moveSubtree.add(item.id);
  }

  async function saveSchoolOptions() {
    if (!current || !canEditSchool || guard.current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/sources/school-options",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            schoolId: current,
            expectedVersion: configurationVersion,
            categoryIds: [...selectedIds],
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (response.status === 409) {
        setNotice("本校可用项已被其他人修改，已刷新数据，请核对后重试。");
        await tree.refetch();
        return;
      }
      if (!response.ok) {
        setNotice("保存未完成，请刷新后核对本校来源可用项。");
        return;
      }
      setNotice("本校来源可用项已保存。");
      await client.invalidateQueries({
        queryKey: ["admission-source-tree", accountKey, current],
      });
    } catch {
      setNotice("保存结果未确认，请刷新核对后再操作。");
      await tree.refetch();
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  async function createCategory() {
    if (!canManageCatalog || guard.current) return;
    const requestId = createRequestId ?? newRequestId();
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      setCreateRequestId(requestId);
      const { response } = await api.POST("/api/admissions/sources", {
        headers: { [token.headerName!]: token.token! },
        body: {
          requestId,
          ...(createParentId ? { parentId: createParentId } : {}),
          code: createCode.trim(),
          name: createName.trim(),
          displayOrder: createOrder,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setNotice(
          response.status === 409
            ? "来源分类已发生变化，请刷新后核对。"
            : response.status >= 500
              ? "创建结果未确认，请保留输入并使用同一请求重试。"
              : "来源分类未创建，请核对编码、名称和上级分类。",
        );
        return;
      }
      setCreateParentId(undefined);
      setCreateCode("");
      setCreateName("");
      setCreateOrder(0);
      setCreateRequestId(undefined);
      setNotice("来源分类已创建。请另行勾选本校可用项并保存。");
      await client.invalidateQueries({ queryKey: ["admission-source-tree"] });
    } catch {
      setNotice("创建结果未确认，请保留输入并使用同一请求重试。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  async function previewSourceImport(rows = importRows) {
    if (!canManageCatalog || !rows.length || guard.current) return;
    guard.current = true;
    setBusy(true);
    setImportError("");
    setImportPreview(undefined);
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/sources/batch/preview",
        {
          headers: { [token.headerName!]: token.token! },
          body: { rows },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setImportError(
          response.status === 403
            ? "当前账号没有维护全租户来源分类的权限。"
            : "预览未完成，请确认文件内容后重试。",
        );
        return;
      }
      setImportPreview(data);
    } catch {
      setImportError("预览结果未确认，请重新计算预览后再导入。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  async function readSourceImportFile(file?: File) {
    if (!file) return;
    setImportError("");
    setImportPreview(undefined);
    setImportRequestId(newRequestId());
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
      const rows = parseSourceCategoryImportCsv(csv);
      setImportRows(rows);
      await previewSourceImport(rows);
    } catch (error) {
      setImportRows([]);
      setImportError(
        error instanceof Error ? error.message : "无法读取 CSV 文件。",
      );
    } finally {
      if (importFile.current) importFile.current.value = "";
    }
  }

  async function importSourceCategories() {
    if (
      !canManageCatalog ||
      !importPreview ||
      !importRequestId ||
      importPreview.invalidRows !== 0 ||
      importPreview.validRows !== importRows.length ||
      guard.current
    )
      return;
    guard.current = true;
    setBusy(true);
    setImportError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/sources/batch",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: importRequestId,
            rows: importRows,
            previewToken: importPreview.previewToken!,
            confirmedRows: importPreview.validRows,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setImportError(
          response.status === 409
            ? "分类目录在预览后已变化，未导入。请重新计算预览后确认。"
            : "整批导入未完成，请重新读取目录并核对结果。",
        );
        setImportPreview(undefined);
        return;
      }
      setImportOpen(false);
      setImportRows([]);
      setImportPreview(undefined);
      setImportRequestId(undefined);
      setNotice(`已导入 ${data.importedCount ?? 0} 条来源分类。`);
      await client.invalidateQueries({ queryKey: ["admission-source-tree"] });
    } catch {
      setImportError(
        "导入结果未确认。请保留当前请求并重试，系统会按请求身份防止重复写入。",
      );
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  function downloadSourceImportTemplate() {
    const blob = new Blob(
      [
        "\uFEFFcode,parentCode,name,displayOrder\r\nexample-root,,线上活动,10\r\nexample-child,example-root,校园讲座,20\r\n",
      ],
      { type: "text/csv;charset=utf-8" },
    );
    const href = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = href;
    link.download = "来源分类导入模板.csv";
    link.click();
    URL.revokeObjectURL(href);
  }

  async function updateCategory() {
    if (!draft || !canManageCatalog || guard.current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/admissions/sources/{id}/update",
        {
          params: { path: { id: draft.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            name: draft.name.trim(),
            active: draft.active,
            displayOrder: draft.displayOrder,
            expectedVersion: draft.version,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setNotice(
          response.status === 409
            ? "分类版本已变化或仍被学校选用，请刷新核对；停用前先从各学校可用项中移除。"
            : "保存未完成，请检查分类状态和名称。",
        );
        await tree.refetch();
        return;
      }
      setNotice("来源分类已更新。");
      setDraft(undefined);
      await client.invalidateQueries({ queryKey: ["admission-source-tree"] });
    } catch {
      setNotice("保存结果未确认，请刷新后核对分类状态。");
      await tree.refetch();
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  async function previewCategoryMove() {
    if (!moveDraft || !canManageCatalog || guard.current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    setMoveImpact(undefined);
    try {
      const { data, response } = await api.GET(
        "/api/admissions/sources/{id}/move-impact",
        {
          params: {
            path: { id: moveDraft.id },
            query: moveDraft.targetParentId
              ? { targetParentId: moveDraft.targetParentId }
              : {},
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setNotice(
          response.status === 409
            ? "来源分类状态已变化，请刷新后重新选择。"
            : "无法计算客户归因影响，请核对上级分类后重试。",
        );
        return;
      }
      setMoveImpact(data);
    } catch {
      setNotice("影响预览未完成，请刷新分类树后重试。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  async function moveCategory() {
    if (!moveDraft || !moveImpact || !canManageCatalog || guard.current) return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/admissions/sources/{id}/move", {
        params: { path: { id: moveDraft.id } },
        headers: { [token.headerName!]: token.token! },
        body: {
          ...(moveDraft.targetParentId
            ? { targetParentId: moveDraft.targetParentId }
            : {}),
          expectedVersion: moveImpact.expectedVersion,
          confirmedAffectedCustomerCount: moveImpact.affectedCustomerCount,
        },
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setNotice(
          response.status === 409
            ? "分类或客户归因已变化，移动未执行。请刷新后重新查看影响并确认。"
            : "分类移动未完成，请刷新后核对当前层级。",
        );
        setMoveImpact(undefined);
        await tree.refetch();
        return;
      }
      setMoveDraft(undefined);
      setMoveImpact(undefined);
      setNotice(
        `分类归属已更新；${moveImpact.affectedCustomerCount ?? 0} 条客户来源统计路径受到影响，客户原有分类记录已保留。`,
      );
      await client.invalidateQueries({ queryKey: ["admission-source-tree"] });
    } catch {
      setNotice("移动结果未确认，请刷新核对分类树后再操作。");
      setMoveImpact(undefined);
      await tree.refetch();
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  async function previewCustomerReassignment() {
    if (
      !reassignmentDraft?.targetCategoryId ||
      !canManageCatalog ||
      guard.current
    )
      return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    setReassignmentImpact(undefined);
    try {
      const { data, response } = await api.GET(
        "/api/admissions/sources/{id}/customer-reassignment-impact",
        {
          params: {
            path: { id: reassignmentDraft.sourceId },
            query: { targetCategoryId: reassignmentDraft.targetCategoryId },
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setNotice(
          response.status === 403
            ? "无权调整该来源下的全部客户，请核对各校渠道和客户维护范围。"
            : "无法计算历史客户归因影响，请刷新分类树后重试。",
        );
        return;
      }
      setReassignmentImpact(data);
    } catch {
      setNotice("影响预览未完成，请刷新分类树后重试。");
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  async function reassignCustomers() {
    if (
      !reassignmentDraft?.targetCategoryId ||
      !reassignmentImpact ||
      !canManageCatalog ||
      reassignmentImpact.affectedCustomerCount === 0 ||
      reassignmentImpact.unavailableSchoolCustomerCount !== 0 ||
      guard.current
    )
      return;
    guard.current = true;
    setBusy(true);
    setNotice("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/sources/{id}/customer-reassignment",
        {
          params: { path: { id: reassignmentDraft.sourceId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: reassignmentDraft.requestId,
            targetCategoryId: reassignmentDraft.targetCategoryId,
            expectedSourceCategoryVersion:
              reassignmentImpact.sourceCategoryVersion,
            expectedTargetCategoryVersion:
              reassignmentImpact.targetCategoryVersion,
            confirmedAffectedCustomerCount:
              reassignmentImpact.affectedCustomerCount,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setNotice(
          response.status === 403
            ? "无权调整该来源下的全部客户，请核对各校渠道和客户维护范围。"
            : response.status === 409
              ? "分类、客户数量或学校可用项已变化，未执行调整。请刷新并重新检查影响。"
              : "归属调整未确认；请使用同一分类组合重试，系统会按请求身份避免重复修改。",
        );
        setReassignmentImpact(undefined);
        await tree.refetch();
        return;
      }
      setNotice(
        `${data.reassignedCustomerCount ?? 0} 条历史客户来源归属已调整，并逐条记录审计。`,
      );
      setReassignmentDraft(undefined);
      setReassignmentImpact(undefined);
      await Promise.all([
        client.invalidateQueries({ queryKey: ["admission-source-tree"] }),
        client.invalidateQueries({ queryKey: ["customers"] }),
        client.invalidateQueries({ queryKey: ["customer-pool"] }),
      ]);
    } catch {
      setNotice(
        "归属调整结果未确认；请保留原分类组合重试，系统会按请求身份避免重复修改。",
      );
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }

  if (capabilities.isPending)
    return (
      <PageState title="客户来源分类" description="正在确认学校范围…" loading />
    );
  if (capabilities.error)
    return (
      <PageState
        title="客户来源分类"
        description="租户分类由各学校共同使用，学校渠道实体在招生渠道页面单独维护。"
        stateTitle="无法读取学校范围"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );

  return (
    <Page>
      <PageHeader
        title="客户来源分类"
        description="维护租户级来源、细分和明细，并为各学校选择可录入项。招生渠道实体及联系人仍在招生渠道页面维护。"
      />
      {notice && !moveDraft && !reassignmentDraft ? (
        <Alert type="info" title={notice} showIcon />
      ) : null}
      {tree.error ? (
        <Alert type="error" title={tree.error.message} showIcon />
      ) : null}
      {!schools.length ? (
        <Panel>
          <PageState
            title="客户来源分类"
            stateTitle="当前账号没有可查看的学校"
            stateHint="请联系管理员分配渠道查看范围。"
          />
        </Panel>
      ) : (
        <Panel
          ariaLabel="客户来源分类管理"
          head={
            !globalSchool && (
              <Select
                aria-label="来源分类学校"
                style={{ minWidth: 220 }}
                value={current}
                disabled={busy}
                options={schools.map((item) => ({
                  value: item.id,
                  label: item.name,
                }))}
                onChange={(value) => {
                  setSchoolId(value);
                  setNotice("");
                }}
              />
            )
          }
          headEnd={
            canEditSchool && categories.length > 0 ? (
              <Button
                type="primary"
                loading={busy}
                onClick={() => void saveSchoolOptions()}
              >
                保存本校可用项
              </Button>
            ) : undefined
          }
        >
          {canManageCatalog ? (
            <Space wrap style={{ marginBottom: 16 }}>
              <Button
                disabled={busy}
                onClick={() => {
                  setImportOpen(true);
                  setImportError("");
                }}
              >
                批量导入预览
              </Button>
              <Select
                aria-label="来源分类上级"
                allowClear
                placeholder="顶级来源；也可选上级分类"
                style={{ minWidth: 250 }}
                value={createParentId}
                disabled={busy}
                options={orderedCategories
                  .filter((item) => item.active && (item.level ?? 0) < 3)
                  .map((item) => ({
                    value: item.id,
                    label: `${"　".repeat(Math.max(0, (item.level ?? 1) - 1))}${item.name}（${item.code}）`,
                  }))}
                onChange={setCreateParentId}
              />
              <Input
                aria-label="来源分类编码"
                placeholder="稳定编码"
                maxLength={40}
                value={createCode}
                disabled={busy}
                onChange={(event) => setCreateCode(event.target.value)}
                style={{ width: 170 }}
              />
              <Input
                aria-label="来源分类名称"
                placeholder="分类名称"
                maxLength={50}
                value={createName}
                disabled={busy}
                onChange={(event) => setCreateName(event.target.value)}
                style={{ width: 180 }}
              />
              <InputNumber
                aria-label="来源分类排序"
                min={0}
                max={100000}
                value={createOrder}
                disabled={busy}
                onChange={(value) => setCreateOrder(value ?? 0)}
              />
              <Button
                type="primary"
                loading={busy}
                disabled={!createCode.trim() || !createName.trim()}
                onClick={() => void createCategory()}
              >
                {createRequestId ? "重试创建" : "新增分类"}
              </Button>
            </Space>
          ) : (
            <Alert
              type="info"
              showIcon
              title="租户级分类仅可由拥有全部学校渠道维护范围的账号修改。"
            />
          )}
          {!canEditSchool ? (
            <Alert
              type="info"
              showIcon
              title="当前学校为只读；仍可查看分类和本校已启用项。"
              style={{ marginBottom: 16 }}
            />
          ) : null}
          <Table<Category>
            scroll={{ x: 780 }}
            rowKey={(item) => item.id!}
            loading={tree.isFetching}
            dataSource={tree.error ? [] : orderedCategories}
            pagination={false}
            locale={{
              emptyText: canManageCatalog
                ? "还没有来源分类。可先新增来源，再配置本校可用项。"
                : "暂无来源分类，请联系有租户分类维护权限的管理员新增。",
            }}
            columns={[
              {
                title: "层级",
                width: 110,
                render: (_, item) =>
                  ["来源", "细分", "明细"][(item.level ?? 1) - 1],
              },
              {
                title: "分类名称",
                dataIndex: "name",
                render: (value: string, item) => (
                  <span
                    style={{
                      paddingInlineStart: `${((item.level ?? 1) - 1) * 20}px`,
                    }}
                  >
                    {value}
                  </span>
                ),
              },
              { title: "稳定编码", dataIndex: "code" },
              {
                title: "本校可用",
                width: 130,
                render: (_, item) => (
                  <Switch
                    aria-label={`${item.name}本校可用`}
                    checked={selectedIds.has(item.id!)}
                    disabled={
                      !canEditSchool ||
                      busy ||
                      (!item.active && !selectedIds.has(item.id!))
                    }
                    onChange={(checked) =>
                      setSelectedIds((currentIds) => {
                        const next = new Set(currentIds);
                        if (checked) next.add(item.id!);
                        else next.delete(item.id!);
                        return next;
                      })
                    }
                  />
                ),
              },
              {
                title: "状态",
                width: 100,
                render: (_, item) =>
                  item.active ? (
                    <StatusTag tone="ok">启用</StatusTag>
                  ) : (
                    <StatusTag tone="neutral">停用</StatusTag>
                  ),
              },
              {
                title: "排序",
                dataIndex: "displayOrder",
                width: 90,
              },
              {
                title: "操作",
                width: 330,
                render: (_, item) =>
                  canManageCatalog && item.id ? (
                    <Space wrap>
                      <Button
                        disabled={busy}
                        onClick={() =>
                          setDraft({
                            id: item.id!,
                            name: item.name ?? "",
                            active: !!item.active,
                            displayOrder: item.displayOrder ?? 0,
                            version: item.version ?? 0,
                          })
                        }
                      >
                        编辑
                      </Button>
                      <Button
                        disabled={busy}
                        onClick={() => {
                          setMoveDraft({
                            id: item.id!,
                            name: item.name ?? "",
                            targetParentId: item.parentId ?? undefined,
                            version: item.version ?? 0,
                          });
                          setMoveImpact(undefined);
                          setNotice("");
                        }}
                      >
                        调整上级
                      </Button>
                      <Button
                        disabled={busy}
                        onClick={() => {
                          setReassignmentDraft({
                            sourceId: item.id!,
                            name: item.name ?? "",
                            requestId: newRequestId(),
                          });
                          setReassignmentImpact(undefined);
                          setNotice("");
                        }}
                      >
                        批量调整客户来源
                      </Button>
                    </Space>
                  ) : null,
              },
            ]}
          />
        </Panel>
      )}
      <Modal
        title="批量导入来源分类"
        open={importOpen}
        width={760}
        onCancel={() => {
          if (busy) return;
          setImportOpen(false);
          setImportRows([]);
          setImportPreview(undefined);
          setImportRequestId(undefined);
          setImportError("");
        }}
        onOk={() => void importSourceCategories()}
        okText={`确认导入 ${importPreview?.validRows ?? 0} 条`}
        okButtonProps={{
          disabled:
            busy ||
            !importPreview ||
            importPreview.invalidRows !== 0 ||
            importPreview.validRows === 0,
        }}
        confirmLoading={busy}
      >
        <Space orientation="vertical" style={{ width: "100%" }}>
          <Alert
            type="info"
            showIcon
            title="CSV 列为 code,parentCode,name,displayOrder；上级编码须先于子级。最多 500 行。预览有错误时整批不写入。"
          />
          <Space wrap>
            <Button disabled={busy} onClick={() => importFile.current?.click()}>
              选择 CSV 文件
            </Button>
            <Button disabled={busy} onClick={downloadSourceImportTemplate}>
              下载 CSV 模板
            </Button>
            {importRows.length > 0 ? (
              <Button
                disabled={busy}
                onClick={() => void previewSourceImport()}
              >
                重新计算预览
              </Button>
            ) : null}
          </Space>
          <input
            ref={importFile}
            type="file"
            accept=".csv,text/csv"
            aria-label="来源分类 CSV 文件"
            hidden
            onChange={(event) =>
              void readSourceImportFile(event.currentTarget.files?.[0])
            }
          />
          {importError ? (
            <Alert type="error" showIcon title={importError} />
          ) : null}
          {importPreview ? (
            <>
              <Alert
                type={importPreview.invalidRows === 0 ? "success" : "error"}
                showIcon
                title={`共 ${importPreview.totalRows} 行，可导入 ${importPreview.validRows} 行，错误 ${importPreview.invalidRows} 行。确认前不会写入。`}
              />
              <Table<ImportRowResult>
                scroll={{ x: 760 }}
                size="small"
                rowKey={(row) => row.rowNumber!}
                dataSource={importPreview.rows ?? []}
                pagination={{ pageSize: 10, showSizeChanger: false }}
                columns={[
                  { title: "行", dataIndex: "rowNumber", width: 55 },
                  { title: "编码", dataIndex: "code", width: 150 },
                  {
                    title: "上级编码",
                    dataIndex: "parentCode",
                    width: 120,
                    render: (value?: string) => value || "顶级",
                  },
                  { title: "名称", dataIndex: "name", width: 130 },
                  {
                    title: "层级",
                    dataIndex: "level",
                    width: 70,
                    render: (value?: number) =>
                      value ? ["", "来源", "细分", "明细"][value] : "—",
                  },
                  {
                    title: "检查结果",
                    dataIndex: "issues",
                    render: (issues: string[]) =>
                      issues?.length ? issues.join("；") : "可导入",
                  },
                ]}
              />
            </>
          ) : null}
        </Space>
      </Modal>
      <Modal
        title="编辑来源分类"
        open={!!draft}
        onCancel={() => !busy && setDraft(undefined)}
        onOk={() => void updateCategory()}
        confirmLoading={busy}
      >
        {draft ? (
          <Space orientation="vertical" style={{ width: "100%" }}>
            <Input
              aria-label="编辑来源分类名称"
              maxLength={50}
              value={draft.name}
              disabled={busy}
              onChange={(event) =>
                setDraft({ ...draft, name: event.target.value })
              }
            />
            <InputNumber
              aria-label="编辑来源分类排序"
              min={0}
              max={100000}
              value={draft.displayOrder}
              disabled={busy}
              onChange={(value) =>
                setDraft({ ...draft, displayOrder: value ?? 0 })
              }
            />
            <Space>
              启用分类
              <Switch
                checked={draft.active}
                disabled={busy}
                onChange={(active) => setDraft({ ...draft, active })}
              />
            </Space>
          </Space>
        ) : null}
      </Modal>
      <Modal
        title={`调整“${moveDraft?.name ?? "来源分类"}”的上级`}
        open={!!moveDraft}
        onCancel={() => {
          if (busy) return;
          setMoveDraft(undefined);
          setMoveImpact(undefined);
        }}
        onOk={() => void moveCategory()}
        okText="确认调整归属"
        okButtonProps={{ disabled: !moveImpact || busy }}
        confirmLoading={busy}
      >
        {moveDraft ? (
          <Space orientation="vertical" style={{ width: "100%" }}>
            <Select
              aria-label="调整分类上级"
              allowClear
              placeholder="留空表示移到顶级"
              style={{ width: "100%" }}
              value={moveDraft.targetParentId}
              disabled={busy}
              options={orderedCategories
                .filter(
                  (item) =>
                    item.id &&
                    item.id !== moveDraft.id &&
                    !moveSubtree.has(item.id) &&
                    item.active &&
                    (item.level ?? 0) < 3,
                )
                .map((item) => ({
                  value: item.id,
                  label: `${"　".repeat(Math.max(0, (item.level ?? 1) - 1))}${item.name}（${item.code}）`,
                }))}
              onChange={(targetParentId) => {
                setMoveDraft({ ...moveDraft, targetParentId });
                setMoveImpact(undefined);
              }}
            />
            <Button
              disabled={
                busy ||
                (moveDraft.targetParentId ?? undefined) ===
                  (categories.find((item) => item.id === moveDraft.id)
                    ?.parentId ?? undefined)
              }
              loading={busy}
              onClick={() => void previewCategoryMove()}
            >
              计算客户影响
            </Button>
            {moveImpact ? (
              <Alert
                type="warning"
                showIcon
                title={`移动后将影响 ${moveImpact.affectedCustomerCount ?? 0} 条客户来源统计路径（分类子树 ${moveImpact.subtreeCategoryCount ?? 0} 项）。确认后保留客户原有分类记录，并记录分类关系变更。`}
              />
            ) : (
              <Alert
                type="info"
                showIcon
                title="调整上级会改变分类路径。请先计算客户影响，再确认移动。"
              />
            )}
            {notice ? <Alert type="error" showIcon title={notice} /> : null}
          </Space>
        ) : null}
      </Modal>
      <Modal
        title={`批量调整“${reassignmentDraft?.name ?? "来源分类"}”下客户的历史来源`}
        open={!!reassignmentDraft}
        onCancel={() => {
          if (busy) return;
          setReassignmentDraft(undefined);
          setReassignmentImpact(undefined);
        }}
        onOk={() => void reassignCustomers()}
        okText="确认调整客户来源"
        okButtonProps={{
          disabled:
            !reassignmentImpact ||
            reassignmentImpact.affectedCustomerCount === 0 ||
            reassignmentImpact.unavailableSchoolCustomerCount !== 0 ||
            busy,
        }}
        confirmLoading={busy}
      >
        {reassignmentDraft ? (
          <Space orientation="vertical" style={{ width: "100%" }}>
            <Select
              aria-label="客户来源调整目标分类"
              placeholder="选择新的来源分类"
              style={{ width: "100%" }}
              value={reassignmentDraft.targetCategoryId}
              disabled={busy}
              options={orderedCategories
                .filter(
                  (item) =>
                    item.id &&
                    item.id !== reassignmentDraft.sourceId &&
                    item.active,
                )
                .map((item) => ({
                  value: item.id,
                  label: `${"　".repeat(Math.max(0, (item.level ?? 1) - 1))}${item.name}（${item.code}）`,
                }))}
              onChange={(targetCategoryId) => {
                setReassignmentDraft({
                  ...reassignmentDraft,
                  targetCategoryId,
                  requestId: newRequestId(),
                });
                setReassignmentImpact(undefined);
              }}
            />
            <Button
              disabled={busy || !reassignmentDraft.targetCategoryId}
              loading={busy}
              onClick={() => void previewCustomerReassignment()}
            >
              计算历史归因影响
            </Button>
            {reassignmentImpact ? (
              reassignmentImpact.unavailableSchoolCustomerCount ? (
                <Alert
                  type="error"
                  showIcon
                  title={`目标来源尚未在相关学校启用，${reassignmentImpact.unavailableSchoolCustomerCount} 条客户记录无法转入。请先调整各校可用项，再重新计算。`}
                />
              ) : reassignmentImpact.affectedCustomerCount ? (
                <Alert
                  type="warning"
                  showIcon
                  title={`将把 ${reassignmentImpact.affectedCustomerCount} 条客户历史来源归属改为所选分类。提交后每条客户记录都会增加版本并写入审计。`}
                />
              ) : (
                <Alert
                  type="info"
                  showIcon
                  title="当前分类下没有需要调整的客户记录。"
                />
              )
            ) : (
              <Alert
                type="info"
                showIcon
                title="请先选择目标来源并计算影响；只有确认预览数量后才能提交。"
              />
            )}
            {notice ? <Alert type="error" showIcon title={notice} /> : null}
          </Space>
        ) : null}
      </Modal>
    </Page>
  );
}
