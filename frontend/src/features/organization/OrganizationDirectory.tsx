import { useEffect, useMemo, useState } from "react";
import type { ReactNode } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Descriptions,
  Input,
  Select,
  Space,
  Table,
  Tabs,
  Tree,
} from "antd";
import type { components } from "../../shared/generated/api";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StateBlock,
  StatusTag,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import {
  CampusDistanceEditor,
  CampusDistanceMatrixModal,
} from "./CampusDistances";
import {
  CampusGroupAssign,
  CampusGroupManager,
  type CampusGroupMemberInput,
  type CampusGroupView,
} from "./CampusGroups";
import { DepartmentManager } from "./DepartmentManager";
import { OnboardingGuide } from "./OnboardingGuide";
import { OrganizationEditor } from "./OrganizationEditor";
import { ResourceWorkspace } from "./ResourceWorkspace";
import { SchoolCreator } from "./SchoolCreator";
import { SchoolEditor } from "./SchoolEditor";
import styles from "./OrganizationPage.module.css";

type Unit = components["schemas"]["OrganizationUnit"];
// 生成契约尚未包含部门 parentId 时也能先通过本地收窄；真实 OpenAPI 导出后由生成器替换。
type DepartmentUnit = Unit & { parentId?: string | null };
// 校区档案里的联系电话与负责人员工姓名是本地分支按旧库补齐的字段，生成契约还没跟上；
// 同样先本地收窄，等 api.ts 重新生成后自动收敛，不改共享生成文件。
type CampusUnit = Unit & {
  contactPhone?: string;
  managerEmployeeName?: string;
};

/** 与 OrganizationEditor 的合同模板清单保持一致：旧系统内置 9 种，不由客户维护。 */
const CONTRACT_TEMPLATES: Record<string, string> = {
  "1": "1 一对一全款",
  "2": "2 一对一定金",
  "3": "3 作业班",
  "4": "4 班课",
  "5": "5 市场活动产品",
  "6": "6 备用合同",
  "7": "7 AI 英语合同",
  "8": "8 校区合同模板（大连）",
  "9": "9 校区合同模板（苏州）",
};

/** 空值统一显示破折号，避免档案面板出现空白格。 */
function filled(value: string | null | undefined) {
  const text = value?.trim();
  return text ? text : "—";
}

/** 证照有效期在旧库里是起止两个字段，展示时合成一段。 */
function validRange(from: string | undefined, to: string | undefined) {
  const start = filled(from);
  const end = filled(to);
  if (start === "—" && end === "—") return "—";
  return start + " 至 " + end;
}

/** 经纬度成对出现；只填一半时按原样显示，提示资料还没补全。 */
function coordinates(
  longitude: string | undefined,
  latitude: string | undefined,
) {
  const lon = filled(longitude);
  const lat = filled(latitude);
  if (lon === "—" && lat === "—") return "—";
  return lon + " / " + lat;
}

/**
 * 校区档案明细。
 *
 * <p>本地分支按旧系统校区编辑框补齐了证照、联系方式、合同模板等字段；
 * 常用项放在目录表的列里，其余在这里一次看全。修改入口仍是操作列的编辑弹窗，
 * 这里只读，避免同一份资料出现两套保存路径。
 */
function CampusProfile({ campus }: { campus: CampusUnit }) {
  return (
    <Descriptions column={{ xs: 1, sm: 2, lg: 3 }} size="small" bordered>
      <Descriptions.Item label="校区编号">
        {filled(campus.code)}
      </Descriptions.Item>
      <Descriptions.Item label="负责人员工">
        {filled(campus.managerEmployeeName)}
      </Descriptions.Item>
      <Descriptions.Item label="合同模板">
        {campus.contractTemplateType
          ? (CONTRACT_TEMPLATES[campus.contractTemplateType] ??
            "未登记模板 " + campus.contractTemplateType)
          : "—"}
      </Descriptions.Item>
      <Descriptions.Item label="纳税人主体">
        {filled(campus.taxpayerName)}
      </Descriptions.Item>
      <Descriptions.Item label="办学许可证号">
        {filled(campus.schoolLicenseNumber)}
      </Descriptions.Item>
      <Descriptions.Item label="办学许可有效期">
        {validRange(campus.schoolLicenseValidFrom, campus.schoolLicenseValidTo)}
      </Descriptions.Item>
      <Descriptions.Item label="审批机关">
        {filled(campus.approvalAuthority)}
      </Descriptions.Item>
      <Descriptions.Item label="登记机关">
        {filled(campus.registrationAuthority)}
      </Descriptions.Item>
      <Descriptions.Item label="统一社会信用代码">
        {filled(campus.unifiedSocialCreditCode)}
      </Descriptions.Item>
      <Descriptions.Item label="营业执照有效期">
        {validRange(
          campus.businessLicenseValidFrom,
          campus.businessLicenseValidTo,
        )}
      </Descriptions.Item>
      <Descriptions.Item label="ICP 备案号">
        {filled(campus.icpRecordNumber)}
      </Descriptions.Item>
      <Descriptions.Item label="营业时间">
        {filled(campus.businessHours)}
      </Descriptions.Item>
      <Descriptions.Item label="电话">{filled(campus.phone)}</Descriptions.Item>
      <Descriptions.Item label="联系电话">
        {filled(campus.contactPhone)}
      </Descriptions.Item>
      <Descriptions.Item label="传真">{filled(campus.fax)}</Descriptions.Item>
      <Descriptions.Item label="邮编">
        {filled(campus.postalCode)}
      </Descriptions.Item>
      <Descriptions.Item label="区/县">
        {filled(campus.district)}
      </Descriptions.Item>
      <Descriptions.Item label="展示色">
        {campus.displayColor ? (
          <Space size={6}>
            <span
              style={{
                display: "inline-block",
                width: 12,
                height: 12,
                borderRadius: 3,
                background: campus.displayColor,
                border: "1px solid rgba(0, 0, 0, 0.15)",
              }}
            />
            <span>{campus.displayColor}</span>
          </Space>
        ) : (
          "—"
        )}
      </Descriptions.Item>
      <Descriptions.Item label="虚拟校区">
        {campus.isVirtual ? "是" : "否"}
      </Descriptions.Item>
      <Descriptions.Item label="经纬度">
        {coordinates(campus.longitude, campus.latitude)}
      </Descriptions.Item>
      <Descriptions.Item label="乘车路线">
        {filled(campus.busRoutes)}
      </Descriptions.Item>
    </Descriptions>
  );
}
type TreeItem = { key: string; title: ReactNode; children?: TreeItem[] };
type Overview = components["schemas"]["OrganizationOverview"];
// 生成器把 record 字段一律标成可选；后端实际全给，这里收窄一次。
type DirectoryHit = Required<components["schemas"]["DirectoryHit"]>;
type DirectoryResult = components["schemas"]["OrganizationDirectory"];
type BatchResult = components["schemas"]["BatchResult"];
type BatchRequest = components["schemas"]["BatchRequest"];
// 生成契约尚未包含 A05 分组筛选字段；后端 BatchRequest 已扩展，真实 OpenAPI 导出后由生成器替换。
type BatchRequestWithGroup = BatchRequest & {
  campusGroupId?: string;
  ungrouped?: boolean;
};
type CampusFilter = "ALL" | "ACTIVE" | "INACTIVE";

type KindFilter = "ALL" | "SCHOOL" | "CAMPUS" | "DEPARTMENT";
// DELETED 不是启停状态，而是回收站视图：目录搜索不参与该视图，改用已删除学校列表。
type ActiveFilter = "ALL" | "ACTIVE" | "INACTIVE" | "DELETED";

/** 回收站条目；契约尚未生成，按服务端字段本地收窄。 */
type DeletedSchool = {
  id: string;
  name: string;
  code?: string | null;
  deleteReason?: string | null;
  deletedAt: string;
  version: number;
};

/**
 * 学校节点：校区与部门都直属学校，人员计数 -1 表示当前账号没有该类资源的查看范围。
 * 生成的 schema 把 record 字段一律标成可选，后端实际全给，这里收窄一次。
 */
type School = {
  id: string;
  name: string;
  active: boolean;
  version: number;
  campuses: Unit[];
  departments: Unit[];
  employees: number;
  teachers: number;
  rooms: number;
  code?: string;
  shortName?: string;
  campusGroups?: CampusGroupView[];
};

/** 右侧分页：学校页的三个 tab。 */
type TabKey = "CAMPUS" | "DEPARTMENT" | "PERSON";

/** 树节点能定位到一所学校：学校、分组（校区/部门）与具体校区或部门。 */
function locate(key: string, schools: School[]) {
  const [type, ...rest] = key.split(":");
  if (type === "GROUP") return { schoolId: rest[0], tab: rest[1] as TabKey };
  if (type === "SCHOOL") return { schoolId: rest[0], tab: undefined };
  const id = rest[0];
  for (const school of schools) {
    if (type === "CAMPUS" && school.campuses.some((unit) => unit.id === id))
      return { schoolId: school.id, tab: "CAMPUS" as TabKey };
    if (
      type === "DEPARTMENT" &&
      school.departments.some((unit) => unit.id === id)
    )
      return { schoolId: school.id, tab: "DEPARTMENT" as TabKey };
  }
  return { schoolId: undefined, tab: undefined };
}

/** 学校节点下的计数；-1 表示当前账号没有该类资源的查看范围。 */
function counts(school: School) {
  const parts = [
    `校区 ${school.campuses.length}`,
    `部门 ${school.departments.length}`,
  ];
  if ((school.employees ?? -1) >= 0) parts.push(`员工 ${school.employees}`);
  if ((school.teachers ?? -1) >= 0) parts.push(`教师 ${school.teachers}`);
  if ((school.rooms ?? -1) >= 0) parts.push(`教室 ${school.rooms}`);
  return parts.join(" · ");
}

function kindLabel(kind: string) {
  if (kind === "SCHOOL") return "学校";
  if (kind === "CAMPUS") return "校区";
  if (kind === "DEPARTMENT") return "部门";
  return kind;
}

/** 部门树标题：编码和停用状态只作辅助，不替代名称。 */
function departmentTitle(unit: DepartmentUnit) {
  return (
    <span>
      {unit.name}
      {unit.code ? <span className={styles.treeMeta}>{unit.code}</span> : null}
      {unit.active === false ? (
        <span className={styles.treeMeta}>已停用</span>
      ) : null}
    </span>
  );
}

/**
 * 把学校下的部门平铺列表整理成同校上下级树。
 *
 * <p>父级缺失或历史环中的节点不会被静默丢掉：无法从学校根到达的节点统一放在“层级异常/未挂接部门”下，
 * 提示迁移或历史数据需要核对，而不是假装是一棵完整树。
 */
function departmentTreeNodes(units: DepartmentUnit[]): TreeItem[] {
  const ids = new Set(units.map((unit) => unit.id).filter(Boolean) as string[]);
  const children = new Map<string | null, DepartmentUnit[]>();
  for (const unit of units) {
    if (!unit.id) continue;
    const parent =
      unit.parentId && unit.parentId !== unit.id && ids.has(unit.parentId)
        ? unit.parentId
        : null;
    const list = children.get(parent) ?? [];
    list.push(unit);
    children.set(parent, list);
  }
  const seen = new Set<string>();
  const build = (parent: string | null): TreeItem[] =>
    (children.get(parent) ?? [])
      .sort(
        (a, b) =>
          (a.name ?? "").localeCompare(b.name ?? "") ||
          (a.id ?? "").localeCompare(b.id ?? ""),
      )
      .map((unit) => {
        const id = unit.id!;
        if (seen.has(id))
          return { key: `DEPARTMENT:${id}`, title: departmentTitle(unit) };
        seen.add(id);
        const nested = build(id);
        return {
          key: `DEPARTMENT:${id}`,
          title: departmentTitle(unit),
          ...(nested.length ? { children: nested } : {}),
        };
      });
  const roots = build(null);
  const leftovers = units.filter((unit) => unit.id && !seen.has(unit.id));
  if (leftovers.length) {
    roots.push({
      key: "DEPARTMENT:__ORPHAN__",
      title: "层级异常或未挂接部门",
      children: leftovers.map((unit) => ({
        key: `DEPARTMENT:${unit.id}`,
        title: departmentTitle(unit),
      })),
    });
  }
  return roots;
}

/**
 * 组织目录：左侧是“在哪”，右侧是“这所学校里有什么”。
 *
 * 学校是根，校区与部门并列直属学校；把不同种类的对象摆在同一张表里会让人读不出层级，
 * 所以这里用树表达归属、用学校页表达内容，条目不再平铺。
 *
 * 零学校时不再显示空目录，而是给出“先建一所学校”的三步引导；
 * 引导是否出现由可读学校为空这一事实决定，不额外存“已引导”标记。
 */
export function OrganizationDirectory() {
  const { session, permissions, permissionsLoading, onUnauthorized, reload } =
    useSession();
  // 引导可以跳过，但跳过只在本次访问有效：不落库、不记住，刷新后仍按事实判定。
  const [guideSkipped, setGuideSkipped] = useState(false);
  const [chosen, setChosen] = useState<{ key: string; tab: TabKey } | null>(
    null,
  );
  const [expanded, setExpanded] = useState<string[]>([]);
  // 搜索输入与真正提交给服务端的条件分开：输入过程中不按每个按键发起查询。
  const [searchInput, setSearchInput] = useState("");
  const [search, setSearch] = useState("");
  const [schoolFilter, setSchoolFilter] = useState<string>();
  const [kindFilter, setKindFilter] = useState<KindFilter>("ALL");
  const [activeFilter, setActiveFilter] = useState<ActiveFilter>("ALL");
  const [resultPage, setResultPage] = useState(0);
  const [restoreBusy, setRestoreBusy] = useState<string>();
  const [matrixOpen, setMatrixOpen] = useState(false);
  // 校区页自己的筛选与批量选择；与上面的全目录检索分开，避免把“当前筛选”误解成别的范围。
  const [campusSearch, setCampusSearch] = useState("");
  const [campusFilter, setCampusFilter] = useState<CampusFilter>("ALL");
  const [campusGroupFilter, setCampusGroupFilter] = useState("ALL");
  const [assignOpen, setAssignOpen] = useState(false);
  const [selectedCampusKeys, setSelectedCampusKeys] = useState<string[]>([]);
  const [lastBatch, setLastBatch] = useState<{
    request: BatchRequestWithGroup;
    result: BatchResult;
  } | null>(null);
  const { message, modal } = AntApp.useApp();
  const queryClient = useQueryClient();
  const hasCriteria =
    search.trim().length > 0 ||
    !!schoolFilter ||
    kindFilter !== "ALL" ||
    activeFilter !== "ALL";
  // 已删除学校不在目录与下拉里，单独走回收站查询；两者互斥，避免同一屏出现两份学校列表。
  const deletedView = activeFilter === "DELETED";
  const canRead = !!permissions?.canReadOrganizations;
  // 删除、恢复与回收站都要求可管理授权（服务端再叠加“覆盖全部学校”判定）。
  const canManageProfile = !!permissions?.canManageAuthorizations;
  const needsOnboarding =
    canRead &&
    (permissions?.readableSchoolIds?.length ?? 0) === 0 &&
    (!!permissions?.canMaintainOrganizations ||
      !!permissions?.canManageAuthorizations);
  const showGuide = needsOnboarding && !guideSkipped;

  const overview = useQuery({
    queryKey: ["organization-overview", session.accountId, session.tenantId],
    enabled: canRead && !showGuide,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/organization/overview", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok)
        throw new Error(
          response.status === 403
            ? "缺少组织查看权限，请联系机构管理员开通"
            : "无法读取组织目录，请稍后重试",
        );
      return data as Overview;
    },
  });

  // 搜索与筛选同样走服务端：总数和条目都只在当前账号的可读学校内计算。
  const directory = useQuery({
    queryKey: [
      "organization-directory",
      session.accountId,
      session.tenantId,
      search,
      schoolFilter,
      kindFilter,
      activeFilter,
      resultPage,
    ],
    enabled: canRead && !showGuide && hasCriteria && !deletedView,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/directory/search",
        {
          signal,
          params: {
            query: {
              search: search.trim(),
              schoolId: schoolFilter,
              kind: kindFilter === "ALL" ? undefined : kindFilter,
              active:
                activeFilter === "ACTIVE"
                  ? true
                  : activeFilter === "INACTIVE"
                    ? false
                    : undefined,
              page: resultPage,
              size: 20,
            },
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok)
        throw new Error(
          response.status === 403
            ? "没有查看该组织结果的权限，请联系机构管理员"
            : "无法搜索组织，请稍后重试",
        );
      return data as DirectoryResult;
    },
  });

  // 回收站只对机构管理员开放：服务端同样要求覆盖全部学校，这里只决定是否发起查询。
  const deletedSchools = useQuery({
    queryKey: [
      "organization-deleted-schools",
      session.accountId,
      session.tenantId,
    ],
    enabled: canRead && !showGuide && deletedView && canManageProfile,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async () => {
      const response = await fetch("/api/organization/schools/deleted", {
        credentials: "same-origin",
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok)
        throw new Error(
          response.status === 403
            ? "只有机构管理员可以查看已删除学校"
            : "无法读取回收站，请稍后重试",
        );
      const data = (await response.json()) as { items?: DeletedSchool[] };
      return data.items ?? [];
    },
  });

  /**
   * 建校成功后同时刷新权限快照和目录缓存。
   *
   * <p>建校会向创建者铺开新学校的动作集合；只刷新目录会让侧栏和按钮继续使用旧权限，
   * 只刷新权限则左树仍可能是建校前的空列表。两处一起失效，等权限落地后目录查询自动重取。
   */
  const refreshAfterProvision = () => {
    reload();
    void queryClient.invalidateQueries({
      queryKey: ["organization-overview"],
    });
    void queryClient.invalidateQueries({
      queryKey: ["organization-directory"],
    });
  };

  const clearFilters = () => {
    setSearchInput("");
    setSearch("");
    setSchoolFilter(undefined);
    setKindFilter("ALL");
    setActiveFilter("ALL");
    setResultPage(0);
  };

  const schools = (overview.data?.schools ?? []) as School[];
  const treeData = useMemo(
    () =>
      schools.map((school) => ({
        key: `SCHOOL:${school.id}`,
        title: (
          <span>
            {school.name}
            {school.code ? (
              <span className={styles.treeMeta}> {school.code}</span>
            ) : null}
            <span className={styles.treeMeta}>{counts(school)}</span>
          </span>
        ),
        children: [
          {
            key: `GROUP:${school.id}:CAMPUS`,
            title: `校区 ${school.campuses.length}`,
            children: school.campuses.map((unit) => ({
              key: `CAMPUS:${unit.id}`,
              title: unit.code ? `${unit.name}（${unit.code}）` : unit.name,
            })),
          },
          {
            key: `GROUP:${school.id}:DEPARTMENT`,
            title: `部门 ${school.departments.length}`,
            children: departmentTreeNodes(
              (school.departments ?? []) as DepartmentUnit[],
            ),
          },
        ],
      })),
    [schools],
  );
  useEffect(() => {
    if (!overview.data) return;
    setExpanded(
      (overview.data.schools ?? []).flatMap((school) => [
        `SCHOOL:${school.id}`,
        `GROUP:${school.id}:CAMPUS`,
        `GROUP:${school.id}:DEPARTMENT`,
      ]),
    );
  }, [overview.data]);

  if (permissionsLoading) {
    return (
      <Page>
        <PageHeader
          title="组织目录"
          description="正在确认当前账号的组织范围…"
        />
        <LoadingBlock />
      </Page>
    );
  }

  if (!canRead) {
    return (
      <Page>
        <PageHeader title="组织目录" />
        <Panel>
          <StateBlock
            title="没有查看组织目录的权限"
            hint="需要 ORGANIZATION_READ 权限；请联系机构管理员在“账号与权限”中开通，或确认当前学校范围。"
          />
        </Panel>
      </Page>
    );
  }

  if (showGuide) {
    return (
      <Page>
        <PageHeader
          title="先建一所学校"
          description="学校是校区、部门、员工、班级和报名的起点；建好后本页会显示完整的组织目录。"
        />
        <OnboardingGuide
          onSchoolCreated={refreshAfterProvision}
          onSkip={() => setGuideSkipped(true)}
        />
      </Page>
    );
  }

  // 刷新失败时 TanStack Query 仍保留上一份 data；这里整块回到错误态，
  // 不复用旧学校标题、计数、详情、筛选学校选项或左树，避免把过期组织显示成当前事实。
  if (overview.error) {
    return (
      <Page>
        <PageHeader
          title="组织目录"
          description="组织目录读取失败；恢复后可重试，成功前不展示上一次的学校与计数。"
        />
        <Panel>
          <StateBlock
            title="组织目录加载失败"
            hint={overview.error.message}
            action={
              <Button onClick={() => void overview.refetch()}>重试</Button>
            }
          />
        </Panel>
      </Page>
    );
  }

  const first = schools[0];
  const located = chosen
    ? locate(chosen.key, schools)
    : first
      ? { schoolId: first.id, tab: "CAMPUS" as TabKey }
      : null;
  const school = schools.find((item) => item.id === located?.schoolId);
  const campusGroups = (school?.campusGroups ?? []) as CampusGroupView[];
  const groupByCampus = new Map<string, CampusGroupView>();
  for (const group of campusGroups)
    for (const campusId of group.campusIds) groupByCampus.set(campusId, group);
  const tab: TabKey = chosen?.tab ?? "CAMPUS";
  const selectedKeys = chosen
    ? [chosen.key]
    : first
      ? [`SCHOOL:${first.id}`]
      : [];
  /**
   * 切换左侧定位点时处理校区页的跨学校状态。
   *
   * <p>分组筛选与勾选都属于当前学校：跨校后旧分组可能在新学校不存在，继续沿用会让
   * 新学校看起来没有校区，批量按钮也可能落进空范围。只有实际跨学校才清空；同校切换
   * tab 或定位到另一个校区/部门节点时保留，避免用户每次跳转都重新筛选。上一校的批量
   * 结果也一并清掉，切回原校时不会重新展示已离开学校的旧结果。
   */
  const selectLocation = (next: { key: string; tab: TabKey }) => {
    const nextSchoolId = locate(next.key, schools).schoolId;
    if (nextSchoolId && nextSchoolId !== located?.schoolId) {
      setCampusGroupFilter("ALL");
      setSelectedCampusKeys([]);
      setLastBatch(null);
    }
    setChosen(next);
  };

  const locateHit = (hit: DirectoryHit) => {
    const nextTab: TabKey = hit.kind === "DEPARTMENT" ? "DEPARTMENT" : "CAMPUS";
    selectLocation({ key: `${hit.kind}:${hit.id}`, tab: nextTab });
    setExpanded((current) => [
      ...new Set([
        ...current,
        `SCHOOL:${hit.schoolId}`,
        `GROUP:${hit.schoolId}:${nextTab}`,
      ]),
    ]);
  };

  // A05 分组与 A04 批量启停都沿用服务端的组织维护权限；学校档案仍走更严的授权管理权限。
  const canMaintainSchool =
    !!school && (permissions?.maintainableSchoolIds ?? []).includes(school.id);
  const schoolOptions = schools.map((item) => ({
    value: item.id,
    label: item.code ? `${item.name}（${item.code}）` : item.name,
  }));
  const refetch = () => {
    void overview.refetch();
    if (hasCriteria && !deletedView) void directory.refetch();
    if (deletedView) void deletedSchools.refetch();
  };
  /** 恢复已删除学校；成功后回收站与目录一起失效，学校立即回到左侧学校列表。 */
  async function restoreDeleted(target: DeletedSchool) {
    if (restoreBusy) return;
    setRestoreBusy(target.id);
    try {
      const token = await csrf();
      const response = await fetch(
        `/api/organization/schools/${target.id}/restore`,
        {
          method: "POST",
          credentials: "same-origin",
          headers: {
            "Content-Type": "application/json",
            [token.headerName!]: token.token!,
          },
          body: JSON.stringify({ expectedVersion: target.version }),
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        message.error(
          response.status === 409
            ? "学校已被修改，或同名编码已被占用，请刷新后重试。"
            : response.status === 403
              ? "当前权限不足。"
              : "恢复失败，请稍后重试。",
        );
        return;
      }
      message.success(`已恢复学校“${target.name}”`);
      await queryClient.invalidateQueries({
        queryKey: ["organization-overview"],
      });
      await deletedSchools.refetch();
    } catch {
      message.error("恢复结果尚未确认，请刷新后核对。");
    } finally {
      setRestoreBusy(undefined);
    }
  }
  const hits = (directory.data?.items ?? []) as DirectoryHit[];
  // 刷新失败时 data 还是上一次成功的结果；标题总数必须回到 0，不能继续显示旧 total。
  const directoryTotal = directory.error ? 0 : (directory.data?.total ?? 0);
  const campusRows = (school?.campuses ?? []).filter((unit) => {
    // 与服务端筛选同口径：名称或编码的字面子串，均不区分大小写，避免同数量但成员不同的范围。
    const keyword = campusSearch.trim().toLocaleLowerCase();
    if (
      keyword &&
      !(unit.name ?? "").toLocaleLowerCase().includes(keyword) &&
      !(unit.code ?? "").toLocaleLowerCase().includes(keyword)
    )
      return false;
    if (campusFilter === "ACTIVE" && unit.active === false) return false;
    if (campusFilter === "INACTIVE" && unit.active !== false) return false;
    const group = unit.id ? groupByCampus.get(unit.id) : undefined;
    if (campusGroupFilter === "NONE") return !group;
    if (campusGroupFilter !== "ALL") return group?.id === campusGroupFilter;
    return true;
  });
  async function runCampusBatch(request: BatchRequestWithGroup) {
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/organization/campuses/status/batch",
        {
          headers: { [token.headerName!]: token.token! },
          body: request,
        },
      );
      if (!response.ok || !data) {
        message.error(
          response.status === 409
            ? "当前筛选范围已变化或存在冲突，请刷新后重新确认。"
            : response.status === 403
              ? "当前权限不足，不能批量操作这些校区。"
              : "批量操作失败，请刷新后重试。",
        );
        return;
      }
      setLastBatch({ request, result: data });
      setSelectedCampusKeys([]);
      if ((data.failed ?? 0) > 0) {
        message.warning(
          `已处理 ${data.succeeded ?? 0} 个，${data.failed ?? 0} 个需处理后再试。`,
        );
      } else {
        message.success(`已处理 ${data.succeeded ?? 0} 个校区。`);
      }
      refetch();
    } catch {
      message.error("批量操作结果尚未确认，请刷新后核对。");
    }
  }
  function askCampusBatch(targetActive: boolean) {
    if (!school) return;
    const selected = new Set(selectedCampusKeys);
    const rows =
      selected.size > 0
        ? campusRows.filter((unit) => selected.has(unit.id!))
        : campusRows;
    if (rows.length === 0) {
      message.info("当前范围没有校区可操作。");
      return;
    }
    const mode = selected.size > 0 ? "SELECTED" : "FILTERED";
    const groupFilterActive =
      mode === "FILTERED" && campusGroupFilter !== "ALL";
    const groupLabel = !groupFilterActive
      ? ""
      : campusGroupFilter === "NONE"
        ? "、分组“未分组”"
        : `、分组“${campusGroups.find((group) => group.id === campusGroupFilter)?.name ?? "已选分组"}”`;
    const request: BatchRequestWithGroup = {
      requestId: newRequestId(),
      mode,
      // FILTERED 也带上确认框里显示的行，服务端据此核对成员集合；数量只用于变化检测。
      campusIds: rows.map((unit) => unit.id!),
      schoolId: school.id,
      search: mode === "FILTERED" ? campusSearch.trim() : undefined,
      currentActive:
        mode === "FILTERED" && campusFilter !== "ALL"
          ? campusFilter === "ACTIVE"
          : undefined,
      // 分组筛选与名称/编码/状态一起由服务端重新解析，并纳入请求指纹；旧无组请求保持原摘要。
      campusGroupId:
        groupFilterActive && campusGroupFilter !== "NONE"
          ? campusGroupFilter
          : undefined,
      ungrouped:
        groupFilterActive && campusGroupFilter === "NONE" ? true : undefined,
      targetActive,
      expectedCount: rows.length,
    };
    modal.confirm({
      title: `${targetActive ? "恢复" : "停用"} ${mode === "SELECTED" ? "所选" : "当前筛选"} ${rows.length} 个校区`,
      content: (
        <div>
          <p>
            范围：
            {mode === "SELECTED"
              ? "勾选的校区"
              : `当前校区名称/编码/状态${groupLabel}筛选`}
            ；数量：{rows.length}；目标：{targetActive ? "恢复可用" : "停用"}。
          </p>
          <p>
            服务端会重新核对权限、版本和未结退款/课次；每个校区独立返回结果，可只重试失败项。
          </p>
        </div>
      ),
      okText: "确认执行",
      okButtonProps: { danger: !targetActive },
      cancelText: "取消",
      onOk: () => runCampusBatch(request),
    });
  }
  function retryFailedCampusBatch() {
    if (!lastBatch) return;
    const failed = (lastBatch.result.items ?? []).filter((item) => !item.ok);
    if (failed.length === 0) return;
    const request: BatchRequestWithGroup = {
      ...lastBatch.request,
      requestId: newRequestId(),
      mode: "SELECTED",
      campusIds: failed.map((item) => item.campusId!),
      search: undefined,
      currentActive: undefined,
      campusGroupId: undefined,
      ungrouped: undefined,
      expectedCount: failed.length,
    };
    void runCampusBatch(request);
  }

  return (
    <Page>
      <PageHeader
        title="组织目录"
        description={
          canManageProfile
            ? "从组织树选择学校，查看校区、部门与人员。误建的学校可以在“管理学校”里删除，在回收站恢复。"
            : "从组织树选择学校，查看这所学校的校区、部门与人员。"
        }
        actions={
          <>
            <SchoolCreator onClosed={refreshAfterProvision} />
            <Button
              loading={
                overview.isFetching ||
                (deletedView
                  ? deletedSchools.isFetching
                  : hasCriteria && directory.isFetching)
              }
              onClick={refetch}
            >
              刷新
            </Button>
          </>
        }
      />
      <Panel ariaLabel="组织搜索与筛选">
        <div className={styles.filters}>
          <div className={`${styles.filterField} ${styles.searchField}`}>
            <span className={styles.filterLabel}>名称搜索</span>
            <Input.Search
              aria-label="搜索学校、校区、部门名称"
              placeholder="搜索学校、校区、部门名称"
              value={searchInput}
              allowClear
              enterButton="搜索"
              onChange={(event) => {
                const value = event.target.value;
                setSearchInput(value);
                // 点清除时立即回到未搜索状态，避免旧的搜索词继续过滤。
                if (!value) {
                  setSearch("");
                  setResultPage(0);
                }
              }}
              onSearch={(value) => {
                setSearch(value.trim());
                setResultPage(0);
              }}
            />
          </div>
          <div className={styles.filterField}>
            <span className={styles.filterLabel}>学校</span>
            <Select
              aria-label="按学校筛选"
              allowClear
              placeholder="全部可读学校"
              value={schoolFilter}
              options={schoolOptions}
              style={{ minWidth: 180 }}
              onChange={(value) => {
                setSchoolFilter(value);
                if (value)
                  selectLocation({ key: "SCHOOL:" + value, tab: "CAMPUS" });
                setResultPage(0);
              }}
            />
          </div>
          <div className={styles.filterField}>
            <span className={styles.filterLabel}>组织类型</span>
            <Select<KindFilter>
              aria-label="按组织类型筛选"
              value={kindFilter}
              style={{ minWidth: 140 }}
              options={[
                { value: "ALL", label: "全部类型" },
                { value: "SCHOOL", label: "学校" },
                { value: "CAMPUS", label: "校区" },
                { value: "DEPARTMENT", label: "部门" },
              ]}
              onChange={(value) => {
                setKindFilter(value);
                setResultPage(0);
              }}
            />
          </div>
          <div className={styles.filterField}>
            <span className={styles.filterLabel}>状态与回收站</span>
            <Select<ActiveFilter>
              aria-label="按启停状态筛选"
              value={activeFilter}
              style={{ minWidth: 140 }}
              options={[
                { value: "ALL", label: "全部状态" },
                { value: "ACTIVE", label: "可用" },
                { value: "INACTIVE", label: "停用" },
                { value: "DELETED", label: "已删除（回收站）" },
              ]}
              onChange={(value) => {
                setActiveFilter(value);
                setResultPage(0);
              }}
            />
          </div>
          <Button onClick={clearFilters} disabled={!hasCriteria}>
            清除筛选
          </Button>
        </div>
        <p className={styles.hint}>
          按名称搜索学校、校区或部门；条件可组合，结果与数量只包含当前账号可读学校内的数据。
          {canManageProfile && "已删除的学校可在“已删除（回收站）”中恢复。"}
        </p>
      </Panel>
      {hasCriteria && !deletedView ? (
        <Panel
          ariaLabel="组织搜索结果"
          head={`搜索结果 ${directoryTotal}`}
          headEnd={
            directory.isFetching && directory.data ? (
              <span className={styles.treeMeta}>正在更新…</span>
            ) : null
          }
        >
          {directory.isPending ? (
            <LoadingBlock>正在搜索组织目录…</LoadingBlock>
          ) : directory.error ? (
            <StateBlock
              title="组织搜索失败"
              hint={directory.error.message}
              action={
                <Button onClick={() => void directory.refetch()}>重试</Button>
              }
            />
          ) : hits.length === 0 ? (
            <StateBlock
              title="没有匹配的学校、校区或部门"
              hint="检查名称是否正确，或放宽学校、类型和启停状态筛选。"
            />
          ) : (
            <Table<DirectoryHit>
              rowKey="id"
              dataSource={hits}
              // 窄窗保留可读列宽，只在表格内部横向滚动；避免名称逐字竖排。
              scroll={{ x: 740 }}
              pagination={{
                current: resultPage + 1,
                pageSize: directory.data?.size ?? 20,
                total: directory.data?.total ?? 0,
                showSizeChanger: false,
                onChange: (page) => setResultPage(page - 1),
              }}
              columns={[
                {
                  title: "名称",
                  dataIndex: "name",
                  width: 220,
                  render: (name: string, hit: DirectoryHit) => (
                    <div>
                      <div>{name}</div>
                      <div className={styles.shortName}>
                        {hit.kind === "SCHOOL"
                          ? "学校"
                          : `所属学校：${hit.schoolName}`}
                      </div>
                    </div>
                  ),
                },
                {
                  title: "类型",
                  dataIndex: "kind",
                  width: 90,
                  render: (kind: string) => kindLabel(kind),
                },
                {
                  title: "所属学校 / 父级定位",
                  key: "location",
                  width: 250,
                  render: (_: unknown, hit: DirectoryHit) =>
                    hit.kind === "SCHOOL" ? (
                      "本校"
                    ) : (
                      <span>
                        {hit.schoolName}
                        <span className={styles.treeMeta}>
                          {kindLabel(hit.kind)}
                        </span>
                      </span>
                    ),
                },
                {
                  title: "状态",
                  dataIndex: "active",
                  width: 90,
                  render: (active: boolean) =>
                    active ? (
                      <StatusTag tone="ok">可用</StatusTag>
                    ) : (
                      <StatusTag tone="neutral">停用</StatusTag>
                    ),
                },
                {
                  title: "操作",
                  key: "locate",
                  width: 90,
                  render: (_: unknown, hit: DirectoryHit) => (
                    <Button size="small" onClick={() => locateHit(hit)}>
                      定位
                    </Button>
                  ),
                },
              ]}
            />
          )}
        </Panel>
      ) : null}
      {deletedView ? (
        <Panel
          ariaLabel="已删除学校"
          head={`回收站 ${deletedSchools.data?.length ?? 0}`}
          headEnd={
            <Button
              loading={deletedSchools.isFetching}
              onClick={() => void deletedSchools.refetch()}
              disabled={!canManageProfile}
            >
              刷新
            </Button>
          }
        >
          {!canManageProfile ? (
            <StateBlock
              title="只有机构管理员可以查看已删除学校"
              hint="删除与恢复要求覆盖全部学校的授权；需要找回学校时请联系机构管理员。"
            />
          ) : deletedSchools.isPending ? (
            <LoadingBlock>正在读取回收站…</LoadingBlock>
          ) : deletedSchools.error ? (
            <StateBlock
              title="回收站读取失败"
              hint={deletedSchools.error.message}
              action={
                <Button onClick={() => void deletedSchools.refetch()}>
                  重试
                </Button>
              }
            />
          ) : (deletedSchools.data?.length ?? 0) === 0 ? (
            <StateBlock
              title="回收站里没有已删除学校"
              hint="被删除的学校会出现在这里，恢复后回到组织目录。"
            />
          ) : (
            <Table<DeletedSchool>
              rowKey="id"
              dataSource={deletedSchools.data ?? []}
              scroll={{ x: 640 }}
              pagination={false}
              columns={[
                {
                  title: "学校名称",
                  dataIndex: "name",
                  width: 220,
                  render: (name: string, item: DeletedSchool) => (
                    <div>
                      <div>{name}</div>
                      <div className={styles.shortName}>
                        {filled(item.code)}
                      </div>
                    </div>
                  ),
                },
                {
                  title: "删除原因",
                  dataIndex: "deleteReason",
                  render: (reason: string | null | undefined) => filled(reason),
                },
                {
                  title: "删除时间",
                  dataIndex: "deletedAt",
                  width: 170,
                  render: (deletedAt: string | null | undefined) =>
                    filled(deletedAt?.replace("T", " ").slice(0, 16)),
                },
                {
                  title: "操作",
                  key: "actions",
                  width: 110,
                  render: (_: unknown, item: DeletedSchool) => (
                    <Button
                      size="small"
                      loading={restoreBusy === item.id}
                      onClick={() =>
                        modal.confirm({
                          title: `恢复学校“${item.name}”？`,
                          content:
                            "恢复后学校回到组织目录，启停状态保持不变，并立即可以用于新业务。",
                          okText: "确认恢复",
                          cancelText: "取消",
                          onOk: () => restoreDeleted(item),
                        })
                      }
                    >
                      恢复
                    </Button>
                  ),
                },
              ]}
            />
          )}
        </Panel>
      ) : (
        <div className={styles.layout}>
          <Panel ariaLabel="组织树" head={`学校 ${schools.length}`}>
            {overview.isPending ? (
              <LoadingBlock>正在读取组织目录…</LoadingBlock>
            ) : schools.length === 0 ? (
              <StateBlock
                title="当前范围内暂无学校"
                hint="账号还没有可读的学校；请先建校，或联系机构管理员调整学校范围。"
              />
            ) : (
              <Tree
                blockNode
                treeData={treeData}
                selectedKeys={selectedKeys}
                expandedKeys={expanded}
                onExpand={(keys) => setExpanded(keys.map(String))}
                onSelect={(keys) => {
                  const key = String(keys[0] ?? "");
                  if (!key) return;
                  const found = locate(key, schools);
                  if (!found.schoolId) return;
                  selectLocation({ key, tab: found.tab ?? tab });
                }}
              />
            )}
          </Panel>
          <Panel
            ariaLabel="学校详情"
            head={
              school ? (
                <div className={styles.schoolHead}>
                  <h2 className={styles.schoolTitle}>{school.name}</h2>
                  <StatusTag tone={school.active === false ? "neutral" : "ok"}>
                    {school.active === false ? "已停用" : "可用"}
                  </StatusTag>
                  <span className={styles.treeMeta}>{counts(school)}</span>
                </div>
              ) : (
                "学校详情"
              )
            }
            headEnd={
              school && canManageProfile ? (
                <SchoolEditor
                  school={school}
                  onSaved={refetch}
                  canManageCities={!!session.tenantAdmin}
                  canDelete={canManageProfile}
                />
              ) : null
            }
          >
            {!school ? (
              <StateBlock
                title="请选择左侧的学校"
                hint="组织目录按学校分组；选中学校后可以维护它的校区、部门与人员。"
              />
            ) : (
              <Tabs
                className={styles.tabs}
                activeKey={tab}
                onChange={(key) =>
                  selectLocation({
                    key: chosen?.key ?? `SCHOOL:${school.id}`,
                    tab: key as TabKey,
                  })
                }
                items={[
                  {
                    key: "CAMPUS",
                    label: `校区 ${school.campuses.length}`,
                    children: (
                      <>
                        <Space wrap style={{ marginBottom: 12 }}>
                          <Input
                            allowClear
                            value={campusSearch}
                            onChange={(event) => {
                              setCampusSearch(event.target.value);
                              setSelectedCampusKeys([]);
                            }}
                            placeholder="按校区名称或编码筛选当前学校"
                            style={{ width: 260 }}
                          />
                          <Select<CampusFilter>
                            aria-label="按校区状态筛选"
                            value={campusFilter}
                            onChange={(value) => {
                              setCampusFilter(value);
                              setSelectedCampusKeys([]);
                            }}
                            options={[
                              { value: "ALL", label: "全部状态" },
                              { value: "ACTIVE", label: "只看可用" },
                              { value: "INACTIVE", label: "只看停用" },
                            ]}
                            style={{ width: 130 }}
                          />
                          <Select
                            aria-label="按分组筛选校区"
                            value={campusGroupFilter}
                            onChange={(value) => {
                              setCampusGroupFilter(value);
                              setSelectedCampusKeys([]);
                            }}
                            options={[
                              { value: "ALL", label: "全部分组" },
                              { value: "NONE", label: "未分组" },
                              ...campusGroups.map((group) => ({
                                value: group.id,
                                label: group.active
                                  ? group.name
                                  : `${group.name}（已停用）`,
                              })),
                            ]}
                            style={{ width: 180 }}
                          />
                          {canMaintainSchool && (
                            <>
                              {" "}
                              <Button
                                danger
                                onClick={() => askCampusBatch(false)}
                              >
                                批量停用
                              </Button>
                              <Button onClick={() => askCampusBatch(true)}>
                                批量恢复
                              </Button>
                              <Button
                                onClick={() => setAssignOpen(true)}
                                disabled={selectedCampusKeys.length === 0}
                              >
                                设置分组
                              </Button>
                            </>
                          )}
                          <CampusGroupManager
                            schoolId={school.id}
                            groups={campusGroups}
                            canManage={canMaintainSchool}
                            onChanged={refetch}
                          />
                          <span className={styles.treeMeta}>
                            当前范围 {campusRows.length} 个
                          </span>
                        </Space>
                        {lastBatch &&
                        lastBatch.request.schoolId === school.id ? (
                          <Alert
                            type={
                              (lastBatch.result.failed ?? 0) > 0
                                ? "warning"
                                : "success"
                            }
                            showIcon
                            style={{ marginBottom: 12 }}
                            title={`${lastBatch.result.scopeLabel ?? "批量范围"}：成功 ${lastBatch.result.succeeded ?? 0} 个，失败 ${lastBatch.result.failed ?? 0} 个`}
                            description={
                              (lastBatch.result.failed ?? 0) > 0 ? (
                                <div>
                                  <ul style={{ margin: 0, paddingLeft: 18 }}>
                                    {(lastBatch.result.items ?? [])
                                      .filter((item) => !item.ok)
                                      .map((item) => {
                                        const unit = school.campuses.find(
                                          (campus) =>
                                            campus.id === item.campusId,
                                        );
                                        const reason =
                                          item.blockers?.[0]?.summary ||
                                          item.blockers?.[0]?.reference ||
                                          item.code ||
                                          "未返回原因";
                                        return (
                                          <li key={item.campusId}>
                                            {unit?.name ?? item.campusId}：
                                            {reason}
                                          </li>
                                        );
                                      })}
                                  </ul>
                                  <Button
                                    size="small"
                                    style={{ marginTop: 8 }}
                                    onClick={retryFailedCampusBatch}
                                  >
                                    重试失败项
                                  </Button>
                                </div>
                              ) : undefined
                            }
                          />
                        ) : null}
                        <Table<Unit>
                          rowKey="id"
                          dataSource={campusRows}
                          pagination={false}
                          scroll={{ x: 1200 }}
                          locale={{ emptyText: "当前筛选没有校区" }}
                          rowSelection={
                            canMaintainSchool
                              ? {
                                  selectedRowKeys: selectedCampusKeys,
                                  onChange: (keys) =>
                                    setSelectedCampusKeys(keys.map(String)),
                                }
                              : undefined
                          }
                          // 常用字段留在列里，完整档案按需展开，避免表格横向无限变宽。
                          expandable={{
                            expandedRowRender: (unit) => (
                              <CampusProfile campus={unit} />
                            ),
                          }}
                          columns={[
                            {
                              title: "名称",
                              dataIndex: "name",
                              width: 180,
                              render: (name: string, unit: Unit) => (
                                <div>
                                  <div>
                                    {unit.displayColor ? (
                                      <span
                                        style={{
                                          display: "inline-block",
                                          width: 8,
                                          height: 8,
                                          borderRadius: "50%",
                                          background: unit.displayColor,
                                          marginRight: 6,
                                        }}
                                      />
                                    ) : null}
                                    {name}
                                    {unit.isVirtual ? (
                                      <span
                                        style={{
                                          marginLeft: 6,
                                          padding: "0 4px",
                                          borderRadius: 2,
                                          border:
                                            "1px solid rgba(0, 0, 0, 0.15)",
                                          color: "rgba(0, 0, 0, 0.45)",
                                          fontSize: 12,
                                        }}
                                      >
                                        虚拟
                                      </span>
                                    ) : null}
                                  </div>
                                  {unit.shortName ? (
                                    <div className={styles.shortName}>
                                      {unit.shortName}
                                    </div>
                                  ) : null}
                                </div>
                              ),
                            },
                            {
                              title: "编码",
                              dataIndex: "code",
                              width: 110,
                              render: (value: string | undefined) =>
                                value || "—",
                            },
                            {
                              title: "联系电话",
                              dataIndex: "contactPhone",
                              width: 130,
                              render: (value: string | undefined) =>
                                value || "—",
                            },
                            {
                              title: "地址",
                              dataIndex: "address",
                              className: styles.textCell,
                              width: 200,
                              render: (value: string | undefined) =>
                                value || "—",
                            },
                            {
                              title: "负责人",
                              key: "manager",
                              width: 130,
                              render: (_: unknown, unit: CampusUnit) =>
                                unit.managerEmployeeName ||
                                unit.managerName ||
                                "—",
                            },
                            {
                              title: "状态",
                              dataIndex: "active",
                              width: 90,
                              render: (active: boolean | undefined) =>
                                active === false ? (
                                  <StatusTag tone="neutral">停用</StatusTag>
                                ) : (
                                  <StatusTag tone="ok">可用</StatusTag>
                                ),
                            },
                            {
                              title: "分组",
                              key: "group",
                              width: 160,
                              render: (_: unknown, unit: Unit) => {
                                const group = unit.id
                                  ? groupByCampus.get(unit.id)
                                  : undefined;
                                if (!group)
                                  return (
                                    <span className={styles.shortName}>
                                      未分组
                                    </span>
                                  );
                                return (
                                  <span>
                                    {group.name}
                                    {group.active ? null : (
                                      <span className={styles.treeMeta}>
                                        已停用
                                      </span>
                                    )}
                                  </span>
                                );
                              },
                            },
                            {
                              title: "操作",
                              key: "actions",
                              width: 200,
                              render: (_: unknown, unit: Unit) => (
                                <Space size="small">
                                  <OrganizationEditor
                                    selected={unit}
                                    identityKey={session.accountId}
                                    onSaved={refetch}
                                  />
                                  {canManageProfile ? (
                                    <CampusDistanceEditor
                                      campus={unit}
                                      onSaved={refetch}
                                    />
                                  ) : null}
                                </Space>
                              ),
                            },
                          ]}
                        />
                      </>
                    ),
                    icon: undefined,
                  },
                  {
                    key: "DEPARTMENT",
                    label: `部门 ${school.departments.length}`,
                    children: (
                      <DepartmentManager
                        schoolId={school.id}
                        identityKey={session.accountId}
                        active={tab === "DEPARTMENT"}
                        canManage={canMaintainSchool}
                        departments={
                          (school.departments ?? []) as DepartmentUnit[]
                        }
                        onChanged={refetch}
                        onOpenEmployees={() =>
                          selectLocation({
                            key: `GROUP:${school.id}:PERSON`,
                            tab: "PERSON",
                          })
                        }
                      />
                    ),
                  },
                  {
                    key: "PERSON",
                    label: "人员",
                    children:
                      tab === "PERSON" ? (
                        <ResourceWorkspace
                          kind="EMPLOYEE"
                          schoolId={school.id}
                          embedded
                        />
                      ) : null,
                  },
                ]}
                tabBarExtraContent={
                  tab === "CAMPUS" ? (
                    <Space size="small">
                      {canManageProfile ? (
                        <Button onClick={() => setMatrixOpen(true)}>
                          通勤距离
                        </Button>
                      ) : null}
                      <OrganizationEditor
                        identityKey={session.accountId}
                        schoolId={school.id}
                        kind="CAMPUS"
                        label="新增校区"
                        onSaved={refetch}
                      />
                    </Space>
                  ) : null
                }
              />
            )}
          </Panel>
        </div>
      )}
      {school ? (
        <CampusDistanceMatrixModal
          schoolId={school.id}
          schoolName={school.name}
          open={matrixOpen}
          onClose={() => setMatrixOpen(false)}
          onSaved={refetch}
        />
      ) : null}
      {school ? (
        <CampusGroupAssign
          open={assignOpen}
          schoolId={school.id}
          groups={campusGroups}
          members={(school.campuses ?? [])
            .filter((unit) => !!unit.id && selectedCampusKeys.includes(unit.id))
            .map<CampusGroupMemberInput>((unit) => ({
              id: unit.id!,
              name: unit.name ?? "",
              version: unit.version,
              groupId: groupByCampus.get(unit.id!)?.id ?? null,
            }))}
          onClose={() => setAssignOpen(false)}
          onChanged={refetch}
        />
      ) : null}
    </Page>
  );
}
