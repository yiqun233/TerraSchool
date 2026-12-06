import { useEffect, useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Button, InputNumber, Modal, Space, Table, Tabs, Tree } from "antd";
import type { components } from "../../shared/generated/api";
import { api, csrf } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StateBlock,
  StatusTag,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import { OnboardingGuide } from "./OnboardingGuide";
import { OrganizationEditor } from "./OrganizationEditor";
import { ResourceWorkspace } from "./ResourceWorkspace";
import { SchoolCreator } from "./SchoolCreator";
import { SchoolEditor } from "./SchoolEditor";
import styles from "./OrganizationPage.module.css";

type Unit = components["schemas"]["OrganizationUnit"];
type Overview = components["schemas"]["OrganizationOverview"];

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
};

/** 右侧分页：学校页的三个 tab。 */
type TabKey = "CAMPUS" | "DEPARTMENT" | "PERSON";

/**
 * 校区通勤分钟数维护：覆盖式保存到同校其他校区，0 表示未配置。
 * 排课时教师同一天跨校区的两节课空档小于该分钟数会被判为冲突。
 */
function CampusDistanceEditor({
  campus,
  onSaved,
}: {
  campus: Unit;
  onSaved: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [rows, setRows] = useState<components["schemas"]["CampusDistance"][]>(
    [],
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const detail = useQuery({
    queryKey: ["campus-distances", campus.id],
    enabled: open,
    queryFn: async () => {
      const { data, response } = await api.GET(
        "/api/organization/campuses/{campusId}/distances",
        { params: { path: { campusId: campus.id! } } },
      );
      if (!response.ok || !data) throw new Error("读取通勤距离失败");
      return data;
    },
  });
  useEffect(() => {
    if (detail.data)
      setRows(
        detail.data.map((row) => ({ ...row, minutes: row.minutes ?? 0 })),
      );
  }, [detail.data]);
  async function save() {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/organization/campuses/{campusId}/distances",
        {
          params: { path: { campusId: campus.id! } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId: crypto.randomUUID(),
            items: rows.map((row) => ({
              campusId: row.campusId!,
              minutes: row.minutes ?? 0,
            })),
          },
        },
      );
      if (!response.ok) {
        setError(
          response.status === 403 ? "当前权限不足。" : "保存失败，请稍后重试。",
        );
        return;
      }
      setOpen(false);
      onSaved();
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <Button size="small" onClick={() => setOpen(true)}>
        通勤设置
      </Button>
      <Modal
        open={open}
        title={`${campus.name} · 到其他校区的通勤分钟`}
        onCancel={() => setOpen(false)}
        onOk={() => void save()}
        okText="保存"
        confirmLoading={busy}
        destroyOnHidden
      >
        <p style={{ color: "var(--ts-ink-4)", fontSize: 12 }}>
          填 0
          表示未配置。教师同一天在两个校区上课时，两节课的空档小于该分钟数会被判为冲突。
        </p>
        {error ? <p style={{ color: "#cf1322" }}>{error}</p> : null}
        {detail.isLoading ? (
          <LoadingBlock>正在读取…</LoadingBlock>
        ) : (
          <Table
            rowKey="campusId"
            dataSource={rows}
            pagination={false}
            size="small"
            columns={[
              { title: "校区", dataIndex: "campusName" },
              {
                title: "分钟",
                dataIndex: "minutes",
                width: 120,
                render: (minutes: number | undefined, row) => (
                  <InputNumber
                    min={0}
                    max={600}
                    value={minutes ?? 0}
                    onChange={(value) =>
                      setRows((current) =>
                        current.map((item) =>
                          item.campusId === row.campusId
                            ? { ...item, minutes: value ?? 0 }
                            : item,
                        ),
                      )
                    }
                  />
                ),
              },
            ]}
          />
        )}
      </Modal>
    </>
  );
}

/** 树节点能定位到一所学校：学校、分组（校区/部门）与具体校区或部门。 */
function locate(key: string, schools: School[]) {
  const [type, ...rest] = key.split(":");
  if (type === "GROUP") return { schoolId: rest[0], tab: rest[1] as TabKey };
  if (type === "SCHOOL") return { schoolId: rest[0], tab: undefined };
  const id = rest[0];
  for (const school of schools) {
    if (type === "CAMPUS" && school.campuses.some((unit) => unit.id === id))
      return { schoolId: school.id, tab: "CAMPUS" as TabKey };
    if (type === "DEPARTMENT" && school.departments.some((unit) => unit.id === id))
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
  const [chosen, setChosen] = useState<{ key: string; tab: TabKey } | null>(null);
  const [expanded, setExpanded] = useState<string[]>([]);
  const canRead = !!permissions?.canReadOrganizations;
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

  const schools = (overview.data?.schools ?? []) as School[];
  const treeData = useMemo(
    () =>
      schools.map((school) => ({
        key: `SCHOOL:${school.id}`,
        title: (
          <span>
            {school.name}
            <span className={styles.treeMeta}>{counts(school)}</span>
          </span>
        ),
        children: [
          {
            key: `GROUP:${school.id}:CAMPUS`,
            title: `校区 ${school.campuses.length}`,
            children: school.campuses.map((unit) => ({
              key: `CAMPUS:${unit.id}`,
              title: unit.name,
            })),
          },
          {
            key: `GROUP:${school.id}:DEPARTMENT`,
            title: `部门 ${school.departments.length}`,
            children: school.departments.map((unit) => ({
              key: `DEPARTMENT:${unit.id}`,
              title: unit.name,
            })),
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
          onSchoolCreated={() => reload()}
          onSkip={() => setGuideSkipped(true)}
        />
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
  const tab: TabKey = chosen?.tab ?? "CAMPUS";
  const selectedKeys = chosen
    ? [chosen.key]
    : first
      ? [`SCHOOL:${first.id}`]
      : [];
  const canManage = !!permissions?.canManageAuthorizations;
  const refetch = () => void overview.refetch();

  return (
    <Page>
      <PageHeader
        title="组织目录"
        description="左侧选学校，右侧显示这所学校的校区、部门与人员。停用后不可用于新业务，历史资料仍可查看。"
        actions={
          <>
            <SchoolCreator onClosed={refetch} />
            <Button loading={overview.isFetching} onClick={refetch}>
              刷新
            </Button>
          </>
        }
      />
      <div className={styles.layout}>
        <Panel ariaLabel="组织树" head={`学校 ${schools.length}`}>
          {overview.isPending ? (
            <LoadingBlock>正在读取组织目录…</LoadingBlock>
          ) : overview.error ? (
            <StateBlock
              title="组织目录加载失败"
              hint={overview.error.message}
              action={<Button onClick={refetch}>重试</Button>}
            />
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
                setChosen({ key, tab: found.tab ?? tab });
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
            school && canManage ? (
              <SchoolEditor school={school} onSaved={refetch} />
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
              activeKey={tab}
              onChange={(key) =>
                setChosen({ key: chosen?.key ?? `SCHOOL:${school.id}`, tab: key as TabKey })
              }
              items={[
                {
                  key: "CAMPUS",
                  label: `校区 ${school.campuses.length}`,
                  children: (
                    <>
                      <Table<Unit>
                        rowKey="id"
                        dataSource={school.campuses}
                        pagination={false}
                        locale={{ emptyText: "这所学校还没有校区" }}
                        columns={[
                          {
                            title: "名称",
                            dataIndex: "name",
                            render: (name: string, unit: Unit) => (
                              <div>
                                <div>{name}</div>
                                {unit.shortName ? (
                                  <div className={styles.shortName}>
                                    {unit.shortName}
                                  </div>
                                ) : null}
                              </div>
                            ),
                          },
                          {
                            title: "地址",
                            dataIndex: "address",
                            className: styles.textCell,
                            render: (value: string | undefined) => value || "—",
                          },
                          {
                            title: "负责人",
                            dataIndex: "managerName",
                            render: (value: string | undefined) => value || "—",
                          },
                          {
                            title: "状态",
                            dataIndex: "active",
                            width: 100,
                            render: (active: boolean | undefined) =>
                              active === false ? (
                                <StatusTag tone="neutral">停用</StatusTag>
                              ) : (
                                <StatusTag tone="ok">可用</StatusTag>
                              ),
                          },
                          {
                            title: "操作",
                            key: "actions",
                            width: 220,
                            render: (_: unknown, unit: Unit) => (
                              <Space size="small">
                                <OrganizationEditor
                                  selected={unit}
                                  identityKey={session.accountId}
                                  onSaved={refetch}
                                />
                                {canManage ? (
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
                    <Table<Unit>
                      rowKey="id"
                      dataSource={school.departments}
                      pagination={false}
                      locale={{ emptyText: "这所学校还没有部门" }}
                      columns={[
                        { title: "名称", dataIndex: "name" },
                        {
                          title: "状态",
                          dataIndex: "active",
                          width: 100,
                          render: (active: boolean | undefined) =>
                            active === false ? (
                              <StatusTag tone="neutral">停用</StatusTag>
                            ) : (
                              <StatusTag tone="ok">可用</StatusTag>
                            ),
                        },
                        {
                          title: "操作",
                          key: "actions",
                          width: 120,
                          render: (_: unknown, unit: Unit) => (
                            <OrganizationEditor
                              selected={unit}
                              identityKey={session.accountId}
                              onSaved={refetch}
                            />
                          ),
                        },
                      ]}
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
                tab === "PERSON" ? null : (
                  <OrganizationEditor
                    identityKey={session.accountId}
                    schoolId={school.id}
                    kind={tab === "CAMPUS" ? "CAMPUS" : "DEPARTMENT"}
                    label={tab === "CAMPUS" ? "新增校区" : "新增部门"}
                    onSaved={refetch}
                  />
                )
              }
            />
          )}
        </Panel>
      </div>
    </Page>
  );
}
