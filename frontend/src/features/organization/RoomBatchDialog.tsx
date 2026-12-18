import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Checkbox,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { newRequestId } from "../../shared/ids";

type Resource = components["schemas"]["ResourceView"];
type Preview = components["schemas"]["RoomCapacityPreview"];
type Impact = components["schemas"]["RoomCapacityImpact"];
type Lesson = components["schemas"]["RoomCapacityLesson"];
type Result = components["schemas"]["RoomBatchResult"];
type Item = components["schemas"]["RoomBatchItem"];

/** 预览时冻结的输入；确认只按这份输入组装请求，不再读取可能已变化的表单控件。 */
type PreviewInput = {
  schoolId: string;
  roomIds: string[];
  campusId?: string;
  capacity?: number;
};

/** 初次提交或待重放的完整载荷；结果未知时原样重放，避免换目标或换版本。 */
type BatchPayload = {
  requestId: string;
  schoolId: string;
  campusId?: string;
  capacity?: number;
  rooms: {
    roomId: string;
    expectedVersion: number;
    impactToken?: string;
  }[];
};

function previewMatches(input: PreviewInput, items: Impact[]) {
  if (items.length !== input.roomIds.length) return false;
  const expected = new Set(input.roomIds);
  if (new Set(items.map((item) => item.roomId)).size !== input.roomIds.length)
    return false;
  return items.every(
    (item) =>
      !!item.roomId &&
      expected.has(item.roomId) &&
      item.version != null &&
      (input.capacity == null || item.targetCapacity === input.capacity),
  );
}

/**
 * 按所选教室批量改校区或容量。
 *
 * <p>只提交明确勾选的字段。新增容量约束或降低容量先由服务端按当前教室版本和未来课次生成预览令牌，确认后逐项执行；同一请求号
 * 原样重试会复用已成功项，只续办未成功项。界面不自行推断超容，也不把部分成功当成整批成功。
 */
export function RoomBatchDialog({
  open,
  rooms,
  onClose,
  onSaved,
}: {
  open: boolean;
  rooms: Resource[];
  onClose: () => void;
  onSaved: () => void;
}) {
  // 失败续办会把范围收缩到失败项；用独立范围保存本次实际提交的教室，避免把旧成功项再提交一次。
  const [scopeRooms, setScopeRooms] = useState<Resource[]>(rooms);
  const schoolId = scopeRooms[0]?.schoolId;
  const sameSchool =
    !!schoolId && scopeRooms.every((room) => room.schoolId === schoolId);
  const [changeCampus, setChangeCampus] = useState(false),
    [changeCapacity, setChangeCapacity] = useState(false),
    [campusId, setCampusId] = useState<string>(),
    [capacity, setCapacity] = useState<number | null>(null);
  const [preview, setPreview] = useState<Preview | null>(null),
    [previewing, setPreviewing] = useState(false),
    [saving, setSaving] = useState(false),
    [locked, setLocked] = useState(false),
    [error, setError] = useState(""),
    [result, setResult] = useState<Result | null>(null);
  const requestId = useRef(newRequestId());
  // 预览输入与返回值成对保存；确认时只使用这一对，不读取当前控件。
  const previewInput = useRef<PreviewInput | null>(null);
  // 初次提交的完整载荷；未知结果后的重试直接原样重放。
  const payload = useRef<BatchPayload | null>(null);
  // 打开、关闭或切换范围时递增，用来丢弃上一会话迟到的响应。
  const session = useRef(0);
  const previewSequence = useRef(0);
  const campuses = useQuery({
    queryKey: ["room-batch-campuses", schoolId],
    enabled: open && !!schoolId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/resources/ROOM/campuses",
        { signal, params: { query: { schoolId: schoolId! } } },
      );
      if (!response.ok || !data)
        throw new Error("无法读取本校校区，请核对权限。");
      return data;
    },
  });

  useEffect(() => {
    session.current += 1;
    previewSequence.current += 1;
    if (!open) return;
    setChangeCampus(false);
    setChangeCapacity(false);
    setCampusId(undefined);
    setCapacity(null);
    setPreview(null);
    setPreviewing(false);
    setSaving(false);
    setLocked(false);
    setError("");
    setResult(null);
    setScopeRooms(rooms);
    requestId.current = newRequestId();
    previewInput.current = null;
    payload.current = null;
    return () => {
      // 关闭或重新打开后，旧学校、旧表单的迟到响应不得再写入状态。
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
    frozenTarget?: { campusId?: string; capacity?: number },
  ) {
    const targetSchoolId = targetRooms[0]?.schoolId;
    const targetSameSchool =
      !!targetSchoolId &&
      targetRooms.every((room) => room.schoolId === targetSchoolId);
    if (!targetSameSchool) {
      setError("批量维护只能选择同一所学校的教室，请缩小选择范围。");
      return;
    }
    if (previewing || saving || locked) return;
    const targetCampusId = frozenTarget
      ? frozenTarget.campusId
      : changeCampus
        ? campusId
        : undefined;
    const targetCapacity = frozenTarget
      ? frozenTarget.capacity
      : changeCapacity
        ? (capacity ?? undefined)
        : undefined;
    if (!frozenTarget) {
      if (!changeCampus && !changeCapacity) {
        setError("请先勾选要修改的校区或容量。");
        return;
      }
      if (changeCampus && !campusId) {
        setError("请选择目标校区。");
        return;
      }
      if (changeCapacity && (!capacity || capacity <= 0)) {
        setError("容量须为正整数。");
        return;
      }
    }
    if (targetCampusId == null && targetCapacity == null) {
      setError("请先勾选要修改的校区或容量。");
      return;
    }
    if (
      targetCapacity != null &&
      (targetCapacity <= 0 || targetCapacity > 100000)
    ) {
      setError("容量须为正整数。");
      return;
    }
    // 预览请求和返回值绑定同一份输入；响应回来时输入或会话已变化就丢弃。
    const input: PreviewInput = {
      schoolId: targetSchoolId,
      roomIds: targetRooms.map((room) => room.id!),
      ...(targetCampusId != null ? { campusId: targetCampusId } : {}),
      ...(targetCapacity != null ? { capacity: targetCapacity } : {}),
    };
    const sequence = previewSequence.current + 1;
    previewSequence.current = sequence;
    const sessionAtStart = session.current;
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
        "/api/organization/resources/ROOM/batch/preview",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            schoolId: input.schoolId,
            roomIds: input.roomIds,
            campusId: input.campusId,
            capacity: input.capacity,
          },
        },
      );
      if (
        sequence !== previewSequence.current ||
        sessionAtStart !== session.current
      )
        return;
      if (!response.ok || !data) {
        setError("无法预览批量修改，请核对选择范围后重试。");
        return;
      }
      if (!previewMatches(input, data.items ?? [])) {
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

  /** 用预览时冻结的输入和返回值组装完整载荷；确认不再读取当前表单控件。 */
  function buildPayload(
    data: Preview,
    input: PreviewInput,
  ): BatchPayload | null {
    const items = data.items ?? [];
    if (!previewMatches(input, items)) return null;
    const byId = new Map(items.map((item) => [item.roomId!, item]));
    const rooms: BatchPayload["rooms"] = [];
    for (const roomId of input.roomIds) {
      const item = byId.get(roomId);
      if (!item || item.version == null) return null;
      rooms.push({
        roomId,
        expectedVersion: item.version,
        impactToken: item.impactToken || undefined,
      });
    }
    return {
      requestId: requestId.current,
      schoolId: input.schoolId,
      ...(input.campusId != null ? { campusId: input.campusId } : {}),
      ...(input.capacity != null ? { capacity: input.capacity } : {}),
      rooms,
    };
  }

  async function submit(frozen: BatchPayload) {
    if (saving) return;
    const sessionAtStart = session.current;
    setSaving(true);
    setError("");
    try {
      const token = await csrf();
      if (sessionAtStart !== session.current) return;
      const { data, response } = await api.POST(
        "/api/organization/resources/ROOM/batch",
        {
          headers: { [token.headerName!]: token.token! },
          body: frozen,
        },
      );
      if (sessionAtStart !== session.current) return;
      if (!response.ok || !data) {
        const status = response.status;
        if (status >= 500 || status === 408) {
          setLocked(true);
          setError(
            "提交结果尚未确认（不是确定失败），可继续点击“重试相同请求”核对逐项结果。",
          );
        } else {
          // 明确拒绝说明这次请求身份已有确定结论；下一次预览使用新的请求号。
          // 旧预览结果不能再提交，但保留预览目标供已出结果后的失败续办使用。
          payload.current = null;
          requestId.current = newRequestId();
          setLocked(false);
          setPreview(null);
          setError("批量修改被拒绝，请重新预览后再试。");
        }
        return;
      }
      setResult(data);
      setLocked(false);
      setError("");
      // 成功和部分成功都刷新列表；弹窗保留逐项结果和失败续办入口。
      onSaved();
    } catch {
      if (sessionAtStart !== session.current) return;
      setLocked(true);
      setError(
        "提交结果尚未确认（不是确定失败），可继续点击“重试相同请求”核对逐项结果。",
      );
    } finally {
      if (sessionAtStart === session.current) setSaving(false);
    }
  }

  function confirm() {
    if (saving) return;
    // 结果未知时只重放初次提交的载荷，不重新读取任何表单值。
    if (locked) {
      const frozen = payload.current;
      if (!frozen) {
        setError("没有可重放的原始请求，请关闭后重新预览。");
        return;
      }
      void submit(frozen);
      return;
    }
    const input = previewInput.current;
    if (!preview || !input) return;
    const frozen = buildPayload(preview, input);
    if (!frozen) {
      invalidatePreview();
      setError("预览范围或版本已变化，请重新预览。");
      return;
    }
    payload.current = frozen;
    void submit(frozen);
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

  /** 确定部分失败后，用新请求身份只续办失败项；预览会重新读取最新版本和影响令牌。 */
  function rePreviewFailed() {
    if (!result || saving || locked) return;
    const failedIds = new Set(
      (result.items ?? [])
        .filter((item) => !item.ok)
        .map((item) => item.roomId),
    );
    // 续办范围取本次实际提交的教室，不用可能已被列表刷新清空的父级勾选。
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
    requestId.current = newRequestId();
    payload.current = null;
    setScopeRooms(retryRooms);
    setResult(null);
    invalidatePreview();
    setError("");
    // 续办沿用刚才已确认的校区/容量，只为失败项重新取最新版本和令牌。
    void loadPreview(retryRooms, {
      campusId: target.campusId,
      capacity: target.capacity,
    });
  }

  const previewRows = preview?.items ?? [];
  const warnings = previewRows.filter(
    (item) =>
      item.impactToken ||
      (item.affectedLessonCount != null && item.affectedLessonCount > 0),
  );
  const failed = result?.items?.filter((item) => !item.ok) ?? [];
  const canReplay = !!payload.current;
  const previewReady = !!preview && !!previewInput.current;

  return (
    <Modal
      title={`批量维护 ${scopeRooms.length} 间教室`}
      open={open}
      onCancel={close}
      closable={!saving && !locked}
      keyboard={!saving && !locked}
      mask={{ closable: !saving && !locked }}
      width={900}
      destroyOnHidden
      footer={
        result ? (
          <>
            {failed.length && !locked ? (
              <Button onClick={rePreviewFailed}>用最新版本续办失败项</Button>
            ) : null}
            <Button onClick={close} disabled={saving || locked}>
              关闭
            </Button>
            {canReplay && (failed.length || locked) ? (
              <Button
                type="primary"
                loading={saving}
                disabled={!canReplay}
                onClick={replay}
              >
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
              disabled={saving || locked || previewing}
            >
              预览影响
            </Button>
            <Button
              type="primary"
              onClick={confirm}
              loading={saving}
              disabled={
                saving || (locked ? !canReplay : !previewReady || previewing)
              }
            >
              {locked ? "重试相同请求" : "确认执行"}
            </Button>
          </>
        )
      }
    >
      {!sameSchool ? (
        <Alert
          type="error"
          title="批量维护只能选择同一所学校的教室，请缩小选择范围。"
        />
      ) : null}
      {error ? (
        <Alert type={locked ? "warning" : "error"} showIcon title={error} />
      ) : null}
      {result ? (
        <>
          <Alert
            type={failed.length ? "warning" : "success"}
            showIcon
            title={`共 ${result.scopeCount ?? 0} 间，成功 ${result.succeeded ?? 0} 间，失败 ${result.failed ?? 0} 间。`}
            description={
              failed.length
                ? "可原样重试同一请求；若失败项版本已变化，请用最新版本只续办失败项，不会重复提交已成功项。"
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
                  ok ? "成功" : "未成功，可重试或重新预览",
              },
              {
                title: "原因",
                dataIndex: "code",
                render: (code: string | null) => code ?? "—",
              },
              {
                title: "版本",
                dataIndex: "version",
                render: (value: number | null) => value ?? "—",
              },
              {
                title: "容量",
                dataIndex: "capacity",
                render: (value: number | null) =>
                  value == null ? "未维护" : value,
              },
            ]}
          />
        </>
      ) : (
        <>
          <Space orientation="vertical" style={{ width: "100%" }} size="middle">
            <Space align="start" wrap>
              <Checkbox
                checked={changeCampus}
                disabled={saving || locked || previewing}
                onChange={(event) => {
                  setChangeCampus(event.target.checked);
                  invalidatePreview();
                }}
              >
                修改校区
              </Checkbox>
              <Select
                style={{ minWidth: 220 }}
                value={campusId}
                onChange={(value) => {
                  setCampusId(value);
                  invalidatePreview();
                }}
                disabled={!changeCampus || saving || locked || previewing}
                options={(campuses.data ?? []).map((item) => ({
                  value: item.id!,
                  label: item.name!,
                }))}
                placeholder="选择目标校区"
              />
              <Checkbox
                checked={changeCapacity}
                disabled={saving || locked || previewing}
                onChange={(event) => {
                  setChangeCapacity(event.target.checked);
                  invalidatePreview();
                }}
              >
                修改容量
              </Checkbox>
              <InputNumber
                min={1}
                max={100000}
                precision={0}
                value={capacity}
                onChange={(value) => {
                  setCapacity(value);
                  invalidatePreview();
                }}
                disabled={!changeCapacity || saving || locked || previewing}
                placeholder="正整数"
              />
            </Space>
            <Typography.Text type="secondary">
              只修改勾选的字段；未勾选的字段保持各教室当前值。新增容量约束或降低既有容量会先列出未来超容课次；
              没有教务读取权限时不返回数量与明细。
            </Typography.Text>
            {warnings.length ? (
              <Alert
                type="warning"
                title={`${warnings.length} 间教室存在需确认的容量影响，请核对下方结果。`}
              />
            ) : null}
            {previewRows.length ? (
              <Table<Impact>
                rowKey="roomId"
                dataSource={previewRows}
                pagination={false}
                size="small"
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
                    title: "容量",
                    render: (_: unknown, item: Impact) =>
                      `${item.currentCapacity ?? "未维护"} → ${item.targetCapacity ?? "未维护"}`,
                  },
                  {
                    title: "未来超容",
                    dataIndex: "affectedLessonCount",
                    render: (count: number | null, item: Impact) =>
                      !item.detailsVisible
                        ? "需教务复核"
                        : count == null
                          ? "未提供"
                          : count
                            ? `${count} 节${item.truncated ? "（仅列前 200）" : ""}`
                            : "无",
                  },
                  {
                    title: "涉及课次",
                    render: (_: unknown, item: Impact) =>
                      !item.detailsVisible ? (
                        <Typography.Text type="secondary">
                          无教务读取权限，不返回数量与明细，请由教务复核
                        </Typography.Text>
                      ) : (item.lessons ?? []).length ? (
                        <Space orientation="vertical" size={0}>
                          {(item.lessons as Lesson[]).map((lesson) => (
                            <Typography.Text key={lesson.lessonId}>
                              {lesson.lessonDate} {lesson.startsAt}-
                              {lesson.endsAt} · {lesson.className} ·{" "}
                              {lesson.memberCount} 人
                            </Typography.Text>
                          ))}
                        </Space>
                      ) : item.affectedLessonCount != null &&
                        item.affectedLessonCount > 0 ? (
                        <Typography.Text type="warning">
                          有超容数量但未返回课次明细，请重新预览核对
                        </Typography.Text>
                      ) : (
                        "无"
                      ),
                  },
                ]}
              />
            ) : null}
          </Space>
        </>
      )}
    </Modal>
  );
}
