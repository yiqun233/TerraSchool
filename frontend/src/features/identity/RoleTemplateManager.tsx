import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  Modal,
  Radio,
  Segmented,
  Select,
  Space,
  Switch,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import {
  actionIndex,
  actionOptionGroups,
  groupActions,
  permissionCatalogQuery,
  type PermissionAction,
} from "../../shared/permissions";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";
import { AMOUNT_TYPES } from "../shared/schoolDictionaryLabels";
import { RoleCurriculumScopeEditor } from "./RoleCurriculumScopeEditor";
import { RoleSupervisionScopeEditor } from "./RoleSupervisionScopeEditor";
type Template = components["schemas"]["RoleTemplate"];
type StartingTemplate = components["schemas"]["StartingTemplate"];
type Create = components["schemas"]["CreateRole"];
type Change = components["schemas"]["RoleChange"];
type Impact = components["schemas"]["RoleImpactPreview"];
type Draft = {
  code: string;
  name: string;
  active: boolean;
  actions: NonNullable<Change["actions"]>;
  teamScopes: NonNullable<Change["teamScopes"]>;
  campusScopes: NonNullable<Change["campusScopes"]>;
  departmentScopes: NonNullable<Change["departmentScopes"]>;
  customerSourceScopes: NonNullable<Change["customerSourceScopes"]>;
  amountTypeScopes: NonNullable<Change["amountTypeScopes"]>;
  channelEntityScopes: NonNullable<Change["channelEntityScopes"]>;
};
const teamResources = [
  { value: "CUSTOMER", label: "招生客户" },
  { value: "STUDENT", label: "学员档案" },
];
const effects = [
  { value: "ALLOW", label: "允许" },
  { value: "DENY", label: "拒绝" },
];
const campusModes = [
  { value: "SELECTED", label: "指定校区" },
  { value: "ALL_CURRENT", label: "保存时快照当前全部校区" },
  { value: "ALL_CURRENT_AND_FUTURE", label: "当前及未来全部校区" },
];
const departmentModes = [
  { value: "SELECTED", label: "指定部门" },
  { value: "ALL_CURRENT", label: "保存时快照当前全部部门" },
  { value: "ALL_CURRENT_AND_FUTURE", label: "当前及未来全部部门" },
];
const customerSourceModes = [
  { value: "SELECTED", label: "指定来源分类" },
  { value: "ALL_AVAILABLE", label: "全部来源分类与未归类客户" },
];
const amountTypeModes = [
  { value: "SELECTED", label: "指定金额类型" },
  { value: "ALL_AVAILABLE", label: "全部金额类型" },
];
const channelEntityModes = [
  { value: "SELECTED", label: "指定招生渠道" },
  { value: "ALL_AVAILABLE", label: "全部招生渠道" },
];

function teamScopeLines(
  scopes: Impact["teamScopesBefore"],
  schoolOptions: { value: string; label: string }[],
  memberOptions: { value: string; label: string }[],
) {
  const schools = new Map(
    schoolOptions.map((option) => [option.value, option.label]),
  );
  const members = new Map(
    memberOptions.map((option) => [option.value, option.label]),
  );
  if (!scopes?.length) return ["无团队范围"];
  return scopes.map((scope) => {
    const school =
      schools.get(scope.schoolId ?? "") ??
      `学校 ${scope.schoolId?.slice(0, 8) ?? "未知"}`;
    const names = (ids?: string[]) =>
      ids?.length
        ? ids
            .map((id) => members.get(id) ?? `账号 ${id.slice(0, 8)}`)
            .join("、")
        : "仅本人";
    const resource = teamResources.find(
      (option) => option.value === scope.resourceKind,
    )?.label;
    return `${resource ?? scope.resourceKind ?? "资源"} / ${school}：查看 ${names(scope.readAccountIds)}；维护 ${names(scope.maintainAccountIds)}`;
  });
}

function campusScopeLines(
  scopes: Impact["campusScopesBefore"],
  schoolOptions: { value: string; label: string }[],
  campuses: { id?: string; schoolId?: string; name?: string }[],
) {
  const schools = new Map(
    schoolOptions.map((option) => [option.value, option.label]),
  );
  const campusNames = new Map(
    campuses.map((campus) => [campus.id ?? "", campus.name ?? "未知校区"]),
  );
  if (!scopes?.length) return ["无校区范围"];
  return scopes.map((scope) => {
    const school =
      schools.get(scope.schoolId ?? "") ??
      `学校 ${scope.schoolId?.slice(0, 8) ?? "未知"}`;
    const names = (mode?: string, ids?: string[]) => {
      if (mode === "ALL_CURRENT_AND_FUTURE") return "当前及未来全部校区";
      if (mode === "ALL_CURRENT")
        return ids?.length
          ? `保存时快照 ${ids.length} 个校区`
          : "保存时快照为空（无校区可访问）";
      return ids?.length
        ? ids
            .map((id) => campusNames.get(id) ?? `校区 ${id.slice(0, 8)}`)
            .join("、")
        : "无校区（范围为空）";
    };
    const resource =
      scope.resourceKind === "EMPLOYEE"
        ? "员工"
        : scope.resourceKind === "ROOM"
          ? "教室"
          : "学员档案";
    return `${resource} / ${school}：查看 ${names(scope.readMode, scope.readCampusIds)}；维护 ${names(scope.maintainMode, scope.maintainCampusIds)}`;
  });
}

function departmentScopeLines(
  scopes: Impact["departmentScopesBefore"],
  schoolOptions: { value: string; label: string }[],
  departments: {
    id?: string;
    schoolId?: string;
    parentId?: string;
    name?: string;
  }[],
) {
  const schools = new Map(
    schoolOptions.map((option) => [option.value, option.label]),
  );
  const departmentRows = new Map(
    departments.map((department) => [department.id ?? "", department]),
  );
  const departmentName = (id: string) => {
    const labels: string[] = [];
    const seen = new Set<string>();
    let current = departmentRows.get(id);
    while (current && !seen.has(current.id ?? "")) {
      seen.add(current.id ?? "");
      labels.unshift(current.name ?? `部门 ${(current.id ?? "").slice(0, 8)}`);
      current = departmentRows.get(current.parentId ?? "");
    }
    return labels.join(" / ") || `部门 ${id.slice(0, 8)}`;
  };
  if (!scopes?.length) return ["无员工、学员或客户部门范围"];
  const describe = (
    mode?: string,
    ids?: string[],
    includesChildren?: boolean,
  ) => {
    let value =
      mode === "ALL_CURRENT_AND_FUTURE"
        ? "当前及未来全部部门"
        : mode === "ALL_CURRENT"
          ? `保存时快照 ${ids?.length ?? 0} 个部门`
          : ids?.length
            ? ids.map(departmentName).join("、")
            : "无部门（范围为空）";
    if (mode === "SELECTED" && includesChildren) value += "（含下级）";
    return value;
  };
  return scopes.map((scope) => {
    const school =
      schools.get(scope.schoolId ?? "") ??
      `学校 ${scope.schoolId?.slice(0, 8) ?? "未知"}`;
    const resource =
      scope.resourceKind === "STUDENT"
        ? "学员负责人"
        : scope.resourceKind === "CUSTOMER"
          ? "客户负责人"
          : "员工";
    return `${resource} / ${school}：查看 ${describe(scope.readMode, scope.readDepartmentIds, scope.readIncludeSubdepartments)}；维护 ${describe(scope.maintainMode, scope.maintainDepartmentIds, scope.maintainIncludeSubdepartments)}`;
  });
}

function customerSourceScopeLines(
  scopes: Impact["customerSourceScopesBefore"],
  schoolOptions: { value: string; label: string }[],
  categories: {
    id?: string;
    schoolId?: string;
    code?: string;
    name?: string;
  }[],
) {
  const schools = new Map(
    schoolOptions.map((option) => [option.value, option.label]),
  );
  const names = new Map(
    categories.map((category) => [
      `${category.schoolId ?? ""}:${category.id ?? ""}`,
      `${category.code ? `${category.code} ` : ""}${category.name ?? "未知来源"}`,
    ]),
  );
  if (!scopes?.length) return ["无客户来源分类范围（沿用学校权限）"];
  return scopes.map((scope) => {
    const school =
      schools.get(scope.schoolId ?? "") ??
      `学校 ${scope.schoolId?.slice(0, 8) ?? "未知"}`;
    const describe = (
      mode?: string,
      ids?: string[],
      includeUncategorized?: boolean,
    ) => {
      if (mode === "ALL_AVAILABLE") return "全部来源分类与未归类客户";
      const selected = ids?.length
        ? ids
            .map(
              (id) =>
                names.get(`${scope.schoolId ?? ""}:${id}`) ??
                `来源 ${id.slice(0, 8)}`,
            )
            .join("、")
        : "无来源分类";
      return includeUncategorized ? `${selected}及未归类客户` : selected;
    };
    return `${school}：查看 ${describe(scope.readMode, scope.readCategoryIds, scope.readIncludeUncategorized)}；维护 ${describe(scope.maintainMode, scope.maintainCategoryIds, scope.maintainIncludeUncategorized)}`;
  });
}

function amountTypeScopeLines(
  scopes: Impact["amountTypeScopesBefore"],
  schoolOptions: { value: string; label: string }[],
) {
  const schools = new Map(
    schoolOptions.map((option) => [option.value, option.label]),
  );
  const names = new Map(AMOUNT_TYPES.map((item) => [item.value, item.label]));
  if (!scopes?.length) return ["无金额类型范围（沿用学校权限）"];
  return scopes.map((scope) => {
    const school =
      schools.get(scope.schoolId ?? "") ??
      `学校 ${scope.schoolId?.slice(0, 8) ?? "未知"}`;
    const describe = (mode?: string, codes?: string[]) =>
      mode === "ALL_AVAILABLE"
        ? "全部金额类型"
        : codes?.length
          ? codes.map((code) => names.get(code) ?? code).join("、")
          : "无金额类型";
    return `${school}：查看 ${describe(scope.readMode, scope.readItemCodes)}；维护 ${describe(scope.maintainMode, scope.maintainItemCodes)}`;
  });
}

function channelEntityScopeLines(
  scopes: Impact["channelEntityScopesBefore"],
  schoolOptions: { value: string; label: string }[],
  channels: { id?: string; schoolId?: string; name?: string }[],
) {
  const schools = new Map(
    schoolOptions.map((option) => [option.value, option.label]),
  );
  const names = new Map(
    channels.map((channel) => [
      `${channel.schoolId ?? ""}:${channel.id ?? ""}`,
      channel.name ?? "渠道",
    ]),
  );
  if (!scopes?.length) return ["无渠道实体范围（沿用学校权限）"];
  return scopes.map((scope) => {
    const schoolId = scope.schoolId ?? "";
    const school = schools.get(schoolId) ?? `学校 ${schoolId.slice(0, 8)}`;
    const describe = (mode?: string, ids?: string[]) =>
      mode === "ALL_AVAILABLE"
        ? "全部渠道"
        : ids?.length
          ? ids
              .map(
                (id) =>
                  names.get(`${schoolId}:${id}`) ?? `渠道 ${id.slice(0, 8)}`,
              )
              .join("、")
          : "无渠道";
    return `${school}：查看 ${describe(scope.readMode, scope.readChannelIds)}；维护 ${describe(scope.maintainMode, scope.maintainChannelIds)}`;
  });
}

function departmentPath(
  department: { id?: string; parentId?: string; name?: string },
  departments: Map<string, { id?: string; parentId?: string; name?: string }>,
) {
  const labels: string[] = [];
  const seen = new Set<string>();
  let current = department;
  while (current.id && !seen.has(current.id)) {
    seen.add(current.id);
    labels.unshift(current.name ?? `部门 ${current.id.slice(0, 8)}`);
    current = departments.get(current.parentId ?? "") ?? {};
  }
  return labels.join(" / ");
}

export function RoleTemplateManager({ onClosed }: { onClosed: () => void }) {
  const [open, setOpen] = useState(false);
  const [search, setSearch] = useState("");
  const [includeInactive, setIncludeInactive] = useState(true);
  const [selectedId, setSelectedId] = useState<string>();
  const [creating, setCreating] = useState(false);
  const [creatingMode, setCreatingMode] = useState<"template" | "blank">(
    "template",
  );
  const [generated, setGenerated] = useState<Template | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const list = useQuery({
    queryKey: ["role-templates", search, includeInactive],
    enabled: open,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/role-templates",
        { signal, params: { query: { search, includeInactive } } },
      );
      if (!response.ok || !data)
        throw new Error("无法读取可维护角色，请检查当前管理范围");
      return data;
    },
  });
  const selected = useQuery({
    queryKey: ["role-template", selectedId],
    enabled: open && !!selectedId,
    refetchOnReconnect: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/role-templates/{id}",
        { signal, params: { path: { id: selectedId! } } },
      );
      if (!response.ok || !data || data.version == null)
        throw new Error("该角色当前不可维护，请检查影响账号范围");
      return data;
    },
  });
  // 角色可选动作与账号授权共用同一份服务端目录。
  const catalog = useQuery({ ...permissionCatalogQuery(), enabled: open });
  function close() {
    if (!busy) {
      setOpen(false);
      setCreating(false);
      resetCreateFlow();
      setSelectedId(undefined);
      onClosed();
    }
  }
  function resetCreateFlow() {
    setCreatingMode("template");
    setGenerated(null);
  }
  const error = list.error || selected.error || catalog.error;
  function saved() {
    setNotice("角色模板已保存，请重新选择核对当前结果。");
    setCreating(false);
    setSelectedId(undefined);
    void list.refetch();
  }
  return (
    <>
      <Button
        onClick={() => {
          setNotice("");
          setOpen(true);
        }}
      >
        维护角色模板
      </Button>
      <Modal
        title="角色模板维护"
        width={820}
        open={open}
        onCancel={close}
        mask={{ closable: !busy }}
        closable={!busy}
        keyboard={!busy}
        footer={
          <Button disabled={busy} onClick={close}>
            关闭角色维护
          </Button>
        }
      >
        <p>
          角色按学校分配后生效。修改或停用会影响全部使用该模板的账号；服务端会检查委派范围和最后管理员。
        </p>
        <Space wrap>
          <Switch
            aria-label="包含停用角色"
            checked={includeInactive}
            onChange={setIncludeInactive}
            checkedChildren="含停用"
            unCheckedChildren="仅可用"
            disabled={busy}
          />
          <Select
            aria-label="选择角色模板"
            placeholder="按代码或名称检索角色"
            style={{ width: 380 }}
            value={selectedId}
            disabled={busy}
            showSearch={{ filterOption: false, onSearch: setSearch }}
            options={
              list.error || list.isFetching
                ? []
                : (list.data ?? []).map((role) => ({
                    value: role.id!,
                    label: `${role.name}（${role.code}）${role.active ? "" : " · 停用"}`,
                  }))
            }
            onChange={(value) => {
              setCreating(false);
              setNotice("");
              setSelectedId(value);
            }}
          />
          <Button
            disabled={busy}
            onClick={() => {
              setSelectedId(undefined);
              resetCreateFlow();
              setCreating(true);
              setNotice("");
            }}
          >
            新建角色
          </Button>
        </Space>
        {notice ? <Alert title={notice} type="success" /> : null}
        {error ? <Alert title={error.message} type="error" /> : null}
        {selectedId && selected.isFetching ? (
          <p role="status">正在读取角色模板…</p>
        ) : null}
        {generated ? (
          <>
            <Alert
              type="success"
              showIcon
              title={`已生成「${generated.name}」（${generated.code}），${generated.actions?.length ?? 0} 个动作，当前版本 ${generated.version}，尚未分配给任何账号。`}
            />
            <Space wrap style={{ marginTop: 16 }}>
              <Button
                type="primary"
                onClick={() => {
                  setGenerated(null);
                  setCreating(false);
                  setSelectedId(generated.id);
                  void list.refetch();
                }}
              >
                继续编辑这个角色
              </Button>
              <Button
                onClick={() => {
                  setNotice(
                    `已生成「${generated.name}」（${generated.code}），可在角色列表里继续编辑或分配给账号。`,
                  );
                  setGenerated(null);
                  setCreating(false);
                  void list.refetch();
                }}
              >
                稍后处理
              </Button>
            </Space>
          </>
        ) : creating ? (
          <>
            <Segmented
              style={{ marginBottom: 16 }}
              value={creatingMode}
              onChange={(value) =>
                setCreatingMode(value as "template" | "blank")
              }
              options={[
                { label: "从模板生成", value: "template" },
                { label: "空白创建", value: "blank" },
              ]}
              disabled={busy}
            />
            {creatingMode === "template" ? (
              <StartingRoleCreator
                catalog={catalog.data ?? []}
                onBusy={setBusy}
                onGenerated={(role) => {
                  setGenerated(role);
                  void list.refetch();
                }}
                onCancel={() => {
                  setCreating(false);
                  resetCreateFlow();
                }}
              />
            ) : (
              <RoleTemplateForm
                key="create"
                actions={actionOptionGroups(catalog.data ?? [])}
                onBusy={setBusy}
                onSaved={saved}
              />
            )}
          </>
        ) : selectedId &&
          selected.data &&
          !selected.isFetching &&
          !selected.error ? (
          <>
            <RoleCurriculumScopeEditor
              key={`curriculum-scope-${selectedId}:${selected.data.version}`}
              roleId={selectedId}
              roleVersion={selected.data.version!}
              onSaved={() => void selected.refetch()}
            />
            <RoleSupervisionScopeEditor
              key={`supervision-scope-${selectedId}:${selected.data.version}`}
              roleId={selectedId}
              roleVersion={selected.data.version!}
              onSaved={() => void selected.refetch()}
            />
            <RoleTemplateForm
              key={`${selectedId}:${selected.data.version}`}
              selected={selected.data}
              actions={actionOptionGroups(catalog.data ?? [])}
              onBusy={setBusy}
              onSaved={saved}
            />
          </>
        ) : null}
      </Modal>
    </>
  );
}

/** 创建保留请求身份和参数；修改固定打开时版本，结果不确定时不自动重试。 */
export function RoleTemplateForm({
  selected,
  actions,
  onBusy,
  onSaved,
}: {
  selected?: Template;
  /** 由服务端动作目录生成的分组选项。 */
  actions: ReturnType<typeof actionOptionGroups>;
  onBusy: (busy: boolean) => void;
  onSaved: () => void;
}) {
  const [form] = Form.useForm<Draft>();
  const [busy, setBusy] = useState(false);
  const [blocked, setBlocked] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState("");
  const [impact, setImpact] = useState<Impact>();
  const inFlight = useRef(false);
  const snapshot = useRef(
    selected ? { id: selected.id!, version: selected.version! } : null,
  );
  // 请求身份只在首次渲染生成一次；useRef 的参数每次渲染都会求值，不能直接写 newRequestId()。
  const [requestId] = useState(() => newRequestId());
  const pending = useRef<Create | null>(null);
  const [directorySearch, setDirectorySearch] = useState("");
  const schools = useQuery({
    queryKey: ["authorization-schools", directorySearch],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/schools", {
        signal,
        params: { query: { search: directorySearch } },
      });
      if (!response.ok || !data) throw new Error("无法读取可管理学校");
      return data;
    },
  });
  const memberAccounts = useQuery({
    queryKey: ["authorization-team-accounts", directorySearch],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/authorization/accounts", {
        signal,
        params: { query: { search: directorySearch } },
      });
      if (!response.ok || !data) throw new Error("无法读取可管理账号");
      return data;
    },
  });
  const currentTeamScopes = selected?.teamScopes ?? [];
  const watchedTeamScopes =
    Form.useWatch("teamScopes", form) ?? currentTeamScopes;
  const previewTeamScopes = [
    ...(impact?.teamScopesBefore ?? []),
    ...(impact?.teamScopesAfter ?? []),
  ];
  const teamScopesForLookup = [...watchedTeamScopes, ...previewTeamScopes];
  const currentCampusScopes = selected?.campusScopes ?? [];
  const watchedCampusScopes =
    Form.useWatch("campusScopes", form) ?? currentCampusScopes;
  const previewCampusScopes = [
    ...(impact?.campusScopesBefore ?? []),
    ...(impact?.campusScopesAfter ?? []),
  ];
  const campusScopesForLookup = [
    ...watchedCampusScopes,
    ...previewCampusScopes,
  ];
  const currentDepartmentScopes = selected?.departmentScopes ?? [];
  const watchedDepartmentScopes =
    Form.useWatch("departmentScopes", form) ?? currentDepartmentScopes;
  const previewDepartmentScopes = [
    ...(impact?.departmentScopesBefore ?? []),
    ...(impact?.departmentScopesAfter ?? []),
  ];
  const departmentScopesForLookup = [
    ...watchedDepartmentScopes,
    ...previewDepartmentScopes,
  ];
  const currentCustomerSourceScopes = selected?.customerSourceScopes ?? [];
  const watchedCustomerSourceScopes =
    Form.useWatch("customerSourceScopes", form) ?? currentCustomerSourceScopes;
  const previewCustomerSourceScopes = [
    ...(impact?.customerSourceScopesBefore ?? []),
    ...(impact?.customerSourceScopesAfter ?? []),
  ];
  const customerSourceScopesForLookup = [
    ...watchedCustomerSourceScopes,
    ...previewCustomerSourceScopes,
  ];
  const currentAmountTypeScopes = selected?.amountTypeScopes ?? [];
  const watchedAmountTypeScopes =
    Form.useWatch("amountTypeScopes", form) ?? currentAmountTypeScopes;
  const previewAmountTypeScopes = [
    ...(impact?.amountTypeScopesBefore ?? []),
    ...(impact?.amountTypeScopesAfter ?? []),
  ];
  const amountTypeScopesForLookup = [
    ...watchedAmountTypeScopes,
    ...previewAmountTypeScopes,
  ];
  const currentChannelEntityScopes = selected?.channelEntityScopes ?? [];
  const watchedChannelEntityScopes =
    Form.useWatch("channelEntityScopes", form) ?? currentChannelEntityScopes;
  const previewChannelEntityScopes = [
    ...(impact?.channelEntityScopesBefore ?? []),
    ...(impact?.channelEntityScopesAfter ?? []),
  ];
  const channelEntityScopesForLookup = [
    ...watchedChannelEntityScopes,
    ...previewChannelEntityScopes,
  ];
  const channelEntitySchoolIds = [
    ...new Set(
      channelEntityScopesForLookup
        .map((scope) => scope.schoolId)
        .filter(Boolean),
    ),
  ].slice(0, 200) as string[];
  const customerSourceSchoolIds = [
    ...new Set(
      customerSourceScopesForLookup
        .map((scope) => scope.schoolId)
        .filter(Boolean),
    ),
  ].slice(0, 200) as string[];
  const departmentSchoolIds = [
    ...new Set(
      departmentScopesForLookup.map((scope) => scope.schoolId).filter(Boolean),
    ),
  ].slice(0, 200) as string[];
  const selectedSchoolIds = [
    ...new Set(
      [
        ...teamScopesForLookup,
        ...campusScopesForLookup,
        ...departmentScopesForLookup,
        ...customerSourceScopesForLookup,
        ...amountTypeScopesForLookup,
        ...channelEntityScopesForLookup,
      ]
        .map((scope) => scope.schoolId)
        .filter(Boolean),
    ),
  ].slice(0, 200) as string[];
  const selectedMemberIds = [
    ...new Set(
      teamScopesForLookup.flatMap((scope) => [
        ...(scope.readAccountIds ?? []),
        ...(scope.maintainAccountIds ?? []),
      ]),
    ),
  ].slice(0, 5000);
  const selectedSchools = useQuery({
    queryKey: ["authorization-team-school-options", selectedSchoolIds],
    enabled: selectedSchoolIds.length > 0,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/team-school-options",
        {
          signal,
          params: { query: { schoolIds: selectedSchoolIds } },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取已关联学校名称");
      return data;
    },
  });
  const selectedMembers = useQuery({
    queryKey: ["authorization-team-member-options", selectedMemberIds],
    enabled: selectedMemberIds.length > 0,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/team-member-options",
        {
          signal,
          params: { query: { accountIds: selectedMemberIds } },
        },
      );
      if (!response.ok || !data) throw new Error("无法读取已关联团队成员名称");
      return data;
    },
  });
  const customerSourceOptions = useQuery({
    queryKey: [
      "authorization-customer-source-options",
      customerSourceSchoolIds,
    ],
    enabled: customerSourceSchoolIds.length > 0,
    queryFn: async ({ signal }) => {
      const groups = await Promise.all(
        customerSourceSchoolIds.map(async (schoolId) => {
          const { data, response } = await api.GET(
            "/api/admissions/sources/role-customer-options",
            { params: { query: { schoolId } }, signal },
          );
          if (!response.ok || !data)
            throw new Error("无法读取客户来源分类选项");
          return data.map((category) => ({ ...category, schoolId }));
        }),
      );
      return groups.flat();
    },
  });
  const campusOptions = useQuery({
    queryKey: ["authorization-campus-options", selectedSchoolIds],
    enabled: selectedSchoolIds.length > 0,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/campus-options",
        { signal, params: { query: { schoolIds: selectedSchoolIds } } },
      );
      if (!response.ok || !data)
        throw new Error("无法读取已配置学校的校区选项");
      return data;
    },
  });
  const departmentOptions = useQuery({
    queryKey: ["authorization-department-options", departmentSchoolIds],
    enabled: departmentSchoolIds.length > 0,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/department-options",
        { signal, params: { query: { schoolIds: departmentSchoolIds } } },
      );
      if (!response.ok || !data)
        throw new Error("无法读取已配置学校的部门选项");
      return data;
    },
  });
  const channelEntityOptions = useQuery({
    queryKey: ["authorization-channel-entity-options", channelEntitySchoolIds],
    enabled: channelEntitySchoolIds.length > 0,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/channels/role-scope-options",
        { signal, params: { query: { schoolIds: channelEntitySchoolIds } } },
      );
      if (!response.ok || !data) throw new Error("无法读取招生渠道选项");
      return data;
    },
  });
  const schoolOptions = [
    ...(schools.data ?? []).map((option) => ({
      value: option.id!,
      label: option.name!,
    })),
    ...(selectedSchools.data ?? []).map((option) => ({
      value: option.id!,
      label: option.name!,
    })),
    ...selectedSchoolIds.map((schoolId) => ({
      value: schoolId,
      label: `学校 ${schoolId.slice(0, 8)}`,
    })),
  ].filter(
    (option, index, all) =>
      all.findIndex((candidate) => candidate.value === option.value) === index,
  );
  const memberOptions = [
    ...(memberAccounts.data ?? []).map((option) => ({
      value: option.id!,
      label: option.name!,
    })),
    ...(selectedMembers.data ?? []).map((option) => ({
      value: option.id!,
      label: option.name!,
    })),
    ...selectedMemberIds.map((id) => ({
      value: id,
      label: `账号 ${id.slice(0, 8)}`,
    })),
  ].filter(
    (option, index, all) =>
      all.findIndex((candidate) => candidate.value === option.value) === index,
  );
  const campusOptionsById = new Map(
    (campusOptions.data ?? []).map((option) => [option.id!, option]),
  );
  const campusOptionsForSchool = (schoolId?: string) => {
    const available = (campusOptions.data ?? [])
      .filter((option) => option.schoolId === schoolId)
      .map((option) => ({ value: option.id!, label: option.name! }));
    const selectedIdsForSchool = campusScopesForLookup
      .filter((scope) => scope.schoolId === schoolId)
      .flatMap((scope) => [
        ...(scope.readCampusIds ?? []),
        ...(scope.maintainCampusIds ?? []),
      ]);
    return [
      ...available,
      ...selectedIdsForSchool.map((id) => ({
        value: id,
        label: campusOptionsById.get(id)?.name ?? `校区 ${id.slice(0, 8)}`,
      })),
      ...selectedIdsForSchool
        .filter((id) => !campusOptionsById.has(id))
        .map((id) => ({ value: id, label: `校区 ${id.slice(0, 8)}` })),
    ].filter(
      (option, index, all) =>
        all.findIndex((candidate) => candidate.value === option.value) ===
        index,
    );
  };
  const departmentOptionsById = new Map(
    (departmentOptions.data ?? []).map((option) => [option.id!, option]),
  );
  const departmentOptionsForSchool = (schoolId?: string) => {
    const available = (departmentOptions.data ?? [])
      .filter((option) => option.schoolId === schoolId)
      .map((option) => ({
        value: option.id!,
        label: departmentPath(option, departmentOptionsById),
      }));
    const selectedIdsForSchool = departmentScopesForLookup
      .filter((scope) => scope.schoolId === schoolId)
      .flatMap((scope) => [
        ...(scope.readDepartmentIds ?? []),
        ...(scope.maintainDepartmentIds ?? []),
      ]);
    return [
      ...available,
      ...selectedIdsForSchool.map((id) => ({
        value: id,
        label: departmentOptionsById.has(id)
          ? departmentPath(
              departmentOptionsById.get(id)!,
              departmentOptionsById,
            )
          : `部门 ${id.slice(0, 8)}`,
      })),
    ].filter(
      (option, index, all) =>
        all.findIndex((candidate) => candidate.value === option.value) ===
        index,
    );
  };
  const customerSourceOptionsForSchool = (schoolId?: string) => {
    const available = (customerSourceOptions.data ?? [])
      .filter((option) => option.schoolId === schoolId)
      .map((option) => ({
        value: option.id!,
        label: `${option.code ? `${option.code} ` : ""}${option.name!}`,
      }));
    const selectedIdsForSchool = customerSourceScopesForLookup
      .filter((scope) => scope.schoolId === schoolId)
      .flatMap((scope) => [
        ...(scope.readCategoryIds ?? []),
        ...(scope.maintainCategoryIds ?? []),
      ]);
    return [
      ...available,
      ...selectedIdsForSchool.map((id) => ({
        value: id,
        label: `来源 ${id.slice(0, 8)}`,
      })),
    ].filter(
      (option, index, all) =>
        all.findIndex((candidate) => candidate.value === option.value) ===
        index,
    );
  };
  const channelEntityOptionsForSchool = (schoolId?: string) => {
    const available = (channelEntityOptions.data ?? [])
      .filter((option) => option.schoolId === schoolId)
      .map((option) => ({
        value: option.id!,
        label: `${option.name!}${option.active ? "" : "（已停用）"}`,
      }));
    const selectedIdsForSchool = channelEntityScopesForLookup
      .filter((scope) => scope.schoolId === schoolId)
      .flatMap((scope) => [
        ...(scope.readChannelIds ?? []),
        ...(scope.maintainChannelIds ?? []),
      ]);
    return [
      ...available,
      ...selectedIdsForSchool
        .filter((id) => !available.some((option) => option.value === id))
        .map((id) => ({
          value: id,
          label: `渠道 ${id.slice(0, 8)}（历史范围）`,
        })),
    ].filter(
      (option, index, all) =>
        all.findIndex((candidate) => candidate.value === option.value) ===
        index,
    );
  };
  async function previewChange() {
    if (!snapshot.current || inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    onBusy(true);
    setImpact(undefined);
    setError("");
    try {
      const values = await form.validateFields([
        "name",
        "active",
        "actions",
        "teamScopes",
        "campusScopes",
        "departmentScopes",
        "customerSourceScopes",
        "amountTypeScopes",
        "channelEntityScopes",
      ]);
      const token = await csrf();
      const result = await api.POST(
        "/api/authorization/role-templates/{id}/preview",
        {
          params: { path: { id: snapshot.current.id } },
          headers: { [token.headerName!]: token.token! },
          body: {
            expectedVersion: snapshot.current.version,
            name: values.name,
            active: values.active,
            actions: values.actions ?? [],
            teamScopes: values.teamScopes ?? [],
            campusScopes: values.campusScopes ?? [],
            departmentScopes: values.departmentScopes ?? [],
            customerSourceScopes: values.customerSourceScopes ?? [],
            amountTypeScopes: values.amountTypeScopes ?? [],
            channelEntityScopes: values.channelEntityScopes ?? [],
          },
        },
      );
      if (!result.response.ok || !result.data) {
        const code = (result.error as { code?: string } | undefined)?.code;
        setError(
          code === "ROLE_VERSION_CONFLICT"
            ? "角色定义或分配范围已变化，请关闭后重新读取"
            : "影响预览失败，请核对权限后重试",
        );
        return;
      }
      setImpact(result.data);
    } catch (reason) {
      setError(
        reason instanceof Error
          ? reason.message
          : "影响预览失败，请核对输入后重试",
      );
    } finally {
      inFlight.current = false;
      setBusy(false);
      onBusy(false);
    }
  }
  async function save(values: Draft) {
    if (inFlight.current || blocked) return;
    if (snapshot.current && !impact) {
      setError("保存前请先预览角色变更影响");
      return;
    }
    inFlight.current = true;
    setBusy(true);
    onBusy(true);
    setError("");
    let sent = false;
    if (!snapshot.current && !uncertain)
      pending.current = {
        requestId,
        code: values.code,
        name: values.name,
        actions: values.actions ?? [],
        teamScopes: values.teamScopes ?? [],
        campusScopes: values.campusScopes ?? [],
        departmentScopes: values.departmentScopes ?? [],
        customerSourceScopes: values.customerSourceScopes ?? [],
        amountTypeScopes: values.amountTypeScopes ?? [],
        channelEntityScopes: values.channelEntityScopes ?? [],
      };
    try {
      const token = await csrf();
      const headers = { [token.headerName!]: token.token! };
      sent = true;
      const result = snapshot.current
        ? await api.POST("/api/authorization/role-templates/{id}/replace", {
            params: { path: { id: snapshot.current.id } },
            headers,
            body: {
              expectedVersion: snapshot.current.version,
              name: values.name,
              active: values.active,
              actions: values.actions ?? [],
              impactToken: impact?.impactToken,
              teamScopes: values.teamScopes ?? [],
              campusScopes: values.campusScopes ?? [],
              departmentScopes: values.departmentScopes ?? [],
              customerSourceScopes: values.customerSourceScopes ?? [],
              amountTypeScopes: values.amountTypeScopes ?? [],
              channelEntityScopes: values.channelEntityScopes ?? [],
            },
          })
        : await api.POST("/api/authorization/role-templates", {
            headers,
            body: pending.current!,
          });
      if (!result.response.ok) {
        const status = result.response.status,
          code = (result.error as { code?: string } | undefined)?.code;
        const trace = result.response.headers?.get("X-Trace-Id");
        const reference =
          trace && /^[0-9a-f-]{36}$/i.test(trace)
            ? `（追踪编号：${trace}）`
            : "";
        const unknown = status >= 500 || status === 408;
        if (snapshot.current && (unknown || status === 409 || status === 403))
          setBlocked(true);
        if (!snapshot.current && unknown) setUncertain(true);
        const message =
          code === "LAST_AUTHORIZATION_ADMINISTRATOR"
            ? "不能停用或撤销最后一位有效权限管理员的角色"
            : code === "ROLE_VERSION_CONFLICT"
              ? "角色定义或分配范围已变化，请关闭后重新读取"
              : code === "ROLE_IMPACT_CHANGED"
                ? "预览后角色影响已变化，请重新预览"
                : code === "ROLE_CODE_EXISTS"
                  ? "角色代码已存在，请先检索核对"
                  : code === "ROLE_REQUEST_MISMATCH"
                    ? "创建请求身份已用于其他参数，请先核对原创建结果"
                    : status === 403
                      ? "没有维护权限或影响账号已超出管理范围，请重新读取"
                      : unknown
                        ? snapshot.current
                          ? "保存结果尚未确认，请关闭后重新读取核对"
                          : "创建结果尚未确认，请重试相同创建；关闭前应记下角色代码以便核对"
                        : "保存失败，请核对输入后重试";
        setError(message + reference);
        return;
      }
      onSaved();
    } catch {
      if (sent) {
        if (snapshot.current) setBlocked(true);
        else setUncertain(true);
      }
      setError(
        !sent
          ? "无法获取安全令牌，请重试"
          : snapshot.current
            ? "保存结果尚未确认，请关闭后重新读取核对"
            : "创建结果尚未确认，请重试相同创建；关闭后先按代码核对",
      );
    } finally {
      inFlight.current = false;
      setBusy(false);
      onBusy(false);
    }
  }
  return (
    <>
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          code: selected?.code ?? "",
          name: selected?.name ?? "",
          active: selected?.active ?? true,
          actions: selected?.actions ?? [],
          teamScopes: selected?.teamScopes ?? [],
          campusScopes: selected?.campusScopes ?? [],
          departmentScopes: selected?.departmentScopes ?? [],
          customerSourceScopes: selected?.customerSourceScopes ?? [],
          amountTypeScopes: selected?.amountTypeScopes ?? [],
          channelEntityScopes: selected?.channelEntityScopes ?? [],
        }}
        disabled={busy || blocked || uncertain}
        onFinish={save}
        onValuesChange={() => {
          if (selected) setImpact(undefined);
          setError("");
        }}
      >
        <Typography.Title level={5}>
          {selected ? "编辑角色" : "新建角色"}
        </Typography.Title>
        {selected ? (
          <p>
            当前已分配给{selected.assignedAccounts ?? 0}
            个账号，以下修改将影响这些账号。
          </p>
        ) : (
          <p>创建后默认可用，需另行按学校分配给账号。</p>
        )}
        {error ? <Alert title={error} type="error" /> : null}
        {impact ? (
          <Alert
            type="info"
            showIcon
            title={`将${impact.activeAfter ? "启用" : "停用"}角色，影响 ${impact.affectedAccounts} 个已分配账号；权限动作新增 ${impact.actionsAdded?.length ?? 0} 项、移除 ${impact.actionsRemoved?.length ?? 0} 项；团队范围组 ${impact.teamScopesBefore?.length ?? 0} → ${impact.teamScopesAfter?.length ?? 0}，校区范围组 ${impact.campusScopesBefore?.length ?? 0} → ${impact.campusScopesAfter?.length ?? 0}，员工/学员部门范围组 ${impact.departmentScopesBefore?.length ?? 0} → ${impact.departmentScopesAfter?.length ?? 0}，客户来源范围组 ${impact.customerSourceScopesBefore?.length ?? 0} → ${impact.customerSourceScopesAfter?.length ?? 0}，收款金额类型范围组 ${impact.amountTypeScopesBefore?.length ?? 0} → ${impact.amountTypeScopesAfter?.length ?? 0}，招生渠道实体范围组 ${impact.channelEntityScopesBefore?.length ?? 0} → ${impact.channelEntityScopesAfter?.length ?? 0}。`}
            description={
              <div>
                <Typography.Text strong>变更前</Typography.Text>
                <ul>
                  {teamScopeLines(
                    impact.teamScopesBefore,
                    schoolOptions,
                    memberOptions,
                  ).map((line) => (
                    <li key={`before-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>
                  变更前员工/学员/客户部门范围
                </Typography.Text>
                <ul>
                  {departmentScopeLines(
                    impact.departmentScopesBefore,
                    schoolOptions,
                    departmentOptions.data ?? [],
                  ).map((line) => (
                    <li key={`department-before-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更前校区范围</Typography.Text>
                <ul>
                  {campusScopeLines(
                    impact.campusScopesBefore,
                    schoolOptions,
                    campusOptions.data ?? [],
                  ).map((line) => (
                    <li key={`campus-before-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更前客户来源范围</Typography.Text>
                <ul>
                  {customerSourceScopeLines(
                    impact.customerSourceScopesBefore,
                    schoolOptions,
                    customerSourceOptions.data ?? [],
                  ).map((line) => (
                    <li key={`source-before-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更前收款金额类型范围</Typography.Text>
                <ul>
                  {amountTypeScopeLines(
                    impact.amountTypeScopesBefore,
                    schoolOptions,
                  ).map((line) => (
                    <li key={`amount-before-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更前招生渠道实体范围</Typography.Text>
                <ul>
                  {channelEntityScopeLines(
                    impact.channelEntityScopesBefore,
                    schoolOptions,
                    channelEntityOptions.data ?? [],
                  ).map((line) => (
                    <li key={`channel-before-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更后</Typography.Text>
                <ul>
                  {teamScopeLines(
                    impact.teamScopesAfter,
                    schoolOptions,
                    memberOptions,
                  ).map((line) => (
                    <li key={`after-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更后校区范围</Typography.Text>
                <ul>
                  {campusScopeLines(
                    impact.campusScopesAfter,
                    schoolOptions,
                    campusOptions.data ?? [],
                  ).map((line) => (
                    <li key={`campus-after-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>
                  变更后员工/学员/客户部门范围
                </Typography.Text>
                <ul>
                  {departmentScopeLines(
                    impact.departmentScopesAfter,
                    schoolOptions,
                    departmentOptions.data ?? [],
                  ).map((line) => (
                    <li key={`department-after-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更后客户来源范围</Typography.Text>
                <ul>
                  {customerSourceScopeLines(
                    impact.customerSourceScopesAfter,
                    schoolOptions,
                    customerSourceOptions.data ?? [],
                  ).map((line) => (
                    <li key={`source-after-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更后收款金额类型范围</Typography.Text>
                <ul>
                  {amountTypeScopeLines(
                    impact.amountTypeScopesAfter,
                    schoolOptions,
                  ).map((line) => (
                    <li key={`amount-after-${line}`}>{line}</li>
                  ))}
                </ul>
                <Typography.Text strong>变更后招生渠道实体范围</Typography.Text>
                <ul>
                  {channelEntityScopeLines(
                    impact.channelEntityScopesAfter,
                    schoolOptions,
                    channelEntityOptions.data ?? [],
                  ).map((line) => (
                    <li key={`channel-after-${line}`}>{line}</li>
                  ))}
                </ul>
              </div>
            }
          />
        ) : null}
        <Form.Item
          name="code"
          label="角色代码"
          rules={[
            { required: true, message: "请输入角色代码" },
            ...(!selected
              ? [
                  {
                    pattern: /^[A-Za-z][A-Za-z0-9_]{2,79}$/,
                    message: "3到80位字母、数字或下划线，字母开头",
                  },
                ]
              : []),
          ]}
        >
          <Input disabled={!!selected || busy || uncertain} maxLength={80} />
        </Form.Item>
        <Form.Item
          name="name"
          label="角色名称"
          rules={[
            { required: true, whitespace: true, message: "请输入角色名称" },
          ]}
        >
          <Input maxLength={100} />
        </Form.Item>
        {selected ? (
          <Form.Item name="active" label="角色可用" valuePropName="checked">
            <Switch />
          </Form.Item>
        ) : null}
        <Typography.Title level={5}>功能动作</Typography.Title>
        <Form.List name="actions">
          {(fields, { add, remove }) => (
            <>
              {fields.map((field) => (
                <Space key={field.key} wrap align="start">
                  <Form.Item
                    name={[field.name, "action"]}
                    rules={[{ required: true, message: "请选择动作" }]}
                  >
                    <Select
                      aria-label="模板动作"
                      style={{ width: 180 }}
                      options={actions}
                    />
                  </Form.Item>
                  <Form.Item
                    name={[field.name, "effect"]}
                    rules={[{ required: true, message: "请选择效果" }]}
                  >
                    <Select
                      aria-label="模板允许或拒绝"
                      style={{ width: 130 }}
                      options={effects}
                    />
                  </Form.Item>
                  <Button onClick={() => remove(field.name)}>移除动作</Button>
                </Space>
              ))}
              <Button
                onClick={() =>
                  add({ action: "ORGANIZATION_READ", effect: "ALLOW" })
                }
              >
                添加模板动作
              </Button>
            </>
          )}
        </Form.List>
        <Typography.Title level={5} style={{ marginTop: 24 }}>
          员工与学员部门范围
        </Typography.Title>
        <p>
          可分别限制员工和按负责人归属的学员查看、维护部门。学员部门取其负责人关联员工的当前部门；负责人未关联本校员工或未归属部门时，不在已配置部门范围内。指定部门可选择包含下级；快照模式固定保存时已有部门，动态模式包含本校当前及以后新增部门。未配置的角色继续沿用原学校范围。
        </p>
        {departmentOptions.error ? (
          <Alert title="无法读取可管理学校的部门选项" type="error" />
        ) : null}
        <Form.List name="departmentScopes">
          {(fields, { add, remove }) => (
            <Space orientation="vertical" style={{ width: "100%" }}>
              {fields.map((field) => {
                const scope = watchedDepartmentScopes[field.name];
                const options = departmentOptionsForSchool(scope?.schoolId);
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
                      name={[field.name, "resourceKind"]}
                      label="部门范围资源"
                      rules={[{ required: true, message: "请选择资源" }]}
                    >
                      <Select
                        aria-label="部门范围资源"
                        options={[
                          { value: "EMPLOYEE", label: "员工档案" },
                          { value: "STUDENT", label: "学员负责人所属部门" },
                          { value: "CUSTOMER", label: "客户负责人所属部门" },
                        ]}
                      />
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "schoolId"]}
                      label="部门范围学校"
                      rules={[{ required: true, message: "请选择学校" }]}
                    >
                      <Select
                        aria-label="部门范围学校"
                        showSearch={{
                          filterOption: false,
                          onSearch: setDirectorySearch,
                        }}
                        options={schoolOptions}
                        loading={schools.isFetching}
                        onChange={() => {
                          form.setFieldValue(
                            [
                              "departmentScopes",
                              field.name,
                              "readDepartmentIds",
                            ],
                            [],
                          );
                          form.setFieldValue(
                            [
                              "departmentScopes",
                              field.name,
                              "maintainDepartmentIds",
                            ],
                            [],
                          );
                        }}
                      />
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "readMode"]}
                      label="可查看部门范围"
                      rules={[{ required: true, message: "请选择查看范围" }]}
                    >
                      <Select
                        aria-label="可查看部门范围模式"
                        options={departmentModes}
                        onChange={() =>
                          form.setFieldValue(
                            [
                              "departmentScopes",
                              field.name,
                              "readDepartmentIds",
                            ],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    <Form.Item noStyle shouldUpdate>
                      {({ getFieldValue }) => {
                        const mode = getFieldValue([
                          "departmentScopes",
                          field.name,
                          "readMode",
                        ]);
                        return (
                          <>
                            <Form.Item
                              hidden={mode !== "SELECTED"}
                              name={[field.name, "readDepartmentIds"]}
                              label="可查看部门"
                            >
                              <Select
                                aria-label="可查看部门"
                                mode="multiple"
                                options={options}
                                loading={departmentOptions.isFetching}
                                placeholder="选择可查看部门；留空表示无部门数据"
                              />
                            </Form.Item>
                            {mode === "SELECTED" ? (
                              <Form.Item
                                name={[field.name, "readIncludeSubdepartments"]}
                                valuePropName="checked"
                              >
                                <Switch
                                  aria-label="查看范围包含下级部门"
                                  checkedChildren="含下级部门"
                                  unCheckedChildren="仅指定部门"
                                />
                              </Form.Item>
                            ) : null}
                            {mode === "ALL_CURRENT" ? (
                              <Typography.Text type="secondary">
                                保存时记录当前全部部门，之后新增部门不自动加入。
                              </Typography.Text>
                            ) : null}
                            {mode === "ALL_CURRENT_AND_FUTURE" ? (
                              <Typography.Text type="secondary">
                                可查看本校当前及以后新增的全部部门。
                              </Typography.Text>
                            ) : null}
                          </>
                        );
                      }}
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "maintainMode"]}
                      label="可维护部门范围"
                      rules={[{ required: true, message: "请选择维护范围" }]}
                    >
                      <Select
                        aria-label="可维护部门范围模式"
                        options={departmentModes}
                        onChange={() =>
                          form.setFieldValue(
                            [
                              "departmentScopes",
                              field.name,
                              "maintainDepartmentIds",
                            ],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    <Form.Item noStyle shouldUpdate>
                      {({ getFieldValue }) => {
                        const mode = getFieldValue([
                          "departmentScopes",
                          field.name,
                          "maintainMode",
                        ]);
                        return (
                          <>
                            <Form.Item
                              hidden={mode !== "SELECTED"}
                              name={[field.name, "maintainDepartmentIds"]}
                              label="可维护部门"
                            >
                              <Select
                                aria-label="可维护部门"
                                mode="multiple"
                                options={options}
                                loading={departmentOptions.isFetching}
                                placeholder="选择可维护部门；留空表示无部门数据"
                              />
                            </Form.Item>
                            {mode === "SELECTED" ? (
                              <Form.Item
                                name={[
                                  field.name,
                                  "maintainIncludeSubdepartments",
                                ]}
                                valuePropName="checked"
                              >
                                <Switch
                                  aria-label="维护范围包含下级部门"
                                  checkedChildren="含下级部门"
                                  unCheckedChildren="仅指定部门"
                                />
                              </Form.Item>
                            ) : null}
                            {mode === "ALL_CURRENT" ? (
                              <Typography.Text type="secondary">
                                保存时记录当前全部部门，之后新增部门不自动加入。
                              </Typography.Text>
                            ) : null}
                            {mode === "ALL_CURRENT_AND_FUTURE" ? (
                              <Typography.Text type="secondary">
                                可维护本校当前及以后新增的全部部门。
                              </Typography.Text>
                            ) : null}
                          </>
                        );
                      }}
                    </Form.Item>
                    <Button onClick={() => remove(field.name)}>
                      移除部门范围
                    </Button>
                  </div>
                );
              })}
              <Button
                onClick={() =>
                  add({
                    resourceKind: "EMPLOYEE",
                    schoolId: undefined,
                    readMode: "SELECTED",
                    readDepartmentIds: [],
                    readIncludeSubdepartments: false,
                    maintainMode: "SELECTED",
                    maintainDepartmentIds: [],
                    maintainIncludeSubdepartments: false,
                  })
                }
              >
                添加员工/学员/客户部门范围
              </Button>
            </Space>
          )}
        </Form.List>
        <Typography.Title level={5} style={{ marginTop: 24 }}>
          客户来源分类范围
        </Typography.Title>
        <p>
          可分别限制客户查看和维护哪些来源分类。指定范围只匹配所选分类；未归类客户默认排除，可单独允许。选择“全部来源分类”会包含未归类客户。未配置的角色继续沿用原学校范围。
        </p>
        {customerSourceOptions.error ? (
          <Alert title="无法读取客户来源分类选项" type="error" />
        ) : null}
        <Form.List name="customerSourceScopes">
          {(fields, { add, remove }) => (
            <Space orientation="vertical" style={{ width: "100%" }}>
              {fields.map((field) => {
                const scope = watchedCustomerSourceScopes[field.name];
                const options = customerSourceOptionsForSchool(scope?.schoolId);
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
                      label="来源范围学校"
                      rules={[{ required: true, message: "请选择学校" }]}
                    >
                      <Select
                        aria-label="客户来源范围学校"
                        showSearch={{
                          filterOption: false,
                          onSearch: setDirectorySearch,
                        }}
                        options={schoolOptions}
                        loading={schools.isFetching}
                        onChange={() => {
                          form.setFieldValue(
                            [
                              "customerSourceScopes",
                              field.name,
                              "readCategoryIds",
                            ],
                            [],
                          );
                          form.setFieldValue(
                            [
                              "customerSourceScopes",
                              field.name,
                              "maintainCategoryIds",
                            ],
                            [],
                          );
                        }}
                      />
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "readMode"]}
                      label="可查看来源范围"
                      rules={[{ required: true, message: "请选择查看范围" }]}
                    >
                      <Select
                        aria-label="客户来源查看范围模式"
                        options={customerSourceModes}
                        onChange={() =>
                          form.setFieldValue(
                            [
                              "customerSourceScopes",
                              field.name,
                              "readCategoryIds",
                            ],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    {scope?.readMode === "SELECTED" ? (
                      <>
                        <Form.Item
                          name={[field.name, "readCategoryIds"]}
                          label="可查看来源分类"
                        >
                          <Select
                            aria-label="可查看客户来源分类"
                            mode="multiple"
                            options={options}
                            loading={customerSourceOptions.isFetching}
                            placeholder="留空表示不允许任何已归类客户"
                          />
                        </Form.Item>
                        <Form.Item
                          name={[field.name, "readIncludeUncategorized"]}
                          valuePropName="checked"
                        >
                          <Switch
                            aria-label="查看范围包含未归类客户"
                            checkedChildren="包含未归类客户"
                            unCheckedChildren="排除未归类客户"
                          />
                        </Form.Item>
                      </>
                    ) : null}
                    <Form.Item
                      name={[field.name, "maintainMode"]}
                      label="可维护来源范围"
                      rules={[{ required: true, message: "请选择维护范围" }]}
                    >
                      <Select
                        aria-label="客户来源维护范围模式"
                        options={customerSourceModes}
                        onChange={() =>
                          form.setFieldValue(
                            [
                              "customerSourceScopes",
                              field.name,
                              "maintainCategoryIds",
                            ],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    {scope?.maintainMode === "SELECTED" ? (
                      <>
                        <Form.Item
                          name={[field.name, "maintainCategoryIds"]}
                          label="可维护来源分类"
                        >
                          <Select
                            aria-label="可维护客户来源分类"
                            mode="multiple"
                            options={options}
                            loading={customerSourceOptions.isFetching}
                            placeholder="留空表示不能维护任何已归类客户"
                          />
                        </Form.Item>
                        <Form.Item
                          name={[field.name, "maintainIncludeUncategorized"]}
                          valuePropName="checked"
                        >
                          <Switch
                            aria-label="维护范围包含未归类客户"
                            checkedChildren="包含未归类客户"
                            unCheckedChildren="排除未归类客户"
                          />
                        </Form.Item>
                      </>
                    ) : null}
                    <Button onClick={() => remove(field.name)}>
                      移除客户来源范围
                    </Button>
                  </div>
                );
              })}
              <Button
                onClick={() =>
                  add({
                    schoolId: undefined,
                    readMode: "SELECTED",
                    readCategoryIds: [],
                    readIncludeUncategorized: false,
                    maintainMode: "SELECTED",
                    maintainCategoryIds: [],
                    maintainIncludeUncategorized: false,
                  })
                }
              >
                添加客户来源范围
              </Button>
            </Space>
          )}
        </Form.List>
        <Typography.Title level={5} style={{ marginTop: 24 }}>
          收款金额类型范围
        </Typography.Title>
        <p>
          可按学校分别限制收款记录的查看和维护类型。未配置时沿用原学校范围；指定范围留空表示不允许任何金额类型。
        </p>
        <Form.List name="amountTypeScopes">
          {(fields, { add, remove }) => (
            <Space orientation="vertical" style={{ width: "100%" }}>
              {fields.map((field) => {
                const scope = watchedAmountTypeScopes[field.name];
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
                      label="金额类型范围学校"
                      rules={[{ required: true, message: "请选择学校" }]}
                    >
                      <Select
                        aria-label="金额类型范围学校"
                        showSearch={{
                          filterOption: false,
                          onSearch: setDirectorySearch,
                        }}
                        options={schoolOptions}
                        loading={schools.isFetching}
                        onChange={() => {
                          form.setFieldValue(
                            ["amountTypeScopes", field.name, "readItemCodes"],
                            [],
                          );
                          form.setFieldValue(
                            [
                              "amountTypeScopes",
                              field.name,
                              "maintainItemCodes",
                            ],
                            [],
                          );
                        }}
                      />
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "readMode"]}
                      label="可查看收款金额类型"
                      rules={[{ required: true, message: "请选择查看范围" }]}
                    >
                      <Select
                        aria-label="收款金额类型查看范围模式"
                        options={amountTypeModes}
                        onChange={() =>
                          form.setFieldValue(
                            ["amountTypeScopes", field.name, "readItemCodes"],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    {scope?.readMode === "SELECTED" ? (
                      <Form.Item
                        name={[field.name, "readItemCodes"]}
                        label="可查看金额类型"
                      >
                        <Select
                          aria-label="可查看收款金额类型"
                          mode="multiple"
                          options={AMOUNT_TYPES}
                          placeholder="留空表示无可查看金额类型"
                        />
                      </Form.Item>
                    ) : null}
                    <Form.Item
                      name={[field.name, "maintainMode"]}
                      label="可维护收款金额类型"
                      rules={[{ required: true, message: "请选择维护范围" }]}
                    >
                      <Select
                        aria-label="收款金额类型维护范围模式"
                        options={amountTypeModes}
                        onChange={() =>
                          form.setFieldValue(
                            [
                              "amountTypeScopes",
                              field.name,
                              "maintainItemCodes",
                            ],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    {scope?.maintainMode === "SELECTED" ? (
                      <Form.Item
                        name={[field.name, "maintainItemCodes"]}
                        label="可维护金额类型"
                      >
                        <Select
                          aria-label="可维护收款金额类型"
                          mode="multiple"
                          options={AMOUNT_TYPES}
                          placeholder="留空表示不能维护任何金额类型"
                        />
                      </Form.Item>
                    ) : null}
                    <Button onClick={() => remove(field.name)}>
                      移除金额类型范围
                    </Button>
                  </div>
                );
              })}
              <Button
                onClick={() =>
                  add({
                    schoolId: undefined,
                    readMode: "SELECTED",
                    readItemCodes: [],
                    maintainMode: "SELECTED",
                    maintainItemCodes: [],
                  })
                }
              >
                添加金额类型范围
              </Button>
            </Space>
          )}
        </Form.List>
        <Typography.Title level={5} style={{ marginTop: 24 }}>
          招生渠道实体范围
        </Typography.Title>
        <p>
          可按学校限制角色可查看和维护的招生渠道；客户目录、客户关联渠道和渠道联系人访问会同时受此范围限制。未配置时沿用原学校范围。
        </p>
        <Form.List name="channelEntityScopes">
          {(fields, { add, remove }) => (
            <Space orientation="vertical" style={{ width: "100%" }}>
              {fields.map((field) => {
                const scope = watchedChannelEntityScopes[field.name];
                const options = channelEntityOptionsForSchool(scope?.schoolId);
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
                      label="招生渠道范围学校"
                      rules={[{ required: true, message: "请选择学校" }]}
                    >
                      <Select
                        aria-label="招生渠道范围学校"
                        showSearch={{
                          filterOption: false,
                          onSearch: setDirectorySearch,
                        }}
                        options={schoolOptions}
                        loading={schools.isFetching}
                        onChange={() => {
                          form.setFieldValue(
                            [
                              "channelEntityScopes",
                              field.name,
                              "readChannelIds",
                            ],
                            [],
                          );
                          form.setFieldValue(
                            [
                              "channelEntityScopes",
                              field.name,
                              "maintainChannelIds",
                            ],
                            [],
                          );
                        }}
                      />
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "readMode"]}
                      label="可查看渠道范围"
                      rules={[{ required: true, message: "请选择查看范围" }]}
                    >
                      <Select
                        aria-label="招生渠道查看范围模式"
                        options={channelEntityModes}
                        onChange={() =>
                          form.setFieldValue(
                            [
                              "channelEntityScopes",
                              field.name,
                              "readChannelIds",
                            ],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    {scope?.readMode === "SELECTED" ? (
                      <Form.Item
                        name={[field.name, "readChannelIds"]}
                        label="可查看招生渠道"
                      >
                        <Select
                          aria-label="可查看招生渠道"
                          mode="multiple"
                          options={options}
                          loading={channelEntityOptions.isFetching}
                          placeholder="留空表示无可查看渠道"
                        />
                      </Form.Item>
                    ) : null}
                    <Form.Item
                      name={[field.name, "maintainMode"]}
                      label="可维护渠道范围"
                      rules={[{ required: true, message: "请选择维护范围" }]}
                    >
                      <Select
                        aria-label="招生渠道维护范围模式"
                        options={channelEntityModes}
                        onChange={() =>
                          form.setFieldValue(
                            [
                              "channelEntityScopes",
                              field.name,
                              "maintainChannelIds",
                            ],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    {scope?.maintainMode === "SELECTED" ? (
                      <Form.Item
                        name={[field.name, "maintainChannelIds"]}
                        label="可维护招生渠道"
                      >
                        <Select
                          aria-label="可维护招生渠道"
                          mode="multiple"
                          options={options}
                          loading={channelEntityOptions.isFetching}
                          placeholder="留空表示无可维护渠道"
                        />
                      </Form.Item>
                    ) : null}
                    <Button onClick={() => remove(field.name)}>
                      移除渠道范围
                    </Button>
                  </div>
                );
              })}
              <Button
                onClick={() =>
                  add({
                    schoolId: undefined,
                    readMode: "SELECTED",
                    readChannelIds: [],
                    maintainMode: "SELECTED",
                    maintainChannelIds: [],
                  })
                }
              >
                添加招生渠道范围
              </Button>
            </Space>
          )}
        </Form.List>
        <Typography.Title level={5} style={{ marginTop: 24 }}>
          角色本人及团队数据范围
        </Typography.Title>
        <p>
          客户和学员按本人及明确关联成员限制。成员列表可留空以仅访问本人档案；未配置的角色继续沿用原学校范围，已配置范围不包含未分配负责人的档案。学校授权仍是外层限制。
        </p>
        {schools.error ||
        memberAccounts.error ||
        selectedSchools.error ||
        selectedMembers.error ||
        campusOptions.error ||
        departmentOptions.error ||
        customerSourceOptions.error ? (
          <Alert title="无法读取账号、学校、组织或业务资源选项" type="error" />
        ) : null}
        {channelEntityOptions.error ? (
          <Alert title="无法读取招生渠道选项" type="error" />
        ) : null}
        <Form.List name="teamScopes">
          {(fields, { add, remove }) => (
            <Space orientation="vertical" style={{ width: "100%" }}>
              {fields.map((field) => (
                <div
                  key={field.key}
                  style={{
                    border: "1px solid #d9d9d9",
                    padding: 12,
                    borderRadius: 6,
                  }}
                >
                  <Form.Item
                    name={[field.name, "resourceKind"]}
                    label="资源"
                    rules={[{ required: true, message: "请选择资源" }]}
                  >
                    <Select aria-label="团队范围资源" options={teamResources} />
                  </Form.Item>
                  <Form.Item
                    name={[field.name, "schoolId"]}
                    label="学校"
                    rules={[{ required: true, message: "请选择学校" }]}
                  >
                    <Select
                      aria-label="团队范围学校"
                      showSearch={{
                        filterOption: false,
                        onSearch: setDirectorySearch,
                      }}
                      options={schoolOptions}
                      loading={schools.isFetching}
                    />
                  </Form.Item>
                  <Form.Item
                    name={[field.name, "readAccountIds"]}
                    label="额外可查看成员（留空仅本人）"
                  >
                    <Select
                      aria-label="额外可查看成员（留空仅本人）"
                      mode="multiple"
                      showSearch={{
                        filterOption: false,
                        onSearch: setDirectorySearch,
                      }}
                      options={memberOptions}
                      loading={memberAccounts.isFetching}
                      placeholder="搜索并选择额外成员，可留空"
                    />
                  </Form.Item>
                  <Form.Item
                    name={[field.name, "maintainAccountIds"]}
                    label="额外可维护成员（留空仅本人）"
                  >
                    <Select
                      aria-label="额外可维护成员（留空仅本人）"
                      mode="multiple"
                      showSearch={{
                        filterOption: false,
                        onSearch: setDirectorySearch,
                      }}
                      options={memberOptions}
                      loading={memberAccounts.isFetching}
                      placeholder="搜索并选择额外成员，可留空"
                    />
                  </Form.Item>
                  <Button onClick={() => remove(field.name)}>
                    移除团队范围
                  </Button>
                </div>
              ))}
              <Button
                onClick={() =>
                  add({
                    resourceKind: "CUSTOMER",
                    schoolId: undefined,
                    readAccountIds: [],
                    maintainAccountIds: [],
                  })
                }
              >
                添加客户或学员团队范围
              </Button>
            </Space>
          )}
        </Form.List>
        <Typography.Title level={5} style={{ marginTop: 24 }}>
          学员、员工与教室校区范围
        </Typography.Title>
        <p>
          可分别限制学员档案、员工或教室的查看和维护校区。指定校区为空表示无权访问任何校区；快照模式只包含配置时已有的校区，动态模式包含以后新增的校区。配置校区范围后，未分配校区的记录不在范围内；未配置的资源继续沿用原学校范围。
        </p>
        {campusOptions.error ? (
          <Alert title="无法读取可管理学校的校区选项" type="error" />
        ) : null}
        <Form.List name="campusScopes">
          {(fields, { add, remove }) => (
            <Space orientation="vertical" style={{ width: "100%" }}>
              {fields.map((field) => {
                const scope = watchedCampusScopes[field.name];
                const options = campusOptionsForSchool(scope?.schoolId);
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
                      name={[field.name, "resourceKind"]}
                      label="范围资源"
                      rules={[{ required: true, message: "请选择资源" }]}
                    >
                      <Select
                        aria-label="校区范围资源"
                        options={[
                          { value: "STUDENT", label: "学员档案" },
                          { value: "EMPLOYEE", label: "员工" },
                          { value: "ROOM", label: "教室" },
                        ]}
                        onChange={() => {
                          form.setFieldValue(
                            ["campusScopes", field.name, "readCampusIds"],
                            [],
                          );
                          form.setFieldValue(
                            ["campusScopes", field.name, "maintainCampusIds"],
                            [],
                          );
                        }}
                      />
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "schoolId"]}
                      label="校区范围学校"
                      rules={[{ required: true, message: "请选择学校" }]}
                    >
                      <Select
                        aria-label="校区范围学校"
                        showSearch={{
                          filterOption: false,
                          onSearch: setDirectorySearch,
                        }}
                        options={schoolOptions}
                        loading={schools.isFetching}
                        onChange={() => {
                          form.setFieldValue(
                            ["campusScopes", field.name, "readCampusIds"],
                            [],
                          );
                          form.setFieldValue(
                            ["campusScopes", field.name, "maintainCampusIds"],
                            [],
                          );
                        }}
                      />
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "readMode"]}
                      label="可查看校区范围"
                      rules={[{ required: true, message: "请选择查看范围" }]}
                    >
                      <Select
                        aria-label="可查看校区范围模式"
                        options={campusModes}
                        onChange={() =>
                          form.setFieldValue(
                            ["campusScopes", field.name, "readCampusIds"],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    <Form.Item noStyle shouldUpdate>
                      {({ getFieldValue }) => {
                        const mode = getFieldValue([
                          "campusScopes",
                          field.name,
                          "readMode",
                        ]);
                        return (
                          <>
                            <Form.Item
                              hidden={mode !== "SELECTED"}
                              name={[field.name, "readCampusIds"]}
                              label="可查看校区"
                            >
                              <Select
                                aria-label="可查看校区"
                                mode="multiple"
                                options={options}
                                loading={campusOptions.isFetching}
                                placeholder="选择可查看校区；留空表示无校区数据"
                              />
                            </Form.Item>
                            {mode === "ALL_CURRENT" ? (
                              <Typography.Text type="secondary">
                                保存时记录当前全部校区，之后新增校区不自动加入。
                              </Typography.Text>
                            ) : null}
                            {mode === "ALL_CURRENT_AND_FUTURE" ? (
                              <Typography.Text type="secondary">
                                可查看本校当前及以后新增的全部校区。
                              </Typography.Text>
                            ) : null}
                          </>
                        );
                      }}
                    </Form.Item>
                    <Form.Item
                      name={[field.name, "maintainMode"]}
                      label="可维护校区范围"
                      rules={[{ required: true, message: "请选择维护范围" }]}
                    >
                      <Select
                        aria-label="可维护校区范围模式"
                        options={campusModes}
                        onChange={() =>
                          form.setFieldValue(
                            ["campusScopes", field.name, "maintainCampusIds"],
                            [],
                          )
                        }
                      />
                    </Form.Item>
                    <Form.Item noStyle shouldUpdate>
                      {({ getFieldValue }) => {
                        const mode = getFieldValue([
                          "campusScopes",
                          field.name,
                          "maintainMode",
                        ]);
                        return (
                          <>
                            <Form.Item
                              hidden={mode !== "SELECTED"}
                              name={[field.name, "maintainCampusIds"]}
                              label="可维护校区"
                            >
                              <Select
                                aria-label="可维护校区"
                                mode="multiple"
                                options={options}
                                loading={campusOptions.isFetching}
                                placeholder="选择可维护校区；留空表示无校区数据"
                              />
                            </Form.Item>
                            {mode === "ALL_CURRENT" ? (
                              <Typography.Text type="secondary">
                                保存时记录当前全部校区，之后新增校区不自动加入。
                              </Typography.Text>
                            ) : null}
                            {mode === "ALL_CURRENT_AND_FUTURE" ? (
                              <Typography.Text type="secondary">
                                可维护本校当前及以后新增的全部校区。
                              </Typography.Text>
                            ) : null}
                          </>
                        );
                      }}
                    </Form.Item>
                    <Button onClick={() => remove(field.name)}>
                      移除校区范围
                    </Button>
                  </div>
                );
              })}
              <Button
                onClick={() =>
                  add({
                    resourceKind: "STUDENT",
                    schoolId: undefined,
                    readMode: "ALL_CURRENT",
                    readCampusIds: [],
                    maintainMode: "ALL_CURRENT",
                    maintainCampusIds: [],
                  })
                }
              >
                添加校区范围
              </Button>
            </Space>
          )}
        </Form.List>
        <Form.Item style={{ marginTop: 24 }}>
          {selected ? (
            <Button
              disabled={busy || blocked}
              onClick={() => void previewChange()}
              style={{ marginRight: 8 }}
            >
              预览影响
            </Button>
          ) : null}
          <Button type="primary" htmlType="submit" loading={busy}>
            {selected ? "保存角色模板" : "创建角色模板"}
          </Button>
        </Form.Item>
      </Form>
      {uncertain && !selected ? (
        <Button
          disabled={busy}
          onClick={() => void save(form.getFieldsValue())}
        >
          重试相同创建
        </Button>
      ) : null}
    </>
  );
}

/**
 * 从预设模板生成角色。
 *
 * <p>模板只提供初始动作：选模板 → 生成 → 再编辑。生成成功后由父组件切换到普通编辑表单；
 * 不在这里维护动作集合，避免前端出现第二份岗位清单。
 */
export function StartingRoleCreator({
  catalog,
  onBusy,
  onGenerated,
  onCancel,
}: {
  catalog: PermissionAction[];
  onBusy: (busy: boolean) => void;
  onGenerated: (role: Template) => void;
  onCancel: () => void;
}) {
  const [templateCode, setTemplateCode] = useState<string>();
  const [name, setName] = useState("");
  const [code, setCode] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [requestId, setRequestId] = useState(() => newRequestId());
  const inFlight = useRef(false);
  const templates = useQuery({
    queryKey: ["role-starting-templates"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/authorization/role-templates/starting",
        { signal },
      );
      if (!response.ok || !data) throw new Error("无法读取预设角色模板");
      return data;
    },
  });
  const selected = templates.data?.find((item) => item.code === templateCode);
  const index = actionIndex(catalog);
  const groups = selected
    ? groupActions(
        (selected.actions ?? [])
          .map((action) => index.get(action))
          .filter((action): action is PermissionAction => !!action),
      )
    : [];
  const unknown = (selected?.actions ?? []).filter(
    (action) => !index.has(action),
  );

  function choose(item: StartingTemplate) {
    setTemplateCode(item.code);
    setName(item.name ?? "");
    setCode((item.code ?? "").toUpperCase());
    setError("");
    setUncertain(false);
    setRequestId(newRequestId());
  }

  /** 参数变化后换请求身份；结果未确认时保持不变，便于原参数重试。 */
  function edited() {
    if (!uncertain) setRequestId(newRequestId());
    setError("");
  }

  async function generate() {
    if (inFlight.current || busy) return;
    if (!selected) {
      setError("请先选择一个模板");
      return;
    }
    const cleanName = name.trim();
    const cleanCode = code.trim().toUpperCase();
    if (!cleanName) {
      setError("请填写角色名称");
      return;
    }
    if (!/^[A-Z][A-Z0-9_]{2,79}$/.test(cleanCode)) {
      setError("角色代码需为 3 到 80 位大写字母、数字或下划线，字母开头");
      return;
    }
    inFlight.current = true;
    setBusy(true);
    onBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await api.POST(
        "/api/authorization/role-templates/from-template",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            templateCode: selected.code,
            name: cleanName,
            code: cleanCode,
          },
        },
      );
      if (!result.response.ok) {
        const status = result.response.status;
        const problem = result.error as { code?: string } | undefined;
        if (status >= 500) {
          setUncertain(true);
          setError("生成结果尚未确认；请用相同参数重试。");
          return;
        }
        setError(
          problem?.code === "ROLE_CODE_EXISTS"
            ? "角色代码已存在，请修改代码，或检索并打开已有角色；系统不会覆盖。"
            : problem?.code === "ROLE_REQUEST_MISMATCH"
              ? "创建请求已用于其他参数，请重新选择模板后再试。"
              : status === 403
                ? "没有维护权限或影响账号已超出管理范围。"
                : status === 400
                  ? "模板或输入无效，请核对后重试。"
                  : "生成失败，请重试。",
        );
        return;
      }
      if (!result.data) {
        setUncertain(true);
        setError("生成结果尚未确认；请用相同参数重试。");
        return;
      }
      setUncertain(false);
      onGenerated(result.data);
    } catch {
      setUncertain(true);
      setError("生成结果尚未确认；请用相同参数重试。");
    } finally {
      inFlight.current = false;
      setBusy(false);
      onBusy(false);
    }
  }

  return (
    <div>
      <Alert
        type="info"
        showIcon
        title="使用方式：① 选一个预设模板 → ② 生成角色 → ③ 再按需要增删动作。"
        description="模板只决定初始动作，生成后就是普通角色；不会自动分配给账号，也不会随后续模板调整自动变化。机构负责人不需要选模板，直接使用平台开通的租户管理员。"
      />
      {templates.error ? (
        <Alert type="error" showIcon title={templates.error.message} />
      ) : null}
      <Typography.Title level={5} style={{ marginTop: 16 }}>
        选择预设模板
      </Typography.Title>
      {templates.isPending ? (
        <p role="status">正在读取预设模板…</p>
      ) : (
        <Radio.Group
          value={templateCode}
          disabled={busy || uncertain}
          onChange={(event) => {
            const item = templates.data?.find(
              (entry) => entry.code === event.target.value,
            );
            if (item) choose(item);
          }}
        >
          <Space orientation="vertical">
            {(templates.data ?? []).map((item) => (
              <Radio key={item.code} value={item.code}>
                {item.name}（{item.code}）· {item.actionCount} 个动作
              </Radio>
            ))}
          </Space>
        </Radio.Group>
      )}
      {selected ? (
        <div
          style={{
            border: "1px solid #e8e8e8",
            borderRadius: 8,
            padding: 12,
            marginTop: 12,
          }}
        >
          <Typography.Text strong>{selected.name}</Typography.Text>{" "}
          <Typography.Text type="secondary">{selected.purpose}</Typography.Text>
          {groups.map((group) => (
            <p key={group.group} style={{ margin: "6px 0" }}>
              <Typography.Text strong>{group.group}</Typography.Text>：
              {group.actions
                .map((action) => action.label ?? action.code)
                .join("、")}
            </p>
          ))}
          {unknown.length > 0 ? <p>未登记动作：{unknown.join("、")}</p> : null}
          <Typography.Text type="secondary">
            数据范围仍需生成后按学校分配。
          </Typography.Text>
        </div>
      ) : (
        <p style={{ marginTop: 12 }}>先选择一个模板。</p>
      )}
      <div style={{ marginTop: 16 }}>
        <label htmlFor="starting-role-name">角色名称</label>
        <Input
          id="starting-role-name"
          value={name}
          maxLength={100}
          disabled={busy || uncertain}
          onChange={(event) => {
            edited();
            setName(event.target.value);
          }}
        />
        <label
          htmlFor="starting-role-code"
          style={{ display: "block", marginTop: 8 }}
        >
          角色代码
        </label>
        <Input
          id="starting-role-code"
          value={code}
          maxLength={80}
          disabled={busy || uncertain}
          onChange={(event) => {
            edited();
            setCode(event.target.value.toUpperCase());
          }}
        />
      </div>
      {error ? (
        <Alert type="error" showIcon title={error} style={{ marginTop: 12 }} />
      ) : null}
      <Space wrap style={{ marginTop: 16 }}>
        <Button
          type="primary"
          loading={busy}
          disabled={!selected || uncertain}
          onClick={() => void generate()}
        >
          按模板生成角色
        </Button>
        {uncertain ? (
          <Button disabled={busy} onClick={() => void generate()}>
            重试相同生成
          </Button>
        ) : null}
        <Button disabled={busy} onClick={onCancel}>
          取消
        </Button>
      </Space>
    </div>
  );
}
