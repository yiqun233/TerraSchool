import { useEffect, useRef, useState } from "react";
import {
  Alert,
  Button,
  Input,
  Modal,
  Radio,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";
import { StatusTag } from "../../shared/ui/Page";

type Resource = components["schemas"]["ResourceView"];
type Preview = components["schemas"]["RoomLifecyclePreview"];
type Impact = components["schemas"]["RoomLifecycleImpact"];
type Lesson = components["schemas"]["RoomCapacityLesson"];
type Result = components["schemas"]["RoomLifecycleResult"];
type Item = components["schemas"]["RoomLifecycleItem"];

type ActiveTarget = "KEEP" | "ENABLE" | "DISABLE";
type EffectiveTarget = "KEEP" | "PERMANENT" | "PERIOD";

/** 预览时冻结的目标；确认只按这份目标和预览返回值组装请求，不再读取当前控件。 */
type TargetDraft = {
  active?: boolean;
  effectiveMode: EffectiveTarget;
  effectiveFrom?: string;
  effectiveTo?: string;
};

type PreviewInput = TargetDraft & {
  schoolId: string;
  roomIds: string[];
};

/** 初次提交或待重放的完整载荷；部分成功和结果未知都原样重放同一请求身份。 */
type BatchPayload = {
  requestId: string;
  schoolId: string;
  rooms: {
    roomId: string;
    expectedVersion: number;
    impactToken?: string;
  }[];
  active?: boolean;
  effectiveMode: EffectiveTarget;
  effectiveFrom?: string;
  effectiveTo?: string;
};

const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;

/**
 * 教室有效期只描述持久事实，首尾日都包含。
 *
 * <p>两个日期都为空表示长期有效；单边缺失属于异常存量，明确显示不完整而不是静默推断长期。
 */
export function effectivePeriodLabel(
  from?: string | null,
  to?: string | null,
  status?: string | null,
): string {
  if (from && to) return `${from} 至 ${to}（含首尾日）`;
  if (!from && !to)
    return status === "INCOMPLETE" ? "有效期不完整，需核对" : "长期有效";
  return "有效期不完整，需核对";
}

/** 只把明确选择的启停目标转成请求值；保持时不发送 active。 */
function activeValue(target: ActiveTarget): boolean | undefined {
  if (target === "ENABLE") return true;
  if (target === "DISABLE") return false;
  return undefined;
}

function isValidDateText(value: string): boolean {
  if (!DATE_PATTERN.test(value)) return false;
  const [year, month, day] = value.split("-").map(Number);
  const date = new Date(Date.UTC(year, month - 1, day));
  return (
    date.getUTCFullYear() === year &&
    date.getUTCMonth() === month - 1 &&
    date.getUTCDate() === day
  );
}

function validateTarget(target: TargetDraft): string | null {
  if (target.active === undefined && target.effectiveMode === "KEEP")
    return "请至少选择一项启停或有效期目标。";
  if (
    target.effectiveMode === "KEEP" &&
    (target.effectiveFrom != null || target.effectiveTo != null)
  )
    return "保持不变时不能提交有效期。";
  if (
    target.effectiveMode === "PERMANENT" &&
    (target.effectiveFrom != null || target.effectiveTo != null)
  )
    return "长期有效不能提交起止日期。";
  if (target.effectiveMode === "PERIOD") {
    const from = target.effectiveFrom?.trim() ?? "";
    const to = target.effectiveTo?.trim() ?? "";
    if (!from || !to) return "指定期间需要填写开始和结束日期。";
    if (!isValidDateText(from) || !isValidDateText(to))
      return "有效期日期须为 YYYY-MM-DD 格式的有效日期。";
    if (from > to) return "有效期开始不能晚于结束日期。";
  }
  return null;
}

function readTarget(
  activeTarget: ActiveTarget,
  effectiveTarget: EffectiveTarget,
  fromText: string,
  toText: string,
): { target?: TargetDraft; error?: string } {
  const from = fromText.trim();
  const to = toText.trim();
  const value = activeValue(activeTarget);
  const target: TargetDraft = {
    ...(value !== undefined ? { active: value } : {}),
    effectiveMode: effectiveTarget,
    ...(effectiveTarget === "PERIOD"
      ? { effectiveFrom: from, effectiveTo: to }
      : {}),
  };
  const error = validateTarget(target);
  return error ? { error } : { target };
}

function sameDate(
  left: string | null | undefined,
  right: string | null | undefined,
): boolean {
  return (left ?? null) === (right ?? null);
}

/** 预览里的教室版本必须是有限的非负整数，浮点、负数或缺失都不能用于确认。 */
function isNonNegativeInteger(value: unknown): value is number {
  return (
    typeof value === "number" &&
    Number.isFinite(value) &&
    Number.isInteger(value) &&
    value >= 0
  );
}

/**
 * 校验预览返回的是这次明确勾选的教室，并且目标事实与冻结输入一致。
 *
 * <p>不能只相信服务端返回的顺序或目标；集合、版本和每间教室的目标事实都要和本次预览输入对上，
 * 否则确认按钮拿到的可能是另一批教室或另一个目标。
 */
function previewMatches(
  input: PreviewInput,
  items: Impact[] | undefined,
): items is Impact[] {
  const list = items ?? [];
  if (list.length !== input.roomIds.length) return false;
  const expected = new Set(input.roomIds);
  const seen = new Set<string>();
  for (const item of list) {
    if (
      !item ||
      typeof item.roomId !== "string" ||
      !expected.has(item.roomId) ||
      seen.has(item.roomId)
    )
      return false;
    if (
      !isNonNegativeInteger(item.version) ||
      typeof item.targetActive !== "boolean"
    )
      return false;
    // 保持启停时服务端必须回填当前 active；缺失当前值就无法证明“保持”，不能确认。
    if (input.active === undefined) {
      if (typeof item.active !== "boolean" || item.targetActive !== item.active)
        return false;
    } else if (item.targetActive !== input.active) return false;
    if (input.effectiveMode === "KEEP") {
      // 保持有效期时目标必须与当前值完全一致；服务端漏字段或返回 null 不能覆盖当前非空值。
      if (!sameDate(item.targetEffectiveFrom, item.effectiveFrom)) return false;
      if (!sameDate(item.targetEffectiveTo, item.effectiveTo)) return false;
    } else if (input.effectiveMode === "PERMANENT") {
      if (item.targetEffectiveFrom != null || item.targetEffectiveTo != null)
        return false;
    } else if (
      item.targetEffectiveFrom !== input.effectiveFrom ||
      item.targetEffectiveTo !== input.effectiveTo
    ) {
      return false;
    }
    seen.add(item.roomId);
  }
  return seen.size === expected.size;
}

/** 用预览时冻结的输入、预览版本和令牌组装完整载荷；不读取确认时的表单控件。 */
function buildPayload(
  data: Preview,
  input: PreviewInput,
  requestId: string,
): BatchPayload | null {
  const items = data.items ?? [];
  if (!previewMatches(input, items)) return null;
  const byId = new Map(items.map((item) => [item.roomId!, item]));
  const rooms: BatchPayload["rooms"] = [];
  for (const roomId of input.roomIds) {
    const item = byId.get(roomId);
    if (!item) return null;
    const version = item.version;
    if (!isNonNegativeInteger(version)) return null;
    rooms.push({
      roomId,
      expectedVersion: version,
      impactToken: item.impactToken || undefined,
    });
  }
  return {
    requestId,
    schoolId: input.schoolId,
    rooms,
    ...(input.active !== undefined ? { active: input.active } : {}),
    effectiveMode: input.effectiveMode,
    ...(input.effectiveFrom != null
      ? { effectiveFrom: input.effectiveFrom }
      : {}),
    ...(input.effectiveTo != null ? { effectiveTo: input.effectiveTo } : {}),
  };
}

/**
 * 校验批量结果是否完整覆盖本次冻结的载荷。
 *
 * <p>HTTP 成功不代表每间教室都有确定结论：漏行、重复房间、越界房间或计数矛盾都会让界面
 * 无法判断哪些项已完成。此时不能把响应当成完整结果，必须保留原载荷和请求号等待原样重放。
 */
function batchResultMatches(frozen: BatchPayload, result: Result): boolean {
  const items = result.items;
  if (!Array.isArray(items)) return false;
  const expected = new Set<string>();
  for (const room of frozen.rooms) {
    if (expected.has(room.roomId)) return false;
    expected.add(room.roomId);
  }
  const { scopeCount, succeeded, failed } = result;
  if (!isNonNegativeInteger(scopeCount)) return false;
  if (!isNonNegativeInteger(succeeded)) return false;
  if (!isNonNegativeInteger(failed)) return false;
  if (scopeCount !== frozen.rooms.length) return false;
  if (scopeCount !== succeeded + failed) return false;
  if (items.length !== expected.size) return false;
  const seen = new Set<string>();
  let okCount = 0;
  for (const item of items) {
    if (
      !item ||
      typeof item.roomId !== "string" ||
      !expected.has(item.roomId) ||
      seen.has(item.roomId)
    )
      return false;
    if (typeof item.ok !== "boolean") return false;
    if (item.ok) okCount += 1;
    seen.add(item.roomId);
  }
  return (
    seen.size === expected.size &&
    succeeded === okCount &&
    failed === items.length - okCount
  );
}

const ERROR_TEXT: Record<string, string> = {
  VERSION_CONFLICT: "教室资料版本已变化，请重新预览后按最新版本执行。",
  LIFECYCLE_IMPACT_REQUIRED:
    "目标会影响未来课次，但本次请求缺少预览影响令牌，请重新预览。",
  LIFECYCLE_IMPACT_CHANGED: "目标事实或受影响课次已变化，请重新预览。",
  IDEMPOTENCY_MISMATCH:
    "请求号与原始参数不一致，请关闭本次会话后重新预览并使用新请求号。",
  ACCESS_DENIED: "当前账号无权维护该教室，或学校已停用。",
  INVALID_INPUT: "目标启停或有效期不合法，请核对后重新预览。",
};

function failureText(code?: string | null): string {
  if (!code) return "服务端未返回错误码，请重试相同请求核对逐项结果。";
  return ERROR_TEXT[code] ?? "未识别的失败码，请重新预览或联系管理员核对。";
}

function lessonStatusText(status?: string | null): string {
  if (status === "DRAFT") return "草稿（DRAFT）";
  if (status === "PUBLISHED") return "已发布（PUBLISHED）";
  return status ? `状态 ${status}` : "状态未提供";
}

/**
 * 教室生命周期批量维护：启停和有效期分别选择目标，先预览未来课次影响再执行。
 *
 * <p>只对明确勾选的同校可写教室预览。确认只使用预览时冻结的目标、每间教室版本和影响令牌，
 * 并沿用同一个请求号；部分成功时刷新列表但保留逐项结果，原样重放同一请求由服务端只续办
 * 失败/未完成项，不会把已成功项重复提交成新请求。拿不到明细时只显示中性提示，不推断数量、
 * 截断或空集，也不显示影响令牌。
 */
export function RoomLifecycleDialog({
  open,
  rooms,
  writableSchoolIds,
  onClose,
  onSaved,
}: {
  open: boolean;
  rooms: Resource[];
  writableSchoolIds?: string[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [scopeRooms, setScopeRooms] = useState<Resource[]>(rooms);
  const schoolId = scopeRooms[0]?.schoolId;
  const sameSchool =
    !!schoolId && scopeRooms.every((room) => room.schoolId === schoolId);
  const schoolWritable =
    writableSchoolIds == null ||
    (!!schoolId && writableSchoolIds.includes(schoolId));
  const maintainable = sameSchool && schoolWritable;

  const [activeTarget, setActiveTarget] = useState<ActiveTarget>("KEEP"),
    [effectiveTarget, setEffectiveTarget] = useState<EffectiveTarget>("KEEP"),
    [effectiveFrom, setEffectiveFrom] = useState(""),
    [effectiveTo, setEffectiveTo] = useState("");
  const [preview, setPreview] = useState<Preview | null>(null),
    [previewing, setPreviewing] = useState(false),
    [saving, setSaving] = useState(false),
    [locked, setLocked] = useState(false),
    [error, setError] = useState(""),
    [result, setResult] = useState<Result | null>(null);
  const requestId = useRef(newRequestId());
  // 预览输入与返回值成对保存；确认时只使用这一对，不读取当前控件。
  const previewInput = useRef<PreviewInput | null>(null);
  // 初次提交的完整载荷；部分成功或结果未知后的重试直接原样重放。
  const payload = useRef<BatchPayload | null>(null);
  // 打开、关闭或切换范围时递增，用来丢弃上一会话迟到的响应。
  const session = useRef(0);
  const previewSequence = useRef(0);

  useEffect(() => {
    session.current += 1;
    previewSequence.current += 1;
    if (!open) return;
    setScopeRooms(rooms);
    setActiveTarget("KEEP");
    setEffectiveTarget("KEEP");
    setEffectiveFrom("");
    setEffectiveTo("");
    setPreview(null);
    setPreviewing(false);
    setSaving(false);
    setLocked(false);
    setError("");
    setResult(null);
    requestId.current = newRequestId();
    previewInput.current = null;
    payload.current = null;
    return () => {
      // 关闭或重新打开后，旧学校、旧目标的迟到响应不得再写入状态。
      session.current += 1;
      previewSequence.current += 1;
    };
  }, [open]);

  function close() {
    if (saving || locked) return;
    session.current += 1;
    previewSequence.current += 1;
    onClose();
  }

  function invalidatePreview() {
    previewSequence.current += 1;
    previewInput.current = null;
    setPreview(null);
    setPreviewing(false);
  }

  async function loadPreview(
    targetRooms: Resource[] = scopeRooms,
    frozenTarget?: TargetDraft,
  ) {
    const targetSchoolId = targetRooms[0]?.schoolId;
    const targetSameSchool =
      !!targetSchoolId &&
      targetRooms.every((room) => room.schoolId === targetSchoolId);
    const targetWritable =
      writableSchoolIds == null ||
      (!!targetSchoolId && writableSchoolIds.includes(targetSchoolId));
    if (!targetSameSchool || !targetWritable) {
      setError("生命周期维护只能选择同一所可写学校的教室，请缩小选择范围。");
      return;
    }
    if (previewing || saving || locked) return;

    let target: TargetDraft;
    if (frozenTarget) {
      const frozenError = validateTarget(frozenTarget);
      if (frozenError) {
        setError(frozenError);
        return;
      }
      target = frozenTarget;
    } else {
      const read = readTarget(
        activeTarget,
        effectiveTarget,
        effectiveFrom,
        effectiveTo,
      );
      if (!read.target) {
        setError(read.error ?? "请核对启停和有效期目标。");
        return;
      }
      target = read.target;
    }

    // 预览请求和返回值绑定同一份输入；响应回来时输入或会话已变化就丢弃。
    const input: PreviewInput = {
      schoolId: targetSchoolId!,
      roomIds: targetRooms.map((room) => room.id!),
      ...target,
    };
    const sequence = previewSequence.current + 1;
    previewSequence.current = sequence;
    const sessionAtStart = session.current;
    // 每次重新预览都换一个请求号；确认和原样重试只复用这次预览生成的号码。
    requestId.current = newRequestId();
    setPreviewing(true);
    setPreview(null);
    previewInput.current = null;
    setError("");
    try {
      const token = await csrf();
      if (
        sequence !== previewSequence.current ||
        sessionAtStart !== session.current
      )
        return;
      const { data, response } = await api.POST(
        "/api/organization/resources/ROOM/lifecycle/preview",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            schoolId: input.schoolId,
            roomIds: input.roomIds,
            ...(input.active !== undefined ? { active: input.active } : {}),
            effectiveMode: input.effectiveMode,
            ...(input.effectiveFrom != null
              ? { effectiveFrom: input.effectiveFrom }
              : {}),
            ...(input.effectiveTo != null
              ? { effectiveTo: input.effectiveTo }
              : {}),
          },
        },
      );
      if (
        sequence !== previewSequence.current ||
        sessionAtStart !== session.current
      )
        return;
      if (!response.ok || !data) {
        setError("无法预览生命周期变更，请核对选择范围后重试。");
        return;
      }
      if (!previewMatches(input, data.items)) {
        setError("预览结果与本次选择不一致，请重新预览。");
        return;
      }
      previewInput.current = input;
      setPreview(data);
    } catch {
      if (
        sequence === previewSequence.current &&
        sessionAtStart === session.current
      )
        setError("无法获取安全令牌或预览结果，请重试。");
    } finally {
      if (sequence === previewSequence.current) setPreviewing(false);
    }
  }

  async function submit(frozen: BatchPayload) {
    if (saving) return;
    const sessionAtStart = session.current;
    setSaving(true);
    setError("");
    let sent = false;
    try {
      const token = await csrf();
      if (sessionAtStart !== session.current) return;
      sent = true;
      const {
        data,
        response,
        error: failure,
      } = await api.POST("/api/organization/resources/ROOM/lifecycle/batch", {
        headers: { [token.headerName!]: token.token! },
        body: frozen,
      });
      if (sessionAtStart !== session.current) return;
      if (!response.ok || !data) {
        const status = response.status;
        const code = (failure as { code?: string } | undefined)?.code;
        if (status >= 500 || status === 408) {
          setLocked(true);
          setError(
            "提交结果尚未确认（不是确定失败），可继续点击“重试相同请求”核对逐项结果。",
          );
        } else {
          // 明确拒绝说明这次请求身份已有确定结论；下一次预览使用新的请求号。
          payload.current = null;
          requestId.current = newRequestId();
          setLocked(false);
          setResult(null);
          invalidatePreview();
          setError(
            `批量维护被拒绝${code ? `（${code}）` : ""}：${failureText(code)}请重新预览后再试。`,
          );
        }
        return;
      }
      if (!batchResultMatches(frozen, data)) {
        // HTTP 成功但逐项结果不完整：不能展示为完整结果，保留身份等待原样重放。
        setResult(null);
        setLocked(true);
        setError(
          "提交结果尚未确认（响应缺少完整逐项结果）：已保留原始请求号和完整载荷，可点击“重试相同请求”核对逐项结果。",
        );
        return;
      }
      setResult(data);
      setLocked(false);
      setError("");
      // 成功和部分成功都刷新列表；弹窗保留逐项结果和失败续办入口。
      onSaved();
    } catch {
      if (sessionAtStart !== session.current) return;
      if (!sent) {
        setError("无法获取安全令牌，请重试。");
        return;
      }
      setLocked(true);
      setError(
        "提交结果尚未确认（不是确定失败），可继续点击“重试相同请求”核对逐项结果。",
      );
    } finally {
      if (sessionAtStart === session.current) setSaving(false);
    }
  }

  function replay() {
    if (saving) return;
    const frozen = payload.current;
    if (!frozen) {
      setError("没有可重放的原始请求，请关闭后重新预览。");
      return;
    }
    void submit(frozen);
  }

  function confirm() {
    if (saving) return;
    // 结果未知时只重放初次提交的载荷，不重新读取任何当前表单值。
    if (locked) {
      replay();
      return;
    }
    const input = previewInput.current;
    if (!preview || !input) return;
    const frozen = buildPayload(preview, input, requestId.current);
    if (!frozen) {
      invalidatePreview();
      setError("预览范围或版本已变化，请重新预览。");
      return;
    }
    payload.current = frozen;
    void submit(frozen);
  }

  /** 确定部分失败后，用新请求号只重新预览失败项；不会把已成功项再次提交。 */
  function rePreviewFailed() {
    if (!result || saving || locked) return;
    const failedIds = new Set(
      (result.items ?? [])
        .filter((item) => !item.ok)
        .map((item) => item.roomId)
        .filter((id): id is string => !!id),
    );
    const retryRooms = scopeRooms.filter(
      (room) => room.id && failedIds.has(room.id),
    );
    if (!retryRooms.length) {
      setError("上次结果没有可续办的失败项，请刷新后重新选择。");
      return;
    }
    const target = previewInput.current;
    if (!target) {
      setError("没有可复用的预览目标，请关闭后重新选择。");
      return;
    }
    const frozenTarget: TargetDraft = {
      ...(target.active !== undefined ? { active: target.active } : {}),
      effectiveMode: target.effectiveMode,
      ...(target.effectiveFrom != null
        ? { effectiveFrom: target.effectiveFrom }
        : {}),
      ...(target.effectiveTo != null
        ? { effectiveTo: target.effectiveTo }
        : {}),
    };
    setScopeRooms(retryRooms);
    setResult(null);
    payload.current = null;
    invalidatePreview();
    setError("");
    void loadPreview(retryRooms, frozenTarget);
  }

  const previewRows = preview?.items ?? [];
  const visibleImpact = previewRows.some(
    (item) =>
      item.detailsVisible === true &&
      item.affectedLessonCount != null &&
      item.affectedLessonCount > 0,
  );
  const failed = (result?.items ?? []).filter((item) => !item.ok);
  const failedCount = result?.failed ?? 0;
  const hasFailure = failed.length > 0 || failedCount > 0;
  const canReplay = !!payload.current;
  const previewReady = !!preview && !!previewInput.current && !previewing;

  const currentTable = (
    <>
      <Typography.Text strong>当前状态（原值）</Typography.Text>
      <Table<Resource>
        rowKey="id"
        dataSource={scopeRooms}
        pagination={false}
        size="small"
        columns={[
          {
            title: "教室",
            dataIndex: "name",
            render: (name: string, room: Resource) => (
              <Space orientation="vertical" size={0}>
                <span>{name}</span>
                <Typography.Text type="secondary">
                  {room.campusName || "未归属校区"}
                </Typography.Text>
              </Space>
            ),
          },
          {
            title: "当前启停",
            dataIndex: "active",
            render: (active: boolean | null | undefined) =>
              active == null ? (
                "—"
              ) : active ? (
                <StatusTag tone="ok">启用</StatusTag>
              ) : (
                <StatusTag tone="neutral">停用</StatusTag>
              ),
          },
          {
            title: "当前有效期",
            render: (_: unknown, room: Resource) =>
              effectivePeriodLabel(
                room.effectiveFrom,
                room.effectiveTo,
                room.effectiveStatus,
              ),
          },
        ]}
      />
    </>
  );

  const resultNode = result ? (
    <>
      <Alert
        type={hasFailure ? "warning" : "success"}
        showIcon
        title={`共 ${result.scopeCount ?? 0} 间，成功 ${result.succeeded ?? 0} 间，失败 ${result.failed ?? 0} 间。`}
        description={
          hasFailure
            ? "列表已刷新，失败项保留在这里。可原样重试同一请求：请求号、完整载荷、预览版本和令牌都不变，服务端只续办失败或未完成项，不会重复提交已成功项。"
            : undefined
        }
      />
      <Table<Item>
        rowKey="roomId"
        dataSource={result.items ?? []}
        pagination={false}
        size="small"
        columns={[
          {
            title: "教室",
            dataIndex: "roomId",
            render: (id: string) =>
              scopeRooms.find((room) => room.id === id)?.name ??
              rooms.find((room) => room.id === id)?.name ??
              id,
          },
          {
            title: "结果",
            dataIndex: "ok",
            render: (ok: boolean) =>
              ok ? (
                <StatusTag tone="ok">成功</StatusTag>
              ) : (
                <StatusTag tone="danger">失败</StatusTag>
              ),
          },
          {
            title: "原因",
            dataIndex: "code",
            render: (code: string | null, item: Item) =>
              item.ok ? (
                "—"
              ) : (
                <Space orientation="vertical" size={0}>
                  <Typography.Text strong>
                    {code ?? "未返回错误码"}
                  </Typography.Text>
                  <Typography.Text type="secondary">
                    {failureText(code)}
                  </Typography.Text>
                </Space>
              ),
          },
          {
            title: "启停",
            dataIndex: "active",
            render: (active: boolean | null, item: Item) =>
              item.ok && active != null ? (active ? "启用" : "停用") : "—",
          },
          {
            title: "有效期",
            render: (_: unknown, item: Item) =>
              item.ok
                ? effectivePeriodLabel(item.effectiveFrom, item.effectiveTo)
                : "—",
          },
          {
            title: "版本",
            dataIndex: "version",
            render: (value: number | null) => value ?? "—",
          },
        ]}
      />
    </>
  ) : null;

  const formNode = (
    <Space orientation="vertical" style={{ width: "100%" }} size="middle">
      {previewRows.length ? null : currentTable}
      <Space align="start" wrap>
        <span>启停目标</span>
        <Radio.Group
          aria-label="启停目标"
          value={activeTarget}
          disabled={saving || locked || previewing || !maintainable}
          onChange={(event) => {
            setActiveTarget(event.target.value as ActiveTarget);
            invalidatePreview();
            setError("");
          }}
        >
          <Radio value="KEEP">保持</Radio>
          <Radio value="ENABLE">启用</Radio>
          <Radio value="DISABLE">停用</Radio>
        </Radio.Group>
      </Space>
      <Space align="start" wrap>
        <span>有效期目标</span>
        <Radio.Group
          aria-label="有效期目标"
          value={effectiveTarget}
          disabled={saving || locked || previewing || !maintainable}
          onChange={(event) => {
            setEffectiveTarget(event.target.value as EffectiveTarget);
            invalidatePreview();
            setError("");
          }}
        >
          <Radio value="KEEP">保持</Radio>
          <Radio value="PERMANENT">长期</Radio>
          <Radio value="PERIOD">指定期间</Radio>
        </Radio.Group>
      </Space>
      {effectiveTarget === "PERIOD" ? (
        <Space align="start" wrap>
          <Input
            type="date"
            aria-label="开始日期"
            value={effectiveFrom}
            disabled={saving || locked || previewing || !maintainable}
            onChange={(event) => {
              setEffectiveFrom(event.target.value);
              invalidatePreview();
              setError("");
            }}
            style={{ width: 180 }}
          />
          <span>至</span>
          <Input
            type="date"
            aria-label="结束日期"
            value={effectiveTo}
            disabled={saving || locked || previewing || !maintainable}
            onChange={(event) => {
              setEffectiveTo(event.target.value);
              invalidatePreview();
              setError("");
            }}
            style={{ width: 180 }}
          />
          <Typography.Text type="secondary">
            包含开始和结束当日，日期格式 YYYY-MM-DD。
          </Typography.Text>
        </Space>
      ) : null}
      <Typography.Text type="secondary">
        只对上方明确勾选的教室预览。启停和有效期分别保存；未选择的目标保持各教室当前值。
        当前账号没有教务读取明细权限时，只显示中性提示，请按预览令牌确认本次变更。
      </Typography.Text>
      {visibleImpact ? (
        <Alert
          type="warning"
          showIcon
          title="预览显示有未来课次受本次目标影响，请逐间核对后再执行。"
        />
      ) : null}
      {previewRows.length ? (
        <Table<Impact>
          rowKey="roomId"
          dataSource={previewRows}
          pagination={false}
          size="small"
          scroll={{ x: 960 }}
          columns={[
            {
              title: "教室",
              dataIndex: "roomName",
              render: (name: string, item: Impact) => (
                <Space orientation="vertical" size={0}>
                  <span>{name}</span>
                  <Typography.Text type="secondary">
                    {item.campusName || "未归属校区"}
                  </Typography.Text>
                </Space>
              ),
            },
            {
              title: "当前启停",
              dataIndex: "active",
              render: (active: boolean | null | undefined) =>
                active == null ? (
                  "—"
                ) : active ? (
                  <StatusTag tone="ok">启用</StatusTag>
                ) : (
                  <StatusTag tone="neutral">停用</StatusTag>
                ),
            },
            {
              title: "当前有效期",
              render: (_: unknown, item: Impact) =>
                effectivePeriodLabel(item.effectiveFrom, item.effectiveTo),
            },
            {
              title: "目标启停",
              dataIndex: "targetActive",
              render: (active: boolean) =>
                active ? (
                  <StatusTag tone="ok">启用</StatusTag>
                ) : (
                  <StatusTag tone="neutral">停用</StatusTag>
                ),
            },
            {
              title: "目标有效期",
              render: (_: unknown, item: Impact) =>
                effectivePeriodLabel(
                  item.targetEffectiveFrom,
                  item.targetEffectiveTo,
                ),
            },
            {
              title: "未来课次",
              dataIndex: "affectedLessonCount",
              render: (count: number | null, item: Impact) =>
                !item.detailsVisible || count == null
                  ? "需按预览令牌确认"
                  : count <= 0
                    ? "无"
                    : `${count} 节${item.truncated ? "（仅列前 200 节）" : ""}`,
            },
            {
              title: "涉及课次",
              render: (_: unknown, item: Impact) => {
                if (!item.detailsVisible || item.affectedLessonCount == null)
                  return (
                    <Typography.Text type="secondary">
                      当前账号无教务读取明细权限，请按预览令牌确认本次变更
                    </Typography.Text>
                  );
                const lessons = (item.lessons ?? []) as Lesson[];
                if (item.affectedLessonCount <= 0)
                  return <Typography.Text type="secondary">无</Typography.Text>;
                if (!lessons.length)
                  return (
                    <Typography.Text type="warning">
                      有 {item.affectedLessonCount}{" "}
                      节受影响课次，但未返回课次明细， 请重新预览核对
                    </Typography.Text>
                  );
                return (
                  <Space orientation="vertical" size={0}>
                    {lessons.map((lesson) => (
                      <Typography.Text key={lesson.lessonId}>
                        {lesson.lessonDate ?? "日期未提供"}{" "}
                        {lesson.startsAt && lesson.endsAt
                          ? `${lesson.startsAt}-${lesson.endsAt}`
                          : "时段未提供"}{" "}
                        · {lessonStatusText(lesson.status)}
                        {lesson.className ? ` · ${lesson.className}` : ""}
                        {lesson.memberCount != null
                          ? ` · ${lesson.memberCount} 人`
                          : ""}
                      </Typography.Text>
                    ))}
                  </Space>
                );
              },
            },
          ]}
        />
      ) : null}
    </Space>
  );

  return (
    <Modal
      title={`生命周期批量维护：启停与有效期（${scopeRooms.length} 间教室）`}
      open={open}
      onCancel={close}
      closable={!saving && !locked}
      keyboard={!saving && !locked}
      mask={{ closable: !saving && !locked }}
      width={980}
      destroyOnHidden
      footer={
        result ? (
          <>
            {failed.length && !locked && previewInput.current ? (
              <Button onClick={rePreviewFailed}>重新预览失败项</Button>
            ) : null}
            <Button onClick={close} disabled={saving || locked}>
              关闭
            </Button>
            {canReplay && (hasFailure || locked) ? (
              <Button type="primary" loading={saving} onClick={replay}>
                重试相同请求
              </Button>
            ) : null}
          </>
        ) : (
          <>
            <Button onClick={close} disabled={saving || locked}>
              取消
            </Button>
            <Button
              onClick={() => void loadPreview()}
              loading={previewing}
              disabled={saving || locked || previewing || !maintainable}
            >
              预览影响
            </Button>
            <Button
              type="primary"
              onClick={confirm}
              loading={saving}
              disabled={
                saving ||
                !maintainable ||
                (locked ? !canReplay : !previewReady || previewing)
              }
            >
              {locked ? "重试相同请求" : "确认执行"}
            </Button>
          </>
        )
      }
    >
      {!maintainable ? (
        <Alert
          type="error"
          title="生命周期维护只能选择同一所可写学校的教室，请缩小选择范围。"
        />
      ) : null}
      {error ? (
        <Alert type={locked ? "warning" : "error"} showIcon title={error} />
      ) : null}
      {result ? resultNode : formNode}
    </Modal>
  );
}
