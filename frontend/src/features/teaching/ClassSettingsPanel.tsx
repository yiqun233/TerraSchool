import { useEffect, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Col,
  Descriptions,
  Input,
  InputNumber,
  Modal,
  Row,
  Select,
  Space,
  Statistic,
  Table,
  Tag,
  Typography,
} from "antd";
import { api, csrf, SessionExpired } from "../../shared/http";
import { businessError, errorMessage } from "../shared/commercial";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";

type Curriculum = components["schemas"]["Curriculum"];
type TeacherBrief = components["schemas"]["TeacherBrief"];

/** 班级设置视图：与后端 ClassSettingsView 一一对应（端点尚未进契约，就地定义）。 */
interface ClassSettingsView {
  id: string;
  schoolId: string;
  name: string;
  status: string;
  beginsOn?: string | null;
  endsOn?: string | null;
  capacity?: number | null;
  ownerAccountId?: string | null;
  ownerAccountName?: string | null;
  note?: string | null;
  version: number;
  curricula: CurriculumPlanRow[];
}

interface CurriculumPlanRow {
  curriculumId: string;
  name: string;
  hours: string;
  plannedLessons: number;
  scheduledLessons: number;
}

interface OwnerOption {
  accountId: string;
  login: string;
}

interface LeftKindCount {
  leftKind: string;
  count: number;
}

interface CurriculumProgress {
  curriculumId: string;
  name: string;
  plannedLessons: number;
  scheduledLessons: number;
}

interface RosterStats {
  activeMembers: number;
  leftMembers: number;
  pendingMembers: number;
  capacity?: number | null;
  remainingSeats?: number | null;
  leftKinds: LeftKindCount[];
  curricula: CurriculumProgress[];
}

interface MemberHistoryEntry {
  enrollmentId: string;
  studentName: string;
  joinedOn: string;
  leftOn?: string | null;
  leftKind?: string | null;
  leftReason?: string | null;
  active: boolean;
}

interface MemberHistoryPage {
  items: MemberHistoryEntry[];
  total: number;
  page: number;
  size: number;
}

interface CancelImpact {
  activeMembers: number;
  futureLessons: number;
  settledLessons: number;
  requiresCloseFirst: boolean;
}

interface TeacherCandidate {
  teacherId: string;
  name: string;
  shared: boolean;
}

/** 退出方式的中文名：与后端 left_kind 取值一一对应。 */
const LEFT_KIND_LABEL: Record<string, string> = {
  WITHDRAWN: "退班",
  TRANSFERRED: "转班",
  CLASS_CLOSED: "结班",
  CLASS_CANCELED: "取消",
  MERGED: "合并",
};

const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;
const HOURS_PATTERN = /^\d{1,6}(\.\d{1,2})?$/;

function leftKindLabel(kind?: string | null) {
  if (!kind) return "—";
  return LEFT_KIND_LABEL[kind] ?? kind;
}

function classPath(classId: string, suffix: string) {
  return "/api/teaching/classes/" + classId + suffix;
}

async function readJson<T>(path: string, signal?: AbortSignal): Promise<T> {
  const response = await fetch(path, { credentials: "same-origin", signal });
  if (response.status === 401) throw new SessionExpired();
  if (!response.ok) throw new Error("读取失败，请核对权限后重试。");
  return (await response.json()) as T;
}

/** 写接口：契约里还没有这些端点，因此手写请求，但 CSRF 头与错误码翻译与其它页面一致。 */
async function writeJson<T>(
  method: "POST" | "PUT",
  path: string,
  body: unknown,
  fallback: string,
): Promise<T> {
  const token = await csrf();
  const response = await fetch(path, {
    method,
    credentials: "same-origin",
    headers: {
      "Content-Type": "application/json",
      [token.headerName!]: token.token!,
    },
    body: JSON.stringify(body),
  });
  if (response.status === 401) throw new SessionExpired();
  const payload = (await response.json().catch(() => null)) as unknown;
  if (!response.ok) throw new Error(businessError(payload, fallback));
  return payload as T;
}

/** 名册统计卡：在班/退出/预进班人数与每门课程的计划进度。 */
function RosterStatsCard({
  classId,
  onUnauthorized,
}: {
  classId: string;
  onUnauthorized: () => void;
}) {
  const stats = useQuery({
    queryKey: ["class-roster-stats", classId],
    queryFn: ({ signal }) =>
      readJson<RosterStats>(classPath(classId, "/roster-stats"), signal),
  });
  const data = stats.data;

  return (
    <Card size="small" title="名册统计" style={{ marginBottom: 16 }}>
      {stats.isError ? (
        <Alert
          type="error"
          showIcon
          title={errorMessage(stats.error, onUnauthorized)}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Row gutter={16}>
        <Col span={4}>
          <Statistic
            title="在班人数"
            value={data?.activeMembers ?? 0}
            suffix="人"
          />
        </Col>
        <Col span={4}>
          <Statistic
            title="已退出"
            value={data?.leftMembers ?? 0}
            suffix="人"
          />
        </Col>
        <Col span={4}>
          <Statistic
            title="预进班"
            value={data?.pendingMembers ?? 0}
            suffix="人"
          />
        </Col>
        <Col span={4}>
          <Statistic title="名额" value={data?.capacity ?? 0} suffix="人" />
        </Col>
        <Col span={4}>
          <Statistic
            title="剩余名额"
            value={data?.remainingSeats ?? 0}
            suffix="人"
            valueStyle={{
              color: (data?.remainingSeats ?? 0) > 0 ? undefined : "#cf1322",
            }}
          />
        </Col>
      </Row>
      {(data?.leftKinds.length ?? 0) > 0 ? (
        <Space wrap style={{ marginTop: 12 }}>
          <Typography.Text type="secondary">退出方式：</Typography.Text>
          {data!.leftKinds.map((item) => (
            <Tag key={item.leftKind}>
              {leftKindLabel(item.leftKind)} {item.count} 人
            </Tag>
          ))}
        </Space>
      ) : null}
      <Table
        size="small"
        style={{ marginTop: 12 }}
        rowKey="curriculumId"
        loading={stats.isLoading}
        pagination={false}
        dataSource={data?.curricula ?? []}
        columns={[
          { title: "课程", dataIndex: "name" },
          { title: "计划课次", dataIndex: "plannedLessons", width: 120 },
          { title: "已排课次", dataIndex: "scheduledLessons", width: 120 },
          {
            title: "完成度",
            width: 140,
            render: (_: unknown, row: CurriculumProgress) =>
              row.plannedLessons > 0
                ? Math.min(
                    100,
                    Math.round(
                      (row.scheduledLessons / row.plannedLessons) * 100,
                    ),
                  ) + "%"
                : "—",
          },
        ]}
        locale={{ emptyText: "该班级还没有课程计划" }}
      />
    </Card>
  );
}

/** 成员历史：enrollment_class 全量（含已退出），显示进班日与退出证据。 */
function MemberHistoryTable({
  classId,
  onUnauthorized,
}: {
  classId: string;
  onUnauthorized: () => void;
}) {
  const [page, setPage] = useState(0);
  const history = useQuery({
    queryKey: ["class-member-history", classId, page],
    queryFn: ({ signal }) =>
      readJson<MemberHistoryPage>(
        classPath(classId, "/member-history?page=" + page + "&size=20"),
        signal,
      ),
  });

  return (
    <Card size="small" title="成员历史" style={{ marginBottom: 16 }}>
      {history.isError ? (
        <Alert
          type="error"
          showIcon
          title={errorMessage(history.error, onUnauthorized)}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Table
        size="small"
        rowKey={(row) => row.enrollmentId + "-" + row.joinedOn}
        loading={history.isLoading}
        dataSource={history.data?.items ?? []}
        pagination={{
          current: page + 1,
          pageSize: history.data?.size ?? 20,
          total: history.data?.total ?? 0,
          showSizeChanger: false,
          onChange: (next) => setPage(next - 1),
        }}
        columns={[
          { title: "学员", dataIndex: "studentName" },
          { title: "进班日", dataIndex: "joinedOn", width: 120 },
          {
            title: "退出日",
            dataIndex: "leftOn",
            width: 120,
            render: (value?: string) => value || "—",
          },
          {
            title: "状态",
            width: 90,
            render: (_: unknown, row: MemberHistoryEntry) =>
              row.active ? <Tag color="green">在班</Tag> : <Tag>已退出</Tag>,
          },
          {
            title: "退出方式",
            width: 100,
            render: (_: unknown, row: MemberHistoryEntry) =>
              row.active ? "—" : leftKindLabel(row.leftKind),
          },
          {
            title: "退出原因",
            dataIndex: "leftReason",
            render: (value?: string) => value || "—",
          },
        ]}
        locale={{ emptyText: "该班级还没有在班或退出记录" }}
      />
    </Card>
  );
}

interface PlanRow {
  curriculumId: string;
  name: string;
  hours: string;
  plannedLessons: number;
  scheduledLessons: number;
}

/** 课程计划：集合替换，课时沿用 hours，计划课次用 planned_lessons。 */
function CurriculumPlanEditor({
  classId,
  view,
  canMaintain,
  onChanged,
  onError,
  onUnauthorized,
}: {
  classId: string;
  view: ClassSettingsView;
  canMaintain: boolean;
  onChanged: () => void;
  onError: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const [rows, setRows] = useState<PlanRow[]>([]);
  const [adding, setAdding] = useState<string | undefined>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => {
    setRows(
      view.curricula.map((row) => ({
        curriculumId: row.curriculumId,
        name: row.name,
        hours: row.hours,
        plannedLessons: row.plannedLessons,
        scheduledLessons: row.scheduledLessons,
      })),
    );
    setError("");
  }, [view]);

  const catalog = useQuery({
    queryKey: ["curriculum-catalog", view.schoolId],
    enabled: canMaintain,
    queryFn: async ({ signal }): Promise<Curriculum[]> => {
      const { data, response } = await api.GET("/api/product/catalog", {
        params: { query: { schoolId: view.schoolId } },
        signal,
      });
      if (response.status === 401) throw new SessionExpired();
      if (!response.ok || !data)
        throw new Error("无法读取课程目录，请稍后重试");
      return data.curricula ?? [];
    },
  });

  const options = useMemo(() => {
    const used = new Set(rows.map((row) => row.curriculumId));
    return (catalog.data ?? [])
      .filter((item) => item.id && !used.has(item.id))
      .map((item) => ({ value: item.id!, label: item.name ?? item.id! }));
  }, [catalog.data, rows]);

  function add() {
    if (!adding) return;
    const found = (catalog.data ?? []).find((item) => item.id === adding);
    setRows([
      ...rows,
      {
        curriculumId: adding,
        name: found?.name ?? adding,
        hours: "0.00",
        plannedLessons: 0,
        scheduledLessons: 0,
      },
    ]);
    setAdding(undefined);
  }

  async function save() {
    if (!canMaintain || busy) return;
    for (const row of rows) {
      if (!HOURS_PATTERN.test(row.hours.trim())) {
        setError("课程「" + row.name + "」的课时需为不超过两位小数的非负数。");
        return;
      }
    }
    setBusy(true);
    setError("");
    try {
      await writeJson<CurriculumPlanRow[]>(
        "PUT",
        classPath(classId, "/curriculum-plan"),
        {
          requestId: newRequestId(),
          expectedVersion: view.version,
          items: rows.map((row) => ({
            curriculumId: row.curriculumId,
            hours: row.hours.trim(),
            plannedLessons: row.plannedLessons,
          })),
        },
        "保存课程计划失败：若有课次仍在使用该课程，请先调整课次。",
      );
      onError("");
      onChanged();
    } catch (failure) {
      const message = errorMessage(failure, onUnauthorized);
      setError(message);
      onError(message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card size="small" title="课程计划" style={{ marginBottom: 16 }}>
      <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
        计划课次用于统计进度；课时沿用课程课时口径。被课次引用的课程不能直接从计划里删除。
      </Typography.Paragraph>
      {error ? (
        <Alert
          type="error"
          showIcon
          title={error}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Table
        size="small"
        rowKey="curriculumId"
        pagination={false}
        dataSource={rows}
        columns={[
          { title: "课程", dataIndex: "name" },
          {
            title: "课时",
            width: 140,
            render: (_: unknown, row: PlanRow) => (
              <Input
                size="small"
                value={row.hours}
                disabled={!canMaintain}
                onChange={(event) =>
                  setRows((current) =>
                    current.map((item) =>
                      item.curriculumId === row.curriculumId
                        ? { ...item, hours: event.target.value }
                        : item,
                    ),
                  )
                }
              />
            ),
          },
          {
            title: "计划课次",
            width: 160,
            render: (_: unknown, row: PlanRow) => (
              <InputNumber
                size="small"
                min={0}
                max={10000}
                precision={0}
                value={row.plannedLessons}
                disabled={!canMaintain}
                onChange={(value) =>
                  setRows((current) =>
                    current.map((item) =>
                      item.curriculumId === row.curriculumId
                        ? { ...item, plannedLessons: Number(value ?? 0) }
                        : item,
                    ),
                  )
                }
              />
            ),
          },
          { title: "已排课次", dataIndex: "scheduledLessons", width: 100 },
          {
            title: "操作",
            width: 80,
            render: (_: unknown, row: PlanRow) => (
              <Button
                size="small"
                danger
                disabled={!canMaintain || busy}
                onClick={() =>
                  setRows((current) =>
                    current.filter(
                      (item) => item.curriculumId !== row.curriculumId,
                    ),
                  )
                }
              >
                移除
              </Button>
            ),
          },
        ]}
        locale={{ emptyText: "该班级还没有课程计划" }}
      />
      <Space wrap style={{ marginTop: 12 }}>
        <Select
          style={{ width: 260 }}
          placeholder="选择要加入计划的课程"
          value={adding}
          onChange={(value: string) => setAdding(value)}
          options={options}
          disabled={!canMaintain || options.length === 0}
          showSearch
          optionFilterProp="label"
        />
        <Button onClick={add} disabled={!canMaintain || !adding}>
          加入计划
        </Button>
        <Button
          type="primary"
          loading={busy}
          disabled={!canMaintain}
          onClick={() => void save()}
        >
          保存课程计划
        </Button>
      </Space>
    </Card>
  );
}

/** 教师候选：该班排课时只在这批教师里选；留空表示从全校教师里选。 */
function TeacherCandidatesEditor({
  classId,
  schoolId,
  canMaintain,
  onError,
  onUnauthorized,
}: {
  classId: string;
  schoolId: string;
  canMaintain: boolean;
  onError: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const [selected, setSelected] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const candidates = useQuery({
    queryKey: ["class-teacher-candidates", classId],
    queryFn: ({ signal }) =>
      readJson<TeacherCandidate[]>(
        classPath(classId, "/teacher-candidates"),
        signal,
      ),
  });

  const teachers = useQuery({
    queryKey: ["teaching-school-teachers", schoolId],
    enabled: canMaintain,
    queryFn: async ({ signal }): Promise<TeacherBrief[]> => {
      const { data, response } = await api.GET(
        "/api/teaching/schools/{schoolId}/teachers",
        {
          params: { path: { schoolId } },
          signal,
        },
      );
      if (response.status === 401) throw new SessionExpired();
      if (!response.ok || !data)
        throw new Error("无法读取教师名单，请稍后重试");
      return data;
    },
  });

  useEffect(() => {
    setSelected((candidates.data ?? []).map((item) => item.teacherId));
  }, [candidates.data]);

  async function save() {
    if (!canMaintain || busy) return;
    if (selected.length > 100) {
      setError("候选教师最多 100 人。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      await writeJson<TeacherCandidate[]>(
        "PUT",
        classPath(classId, "/teacher-candidates"),
        { requestId: newRequestId(), teacherIds: selected },
        "保存教师候选失败，请核对教师是否在本校启用。",
      );
      onError("");
      await candidates.refetch();
    } catch (failure) {
      const message = errorMessage(failure, onUnauthorized);
      setError(message);
      onError(message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card size="small" title="教师候选" style={{ marginBottom: 16 }}>
      <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
        留空表示自动排课可以从全校教师里挑；一旦选定，该班自动排课只在这些教师中挑选，并且仍会校验可授课程。
      </Typography.Paragraph>
      {error ? (
        <Alert
          type="error"
          showIcon
          title={error}
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {(teachers.data ?? []).length === 0 && canMaintain ? (
        <Alert
          type="warning"
          showIcon
          title="本校暂无启用中的教师。"
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Select
        mode="multiple"
        style={{ width: "100%" }}
        placeholder="选择该班的候选教师（最多 100 人）"
        value={selected}
        onChange={(value: string[]) => setSelected(value)}
        options={(teachers.data ?? []).map((item) => ({
          value: item.id!,
          label: item.name ?? item.id!,
        }))}
        disabled={!canMaintain}
        showSearch
        optionFilterProp="label"
        maxTagCount="responsive"
      />
      <Space wrap style={{ marginTop: 12 }}>
        <Button
          type="primary"
          loading={busy}
          disabled={!canMaintain}
          onClick={() => void save()}
        >
          保存教师候选
        </Button>
        <Typography.Text type="secondary">
          已选 {selected.length} 人（含共享教师）
        </Typography.Text>
      </Space>
    </Card>
  );
}

const STATUS_LABEL: Record<string, string> = {
  DRAFT: "草稿",
  ACTIVE: "新班",
  STARTED: "开课中",
  CLOSED: "已结班",
  CANCELED: "已取消",
};

const STATUS_COLOR: Record<string, string> = {
  DRAFT: "default",
  ACTIVE: "processing",
  STARTED: "success",
  CLOSED: "default",
  CANCELED: "error",
};

/** 班级设置：基本信息、续期、重新开班、名册统计、成员历史、课程计划、教师候选与取消影响预览。 */
export function ClassSettingsPanel({
  classId,
  canMaintain,
  onError,
  onUnauthorized,
}: {
  classId: string;
  canMaintain: boolean;
  onError: (message: string) => void;
  onUnauthorized: () => void;
}) {
  const queryClient = useQueryClient();
  const settings = useQuery({
    queryKey: ["class-settings", classId],
    queryFn: ({ signal }) =>
      readJson<ClassSettingsView>(classPath(classId, "/settings"), signal),
  });
  const view = settings.data;
  const owners = useQuery({
    queryKey: ["class-owner-options", classId],
    enabled: canMaintain,
    queryFn: ({ signal }) =>
      readJson<OwnerOption[]>(classPath(classId, "/owner-options"), signal),
  });

  const [name, setName] = useState("");
  const [owner, setOwner] = useState<string | undefined>();
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [extendOpen, setExtendOpen] = useState(false);
  const [extendDate, setExtendDate] = useState("");
  const [extendReason, setExtendReason] = useState("");
  const [reopenOpen, setReopenOpen] = useState(false);
  const [reopenReason, setReopenReason] = useState("");
  const [impactOpen, setImpactOpen] = useState(false);
  const [impact, setImpact] = useState<CancelImpact | undefined>();
  const [impactLoading, setImpactLoading] = useState(false);

  useEffect(() => {
    if (!view) return;
    setName(view.name);
    setOwner(view.ownerAccountId ?? undefined);
    setNote(view.note ?? "");
  }, [view]);

  const ownerOptions = useMemo(() => {
    const options: { value: string; label: string }[] = [
      { value: "", label: "未指定（清空责任人）" },
      ...(owners.data ?? []).map((item) => ({
        value: item.accountId,
        label: item.login,
      })),
    ];
    if (
      view?.ownerAccountId &&
      !options.some((item) => item.value === view.ownerAccountId)
    ) {
      options.push({
        value: view.ownerAccountId,
        label: view.ownerAccountName ?? view.ownerAccountId,
      });
    }
    return options;
  }, [owners.data, view]);

  function failed(failure: unknown) {
    const message = errorMessage(failure, onUnauthorized);
    setError(message);
    onError(message);
  }

  function reload() {
    void queryClient.invalidateQueries({
      queryKey: ["class-settings", classId],
    });
    void queryClient.invalidateQueries({
      queryKey: ["class-roster-stats", classId],
    });
    void queryClient.invalidateQueries({
      queryKey: ["class-member-history", classId],
    });
  }

  async function save() {
    if (!canMaintain || !view || busy) return;
    const trimmed = name.trim();
    if (!trimmed) {
      setError("班级名称不能为空。");
      return;
    }
    if (note.length > 500) {
      setError("备注最多 500 字。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      await writeJson<ClassSettingsView>(
        "PUT",
        classPath(classId, "/settings"),
        {
          requestId: newRequestId(),
          expectedVersion: view.version,
          name: trimmed,
          ownerAccountId: owner ?? null,
          note,
        },
        "保存班级设置失败，请刷新后重试。",
      );
      onError("");
      reload();
    } catch (failure) {
      failed(failure);
    } finally {
      setBusy(false);
    }
  }

  async function extend() {
    if (!view || busy) return;
    const target = extendDate.trim();
    if (!DATE_PATTERN.test(target)) {
      setError("请输入 YYYY-MM-DD 格式的新结束日期。");
      return;
    }
    if (!extendReason.trim()) {
      setError("请填写延期原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      await writeJson<ClassSettingsView>(
        "POST",
        classPath(classId, "/extend-plan"),
        {
          requestId: newRequestId(),
          expectedVersion: view.version,
          newEndsOn: target,
          reason: extendReason.trim(),
        },
        "延期失败，请刷新后重试。",
      );
      setExtendOpen(false);
      setExtendDate("");
      setExtendReason("");
      onError("");
      reload();
    } catch (failure) {
      failed(failure);
    } finally {
      setBusy(false);
    }
  }

  async function reopen() {
    if (busy) return;
    if (!reopenReason.trim()) {
      setError("请填写重新开班原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      await writeJson<ClassSettingsView>(
        "POST",
        classPath(classId, "/reopen"),
        { requestId: newRequestId(), reason: reopenReason.trim() },
        "重新开班失败，请稍后重试。",
      );
      setReopenOpen(false);
      setReopenReason("");
      onError("");
      reload();
    } catch (failure) {
      failed(failure);
    } finally {
      setBusy(false);
    }
  }

  async function previewImpact() {
    if (impactLoading) return;
    setImpactLoading(true);
    setError("");
    try {
      setImpact(
        await readJson<CancelImpact>(classPath(classId, "/cancel-impact")),
      );
      setImpactOpen(true);
    } catch (failure) {
      failed(failure);
    } finally {
      setImpactLoading(false);
    }
  }

  if (settings.isLoading) {
    return (
      <Card size="small">
        <Typography.Text type="secondary">正在读取班级设置…</Typography.Text>
      </Card>
    );
  }
  if (settings.isError || !view) {
    return (
      <Card size="small">
        <Alert
          type="error"
          showIcon
          title={errorMessage(settings.error, onUnauthorized)}
        />
      </Card>
    );
  }

  const extendable = view.status === "ACTIVE" || view.status === "STARTED";

  return (
    <div>
      <Card size="small" title="基本信息" style={{ marginBottom: 16 }}>
        {error ? (
          <Alert
            type="error"
            showIcon
            title={error}
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Descriptions column={3} size="small" bordered>
          <Descriptions.Item label="班级状态">
            <Tag color={STATUS_COLOR[view.status] ?? "default"}>
              {STATUS_LABEL[view.status] ?? view.status}
            </Tag>
          </Descriptions.Item>
          <Descriptions.Item label="起止日期">
            {(view.beginsOn || "未排定") + " 至 " + (view.endsOn || "未排定")}
          </Descriptions.Item>
          <Descriptions.Item label="名额">
            {view.capacity ?? "不限"}
          </Descriptions.Item>
          <Descriptions.Item label="责任人">
            {view.ownerAccountName ?? "未指定"}
          </Descriptions.Item>
          <Descriptions.Item label="版本">{view.version}</Descriptions.Item>
          <Descriptions.Item label="备注">{view.note || "—"}</Descriptions.Item>
        </Descriptions>
        <Row gutter={12} style={{ marginTop: 16 }}>
          <Col span={7}>
            <Typography.Text type="secondary">班级名称</Typography.Text>
            <Input
              value={name}
              maxLength={100}
              disabled={!canMaintain}
              onChange={(event) => setName(event.target.value)}
            />
          </Col>
          <Col span={7}>
            <Typography.Text type="secondary">
              责任人（本校具备教务读取的账号）
            </Typography.Text>
            <Select
              style={{ width: "100%" }}
              placeholder="未指定"
              value={owner ?? null}
              disabled={!canMaintain}
              loading={owners.isLoading}
              onChange={(value?: string) => setOwner(value)}
              options={ownerOptions}
              showSearch
              optionFilterProp="label"
            />
          </Col>
          <Col span={10}>
            <Typography.Text type="secondary">备注</Typography.Text>
            <Input.TextArea
              value={note}
              rows={1}
              maxLength={500}
              disabled={!canMaintain}
              onChange={(event) => setNote(event.target.value)}
            />
          </Col>
        </Row>
        <Space wrap style={{ marginTop: 12 }}>
          <Button
            type="primary"
            loading={busy}
            disabled={!canMaintain}
            onClick={() => void save()}
          >
            保存设置
          </Button>
          <Button
            disabled={!canMaintain || !extendable}
            onClick={() => {
              setExtendDate("");
              setExtendReason("");
              setExtendOpen(true);
            }}
          >
            续期
          </Button>
          <Button
            disabled={!canMaintain || view.status !== "CLOSED"}
            onClick={() => setReopenOpen(true)}
          >
            重新开班
          </Button>
          <Button loading={impactLoading} onClick={() => void previewImpact()}>
            取消影响预览
          </Button>
        </Space>
        <Alert
          type="info"
          showIcon
          style={{ marginTop: 12 }}
          title="结班与取消不会自动补偿或结转剩余课时"
          description="剩余课时、退费与补课请走退费与补课流程处理；重新开班只把班级回到新班状态，不恢复原有在班成员，需要重新审核与开班。"
        />
      </Card>
      <RosterStatsCard classId={classId} onUnauthorized={onUnauthorized} />
      <MemberHistoryTable classId={classId} onUnauthorized={onUnauthorized} />
      <CurriculumPlanEditor
        classId={classId}
        view={view}
        canMaintain={canMaintain}
        onChanged={reload}
        onError={onError}
        onUnauthorized={onUnauthorized}
      />
      <TeacherCandidatesEditor
        classId={classId}
        schoolId={view.schoolId}
        canMaintain={canMaintain}
        onError={onError}
        onUnauthorized={onUnauthorized}
      />
      <Modal
        open={extendOpen}
        title="班级续期"
        onCancel={() => setExtendOpen(false)}
        onOk={() => void extend()}
        okText="确认延期"
        confirmLoading={busy}
        destroyOnHidden
      >
        <Space direction="vertical" style={{ width: "100%" }}>
          <Typography.Text type="secondary">
            {"当前结束日期：" +
              (view.endsOn || "未排定") +
              "；新结束日期必须晚于它。"}
          </Typography.Text>
          <Input
            placeholder="新结束日期 YYYY-MM-DD"
            value={extendDate}
            onChange={(event) => setExtendDate(event.target.value)}
          />
          <Input
            placeholder="延期原因（必填）"
            value={extendReason}
            maxLength={200}
            onChange={(event) => setExtendReason(event.target.value)}
          />
          <Typography.Text type="secondary">
            延期不改变已排课次，也不会阻断排课。
          </Typography.Text>
        </Space>
      </Modal>
      <Modal
        open={reopenOpen}
        title="重新开班"
        onCancel={() => setReopenOpen(false)}
        onOk={() => void reopen()}
        okText="确认重新开班"
        confirmLoading={busy}
        destroyOnHidden
      >
        <Space direction="vertical" style={{ width: "100%" }}>
          <Alert
            type="warning"
            showIcon
            title="重新开班会让班级回到新班状态，需要重新审核与开班，原在班成员不会自动恢复。"
          />
          <Input
            placeholder="重新开班原因（必填）"
            value={reopenReason}
            maxLength={200}
            onChange={(event) => setReopenReason(event.target.value)}
          />
        </Space>
      </Modal>
      <Modal
        open={impactOpen}
        title="取消班级影响预览"
        onCancel={() => setImpactOpen(false)}
        footer={[
          <Button key="close" onClick={() => setImpactOpen(false)}>
            关闭
          </Button>,
        ]}
      >
        <Descriptions column={1} size="small" bordered>
          <Descriptions.Item label="在班人数">
            {impact?.activeMembers ?? 0}
          </Descriptions.Item>
          <Descriptions.Item label="未来未上课次">
            {impact?.futureLessons ?? 0}
          </Descriptions.Item>
          <Descriptions.Item label="已结算课次">
            {impact?.settledLessons ?? 0}
          </Descriptions.Item>
          <Descriptions.Item label="需先结班">
            {impact?.requiresCloseFirst ? "是，开课中的班级需先结班" : "否"}
          </Descriptions.Item>
        </Descriptions>
        <Alert
          type="warning"
          showIcon
          style={{ marginTop: 12 }}
          title="取消班级只做状态变更，不自动补偿或结转课时"
        />
      </Modal>
    </div>
  );
}
