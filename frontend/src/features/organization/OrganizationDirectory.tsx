import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Button, InputNumber, Modal, Space, Table } from "antd";
import type { components } from "../../shared/generated/api";
import { api, csrf } from "../../shared/http";
import {
  LoadingBlock,
  Page,
  PageHeader,
  Panel,
  StateBlock,
  StatusTag,
  TableFooter,
} from "../../shared/ui/Page";
import { useSession } from "../../app/session";
import { OnboardingGuide } from "./OnboardingGuide";
import { OrganizationEditor } from "./OrganizationEditor";
import { SchoolCreator } from "./SchoolCreator";
import { SchoolEditor } from "./SchoolEditor";
import styles from "./OrganizationPage.module.css";

type Unit = components["schemas"]["OrganizationUnit"];

const KIND_LABEL: Record<string, string> = {
  SCHOOL: "学校",
  CAMPUS: "校区",
  DEPARTMENT: "部门",
};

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

/**
 * 组织目录：学校是根，校区与部门直属学校。
 *
 * 零学校时不再显示空表，而是给出“先建一所学校”的三步引导；
 * 引导是否出现由可读学校为空这一事实决定，不额外存“已引导”标记。
 */
export function OrganizationDirectory() {
  const { session, permissions, permissionsLoading, onUnauthorized, reload } =
    useSession();
  const [page, setPage] = useState(0);
  // 引导可以跳过，但跳过只在本次访问有效：不落库、不记住，刷新后仍按事实判定。
  const [guideSkipped, setGuideSkipped] = useState(false);
  const canRead = !!permissions?.canReadOrganizations;
  const needsOnboarding =
    canRead &&
    (permissions?.readableSchoolIds?.length ?? 0) === 0 &&
    (!!permissions?.canMaintainOrganizations ||
      !!permissions?.canManageAuthorizations);
  const showGuide = needsOnboarding && !guideSkipped;

  const schoolOptions = useQuery({
    queryKey: ["organization-school-options", session.tenantId],
    enabled: canRead && !showGuide,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/school-options",
        { params: { query: { search: "" } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok) throw new Error("无法读取学校列表");
      return data ?? [];
    },
  });

  const units = useQuery({
    queryKey: [
      "organization",
      session.accountId,
      session.tenantId,
      "units",
      page,
    ],
    enabled: canRead && !showGuide,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/organization/units", {
        params: { query: { page, size: 20 } },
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
      return data;
    },
  });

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

  const items = units.data?.items ?? [];
  const schoolNames = new Map(
    (schoolOptions.data ?? []).map((unit) => [unit.id, unit.name]),
  );
  const canManage = !!permissions?.canManageAuthorizations;

  return (
    <Page>
      <PageHeader
        title="组织目录"
        description="校区和部门直属学校。停用后不可用于新业务，历史资料仍可查看。"
        actions={
          <>
            <SchoolCreator onClosed={() => void units.refetch()} />
            <OrganizationEditor
              identityKey={session.accountId}
              onSaved={() => void units.refetch()}
            />
            <Button
              loading={units.isFetching}
              onClick={() => void units.refetch()}
            >
              刷新
            </Button>
          </>
        }
      />
      <Panel
        ariaLabel="组织目录"
        footer={
          units.error || units.isPending ? null : (
            <TableFooter
              total={units.data?.total ?? 0}
              page={page}
              pageSize={20}
              onChange={setPage}
              unit="个单位"
              noun="组织"
            />
          )
        }
      >
        {units.isPending ? (
          <LoadingBlock>正在读取组织目录…</LoadingBlock>
        ) : units.error ? (
          <StateBlock
            title="组织目录加载失败"
            hint={units.error.message}
            action={<Button onClick={() => void units.refetch()}>重试</Button>}
          />
        ) : items.length === 0 ? (
          <StateBlock
            title="当前范围内暂无组织"
            hint="账号还没有可读的学校；请先建校，或联系机构管理员调整学校范围。"
          />
        ) : (
          <Table<Unit>
            rowKey="id"
            scroll={{ x: 800 }}
            dataSource={items}
            pagination={false}
            loading={units.isFetching}
            locale={{ emptyText: "当前范围内暂无组织" }}
            columns={[
              {
                title: "名称",
                dataIndex: "name",
                width: "24%",
                className: styles.textCell,
                render: (name: string, unit) => (
                  <div>
                    <div>{name}</div>
                    {unit.kind === "CAMPUS" && unit.shortName ? (
                      <div className={styles.shortName}>{unit.shortName}</div>
                    ) : null}
                  </div>
                ),
              },
              {
                title: "类型",
                dataIndex: "kind",
                width: 90,
                render: (kind: string) => KIND_LABEL[kind] ?? kind,
              },
              {
                title: "所属学校",
                dataIndex: "schoolId",
                width: "22%",
                className: styles.textCell,
                render: (schoolId: string, unit) =>
                  unit.kind === "SCHOOL"
                    ? "—"
                    : (schoolNames.get(schoolId) ?? "—"),
              },
              {
                title: "地址",
                dataIndex: "address",
                className: styles.textCell,
                render: (address: string | undefined, unit) =>
                  unit.kind === "CAMPUS" ? address || "—" : "—",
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
                render: (_, unit) =>
                  unit.kind === "SCHOOL" && canManage ? (
                    <SchoolEditor
                      school={unit}
                      onSaved={() => void units.refetch()}
                    />
                  ) : (
                    <Space size="small">
                      <OrganizationEditor
                        selected={unit}
                        identityKey={session.accountId}
                        onSaved={() => void units.refetch()}
                      />
                      {unit.kind === "CAMPUS" && canManage ? (
                        <CampusDistanceEditor
                          campus={unit}
                          onSaved={() => void units.refetch()}
                        />
                      ) : null}
                    </Space>
                  ),
              },
            ]}
          />
        )}
      </Panel>
    </Page>
  );
}
