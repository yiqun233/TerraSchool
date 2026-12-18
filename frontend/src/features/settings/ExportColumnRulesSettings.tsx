import { useSchoolId } from "../../app/school";
import { useEffect, useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App as AntApp,
  Button,
  Checkbox,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from "antd";
import type { ColumnsType } from "antd/es/table";
import { csrf } from "../../shared/http";
import { useSession } from "../../app/session";
import { newRequestId } from "../../shared/ids";
import { Page, PageHeader, Panel, StateBlock } from "../../shared/ui/Page";
import {
  problemText,
  requestJson,
  type ExportRule,
  type ExportRulesView,
  type ExportTypeCatalog,
  type SchoolOption,
} from "./settingsApi";
import styles from "./settings.module.css";

/**
 * 导出列与可用数据：按「导出类型 × 角色」限定导出列，未配置按全列导出。
 *
 * <p>裁剪在服务端执行并写审计；重置即删除该角色在该类型上的限制，回到全列。
 */
export function ExportColumnRulesSettings({
  onUnauthorized: onUnauthorizedProp,
}: {
  onUnauthorized?: () => void;
} = {}) {
  const { permissions, onUnauthorized: sessionUnauthorized } = useSession();
  const onUnauthorized = onUnauthorizedProp ?? sessionUnauthorized;
  const { message } = AntApp.useApp();
  const canMaintain = !!permissions?.grantedActions?.includes(
    "EXPORT_COLUMN_MAINTAIN",
  );

  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [exportType, setExportType] = useState<string>();
  const [roleId, setRoleId] = useState<string>();
  const [selected, setSelected] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const schools = useQuery({
    queryKey: ["export-column-schools"],
    enabled: canMaintain && !globalSchool,
    queryFn: async ({ signal }) => {
      const result = await requestJson<SchoolOption[]>(
        "/api/exports/column-rules/schools",
        { signal },
      );
      if (result.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!result.ok || !result.data)
        throw new Error("无法读取可配置的学校，请确认导出列配置权限");
      return result.data;
    },
  });

  const catalog = useQuery({
    queryKey: ["export-column-catalog"],
    enabled: canMaintain,
    queryFn: async ({ signal }) => {
      const result = await requestJson<ExportTypeCatalog[]>(
        "/api/exports/column-rules/catalog",
        { signal },
      );
      if (!result.ok || !result.data) throw new Error("无法读取导出列目录");
      return result.data;
    },
  });

  useEffect(() => {
    const first = schools.data?.[0]?.id;
    if (!schoolId && first) setSchoolId(first);
  }, [schools.data, schoolId]);

  useEffect(() => {
    const first = catalog.data?.[0]?.type;
    if (!exportType && first) setExportType(first);
  }, [catalog.data, exportType]);

  const view = useQuery({
    queryKey: ["export-column-rules", schoolId],
    enabled: canMaintain && !!schoolId,
    queryFn: async ({ signal }) => {
      const result = await requestJson<ExportRulesView>(
        `/api/exports/column-rules?schoolId=${encodeURIComponent(schoolId!)}`,
        { signal },
      );
      if (result.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!result.ok || !result.data) throw new Error("无法读取本校导出列配置");
      return result.data;
    },
  });

  const type = useMemo(
    () => catalog.data?.find((item) => item.type === exportType),
    [catalog.data, exportType],
  );
  const rule = view.data?.rules.find(
    (item) => item.exportType === exportType && item.roleId === roleId,
  );

  useEffect(() => {
    if (!type) return;
    if (!roleId) {
      setSelected([]);
      return;
    }
    const existing = view.data?.rules.find(
      (item) => item.exportType === type.type && item.roleId === roleId,
    );
    setSelected(
      existing ? existing.columns : type.columns.map((column) => column.key),
    );
  }, [type, roleId, view.data]);

  async function save() {
    if (!schoolId || !exportType || !roleId || !type) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await requestJson<ExportRulesView>(
        "/api/exports/column-rules",
        {
          method: "PUT",
          headers: { [token.headerName!]: token.token! },
          body: JSON.stringify({
            schoolId,
            exportType,
            roleId,
            requestId: newRequestId(),
            expectedVersion: rule?.version ?? null,
            columns: selected,
          }),
        },
      );
      if (result.status === 401) {
        onUnauthorized();
        return;
      }
      if (!result.ok) {
        setError(
          problemText(
            result,
            "保存导出列配置失败，请核对维护权限与列是否为空。",
          ),
        );
        if (result.status === 409) void view.refetch();
        return;
      }
      message.success("导出列配置已保存，之后的导出按该角色裁剪。");
      void view.refetch();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function reset(target: {
    exportType: string;
    roleId: string;
    roleName: string;
  }) {
    if (!schoolId) return;
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const result = await requestJson<ExportRulesView>(
        `/api/exports/column-rules/${encodeURIComponent(target.exportType)}/roles/${encodeURIComponent(target.roleId)}?schoolId=${encodeURIComponent(schoolId)}`,
        { method: "DELETE", headers: { [token.headerName!]: token.token! } },
      );
      if (result.status === 401) {
        onUnauthorized();
        return;
      }
      if (!result.ok) {
        setError(problemText(result, "重置导出列配置失败，请重试。"));
        return;
      }
      message.success(`已重置 ${target.roleName} 的导出列限制，回到全列。`);
      void view.refetch();
    } catch {
      setError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  if (!canMaintain) {
    return (
      <Page>
        <PageHeader
          title="导出列配置"
          description="按导出类型与角色限定可用列。"
        />
        <Panel>
          <StateBlock
            title="没有导出列配置的权限"
            hint="需要 EXPORT_COLUMN_MAINTAIN；请联系机构管理员开通。"
          />
        </Panel>
      </Page>
    );
  }

  const columns: ColumnsType<ExportRule> = [
    {
      title: "导出类型",
      dataIndex: "exportType",
      render: (value: string) => typeLabel(value),
    },
    { title: "角色", dataIndex: "roleName" },
    {
      title: "可用列",
      key: "columns",
      render: (_: unknown, item: ExportRule) => (
        <Typography.Text type="secondary">
          {item.columns
            .map((key) => columnLabel(item.exportType, key))
            .join("、")}
        </Typography.Text>
      ),
    },
    {
      title: "版本",
      dataIndex: "version",
      width: 80,
      render: (value: number) => <Tag>v{value}</Tag>,
    },
    {
      title: "操作",
      key: "actions",
      width: 180,
      render: (_: unknown, item: ExportRule) => (
        <Space wrap>
          <Button
            size="small"
            onClick={() => {
              setExportType(item.exportType);
              setRoleId(item.roleId);
            }}
          >
            编辑
          </Button>
          <Button
            size="small"
            danger
            disabled={busy}
            onClick={() => void reset(item)}
          >
            重置默认
          </Button>
        </Space>
      ),
    },
  ];

  const typeLabel = (key?: string) =>
    catalog.data?.find((item) => item.type === key)?.label ?? key ?? "—";
  const columnLabel = (exportTypeKey: string, key: string) =>
    catalog.data
      ?.find((item) => item.type === exportTypeKey)
      ?.columns.find((column) => column.key === key)?.label ?? key;

  return (
    <Page>
      <PageHeader
        title="导出列配置"
        description="按「导出类型 × 角色」限定可用列：导出时按账号角色裁剪并写审计；未配置的角色仍导出全列。"
        actions={
          !globalSchool && (
            <Select
              aria-label="学校"
              style={{ minWidth: 200 }}
              value={schoolId}
              onChange={setSchoolId}
              loading={schools.isFetching}
              placeholder="选择学校"
              options={(schools.data ?? []).map((school) => ({
                value: school.id,
                label: school.name,
              }))}
            />
          )
        }
      />

      {schools.error ? (
        <Alert
          type="error"
          showIcon
          title={schools.error.message}
          action={<Button onClick={() => void schools.refetch()}>重试</Button>}
        />
      ) : null}
      {catalog.error ? (
        <Alert
          type="error"
          showIcon
          title={catalog.error.message}
          action={<Button onClick={() => void catalog.refetch()}>重试</Button>}
        />
      ) : null}
      {view.error ? (
        <Alert
          type="error"
          showIcon
          title={view.error.message}
          action={<Button onClick={() => void view.refetch()}>重试</Button>}
        />
      ) : null}
      {error ? <Alert type="error" showIcon title={error} /> : null}

      <Panel
        ariaLabel="配置可用列"
        head={<h2 className={styles.sectionTitle}>配置可用列</h2>}
      >
        <Space wrap size={12}>
          <Select
            aria-label="导出类型"
            style={{ minWidth: 200 }}
            value={exportType}
            loading={catalog.isFetching}
            placeholder="选择导出类型"
            onChange={(value) => {
              setExportType(value);
              setRoleId(undefined);
            }}
            options={(catalog.data ?? []).map((item) => ({
              value: item.type,
              label: item.label,
            }))}
          />
          <Select
            aria-label="角色"
            style={{ minWidth: 220 }}
            value={roleId}
            placeholder="选择角色"
            onChange={setRoleId}
            options={(view.data?.roles ?? []).map((role) => ({
              value: role.id,
              label: role.name,
            }))}
          />
          <Button
            type="primary"
            loading={busy}
            disabled={
              !view.isSuccess ||
              view.isFetching ||
              !catalog.isSuccess ||
              !schoolId ||
              !exportType ||
              !roleId ||
              selected.length === 0
            }
            onClick={() => void save()}
          >
            {rule ? "保存列限制" : "新增列限制"}
          </Button>
        </Space>

        {!schoolId ? (
          <StateBlock
            title="还没有可配置的学校"
            hint="导出列配置范围内没有学校时不能保存；请先确认学校与权限。"
          />
        ) : !type ? (
          <StateBlock title="正在读取导出类型" hint="请稍候…" />
        ) : !roleId ? (
          <StateBlock
            title="先选择导出类型与角色"
            hint="未配置的角色导出全部列；配置后只导出勾选的列。"
          />
        ) : (
          <>
            <div style={{ marginTop: 12 }}>
              <Checkbox.Group
                value={selected}
                options={type.columns.map((column) => ({
                  value: column.key,
                  label: column.sensitiveField
                    ? `${column.label}（敏感字段）`
                    : column.label,
                }))}
                onChange={(checked) => setSelected(checked.map(String))}
              />
            </div>
            <Typography.Text type="secondary" style={{ fontSize: 12.5 }}>
              共 {type.columns.length} 列；当前勾选 {selected.length} 列。
              {rule
                ? ` 已有配置版本 v${rule.version}，保存后升版本。`
                : " 该角色在该类型上还没有配置。"}
            </Typography.Text>
            {selected.length === 0 ? (
              <Alert type="warning" showIcon title="至少勾选一列才能保存" />
            ) : null}
          </>
        )}
      </Panel>

      <Panel
        ariaLabel="已有配置"
        head={<h2 className={styles.sectionTitle}>已有配置</h2>}
      >
        <Table
          scroll={{ x: 820 }}
          rowKey={(item) => `${item.exportType}:${item.roleId}`}
          size="small"
          loading={view.isFetching}
          pagination={false}
          dataSource={view.error ? [] : (view.data?.rules ?? [])}
          columns={columns}
          locale={{ emptyText: "本校还没有导出列限制；所有角色导出全列" }}
        />
      </Panel>
    </Page>
  );
}
