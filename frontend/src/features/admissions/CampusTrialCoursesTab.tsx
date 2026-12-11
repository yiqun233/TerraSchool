import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Checkbox, Select, Space, Tag } from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { Panel, StateBlock } from "../../shared/ui/Page";
import { checked, errorMessage } from "../shared/commercial";

type CampusTrialCourses = components["schemas"]["CampusTrialCoursesView"];

/**
 * 校区可预约试听课程：勾选本校试听课程集合后整体替换该校区配置。
 *
 * 停用校区不允许查看与维护，与后端 CAMPUS_INACTIVE 保持一致；
 * 保存走集合替换，重复提交同一集合结果一致。
 */
export function CampusTrialCoursesTab({
  schoolId,
  canRead,
  canMaintain,
  onUnauthorized,
}: {
  schoolId: string;
  canRead: boolean;
  canMaintain: boolean;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const [campusId, setCampusId] = useState<string>();
  const [picked, setPicked] = useState<string[]>([]);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [saving, setSaving] = useState(false);

  const campuses = useQuery({
    queryKey: ["trial-campus-list", schoolId],
    enabled: canRead && !!schoolId,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/enrollment/schools/{schoolId}/campuses", {
          params: { path: { schoolId } },
          signal,
        }),
        "无法读取校区列表",
      ),
  });
  const current = campusId ?? campuses.data?.[0]?.id;
  const mapping = useQuery({
    queryKey: ["campus-trial-courses", current],
    enabled: canRead && !!current,
    queryFn: async ({ signal }) =>
      checked(
        await api.GET("/api/admissions/campuses/{campusId}/trial-courses", {
          params: { path: { campusId: current! } },
          signal,
        }),
        "无法读取校区试听课程",
      ),
  });

  useEffect(() => {
    const items: CampusTrialCourses["items"] = mapping.data?.items ?? [];
    setPicked(
      items.filter((item) => item.selected).map((item) => item.trialCourseId!),
    );
  }, [mapping.data]);

  async function save() {
    if (!current) return;
    setSaving(true);
    setError("");
    setNotice("");
    try {
      const token = await csrf();
      checked(
        await api.PUT("/api/admissions/campuses/{campusId}/trial-courses", {
          params: { path: { campusId: current } },
          headers: { [token.headerName!]: token.token! },
          body: { trialCourseIds: picked },
        }),
        "保存校区试听课程失败",
      );
      setNotice("已保存本校区可预约试听课程。");
      await queryClient.invalidateQueries({
        queryKey: ["campus-trial-courses"],
      });
    } catch (failure) {
      setError(errorMessage(failure, onUnauthorized));
    } finally {
      setSaving(false);
    }
  }

  if (!canRead) {
    return (
      <StateBlock
        title="没有试听查看权限"
        hint="请联系机构管理员在角色模板中授予「试听查看」后再访问。"
      />
    );
  }

  const options = (mapping.data?.items ?? []).map((item) => ({
    label: (
      <Space size={6}>
        <span>{item.name}</span>
        {item.status === "ACTIVE" ? null : <Tag>停用</Tag>}
      </Space>
    ),
    value: item.trialCourseId!,
  }));

  return (
    <Panel ariaLabel="校区可预约试听课程">
      <Space direction="vertical" size={12} style={{ width: "100%" }}>
        {error || campuses.error || mapping.error ? (
          <Alert
            type="error"
            showIcon
            title={error || campuses.error?.message || mapping.error?.message}
          />
        ) : null}
        {notice ? (
          <Alert
            type="success"
            showIcon
            title={notice}
            closable
            onClose={() => setNotice("")}
          />
        ) : null}
        <Space wrap>
          <span>校区</span>
          <Select
            style={{ minWidth: 240 }}
            value={current}
            loading={campuses.isLoading}
            placeholder="选择校区"
            onChange={(value) => {
              setCampusId(String(value));
              setError("");
              setNotice("");
            }}
            options={(campuses.data ?? []).map((campus) => ({
              label: campus.name!,
              value: campus.id!,
            }))}
          />
          <span style={{ color: "var(--ts-muted, #666)" }}>
            勾选后客户在本校区可预约这些试听课程；取消勾选即下架。
          </span>
        </Space>
        {!current ? (
          <StateBlock title="还没有校区" hint="请先在学校下建立校区。" />
        ) : (
          <Space direction="vertical" size={12} style={{ width: "100%" }}>
            <Checkbox.Group
              value={picked}
              onChange={(values) => setPicked(values as string[])}
              options={options}
              disabled={!canMaintain}
            />
            {options.length === 0 ? (
              <span style={{ color: "var(--ts-muted, #666)" }}>
                本校还没有试听课程，请先在「试听课程」页签新建。
              </span>
            ) : null}
            {canMaintain ? (
              <Button
                type="primary"
                loading={saving}
                onClick={() => void save()}
              >
                保存本校区配置
              </Button>
            ) : null}
          </Space>
        )}
      </Space>
    </Panel>
  );
}
