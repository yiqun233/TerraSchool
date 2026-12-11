import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Input,
  Popconfirm,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { businessError, checked, errorMessage } from "../shared/commercial";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";

type TeacherBrief = components["schemas"]["TeacherBrief"];
type TeacherAvailabilityView = components["schemas"]["TeacherAvailabilityView"];

const WEEKDAY_OPTIONS = [
  { value: 1, label: "周一" },
  { value: 2, label: "周二" },
  { value: 3, label: "周三" },
  { value: 4, label: "周四" },
  { value: 5, label: "周五" },
  { value: 6, label: "周六" },
  { value: 7, label: "周日" },
];

const TIME_PATTERN = /^([01]\d|2[0-3]):[0-5]\d$/;
const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;

function isoDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

function weekdayLabel(value?: number) {
  return WEEKDAY_OPTIONS.find((item) => item.value === value)?.label ?? "—";
}

/** 一条周内可授时段；批量维护时多行一起提交。 */
type RangeRow = {
  key: string;
  weekday: number;
  startsAt: string;
  endsAt: string;
};

function newRange(): RangeRow {
  return {
    key: newRequestId(),
    weekday: 1,
    startsAt: "09:00",
    endsAt: "12:00",
  };
}

/**
 * 教师可授时段：按教师 × 周内时段 × 生效区间维护周期模板。
 *
 * 模板只作排课候选提示与冲突提示，不硬性阻断排课；可批量给多名教师建模板，
 * 也可把一名教师未撤销的模板整体复制给其他教师。
 */
export function TeacherAvailabilityTab({
  schoolId,
  canMaintain,
  onError,
  onMessage,
  onUnauthorized,
}: {
  schoolId: string;
  canMaintain: boolean;
  onError: (message: string) => void;
  onMessage: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const [teacherIds, setTeacherIds] = useState<string[]>([]);
  const [ranges, setRanges] = useState<RangeRow[]>(() => [newRange()]);
  const [effectiveFrom, setEffectiveFrom] = useState(() => isoDate(new Date()));
  const [effectiveTo, setEffectiveTo] = useState("");
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [listTeacherId, setListTeacherId] = useState<string>();
  const [listWeekday, setListWeekday] = useState<number>();
  const [copyFrom, setCopyFrom] = useState<string>();
  const [copyTo, setCopyTo] = useState<string[]>([]);

  const teachers = useQuery({
    queryKey: ["teaching-teachers", schoolId],
    queryFn: async ({ signal }): Promise<TeacherBrief[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/teachers",
        { params: { path: { schoolId } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教师");
      return data;
    },
  });

  const teacherRows = teachers.data ?? [];
  const teacherOptions = teacherRows.map((item) => ({
    value: item.id!,
    label: item.name,
  }));
  const currentTeacher = listTeacherId ?? teacherRows[0]?.id;

  const availabilities = useQuery({
    queryKey: ["teacher-availability", currentTeacher, listWeekday],
    enabled: Boolean(currentTeacher),
    queryFn: async ({ signal }): Promise<TeacherAvailabilityView[]> => {
      const result = await api.GET("/api/teaching/teacher-availability", {
        params: {
          query: { teacherId: currentTeacher!, weekday: listWeekday },
        },
        signal,
      });
      return checked(result, "无法读取教师可授时段");
    },
  });

  function updateRange(key: string, patch: Partial<RangeRow>) {
    setRanges((current) =>
      current.map((item) => (item.key === key ? { ...item, ...patch } : item)),
    );
  }

  function validateBatch() {
    if (teacherIds.length === 0) return "请至少选择一名教师。";
    if (ranges.length === 0) return "请至少填写一条周内时段。";
    if (ranges.length > 20) return "一次最多 20 条周内时段。";
    for (const range of ranges) {
      if (
        !TIME_PATTERN.test(range.startsAt) ||
        !TIME_PATTERN.test(range.endsAt)
      )
        return "时间格式应为 HH:mm，例如 09:00。";
      if (range.startsAt >= range.endsAt) return "结束时间必须晚于开始时间。";
    }
    if (!DATE_PATTERN.test(effectiveFrom))
      return "生效开始日期格式应为 YYYY-MM-DD。";
    if (effectiveTo && !DATE_PATTERN.test(effectiveTo))
      return "生效结束日期格式应为 YYYY-MM-DD，或留空表示长期有效。";
    if (effectiveTo && effectiveTo < effectiveFrom)
      return "生效结束日期不能早于开始日期。";
    return "";
  }

  async function saveBatch() {
    if (!canMaintain || busy) return;
    const problem = validateBatch();
    if (problem) {
      onError(problem);
      return;
    }
    setBusy(true);
    onError("");
    try {
      const token = await csrf();
      const created = checked(
        await api.POST("/api/teaching/teacher-availability/batch", {
          headers: { [token.headerName!]: token.token! },
          body: {
            schoolId,
            teacherIds,
            weekdayRanges: ranges.map((range) => ({
              weekday: range.weekday,
              startsAt: range.startsAt,
              endsAt: range.endsAt,
            })),
            effectiveFrom,
            effectiveTo: effectiveTo || undefined,
            note: note.trim() || undefined,
            requestId: newRequestId(),
          },
        }),
        "保存教师可授时段失败",
      );
      onMessage(
        `已新增 ${created.length} 条可授时段；完全相同的模板会自动跳过。`,
      );
      await availabilities.refetch();
    } catch (failure) {
      onError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function copyTemplates() {
    if (!canMaintain || busy) return;
    if (!copyFrom) {
      onError("请选择来源教师。");
      return;
    }
    if (copyTo.length === 0) {
      onError("请选择至少一名目标教师。");
      return;
    }
    setBusy(true);
    onError("");
    try {
      const token = await csrf();
      const created = checked(
        await api.POST("/api/teaching/teacher-availability/copy", {
          headers: { [token.headerName!]: token.token! },
          body: {
            fromTeacherId: copyFrom,
            toTeacherIds: copyTo,
            requestId: newRequestId(),
          },
        }),
        "复制教师可授时段失败",
      );
      onMessage(
        `已复制 ${created.length} 条可授时段；目标教师已有的相同模板会跳过。`,
      );
      await availabilities.refetch();
    } catch (failure) {
      onError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  async function revoke(id: string) {
    if (!canMaintain || busy) return;
    setBusy(true);
    try {
      const token = await csrf();
      const { response, error } = await api.DELETE(
        "/api/teaching/teacher-availability/{id}",
        {
          headers: { [token.headerName!]: token.token! },
          params: { path: { id } },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok)
        throw new Error(businessError(error, "撤销可授时段失败"));
      onMessage("已撤销该可授时段，之后的排课提示不再按它判断。");
      await availabilities.refetch();
    } catch (failure) {
      onError(errorMessage(failure, onUnauthorized));
    } finally {
      setBusy(false);
    }
  }

  const rows = availabilities.data ?? [];

  return (
    <div>
      <Alert
        type="info"
        showIcon
        title="可授时段只作排课提示，不硬性阻断"
        description="排课候选与冲突提示会给出「不在教师可授时段」的警告；撤销后不再参与判断，已排课次不会被改动。"
        style={{ marginBottom: 12 }}
      />
      <Typography.Text strong>批量维护</Typography.Text>
      <Space direction="vertical" style={{ width: "100%", marginTop: 8 }}>
        <Select
          mode="multiple"
          style={{ width: "100%" }}
          value={teacherIds}
          onChange={setTeacherIds}
          options={teacherOptions}
          placeholder="选择教师（可多选）"
          disabled={!canMaintain}
          showSearch
          optionFilterProp="label"
        />
        {ranges.map((range) => (
          <Space key={range.key} wrap>
            <Select
              style={{ width: 110 }}
              value={range.weekday}
              onChange={(value: number) =>
                updateRange(range.key, { weekday: value })
              }
              options={WEEKDAY_OPTIONS}
              disabled={!canMaintain}
            />
            <Input
              style={{ width: 100 }}
              value={range.startsAt}
              onChange={(event) =>
                updateRange(range.key, { startsAt: event.target.value })
              }
              placeholder="09:00"
              disabled={!canMaintain}
            />
            <Typography.Text type="secondary">至</Typography.Text>
            <Input
              style={{ width: 100 }}
              value={range.endsAt}
              onChange={(event) =>
                updateRange(range.key, { endsAt: event.target.value })
              }
              placeholder="12:00"
              disabled={!canMaintain}
            />
            <Button
              size="small"
              danger
              disabled={!canMaintain || ranges.length <= 1}
              onClick={() =>
                setRanges((current) =>
                  current.filter((item) => item.key !== range.key),
                )
              }
            >
              删除
            </Button>
          </Space>
        ))}
        <Space wrap>
          <Button
            size="small"
            disabled={!canMaintain || ranges.length >= 20}
            onClick={() => setRanges((current) => [...current, newRange()])}
          >
            添加时段
          </Button>
          <Input
            style={{ width: 150 }}
            value={effectiveFrom}
            onChange={(event) => setEffectiveFrom(event.target.value.trim())}
            placeholder="生效开始 YYYY-MM-DD"
            disabled={!canMaintain}
          />
          <Input
            style={{ width: 150 }}
            value={effectiveTo}
            onChange={(event) => setEffectiveTo(event.target.value.trim())}
            placeholder="生效结束（可留空）"
            disabled={!canMaintain}
          />
          <Input
            style={{ width: 220 }}
            value={note}
            onChange={(event) => setNote(event.target.value)}
            placeholder="备注（可选，最多 200 字）"
            maxLength={200}
            disabled={!canMaintain}
          />
          <Button
            type="primary"
            loading={busy}
            disabled={!canMaintain}
            onClick={() => void saveBatch()}
          >
            保存批量模板
          </Button>
        </Space>
      </Space>
      <Typography.Title level={5} style={{ marginTop: 20 }}>
        已有模板
      </Typography.Title>
      <Space wrap style={{ marginBottom: 8 }}>
        <Select
          style={{ width: 200 }}
          value={currentTeacher}
          onChange={setListTeacherId}
          options={teacherOptions}
          placeholder="选择教师查看"
          showSearch
          optionFilterProp="label"
        />
        <Select
          style={{ width: 120 }}
          allowClear
          value={listWeekday}
          onChange={setListWeekday}
          options={WEEKDAY_OPTIONS}
          placeholder="全部周内"
        />
        <Button
          onClick={() => void availabilities.refetch()}
          loading={availabilities.isFetching}
        >
          刷新
        </Button>
      </Space>
      <Table
        size="small"
        rowKey="id"
        dataSource={rows}
        loading={availabilities.isLoading}
        pagination={false}
        columns={[
          {
            title: "星期",
            width: 80,
            render: (_: unknown, row: TeacherAvailabilityView) =>
              weekdayLabel(row.weekday),
          },
          {
            title: "时段",
            width: 130,
            render: (_: unknown, row: TeacherAvailabilityView) =>
              `${row.startsAt ?? ""}–${row.endsAt ?? ""}`,
          },
          {
            title: "生效区间",
            width: 200,
            render: (_: unknown, row: TeacherAvailabilityView) =>
              `${row.effectiveFrom ?? "—"} 至 ${row.effectiveTo ?? "长期"}`,
          },
          {
            title: "备注",
            dataIndex: "note",
            render: (value?: string) =>
              value || <Typography.Text type="secondary">—</Typography.Text>,
          },
          {
            title: "操作",
            width: 100,
            render: (_: unknown, row: TeacherAvailabilityView) => (
              <Popconfirm
                title="撤销这条可授时段？"
                description="撤销后不再参与排课提示，历史课次不受影响。"
                onConfirm={() => void revoke(row.id!)}
                okText="撤销"
                cancelText="取消"
                disabled={!canMaintain || busy}
              >
                <Button size="small" danger disabled={!canMaintain || busy}>
                  撤销
                </Button>
              </Popconfirm>
            ),
          },
        ]}
        locale={{ emptyText: "该教师还没有可授时段模板" }}
      />
      <Typography.Title level={5} style={{ marginTop: 20 }}>
        复制到其他教师
      </Typography.Title>
      <Space wrap>
        <Select
          style={{ width: 200 }}
          value={copyFrom}
          onChange={setCopyFrom}
          options={teacherOptions}
          placeholder="来源教师"
          showSearch
          optionFilterProp="label"
          disabled={!canMaintain}
        />
        <Select
          mode="multiple"
          style={{ width: 320 }}
          value={copyTo}
          onChange={setCopyTo}
          options={teacherOptions}
          placeholder="目标教师（可多选）"
          showSearch
          optionFilterProp="label"
          disabled={!canMaintain}
        />
        <Button
          loading={busy}
          disabled={!canMaintain}
          onClick={() => void copyTemplates()}
        >
          复制模板
        </Button>
      </Space>
    </div>
  );
}
