import { useEffect, useMemo, useRef, useState } from "react";
import type { Key } from "react";
import {
  Alert,
  App as AntApp,
  Button,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
} from "antd";
import { useQuery } from "@tanstack/react-query";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import { StatusTag } from "../../shared/ui/Page";
import styles from "./OrganizationPage.module.css";

/** 后端 DepartmentView 的前端收窄；生成器把 record 字段标成可选，实际接口全部返回。 */
export type DepartmentView = {
  id: string;
  schoolId: string;
  name: string;
  code?: string | null;
  remark?: string | null;
  active: boolean;
  version: number;
  parentId?: string | null;
  parentName?: string | null;
  parentCode?: string | null;
  leaderEmployeeId?: string | null;
  leaderEmployeeName?: string | null;
  leaderName?: string | null;
  legacyCode?: string | null;
  legacySchoolCode?: string | null;
  legacyParentCode?: string | null;
  legacyMemo?: string | null;
  legacyLeaderCode?: string | null;
  legacyLeaderName?: string | null;
  legacyActive?: boolean | null;
  legacyTeachingItemCode?: string | null;
  legacyPrDistribution?: boolean | null;
};

type Blocker = {
  category?: string;
  code?: string;
  summary?: string;
  resourceId?: string;
  reference?: string;
  status?: string;
};

type PendingSource = { code?: string; description?: string };

export type DepartmentBlockers = {
  items?: Blocker[];
  pendingSources?: PendingSource[];
};

type DepartmentPage = {
  items?: DepartmentView[];
  page?: number;
  size?: number;
  total?: number;
};

type DepartmentItem = {
  departmentId?: string;
  ok?: boolean;
  code?: string;
  version?: number;
  parentId?: string | null;
  active?: boolean | null;
  blockers?: Blocker[];
};

type DepartmentBatchResult = {
  total?: number;
  succeeded?: number;
  failed?: number;
  parentId?: string | null;
  active?: boolean | null;
  items?: DepartmentItem[];
};

/** 上级选项来自组织总览，包含 parentId；可选项不依赖当前筛选结果。 */
export type DepartmentOption = {
  id?: string;
  name?: string;
  code?: string | null;
  parentId?: string | null;
  active?: boolean;
};

/** 待加载、查询失败或空结果时复用同一列表，避免 rows/expandedKeys 随每次渲染被改写而循环更新。 */
const EMPTY_DEPARTMENTS: DepartmentView[] = [];

const ROOT = "__ROOT__";

function codeText(code?: string) {
  switch (code) {
    case "VERSION_CONFLICT":
      return "部门资料已变化，请刷新后重新选择";
    case "PARENT_SELF":
      return "不能把部门挂到自己下面";
    case "PARENT_CYCLE":
      return "不能把部门挂到自己的下级或已形成的循环里";
    case "PARENT_INACTIVE":
      return "目标上级已停用，不能挂接或恢复";
    case "PARENT_NOT_DEPARTMENT":
      return "上级必须是同校部门，不能是校区或学校";
    case "DEPARTMENT_CODE_EXISTS":
      return "同校已有相同部门编码";
    case "DEPARTMENT_LEADER_NOT_IN_SCHOOL":
    case "DEPARTMENT_LEADER_NOT_SHARED_TO_SCHOOL":
      return "负责人必须是本校员工或已共享到本校的员工";
    case "DEPARTMENT_LEADER_INACTIVE":
      return "不能新关联已停用员工；原关联可以保留";
    case "DEPARTMENT_HAS_BLOCKERS":
      return "停用前还有活跃下级或在职成员需要处理";
    case "DEPARTMENT_INACTIVE":
      return "目标部门已停用，不能新设归属或恢复在职；请先恢复部门或迁出";
    case "ACCESS_DENIED":
      return "权限或学校范围不足";
    case "INVALID_INPUT":
      return "输入不合法";
    case "IDEMPOTENCY_MISMATCH":
      return "请求身份与原提交不一致，请刷新后重新发起";
    default:
      return code || "未返回原因";
  }
}

function responseError(response: Response, action: string) {
  if (response.status === 403) return `当前权限不足，不能${action}。`;
  if (response.status === 409) return "版本或请求发生冲突，请刷新核对后再试。";
  if (response.status === 400)
    return "输入不合法，请检查部门名称、编码或上级。";
  return `${action}失败，请稍后重试。`;
}

const OUTSIDE_PARENT = "__OUTSIDE_PARENT__";
const ORPHAN = "__ORPHAN__";

/**
 * 把当前页条目组装成树。
 *
 * <p>父节点不在本页时不能当成“学校直属”：这部分条目单独归入“上级不在本页”分组，仍保留真实 parentId/parentName，
 * 由“上级”列明确标注；历史环或自指等异常数据继续进入“层级异常”分组。分页只影响本页展示，不改变服务端返回的
 * 真实父级。
 */
function buildRows(items: DepartmentView[]) {
  const ids = new Set(items.map((item) => item.id));
  const children = new Map<string | null, DepartmentView[]>();
  for (const item of items) {
    let parent: string | null = null;
    if (item.parentId && item.parentId !== item.id) {
      parent = ids.has(item.parentId) ? item.parentId : OUTSIDE_PARENT;
    }
    const list = children.get(parent) ?? [];
    list.push(item);
    children.set(parent, list);
  }
  const seen = new Set<string>();
  type Row = DepartmentView & { children?: Row[] };
  const build = (parent: string | null): Row[] =>
    (children.get(parent) ?? [])
      .sort((a, b) => a.name.localeCompare(b.name) || a.id.localeCompare(b.id))
      .map((item) => {
        if (seen.has(item.id)) return { ...item };
        seen.add(item.id);
        const nested = build(item.id);
        return { ...item, ...(nested.length ? { children: nested } : {}) };
      });
  const rows = build(null);
  const outside = build(OUTSIDE_PARENT);
  if (outside.length) {
    rows.push({
      id: OUTSIDE_PARENT,
      schoolId: outside[0].schoolId,
      name: "上级不在本页的部门",
      active: true,
      version: 0,
      children: outside,
    });
  }
  const leftovers = items.filter((item) => !seen.has(item.id));
  if (leftovers.length) {
    rows.push({
      id: ORPHAN,
      schoolId: leftovers[0].schoolId,
      name: "层级异常或未挂接部门",
      active: true,
      version: 0,
      children: leftovers.map((item) => ({ ...item })),
    });
  }
  return rows;
}

/** 计算某部门的所有下级 id；用于上级选择时提前排除明显会成环的目标。 */
function descendantIds(id: string, items: DepartmentOption[]) {
  const result = new Set<string>([id]);
  let changed = true;
  while (changed) {
    changed = false;
    for (const item of items) {
      if (
        item.id &&
        item.parentId &&
        result.has(item.parentId) &&
        !result.has(item.id)
      ) {
        result.add(item.id);
        changed = true;
      }
    }
  }
  return result;
}

function optionLabel(item: DepartmentOption) {
  const suffix = item.active === false ? "（已停用）" : "";
  return `${item.name ?? item.id ?? ""}${item.code ? `（${item.code}）` : ""}${suffix}`;
}

/**
 * 部门维护：同校上下级树、编码/备注、负责人、停用恢复和批量调整。
 *
 * <p>部门与校区平行，上级只能选学校直属或同校部门；校区不会出现在父级选项里。停用前先读阻断预览，
 * 活跃下级和在职成员提供定位/人员页入口；旧库待办、资源、教学项目与监督人关系明确标为“待联动”，
 * 不在本批伪造处理入口。批量动作逐项带版本，失败项不会用旧确认静默覆盖。
 */
export function DepartmentManager({
  schoolId,
  identityKey,
  active,
  canManage,
  departments,
  onChanged,
  onOpenEmployees,
}: {
  schoolId: string;
  identityKey: string;
  active: boolean;
  canManage: boolean;
  departments: DepartmentOption[];
  onChanged: () => void;
  onOpenEmployees: () => void;
}) {
  const { message, modal } = AntApp.useApp();
  const [searchInput, setSearchInput] = useState("");
  const [search, setSearch] = useState("");
  const [parentFilter, setParentFilter] = useState("ALL");
  const [statusFilter, setStatusFilter] = useState<
    "ALL" | "ACTIVE" | "INACTIVE"
  >("ALL");
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(200);
  const [selected, setSelected] = useState<Key[]>([]);
  const [expandedKeys, setExpandedKeys] = useState<Key[]>([]);
  const pendingBatch = useRef<{
    kind: "STATUS";
    requestId: string;
    schoolId: string;
    targetActive: boolean;
    departmentIds: string[];
    members: Array<{ departmentId: string; expectedVersion: number }>;
  } | null>(null);
  const [lastBatch, setLastBatch] = useState<{
    kind: "PARENT" | "STATUS";
    targetActive?: boolean;
    result: DepartmentBatchResult;
  } | null>(null);
  const [profile, setProfile] = useState<{
    open: boolean;
    department: DepartmentView | null;
  }>({ open: false, department: null });
  const [parentEdit, setParentEdit] = useState<{
    open: boolean;
    members: DepartmentView[];
    target?: string;
  }>({ open: false, members: [] });
  const [blockerState, setBlockerState] = useState<{
    department: DepartmentView;
    data: DepartmentBlockers;
    loading: boolean;
  } | null>(null);
  const [deleteState, setDeleteState] = useState<{
    department: DepartmentView;
    data: DepartmentBlockers;
    loading: boolean;
  } | null>(null);
  const [deleteReason, setDeleteReason] = useState("");

  const options = useMemo(
    () => departments.filter((item) => !!item.id),
    [departments],
  );

  useEffect(() => {
    setSelected([]);
    setLastBatch(null);
    setSearchInput("");
    setSearch("");
    setParentFilter("ALL");
    setStatusFilter("ALL");
    setPage(0);
    pendingBatch.current = null;
    setProfile({ open: false, department: null });
    setParentEdit({ open: false, members: [] });
    setBlockerState(null);
    setDeleteState(null);
    setDeleteReason("");
  }, [schoolId]);

  useEffect(() => {
    setSelected([]);
    setLastBatch(null);
    setPage(0);
    pendingBatch.current = null;
  }, [search, parentFilter, statusFilter]);

  const query = useQuery({
    queryKey: [
      "organization-departments",
      identityKey,
      schoolId,
      search,
      parentFilter,
      statusFilter,
      page,
      pageSize,
    ],
    enabled: active,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/departments",
        {
          signal,
          params: {
            query: {
              schoolId,
              search,
              ...(parentFilter === ROOT
                ? { rootOnly: true }
                : parentFilter !== "ALL"
                  ? { parentId: parentFilter }
                  : {}),
              ...(statusFilter === "ALL"
                ? {}
                : { active: statusFilter === "ACTIVE" }),
              page,
              size: pageSize,
            },
          },
        },
      );
      if (response.status === 401) throw new Error("登录已失效，请重新登录");
      if (!response.ok)
        throw new Error(
          response.status === 403
            ? "缺少部门查看权限或学校范围"
            : "无法读取部门列表，请稍后重试",
        );
      return data as unknown as DepartmentPage;
    },
  });

  const items = query.error
    ? EMPTY_DEPARTMENTS
    : (query.data?.items ?? EMPTY_DEPARTMENTS);
  const rows = useMemo(() => buildRows(items), [items]);
  useEffect(() => {
    const keys: string[] = [];
    const collect = (
      list: Array<DepartmentView & { children?: unknown[] }>,
    ) => {
      for (const row of list) {
        if ((row.children?.length ?? 0) > 0) {
          keys.push(row.id);
          collect(
            row.children as Array<DepartmentView & { children?: unknown[] }>,
          );
        }
      }
    };
    collect(rows);
    setExpandedKeys(keys);
  }, [rows]);
  const selectedItems = items.filter((item) => selected.includes(item.id));
  const total = query.error ? 0 : (query.data?.total ?? 0);

  const refresh = () => {
    void query.refetch();
    onChanged();
  };

  async function loadBlockers(department: DepartmentView) {
    setBlockerState({
      department,
      data: { items: [], pendingSources: [] },
      loading: true,
    });
    try {
      const { data, response } = await api.GET(
        "/api/organization/departments/{id}/blockers",
        { params: { path: { id: department.id } } },
      );
      if (!response.ok || !data) {
        setBlockerState(null);
        message.error(responseError(response, "读取停用检查"));
        return;
      }
      setBlockerState({
        department,
        data: data as unknown as DepartmentBlockers,
        loading: false,
      });
    } catch {
      setBlockerState(null);
      message.error("读取停用检查失败，请稍后重试。");
    }
  }

  /** 删除是软删：先读删除检查，存在任何下级、成员或角色部门范围时不提交。 */
  async function loadDeleteBlockers(department: DepartmentView) {
    setDeleteReason("");
    setDeleteState({
      department,
      data: { items: [], pendingSources: [] },
      loading: true,
    });
    try {
      const { data, response } = await api.GET(
        "/api/organization/departments/{id}/delete-blockers",
        { params: { path: { id: department.id } } },
      );
      if (!response.ok || !data) {
        setDeleteState(null);
        message.error(responseError(response, "读取删除检查"));
        return;
      }
      setDeleteState({
        department,
        data: data as unknown as DepartmentBlockers,
        loading: false,
      });
    } catch {
      setDeleteState(null);
      message.error("读取删除检查失败，请稍后重试。");
    }
  }

  async function deleteDepartment(
    department: DepartmentView,
    reason: string,
  ) {
    try {
      const token = await csrf();
      const { data, error, response } = await api.POST(
        "/api/organization/departments/{id}/delete",
        {
          params: { path: { id: department.id } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: department.version, reason },
        },
      );
      if (!response.ok || !data) {
        if (response.status === 409) {
          const problem = error as unknown as {
            code?: string;
            blockers?: Blocker[];
          } | null;
          message.error(codeText(problem?.code));
          if (problem?.blockers?.length)
            setDeleteState({
              department,
              data: { items: problem.blockers, pendingSources: [] },
              loading: false,
            });
        } else message.error(responseError(response, "删除部门"));
        return;
      }
      message.success("部门已删除，历史记录保留");
      setDeleteState(null);
      setDeleteReason("");
      refresh();
    } catch {
      message.error("提交结果尚未确认，请刷新后核对部门状态。");
    }
  }

  async function changeStatus(
    department: DepartmentView,
    targetActive: boolean,
  ) {
    try {
      const token = await csrf();
      const { data, error, response } = await api.POST(
        "/api/organization/departments/{id}/status",
        {
          params: { path: { id: department.id } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: department.version, active: targetActive },
        },
      );
      if (!response.ok || !data) {
        if (response.status === 409) {
          const problem = error as unknown as {
            code?: string;
            blockers?: Blocker[];
          } | null;
          message.error(codeText(problem?.code));
          if (problem?.blockers?.length)
            setBlockerState({
              department,
              data: {
                items: problem.blockers,
                pendingSources: blockerState?.data.pendingSources ?? [],
              },
              loading: false,
            });
        } else
          message.error(
            responseError(response, targetActive ? "恢复部门" : "停用部门"),
          );
        return;
      }
      message.success(targetActive ? "部门已恢复" : "部门已停用");
      setBlockerState(null);
      refresh();
    } catch {
      message.error("提交结果尚未确认，请刷新后核对部门状态。");
    }
  }

  async function batchStatus(targetActive: boolean) {
    if (!selectedItems.length) return;
    const members = selectedItems.map((item) => ({
      departmentId: item.id,
      expectedVersion: item.version,
    }));
    const departmentIds = members.map((member) => member.departmentId).sort();
    modal.confirm({
      title: targetActive ? "批量恢复部门" : "批量停用部门",
      content: `将对所选 ${selectedItems.length} 个部门逐项提交；版本冲突或存在活跃下级/在职成员的项目会单独失败，不会用旧版本覆盖。`,
      okText: targetActive ? "确认恢复" : "确认停用",
      cancelText: "取消",
      onOk: async () => {
        try {
          const token = await csrf();
          // 结果未知时按“同一组部门+同一目标”复用原请求身份和原确认版本；即使后台刷新改变了行版本，
          // 也不能悄悄换成新请求。服务端用原参数返回已成功项历史结果，只续办未成功项。
          const pending = pendingBatch.current;
          const sameRequest =
            pending !== null &&
            pending.schoolId === schoolId &&
            pending.targetActive === targetActive &&
            pending.departmentIds.join(",") === departmentIds.join(",");
          const requestId =
            sameRequest && pending
              ? pending.requestId
              : (pendingBatch.current = {
                  kind: "STATUS",
                  requestId: newRequestId(),
                  schoolId,
                  targetActive,
                  departmentIds,
                  members,
                }).requestId;
          const requestMembers =
            sameRequest && pending ? pending.members : members;
          const { data, response } = await api.POST(
            "/api/organization/departments/batch-status",
            {
              headers: { [token.headerName!]: token.token! },
              body: {
                requestId,
                schoolId,
                targetActive,
                members: requestMembers,
              },
            },
          );
          if (!response.ok || !data) {
            if (response.status >= 500 || response.status === 408) {
              message.error(
                "批量提交结果尚未确认；已保留本次选择，请重试同一请求。",
              );
              return;
            }
            pendingBatch.current = null;
            message.error(responseError(response, "批量调整部门状态"));
            return;
          }
          pendingBatch.current = null;
          setLastBatch({
            kind: "STATUS",
            targetActive,
            result: data as unknown as DepartmentBatchResult,
          });
          setSelected([]);
          refresh();
        } catch {
          message.error(
            "批量提交结果尚未确认；已保留本次选择，请重试同一请求。",
          );
        }
      },
    });
  }

  /** 确定部分失败后，用刷新后的最新版本重新选中失败项；重试会生成新的请求身份。 */
  function retryFailedItems() {
    if (!lastBatch) return;
    const failedIds = (lastBatch.result.items ?? [])
      .filter((item) => !item.ok && item.departmentId)
      .map((item) => item.departmentId!);
    const retryable = failedIds
      .map((id) => items.find((item) => item.id === id))
      .filter((item): item is DepartmentView => !!item);
    if (!retryable.length) {
      message.info("失败项不在当前页或已不可见，请刷新后按筛选重新办理。");
      return;
    }
    if (lastBatch.kind === "PARENT") {
      setParentEdit({
        open: true,
        members: retryable,
        target: lastBatch.result.parentId ?? ROOT,
      });
      return;
    }
    setSelected(retryable.map((item) => item.id));
    message.info(`已选中 ${retryable.length} 个失败项，请用最新版本重新提交。`);
  }

  function locateBlocker(blocker: Blocker) {
    const target = options.find((item) => item.id === blocker.resourceId);
    if (!target) {
      message.info("该事项没有可直接定位的部门，请刷新后核对。");
      return;
    }
    setSearchInput(target.name ?? "");
    setSearch(target.name ?? "");
    setParentFilter("ALL");
    setStatusFilter("ALL");
    setBlockerState(null);
  }

  if (!active) return null;

  return (
    <div>
      <Space wrap className={styles.filters} style={{ marginBottom: 12 }}>
        <Input.Search
          aria-label="搜索部门名称或编码"
          placeholder="搜索部门名称或编码"
          allowClear
          maxLength={100}
          value={searchInput}
          onChange={(event) => {
            setSearchInput(event.target.value);
            if (!event.target.value) setSearch("");
          }}
          onSearch={(value) => setSearch(value.trim())}
          style={{ width: 300 }}
        />
        <Select
          aria-label="按上级筛选部门"
          value={parentFilter}
          onChange={setParentFilter}
          style={{ minWidth: 190 }}
          showSearch
          optionFilterProp="label"
          options={[
            { value: "ALL", label: "全部上级" },
            { value: ROOT, label: "学校直属" },
            ...options.map((item) => ({
              value: item.id!,
              label: optionLabel(item),
            })),
          ]}
        />
        <Select
          aria-label="按状态筛选部门"
          value={statusFilter}
          onChange={setStatusFilter}
          style={{ minWidth: 130 }}
          options={[
            { value: "ALL", label: "全部状态" },
            { value: "ACTIVE", label: "可用" },
            { value: "INACTIVE", label: "停用" },
          ]}
        />
        {canManage ? (
          <Button
            type="primary"
            onClick={() => setProfile({ open: true, department: null })}
          >
            新增部门
          </Button>
        ) : null}
        {canManage ? (
          <Button
            disabled={!selectedItems.length}
            onClick={() =>
              setParentEdit({ open: true, members: selectedItems })
            }
          >
            批量调整上级
          </Button>
        ) : null}
        {canManage ? (
          <Button
            danger
            disabled={!selectedItems.length}
            onClick={() => void batchStatus(false)}
          >
            批量停用
          </Button>
        ) : null}
        {canManage ? (
          <Button
            disabled={!selectedItems.length}
            onClick={() => void batchStatus(true)}
          >
            批量恢复
          </Button>
        ) : null}
      </Space>
      <p className={styles.hint}>
        部门与校区平行直属学校；上级只能选学校直属或同校部门。当前筛选共 {total}{" "}
        个部门，按页加载；切换页面前请先处理当前选择。
      </p>
      {query.error ? (
        <Alert
          type="error"
          showIcon
          title="部门列表加载失败"
          description={query.error.message}
          action={<Button onClick={() => void query.refetch()}>重试</Button>}
        />
      ) : null}
      {lastBatch ? (
        <Alert
          style={{ marginBottom: 12 }}
          type={lastBatch.result.failed ? "warning" : "success"}
          showIcon
          title={`批量${
            lastBatch.kind === "PARENT"
              ? "调整上级"
              : lastBatch.targetActive
                ? "恢复"
                : "停用"
          }：成功 ${lastBatch.result.succeeded ?? 0} 个，失败 ${
            lastBatch.result.failed ?? 0
          } 个`}
          description={
            <div>
              <div className={styles.hint}>
                版本冲突或阻断项不会用旧确认自动覆盖；请刷新后重新选择失败项。
              </div>
              <ul style={{ margin: 0, paddingLeft: 18 }}>
                {(lastBatch.result.items ?? []).map((item, index) => {
                  const row = items.find(
                    (entry) => entry.id === item.departmentId,
                  );
                  return (
                    <li key={item.departmentId ?? index}>
                      {row?.name ?? item.departmentId}：
                      {item.ok ? "成功" : codeText(item.code)}
                      {item.blockers?.length
                        ? `（${item.blockers
                            .map((blocker) => blocker.summary ?? blocker.code)
                            .join("；")}）`
                        : ""}
                    </li>
                  );
                })}
              </ul>
              {lastBatch.result.failed ? (
                <Button
                  size="small"
                  style={{ marginTop: 8 }}
                  disabled={query.isFetching}
                  onClick={retryFailedItems}
                >
                  用最新版本重试失败项
                </Button>
              ) : null}
            </div>
          }
        />
      ) : null}
      <Table<DepartmentView & { children?: unknown[] }>
        rowKey="id"
        loading={query.isFetching}
        dataSource={rows}
        pagination={{
          current: page + 1,
          pageSize,
          total,
          showSizeChanger: true,
          pageSizeOptions: ["50", "100", "200"],
          showTotal: (value) => `共 ${value} 个部门`,
          onChange: (nextPage, nextSize) => {
            setSelected([]);
            setPage(nextSize !== pageSize ? 0 : nextPage - 1);
            setPageSize(nextSize);
          },
        }}
        scroll={{ x: 980 }}
        expandable={{
          expandedRowKeys: expandedKeys,
          onExpandedRowsChange: (keys) => setExpandedKeys([...keys]),
        }}
        rowSelection={
          canManage
            ? {
                selectedRowKeys: selected,
                checkStrictly: true,
                onChange: (keys) => setSelected(keys),
                getCheckboxProps: (record) => ({
                  disabled:
                    record.id === ORPHAN || record.id === OUTSIDE_PARENT,
                }),
              }
            : undefined
        }
        locale={{
          emptyText: canManage ? "这所学校还没有部门" : "没有可查看的部门",
        }}
        columns={[
          {
            title: "名称",
            dataIndex: "name",
            width: 220,
            render: (_: unknown, record) => (
              <span>
                {record.name}
                {record.legacyCode ? (
                  <span className={styles.treeMeta}>
                    旧码 {record.legacyCode}
                  </span>
                ) : null}
              </span>
            ),
          },
          { title: "编码", dataIndex: "code", width: 130 },
          {
            title: "上级",
            key: "parent",
            width: 200,
            render: (_: unknown, record) => {
              if (record.id === ORPHAN || record.id === OUTSIDE_PARENT)
                return "-";
              if (!record.parentId) return "学校直属";
              if (record.parentId === record.id) return "层级异常（指向自身）";
              const parentOnPage = items.some(
                (item) => item.id === record.parentId,
              );
              const label = record.parentName || record.parentId;
              return parentOnPage ? (
                label
              ) : (
                <span>
                  {label}
                  <span className={styles.treeMeta}>上级不在本页</span>
                </span>
              );
            },
          },
          {
            title: "负责人",
            key: "leader",
            width: 220,
            render: (_: unknown, record) => {
              const current = record.leaderEmployeeName || record.leaderName;
              const snapshot = record.leaderName;
              return (
                <span>
                  {current || "未指定"}
                  {snapshot && snapshot !== current ? (
                    <span className={styles.treeMeta}>原姓名 {snapshot}</span>
                  ) : null}
                  {record.legacyLeaderCode ? (
                    <span className={styles.treeMeta}>
                      旧负责人码 {record.legacyLeaderCode}
                    </span>
                  ) : null}
                  {record.legacyLeaderName &&
                  record.legacyLeaderName !== snapshot ? (
                    <span className={styles.treeMeta}>
                      旧姓名 {record.legacyLeaderName}
                    </span>
                  ) : null}
                </span>
              );
            },
          },
          {
            title: "状态",
            dataIndex: "active",
            width: 130,
            render: (value: boolean | undefined, record) => (
              <Space size={4} wrap>
                {value === false ? (
                  <StatusTag tone="neutral">停用</StatusTag>
                ) : (
                  <StatusTag tone="ok">可用</StatusTag>
                )}
                {record.legacyActive != null &&
                record.legacyActive !== value ? (
                  <span className={styles.treeMeta}>
                    旧状态 {record.legacyActive ? "可用" : "停用"}
                  </span>
                ) : null}
              </Space>
            ),
          },
          {
            title: "备注",
            dataIndex: "remark",
            width: 180,
            ellipsis: true,
            render: (value: string | null | undefined, record) => (
              <span>
                {value || "-"}
                {record.legacyMemo && record.legacyMemo !== value ? (
                  <span className={styles.treeMeta}>
                    旧备注 {record.legacyMemo}
                  </span>
                ) : null}
              </span>
            ),
          },
          {
            title: "操作",
            key: "actions",
            width: 300,
            render: (_: unknown, record) => {
              if (record.id === ORPHAN || record.id === OUTSIDE_PARENT)
                return <span className={styles.shortName}>请核对历史层级</span>;
              return (
                <Space size="small" wrap>
                  {canManage ? (
                    <Button
                      size="small"
                      onClick={() =>
                        setProfile({ open: true, department: record })
                      }
                    >
                      编辑资料
                    </Button>
                  ) : null}
                  {canManage ? (
                    <Button
                      size="small"
                      onClick={() =>
                        setParentEdit({ open: true, members: [record] })
                      }
                    >
                      调整上级
                    </Button>
                  ) : null}
                  {canManage && record.active ? (
                    <Button
                      size="small"
                      danger
                      onClick={() => void loadBlockers(record)}
                    >
                      停用检查
                    </Button>
                  ) : null}
                  {canManage && !record.active ? (
                    <Button
                      size="small"
                      onClick={() => void changeStatus(record, true)}
                    >
                      恢复
                    </Button>
                  ) : null}
                  {canManage ? (
                    <Button
                      size="small"
                      danger
                      onClick={() => void loadDeleteBlockers(record)}
                    >
                      删除
                    </Button>
                  ) : null}
                </Space>
              );
            },
          },
        ]}
      />
      <DepartmentProfileModal
        open={profile.open}
        identityKey={identityKey}
        schoolId={schoolId}
        department={profile.department}
        departments={options}
        onClose={() => setProfile({ open: false, department: null })}
        onSaved={() => {
          setProfile({ open: false, department: null });
          refresh();
        }}
      />
      <DepartmentParentModal
        open={parentEdit.open}
        schoolId={schoolId}
        members={parentEdit.members}
        initialTarget={parentEdit.target}
        departments={options}
        onClose={() => setParentEdit({ open: false, members: [] })}
        onSaved={() => {
          setParentEdit({ open: false, members: [] });
          setSelected([]);
          refresh();
        }}
        onBatchResult={(result) => {
          setParentEdit({ open: false, members: [] });
          setLastBatch({ kind: "PARENT", result });
          setSelected([]);
          refresh();
        }}
      />
      <Modal
        open={!!blockerState}
        title={
          blockerState
            ? `停用检查 · ${blockerState.department.name}`
            : "停用检查"
        }
        onCancel={() => setBlockerState(null)}
        footer={
          <Space>
            <Button onClick={() => setBlockerState(null)}>关闭</Button>
            {blockerState?.department.active ? (
              <Button
                danger
                disabled={
                  blockerState.loading ||
                  (blockerState.data.items?.length ?? 0) > 0
                }
                onClick={() =>
                  void changeStatus(blockerState.department, false)
                }
              >
                确认停用
              </Button>
            ) : null}
          </Space>
        }
      >
        {blockerState ? (
          <div>
            {blockerState.loading ? (
              <p className={styles.hint}>正在检查…</p>
            ) : null}
            {!blockerState.loading &&
            (blockerState.data.items?.length ?? 0) === 0 ? (
              <Alert type="success" showIcon title="未发现活跃下级或在职成员" />
            ) : null}
            {!blockerState.loading &&
            (blockerState.data.items?.length ?? 0) > 0 ? (
              <Alert
                type="warning"
                showIcon
                title="停用前需先处理以下事项"
                description={
                  <ul style={{ margin: 0, paddingLeft: 18 }}>
                    {(blockerState.data.items ?? []).map((blocker, index) => (
                      <li
                        key={`${blocker.category}-${blocker.resourceId}-${index}`}
                      >
                        <strong>{blocker.summary ?? blocker.code}</strong>
                        <div className={styles.shortName}>
                          {blocker.reference ?? blocker.resourceId ?? ""}
                        </div>
                        {blocker.category === "DEPARTMENT_ACTIVE_CHILDREN" &&
                        blocker.resourceId ? (
                          <Button
                            size="small"
                            onClick={() => locateBlocker(blocker)}
                          >
                            定位下级部门
                          </Button>
                        ) : null}
                        {blocker.category === "DEPARTMENT_ACTIVE_EMPLOYEES" ? (
                          <Button
                            size="small"
                            onClick={() => {
                              setBlockerState(null);
                              onOpenEmployees();
                            }}
                          >
                            打开人员页处理
                          </Button>
                        ) : null}
                      </li>
                    ))}
                  </ul>
                }
              />
            ) : null}
            <div style={{ marginTop: 12 }}>
              <div className={styles.hint}>
                以下检查来源尚未接入本批；停用前仍需人工核对，不在本页伪造处理入口。
              </div>
              <ul style={{ margin: 0, paddingLeft: 18 }}>
                {(blockerState.data.pendingSources ?? []).map(
                  (source, index) => (
                    <li key={source.code ?? index}>
                      <Tag>待联动</Tag>
                      {source.description ?? source.code}
                    </li>
                  ),
                )}
              </ul>
            </div>
          </div>
        ) : null}
      </Modal>
      <Modal
        open={!!deleteState}
        title={
          deleteState
            ? `删除部门 · ${deleteState.department.name}`
            : "删除部门"
        }
        onCancel={() => {
          setDeleteState(null);
          setDeleteReason("");
        }}
        footer={
          <Space>
            <Button
              onClick={() => {
                setDeleteState(null);
                setDeleteReason("");
              }}
            >
              取消
            </Button>
            <Button
              danger
              disabled={
                (deleteState?.data.items?.length ?? 0) > 0 ||
                !deleteReason.trim()
              }
              onClick={() => {
                if (deleteState)
                  void deleteDepartment(
                    deleteState.department,
                    deleteReason.trim(),
                  );
              }}
            >
              确认删除
            </Button>
          </Space>
        }
      >
        {deleteState ? (
          <div>
            {deleteState.loading ? (
              <p className={styles.hint}>正在检查…</p>
            ) : null}
            {!deleteState.loading &&
            (deleteState.data.items?.length ?? 0) === 0 ? (
              <Alert
                type="warning"
                showIcon
                title="删除为软删，可从历史记录追溯"
              />
            ) : null}
            {!deleteState.loading &&
            (deleteState.data.items?.length ?? 0) > 0 ? (
              <Alert
                type="error"
                showIcon
                title="存在下级部门、员工归属或角色部门范围引用，不能删除"
                description={
                  <ul style={{ margin: 0, paddingLeft: 18 }}>
                    {(deleteState.data.items ?? []).map(
                      (blocker, index) => (
                        <li
                          key={`${blocker.category}-${blocker.resourceId}-${index}`}
                        >
                          <strong>{blocker.summary ?? blocker.code}</strong>
                          <div className={styles.shortName}>
                            {blocker.reference ?? blocker.resourceId ?? ""}
                          </div>
                        </li>
                      ),
                    )}
                  </ul>
                }
              />
            ) : null}
            <div style={{ marginTop: 12 }}>
              <div className={styles.hint}>删除原因（必填，最多200字符）</div>
              <Input.TextArea
                value={deleteReason}
                maxLength={200}
                rows={3}
                placeholder="例如：该部门已撤并至综合办公室"
                onChange={(event) => setDeleteReason(event.target.value)}
              />
            </div>
          </div>
        ) : null}
      </Modal>
    </div>
  );
}

type FormValues = {
  name: string;
  code?: string;
  remark?: string;
  parentId?: string;
  leaderEmployeeId?: string;
  leaderName?: string;
};

/** 新建/编辑部门资料；上级单独走调整动作，避免保存资料时顺带改变树。 */
function DepartmentProfileModal({
  open,
  identityKey,
  schoolId,
  department,
  departments,
  onClose,
  onSaved,
}: {
  open: boolean;
  identityKey: string;
  schoolId: string;
  department: DepartmentView | null;
  departments: DepartmentOption[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm<FormValues>();
  const [busy, setBusy] = useState(false);
  const [locked, setLocked] = useState(false);
  const [error, setError] = useState("");
  const [leaderSearch, setLeaderSearch] = useState("");
  const pending = useRef<{ requestId: string; signature: string } | null>(null);
  const inFlight = useRef(false);

  const employees = useQuery({
    queryKey: [
      "department-leader-options",
      identityKey,
      schoolId,
      leaderSearch,
    ],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}/options",
        {
          signal,
          params: {
            path: { kind: "EMPLOYEE" },
            query: { type: "EMPLOYEE", schoolId, search: leaderSearch },
          },
        },
      );
      // 没有员工读取权限时仍允许保留/填写原负责人姓名，不因选项失败挡住部门资料。
      if (!response.ok) return [];
      return (data ?? []) as unknown as Array<{ id?: string; name?: string }>;
    },
  });

  useEffect(() => {
    if (!open) return;
    setError("");
    setLocked(false);
    pending.current = null;
    setLeaderSearch("");
    form.setFieldsValue({
      name: department?.name ?? "",
      code: department?.code ?? "",
      remark: department?.remark ?? "",
      parentId: department?.parentId ?? ROOT,
      leaderEmployeeId: department?.leaderEmployeeId ?? undefined,
      leaderName: department?.leaderName ?? "",
    });
  }, [open, department, form]);

  async function save(values: FormValues) {
    if (inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      if (!department) {
        const signature = JSON.stringify({
          name: values.name,
          code: values.code ?? "",
          remark: values.remark ?? "",
          parentId: values.parentId ?? "",
          leaderEmployeeId: values.leaderEmployeeId ?? "",
          leaderName: values.leaderName ?? "",
        });
        if (!pending.current || pending.current.signature !== signature)
          pending.current = { requestId: newRequestId(), signature };
        const { data, error, response } = await api.POST(
          "/api/organization/departments",
          {
            headers,
            body: {
              requestId: pending.current.requestId,
              schoolId,
              parentId:
                values.parentId && values.parentId !== ROOT
                  ? values.parentId
                  : undefined,
              name: values.name,
              code: values.code ?? "",
              remark: values.remark ?? "",
              leaderEmployeeId: values.leaderEmployeeId || undefined,
              leaderName: values.leaderName ?? "",
            },
          },
        );
        if (!response.ok || !data) {
          if (response.status >= 500 || response.status === 408) {
            setLocked(true);
            setError("提交结果尚未确认，输入已保留，请重试同一请求。");
          } else {
            pending.current = null;
            setLocked(false);
            const problem = error as unknown as { code?: string } | null;
            setError(
              problem?.code
                ? codeText(problem.code)
                : responseError(response, "新增部门"),
            );
          }
          return;
        }
        pending.current = null;
        onSaved();
        return;
      }
      const { data, error, response } = await api.POST(
        "/api/organization/departments/{id}/update",
        {
          params: { path: { id: department.id } },
          headers,
          body: {
            expectedVersion: department.version,
            name: values.name,
            code: values.code ?? "",
            remark: values.remark ?? "",
            leaderEmployeeId: values.leaderEmployeeId || undefined,
            leaderName: values.leaderName ?? "",
            clearLeaderEmployee:
              !values.leaderEmployeeId && !!department.leaderEmployeeId,
          },
        },
      );
      if (!response.ok || !data) {
        if (response.status === 409) {
          const problem = error as unknown as { code?: string } | null;
          setError(
            `保存被拒绝：${codeText(problem?.code)}。请关闭后刷新核对资料。`,
          );
        } else setError(responseError(response, "保存部门资料"));
        return;
      }
      onSaved();
    } catch {
      if (!department) {
        setLocked(true);
        setError("提交结果尚未确认，输入已保留，请重试同一请求。");
      } else setError("提交结果尚未确认，请刷新后核对部门资料。");
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  const employeeOptions: Array<{ id?: string; name?: string }> =
    employees.data ?? [];
  const currentLeaderId = department?.leaderEmployeeId;
  const leaderOptions: Array<{ id?: string; name?: string }> =
    currentLeaderId &&
    !employeeOptions.some((item) => item.id === currentLeaderId)
      ? [
          ...employeeOptions,
          {
            id: currentLeaderId,
            name:
              department?.leaderEmployeeName ??
              department?.leaderName ??
              "当前负责人",
          },
        ]
      : employeeOptions;

  return (
    <Modal
      open={open}
      title={department ? "编辑部门资料" : "新增部门"}
      onCancel={() => {
        if (!locked && !busy) onClose();
      }}
      closable={!locked && !busy}
      keyboard={!locked && !busy}
      mask={{ closable: false }}
      footer={
        <Space>
          <Button disabled={locked || busy} onClick={onClose}>
            取消
          </Button>
          <Button type="primary" loading={busy} onClick={() => form.submit()}>
            保存
          </Button>
        </Space>
      }
    >
      {error ? (
        <Alert
          title={error}
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Form
        form={form}
        layout="vertical"
        onFinish={save}
        disabled={busy || locked}
      >
        <Form.Item
          name="name"
          label="部门名称"
          rules={[
            { required: true, whitespace: true, message: "请输入部门名称" },
            { max: 100, message: "名称最多100字符" },
          ]}
        >
          <Input maxLength={100} />
        </Form.Item>
        <Form.Item name="code" label="部门编码" rules={[{ max: 50 }]}>
          <Input maxLength={50} placeholder="同校部门内唯一，可后补" />
        </Form.Item>
        {!department ? (
          <Form.Item name="parentId" label="上级部门">
            <Select
              showSearch
              optionFilterProp="label"
              options={[
                { value: ROOT, label: "学校直属（无上级）" },
                ...departments
                  .filter((item) => item.active !== false)
                  .map((item) => ({
                    value: item.id!,
                    label: optionLabel(item),
                  })),
              ]}
            />
          </Form.Item>
        ) : null}
        <Form.Item name="remark" label="备注" rules={[{ max: 500 }]}>
          <Input.TextArea maxLength={500} rows={3} />
        </Form.Item>
        <Form.Item name="leaderEmployeeId" label="负责人员工关联">
          <Select
            allowClear
            showSearch={{ filterOption: false, onSearch: setLeaderSearch }}
            placeholder="选择本校或已共享到本校的在职员工；未匹配可只保留原姓名"
            loading={employees.isFetching}
            options={leaderOptions
              .filter((item) => !!item.id)
              .map((item) => ({ value: item.id!, label: item.name }))}
            onChange={(value) => {
              const employee = leaderOptions.find((item) => item.id === value);
              if (employee) form.setFieldValue("leaderName", employee.name);
            }}
          />
        </Form.Item>
        <Form.Item
          name="leaderName"
          label="负责人原姓名快照（未匹配时保留）"
          rules={[{ max: 100 }]}
        >
          <Input maxLength={100} />
        </Form.Item>
      </Form>
    </Modal>
  );
}

/** 单个或批量调整上级；先排除自身及后代，服务端仍会再次做循环和状态检查。 */
function DepartmentParentModal({
  open,
  schoolId,
  members,
  initialTarget,
  departments,
  onClose,
  onSaved,
  onBatchResult,
}: {
  open: boolean;
  schoolId: string;
  members: DepartmentView[];
  initialTarget?: string;
  departments: DepartmentOption[];
  onClose: () => void;
  onSaved: () => void;
  onBatchResult: (result: DepartmentBatchResult) => void;
}) {
  const [target, setTarget] = useState<string>(ROOT);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const pending = useRef<{ requestId: string; signature: string } | null>(null);

  useEffect(() => {
    if (!open) return;
    setTarget(
      initialTarget !== undefined
        ? initialTarget
        : members.length === 1
          ? (members[0].parentId ?? ROOT)
          : ROOT,
    );
    setError("");
    setBusy(false);
    pending.current = null;
  }, [open, members, initialTarget]);

  useEffect(() => {
    pending.current = null;
    setError("");
  }, [target]);

  const excluded = useMemo(() => {
    const result = new Set<string>();
    for (const member of members) {
      for (const id of descendantIds(member.id, departments)) result.add(id);
    }
    return result;
  }, [members, departments]);

  async function save() {
    if (!members.length || busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      const parentId = target === ROOT ? undefined : target;
      if (members.length === 1) {
        const { data, error, response } = await api.POST(
          "/api/organization/departments/{id}/parent",
          {
            params: { path: { id: members[0].id } },
            headers,
            body: { expectedVersion: members[0].version, parentId },
          },
        );
        if (!response.ok || !data) {
          const problem = error as unknown as { code?: string } | null;
          setError(
            problem?.code
              ? codeText(problem.code)
              : responseError(response, "调整上级"),
          );
          return;
        }
        onSaved();
        return;
      }
      const requestMembers = members.map((member) => ({
        departmentId: member.id,
        expectedVersion: member.version,
      }));
      const signature = JSON.stringify({
        schoolId,
        parentId: parentId ?? "",
        requestMembers,
      });
      const requestId =
        pending.current && pending.current.signature === signature
          ? pending.current.requestId
          : (pending.current = { requestId: newRequestId(), signature })
              .requestId;
      const { data, response } = await api.POST(
        "/api/organization/departments/batch-parent",
        {
          headers,
          body: {
            requestId,
            schoolId,
            parentId,
            members: requestMembers,
          },
        },
      );
      if (!response.ok || !data) {
        if (response.status >= 500 || response.status === 408) {
          setError("提交结果尚未确认；已保留本次选择，请重试同一请求。");
          return;
        }
        pending.current = null;
        setError(responseError(response, "批量调整上级"));
        return;
      }
      pending.current = null;
      onBatchResult(data as unknown as DepartmentBatchResult);
    } catch {
      setError("提交结果尚未确认；已保留本次选择，请重试同一请求。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open={open}
      title={members.length === 1 ? "调整上级" : "批量调整上级"}
      onCancel={() => {
        if (!busy) onClose();
      }}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      footer={
        <Space>
          <Button disabled={busy} onClick={onClose}>
            取消
          </Button>
          <Button type="primary" loading={busy} onClick={() => void save()}>
            提交调整
          </Button>
        </Space>
      }
    >
      {error ? (
        <Alert
          title={error}
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <p className={styles.hint}>
        只能选择同校可用部门或学校直属；自身和已选部门的下级不会出现在选项中，服务端仍会再次检查循环。
      </p>
      <Select
        aria-label="目标上级部门"
        value={target}
        onChange={setTarget}
        style={{ width: "100%" }}
        showSearch
        optionFilterProp="label"
        options={[
          { value: ROOT, label: "学校直属（无上级）" },
          ...departments
            .filter((item) => item.id && !excluded.has(item.id))
            .map((item) => ({
              value: item.id!,
              label: optionLabel(item),
              disabled: item.active === false,
            })),
        ]}
      />
    </Modal>
  );
}
