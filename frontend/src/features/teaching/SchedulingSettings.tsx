import { useEffect, useRef, useState } from "react";
import {
  useInfiniteQuery,
  useQuery,
  useQueryClient,
} from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { newRequestId } from "../../shared/ids";
import type { components } from "../../shared/generated/api";
import { MinuteSpaceTab } from "./MinuteSpaceTab";
import { RoomAdjustmentsTab } from "./RoomAdjustmentsTab";
import { RoomPriorityTab } from "./RoomPriorityTab";
import { TeacherActivityTab } from "./TeacherActivityTab";
import { TeacherAvailabilityTab } from "./TeacherAvailabilityTab";
import { TeacherLeaveTab } from "./TeacherLeaveTab";
import { DailyDigestSettingPanel } from "./TeacherAttendancePanels";

type ResourceBlockView = components["schemas"]["ResourceBlockView"];
type ResourceBlockPreview = components["schemas"]["ResourceBlockPreview"];
type ResourceBlockRequest = components["schemas"]["ResourceBlock"];
type AffectedLesson = components["schemas"]["AffectedLesson"];
type SchedulePolicyView = components["schemas"]["SchedulePolicyView"];
type SchedulePolicyValues = {
  blockTeacherUnavailable: boolean;
  blockRoomUnavailable: boolean;
  minGapMinutes: number;
  minutesPerHour: number;
  requireCampusDistance: boolean;
};
type SchoolClosureView = components["schemas"]["SchoolClosureView"];
type ResourceOption = { id?: string; name?: string };
type BlockKind = "TEACHER" | "ROOM";
type BlockFacts = {
  kind: BlockKind;
  schoolId: string;
  resourceId: string;
  blockDate: string;
  startsAt: string;
  endsAt: string;
  reason?: string;
};

const LESSON_STATUS_LABEL: Record<string, string> = {
  DRAFT: "草稿",
  PUBLISHED: "已发布",
  CONFIRMED: "已确认",
  CLOSED: "已关课",
};

/** 组织资源列表按 page/size 分页，接口允许的 size 上限为 100。 */
const RESOURCE_PAGE_SIZE = 100;
/** 服务端允许的最大页号（含），页号从 0 开始；用于给异常分页兜底。 */
const RESOURCE_PAGE_LIMIT = 100000;

/** 一页资源选项及其分页校验信息。 */
type ResourcePage = {
  page: number;
  /** 仅当前学校、可用于下拉展示的资源。 */
  items: ResourceOption[];
  /** 接口本页返回的原始条目数；判断是否满页必须用原始数，避免学校过滤后误判。 */
  received: number;
  /** 截至本页累计读取的原始条目数，用于识别短页与已知 total 的矛盾。 */
  fetched: number;
  /** 服务端给出的总数；接口未提供时保持 undefined。 */
  total?: number;
};

/** 下一页请求参数；携带上一页已知的 total 与累计数，才能独立校验短页。 */
type ResourcePageParam = {
  page: number;
  knownTotal?: number;
  fetchedBefore: number;
};

function factsFromValues(
  values: Record<string, unknown>,
  schoolId: string,
): BlockFacts {
  return {
    kind: values.kind === "ROOM" ? "ROOM" : "TEACHER",
    schoolId,
    resourceId: String(values.resourceId ?? "").trim(),
    blockDate: String(values.blockDate ?? "").trim(),
    startsAt: String(values.startsAt ?? "").trim(),
    endsAt: String(values.endsAt ?? "").trim(),
    reason: String(values.reason ?? "").trim() || undefined,
  };
}

function factsEqual(left: BlockFacts, right: BlockFacts) {
  return (
    left.kind === right.kind &&
    left.schoolId === right.schoolId &&
    left.resourceId === right.resourceId &&
    left.blockDate === right.blockDate &&
    left.startsAt === right.startsAt &&
    left.endsAt === right.endsAt &&
    left.reason === right.reason
  );
}

function previewMatchesFacts(facts: BlockFacts, preview: ResourceBlockPreview) {
  return (
    preview.schoolId === facts.schoolId &&
    preview.roomId === facts.resourceId &&
    preview.blockDate === facts.blockDate &&
    preview.startsAt === facts.startsAt &&
    preview.endsAt === facts.endsAt
  );
}

/** 确认必须持有本轮预览签发的非空影响令牌；缺失时不得进入必然失败的创建请求。 */
function hasImpactToken(
  preview: ResourceBlockPreview,
): preview is ResourceBlockPreview & { impactToken: string } {
  return (
    typeof preview.impactToken === "string" &&
    preview.impactToken.trim().length > 0
  );
}

function policyValues(policy: SchedulePolicyView): SchedulePolicyValues {
  return {
    blockTeacherUnavailable: policy.blockTeacherUnavailable ?? true,
    blockRoomUnavailable: policy.blockRoomUnavailable ?? true,
    minGapMinutes: policy.minGapMinutes ?? 0,
    minutesPerHour: policy.minutesPerHour ?? 60,
    requireCampusDistance: policy.requireCampusDistance ?? false,
  };
}

function samePolicyValues(
  left: SchedulePolicyValues,
  right: SchedulePolicyValues,
) {
  return (
    left.blockTeacherUnavailable === right.blockTeacherUnavailable &&
    left.blockRoomUnavailable === right.blockRoomUnavailable &&
    left.minGapMinutes === right.minGapMinutes &&
    left.minutesPerHour === right.minutesPerHour &&
    left.requireCampusDistance === right.requireCampusDistance
  );
}

function policyImpactLines(
  current: SchedulePolicyValues,
  next: SchedulePolicyValues,
) {
  const lines: string[] = [];
  if (current.blockTeacherUnavailable !== next.blockTeacherUnavailable)
    lines.push(
      `教师活动/休假时将${next.blockTeacherUnavailable ? "阻断" : "仅提示并允许继续"}后续排课、调整和发布。`,
    );
  if (current.blockRoomUnavailable !== next.blockRoomUnavailable)
    lines.push(
      `教室预订时将${next.blockRoomUnavailable ? "阻断" : "仅提示并允许继续"}后续排课、调整和发布。`,
    );
  if (current.requireCampusDistance !== next.requireCampusDistance)
    lines.push(
      `已维护的跨校区通勤时间不足时将${next.requireCampusDistance ? "阻断发布" : "标红提示并允许发布"}；距离未维护时仍仅提示、不阻断。`,
    );
  if (current.minGapMinutes !== next.minGapMinutes)
    lines.push(
      `教师最小课间从 ${current.minGapMinutes} 分钟调整为 ${next.minGapMinutes} 分钟，后续手动/自动排课、调整和发布使用新值。`,
    );
  if (current.minutesPerHour !== next.minutesPerHour)
    lines.push(
      `每课时折算分钟数从 ${current.minutesPerHour} 调整为 ${next.minutesPerHour}；只影响之后未显式填写课时的新课次，不重算已有课次。`,
    );
  return lines;
}

/**
 * 排课设置：资源不可用时间、待调整课次与学校级策略。
 *
 * 不可用时间对应旧系统的"教师活动/休假、教室预订"；策略决定这些不可用是阻断还是只警告，
 * 以及同一教师两节课之间至少要隔多少分钟。
 */
export function SchedulingSettings({
  schoolId,
  canMaintain,
  onClose,
  onUnauthorized,
}: {
  schoolId: string;
  canMaintain: boolean;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const [error, setError] = useState("");
  const [message, setMessage] = useState("");
  // 子页创建结果未确定时，外层弹窗也不能关闭：关闭会卸载子页并丢失原样重试身份。
  const [unknownResultPending, setUnknownResultPending] = useState(false);

  const policy = useQuery({
    queryKey: ["schedule-policy", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/schedule-policy",
        {
          params: { query: { schoolId } },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取排课策略");
      return data;
    },
  });

  return (
    <Modal
      title="排课设置"
      open
      width={720}
      // 未确定请求期间保留关闭按钮但禁用，并同时拦住 Escape 与遮罩关闭，
      // 让用户仍能看到“为什么不能关”，而不是误以为界面卡住。
      closable={{ disabled: unknownResultPending }}
      keyboard={!unknownResultPending}
      mask={{ closable: !unknownResultPending }}
      onCancel={() => {
        if (unknownResultPending) return;
        onClose();
      }}
      footer={null}
    >
      {error ? <Alert title={error} type="error" showIcon /> : null}
      {message ? <Alert title={message} type="success" showIcon /> : null}
      {unknownResultPending ? (
        <Alert
          type="warning"
          showIcon
          title="不可用时间有请求结果未确定，暂时不能关闭排课设置。"
          description="请回到“不可用时间”页，用原请求号和原始内容重试；确认成功或服务端明确拒绝后才能关闭。"
          style={{ marginBottom: 12 }}
        />
      ) : null}
      {!canMaintain ? (
        <Alert
          title="当前账号只能查看"
          description="维护不可用时间、处理待调整课次与策略需要该学校的课次维护权限。"
          type="info"
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Tabs
        items={[
          {
            key: "blocks",
            label: "不可用时间",
            children: (
              <BlocksTab
                key={schoolId}
                schoolId={schoolId}
                canMaintain={canMaintain}
                onError={setError}
                onMessage={setMessage}
                onUnknownResultChange={setUnknownResultPending}
              />
            ),
          },
          {
            key: "adjustments",
            label: "待调整课次",
            children: (
              <RoomAdjustmentsTab
                key={schoolId}
                schoolId={schoolId}
                canMaintain={canMaintain}
                onError={setError}
                onMessage={setMessage}
              />
            ),
          },
          {
            key: "minute-spaces",
            label: "上课时段模板",
            children: (
              <MinuteSpaceTab
                key={schoolId}
                schoolId={schoolId}
                canMaintain={canMaintain}
                minutesPerHour={policy.data?.minutesPerHour}
                onError={setError}
                onMessage={setMessage}
                onUnauthorized={onUnauthorized}
              />
            ),
          },
          {
            key: "policy",
            label: "排课策略",
            children: (
              <PolicyTab
                schoolId={schoolId}
                canMaintain={canMaintain}
                policy={policy.data}
                onError={setError}
                onMessage={setMessage}
                onSaved={() => void policy.refetch()}
              />
            ),
          },
          {
            key: "calendar",
            label: "学校校历",
            children: (
              <SchoolCalendarTab
                schoolId={schoolId}
                canMaintain={canMaintain}
                onError={setError}
                onMessage={setMessage}
              />
            ),
          },
          {
            key: "availability",
            label: "教师可授时段",
            children: (
              <TeacherAvailabilityTab
                key={schoolId}
                schoolId={schoolId}
                canMaintain={canMaintain}
                onError={setError}
                onMessage={setMessage}
                onUnauthorized={onUnauthorized}
              />
            ),
          },
          {
            key: "roomPriority",
            label: "教室优先序",
            children: (
              <RoomPriorityTab
                key={schoolId}
                schoolId={schoolId}
                canMaintain={canMaintain}
                onError={setError}
                onMessage={setMessage}
              />
            ),
          },
          {
            key: "teacher-leave",
            label: "教师休假",
            children: (
              <TeacherLeaveTab
                key={schoolId}
                schoolId={schoolId}
                canMaintain={canMaintain}
                onError={setError}
                onMessage={setMessage}
                onUnauthorized={onUnauthorized}
              />
            ),
          },
          {
            key: "daily-digest",
            label: "日课表推送",
            children: (
              <DailyDigestSettingPanel
                key={schoolId}
                schoolId={schoolId}
                canMaintain={canMaintain}
                onUnauthorized={onUnauthorized}
              />
            ),
          },
          {
            key: "teacher-activity",
            label: "活动与酬劳",
            children: (
              <TeacherActivityTab
                key={schoolId}
                schoolId={schoolId}
                canMaintain={canMaintain}
                onError={setError}
                onMessage={setMessage}
                onUnauthorized={onUnauthorized}
              />
            ),
          },
        ]}
      />
    </Modal>
  );
}

/** 管理整日停课，并列出当天仍需处理的草稿和已发布课次。 */
export function SchoolCalendarTab({
  schoolId,
  canMaintain,
  onError,
  onMessage,
}: {
  schoolId: string;
  canMaintain: boolean;
  onError: (message: string) => void;
  onMessage: (message: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [selection, setSelection] = useState<{
    schoolId: string;
    date: string;
  }>();
  const affectedDate =
    selection?.schoolId === schoolId ? selection.date : undefined;
  const queryClient = useQueryClient();
  const [form] = Form.useForm();
  const closures = useQuery({
    queryKey: ["school-closures", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/school-closures",
        {
          params: { query: { schoolId } },
          signal,
        },
      );
      if (!response.ok || !data) return [];
      return data;
    },
  });
  const affectedLessons = useQuery({
    queryKey: [
      "school-conflicts",
      schoolId,
      affectedDate,
      affectedDate,
      "SCHOOL_CLOSED",
    ],
    enabled: Boolean(affectedDate),
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/conflicts", {
        params: {
          query: {
            schoolId,
            from: affectedDate!,
            to: affectedDate!,
            type: "SCHOOL_CLOSED",
          },
        },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取受影响课次");
      return data;
    },
  });

  async function save() {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/teaching/school-closures", {
        headers: { [token.headerName!]: token.token! },
        body: { schoolId, closedOn: values.closedOn, reason: values.reason },
      });
      if (!response.ok) {
        onError("保存失败：请核对日期、原因与课次维护权限。");
        return;
      }
      onMessage("已登记学校停课日");
      setSelection({ schoolId, date: values.closedOn.trim() });
      form.resetFields();
      await Promise.all([
        closures.refetch(),
        queryClient.invalidateQueries({
          queryKey: ["school-conflicts", schoolId],
        }),
      ]);
    } catch {
      onError("请求结果不确定时可用相同日期和原因安全重试。");
    } finally {
      setBusy(false);
    }
  }

  async function cancel(closure: SchoolClosureView) {
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/teaching/school-closures/{id}/cancel",
        {
          params: { path: { id: closure.id! } },
          headers: { [token.headerName!]: token.token! },
          body: { expectedVersion: closure.version! },
        },
      );
      if (!response.ok) {
        onError("取消失败：记录可能已变化，请刷新后重试。");
        return;
      }
      onMessage("已取消停课日，历史记录保留");
      if (closure.closedOn === affectedDate) setSelection(undefined);
      await Promise.all([
        closures.refetch(),
        queryClient.invalidateQueries({
          queryKey: ["school-conflicts", schoolId],
        }),
      ]);
    } catch {
      onError("无法获取安全令牌或网络中断，请刷新后核对结果。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      {canMaintain ? (
        <Form form={form} layout="vertical">
          <Space wrap>
            <Form.Item
              label="停课日期"
              name="closedOn"
              rules={[{ required: true, message: "请输入日期" }]}
            >
              <Input
                placeholder="2026-11-11"
                maxLength={10}
                style={{ width: 140 }}
                disabled={busy}
              />
            </Form.Item>
            <Form.Item
              label="原因"
              name="reason"
              rules={[{ required: true, message: "请填写原因" }]}
            >
              <Input maxLength={200} style={{ width: 260 }} disabled={busy} />
            </Form.Item>
            <Button
              type="primary"
              onClick={() => void save()}
              loading={busy}
              disabled={busy}
            >
              登记停课日
            </Button>
          </Space>
        </Form>
      ) : null}
      <Table
        rowKey="id"
        size="small"
        loading={closures.isPending}
        dataSource={closures.data ?? []}
        pagination={false}
        columns={[
          { title: "日期", dataIndex: "closedOn" },
          { title: "原因", dataIndex: "reason" },
          {
            title: "状态",
            dataIndex: "active",
            render: (active: boolean) => (active ? "停课" : "已取消"),
          },
          {
            title: "操作",
            key: "actions",
            render: (_: unknown, closure: SchoolClosureView) =>
              closure.active && closure.closedOn ? (
                <Space wrap>
                  <Button
                    size="small"
                    onClick={() =>
                      setSelection({ schoolId, date: closure.closedOn! })
                    }
                  >
                    查看受影响课次
                  </Button>
                  {canMaintain ? (
                    <Popconfirm
                      title="取消这个停课日？"
                      description={`${closure.closedOn} · ${closure.reason}`}
                      okText="取消停课"
                      cancelText="返回"
                      onConfirm={() => void cancel(closure)}
                    >
                      <Button size="small" danger loading={busy}>
                        取消
                      </Button>
                    </Popconfirm>
                  ) : null}
                </Space>
              ) : null,
          },
        ]}
        locale={{ emptyText: "尚无学校停课日" }}
      />
      {affectedDate ? (
        <>
          <Typography.Title level={5}>
            {affectedDate} 受影响课次
          </Typography.Title>
          <Typography.Paragraph>
            由教务在教务工作台或课表办理改期、取消及通知。
          </Typography.Paragraph>
          {affectedLessons.isError ? (
            <Alert
              type="error"
              message="无法读取受影响课次"
              action={
                <Button
                  size="small"
                  onClick={() => void affectedLessons.refetch()}
                >
                  重试
                </Button>
              }
            />
          ) : null}
          <Table
            rowKey={(lesson) => lesson.lessonId!}
            size="small"
            loading={affectedLessons.isFetching}
            dataSource={affectedLessons.data ?? []}
            columns={[
              { title: "班级", dataIndex: "className" },
              {
                title: "时间",
                render: (_, lesson) => `${lesson.startsAt}–${lesson.endsAt}`,
              },
              { title: "教师", dataIndex: "teacherName" },
            ]}
            locale={{
              emptyText: affectedLessons.isError
                ? "暂无法显示结果"
                : "暂无受影响课次",
            }}
          />
        </>
      ) : null}
    </>
  );
}

/** 不可用时间：教师直登记；教室预订先预览影响、再按同轮令牌显式确认。 */
export function BlocksTab({
  schoolId,
  canMaintain,
  onError,
  onMessage,
  onUnknownResultChange,
}: {
  schoolId: string;
  canMaintain: boolean;
  onError: (message: string) => void;
  onMessage: (message: string) => void;
  /** 把未确定结果的生命周期上报给设置弹窗，供其锁定 X、Escape 与遮罩关闭。 */
  onUnknownResultChange?: (pending: boolean) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [includeRevoked, setIncludeRevoked] = useState(false);
  const [previewState, setPreviewState] = useState<{
    facts: BlockFacts;
    preview: ResourceBlockPreview;
    impactToken: string;
  } | null>(null);
  const [retryBody, setRetryBody] = useState<ResourceBlockRequest | null>(null);
  // 创建请求在途时结果同样未知：从发出确认起就锁住外层关闭，直到确定成功或失败。
  const [submitPending, setSubmitPending] = useState(false);
  const [form] = Form.useForm();
  const kind =
    (Form.useWatch("kind", form) as BlockKind | undefined) ?? "TEACHER";
  const previewSeq = useRef(0);
  useEffect(() => {
    // 学校或维护权限变化后，旧预览与请求号不能继续用于当前入口。
    previewSeq.current += 1;
    setPreviewState(null);
    setRetryBody(null);
    if (canMaintain) form.resetFields();
  }, [schoolId, canMaintain, form]);
  useEffect(() => {
    // 进入/离开未知结果状态都要通知父级，父级据此锁定或恢复关闭入口。
    onUnknownResultChange?.(submitPending || retryBody !== null);
  }, [onUnknownResultChange, retryBody, submitPending]);
  const blocks = useQuery({
    queryKey: ["resource-blocks", schoolId, includeRevoked],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/resource-blocks",
        {
          params: { query: { schoolId, includeRevoked } },
          signal,
        },
      );
      if (!response.ok || !data) return [];
      return data;
    },
  });
  const resources = useResourceOptions(schoolId, kind);
  const resourceOptions =
    resources.data?.pages.flatMap((page) => page.items) ?? [];
  // 任意一页失败都不能把当前已展示内容谎称为空列表；只有确认没有更多页时才显示空态。
  const resourceLoadFailed =
    resources.isError || resources.isFetchNextPageError;
  // 只要可能还有下一页，或正在加载/加载失败，就保留“加载更多资源”入口。
  const resourceHasMore =
    resources.hasNextPage ||
    resources.isFetchingNextPage ||
    resources.isFetchNextPageError;
  const resourceEmptyText = resources.isPending
    ? "正在读取资源…"
    : resources.isFetchNextPageError
      ? "资源未完整加载，请重试加载更多"
      : resources.isError
        ? "无法读取资源，请稍后重试"
        : resources.hasNextPage
          ? "当前已加载资源中无匹配，可加载更多资源继续查找"
          : "没有可选择的资源";
  const visibleBlocks = (blocks.data ?? []).filter(
    (block) => includeRevoked || !block.revoked,
  );

  /** 只作废旧预览及其令牌；不触碰未确定请求的 body/requestId。 */
  function invalidatePreview() {
    previewSeq.current += 1;
    setPreviewState(null);
  }

  /** 仅在成功或服务端明确拒绝旧令牌/旧事实后调用。 */
  function discardPreviewAndRetry() {
    invalidatePreview();
    setRetryBody(null);
  }

  function currentFacts() {
    return factsFromValues(
      form.getFieldsValue() as Record<string, unknown>,
      schoolId,
    );
  }

  async function previewRoom(values: Record<string, unknown>) {
    // 未确定的创建请求不能再发起新一轮预览：原 body/requestId 必须先原样重试。
    if (retryBody) return;
    const facts = factsFromValues(values, schoolId);
    invalidatePreview();
    const seq = previewSeq.current;
    setBusy(true);
    setRetryBody(null);
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/teaching/resource-blocks/preview",
        {
          headers: { [token.headerName!]: token.token! },
          body: {
            schoolId: facts.schoolId,
            roomId: facts.resourceId,
            blockDate: facts.blockDate,
            startsAt: facts.startsAt,
            endsAt: facts.endsAt,
            reason: facts.reason,
          },
        },
      );
      // 输入已变化或已有更新一轮预览时，旧响应不得覆盖当前表单。
      if (seq !== previewSeq.current) return;
      if (!response.ok || !data) {
        onError("预览失败：请核对教室、日期、时段与课次维护权限。");
        return;
      }
      if (!previewMatchesFacts(facts, data)) {
        onError("预览回显与本次输入不一致，请重新预览。");
        return;
      }
      if (!hasImpactToken(data)) {
        onError(
          "预览未返回有效的影响令牌，无法确认。请重新预览；若仍失败，请联系管理员核对。",
        );
        return;
      }
      if (!factsEqual(facts, currentFacts())) return;
      // 影响令牌是不透明凭证，只允许用 trim 判断是否全空；进入 state 与创建 body 时必须保留原值。
      setPreviewState({
        facts,
        preview: data,
        impactToken: data.impactToken,
      });
    } catch {
      if (seq === previewSeq.current)
        onError("无法获取安全令牌或网络中断，请重新预览。");
    } finally {
      setBusy(false);
    }
  }

  async function submitRoom(body: ResourceBlockRequest) {
    setBusy(true);
    setSubmitPending(true);
    try {
      const token = await csrf();
      const {
        data,
        response,
        error: problem,
      } = await api.POST("/api/teaching/resource-blocks", {
        headers: { [token.headerName!]: token.token! },
        body,
      });
      const code = (problem as { code?: string } | undefined)?.code;
      if (
        code === "ROOM_BLOCK_IMPACT_REQUIRED" ||
        code === "ROOM_BLOCK_IMPACT_CHANGED"
      ) {
        // 服务端明确拒绝本轮令牌/事实，可确认未提交，才允许清除原请求身份。
        discardPreviewAndRetry();
        onError(
          code === "ROOM_BLOCK_IMPACT_REQUIRED"
            ? "登记教室预订前需要重新预览影响并确认。"
            : "教室影响已变化，请重新预览后再确认。",
        );
        return;
      }
      const success = response.status >= 200 && response.status < 300;
      // 408、5xx 与成功状态但缺少响应体都可能已经提交，必须保留原样重试身份。
      if (
        response.status === 408 ||
        response.status >= 500 ||
        (success && !data)
      ) {
        setRetryBody(body);
        onError("请求结果未确定：已保留本次请求号和原始提交内容，可原样重试。");
        return;
      }
      if (!response.ok || !data) {
        // 普通 4xx 是确定失败；若此前有未确定请求，仍保留其身份供原样重试。
        onError("新增失败：请核对教室、日期、时段与课次维护权限。");
        return;
      }
      onMessage("已新增教室预订");
      setRetryBody(null);
      // 创建结果已确定，列表刷新不应继续阻止关闭设置。
      setSubmitPending(false);
      form.resetFields();
      invalidatePreview();
      await blocks.refetch().catch(() => undefined);
    } catch {
      setRetryBody(body);
      onError("请求结果未确定：已保留本次请求号和原始提交内容，可原样重试。");
    } finally {
      setBusy(false);
      setSubmitPending(false);
    }
  }

  async function confirmRoom() {
    if (!canMaintain) return;
    if (!previewState) {
      onError("请先预览教室预订影响。");
      return;
    }
    const facts = currentFacts();
    if (!factsEqual(facts, previewState.facts)) {
      // 仅作废旧预览；若另有未确定请求，其 body/requestId 仍须保留。
      invalidatePreview();
      onError("输入已变化，请重新预览教室预订影响。");
      return;
    }
    await submitRoom({
      schoolId: facts.schoolId,
      roomId: facts.resourceId,
      blockDate: facts.blockDate,
      startsAt: facts.startsAt,
      endsAt: facts.endsAt,
      reason: facts.reason,
      impactToken: previewState.impactToken,
      confirmed: true,
      requestId: newRequestId(),
    });
  }

  async function retryRoom() {
    if (!canMaintain || !retryBody) return;
    await submitRoom(retryBody);
  }

  async function saveTeacher(values: Record<string, unknown>) {
    const facts = factsFromValues(values, schoolId);
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/teaching/resource-blocks", {
        headers: { [token.headerName!]: token.token! },
        body: {
          schoolId,
          teacherId: facts.resourceId,
          blockDate: facts.blockDate,
          startsAt: facts.startsAt,
          endsAt: facts.endsAt,
          reason: facts.reason,
        },
      });
      if (!response.ok) {
        onError("新增失败：请核对资源、日期范围与课次维护权限。");
        return;
      }
      onMessage("已新增不可用时间");
      form.resetFields();
      invalidatePreview();
      await blocks.refetch();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  async function save() {
    if (retryBody) {
      onError("请先原样重试未确定的请求；重试前事实输入已锁定。");
      return;
    }
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    const typed = values as Record<string, unknown>;
    if (typed.kind === "ROOM") {
      await previewRoom(typed);
      return;
    }
    // 教师不可用沿用既有直登记路径，不调用教室预约预览。
    await saveTeacher(typed);
  }

  async function remove(block: ResourceBlockView) {
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.DELETE(
        "/api/teaching/resource-blocks/{id}",
        {
          params: { path: { id: block.id! } },
          headers: { [token.headerName!]: token.token! },
        },
      );
      if (!response.ok) {
        // 休假/活动派生的占用与来源记录共享状态，只能回到来源页面撤销。
        const problem = (await response.json().catch(() => null)) as {
          code?: string;
        } | null;
        if (problem?.code === "TEACHING_BLOCK_DERIVED_BY_LEAVE") {
          onError("该不可用时间由教师休假或活动生成，请在休假/活动页撤销。");
          return;
        }
        onError("撤销失败，请核对课次维护权限。");
        return;
      }
      onMessage("已撤销该不可用时间");
      await blocks.refetch();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  const showPreviewDetails =
    previewState?.preview.detailsVisible === true &&
    previewState.preview.affectedLessonCount != null;
  // 未确定的请求必须能按原 requestId/body 重试；重试前不允许再改事实输入。
  const factFieldsDisabled = busy || Boolean(retryBody);

  return (
    <>
      {canMaintain ? (
        <Form
          form={form}
          layout="vertical"
          initialValues={{ kind: "TEACHER" }}
          onValuesChange={() => {
            // 任一输入变化都让旧预览和旧令牌失效；但不得丢弃未确定请求的身份。
            invalidatePreview();
          }}
        >
          <Space wrap>
            <Form.Item label="资源类型" name="kind">
              <Select
                style={{ width: 110 }}
                options={[
                  { value: "TEACHER", label: "教师" },
                  { value: "ROOM", label: "教室" },
                ]}
                onChange={() => form.setFieldValue("resourceId", undefined)}
                disabled={factFieldsDisabled}
              />
            </Form.Item>
            <Form.Item
              label="资源"
              name="resourceId"
              rules={[{ required: true, message: "请选择资源" }]}
            >
              <Select
                showSearch
                optionFilterProp="label"
                style={{ width: 160 }}
                placeholder="请选择资源"
                status={resourceLoadFailed ? "error" : undefined}
                loading={resources.isPending}
                notFoundContent={resourceEmptyText}
                options={resourceOptions.map((item) => ({
                  value: item.id!,
                  label: item.name!,
                }))}
                disabled={factFieldsDisabled}
                popupRender={(menu) => (
                  <>
                    {menu}
                    {resourceHasMore ? (
                      <div style={{ padding: "4px 8px" }}>
                        {resources.isFetchNextPageError ? (
                          <Typography.Text
                            type="danger"
                            style={{ display: "block", fontSize: 12 }}
                          >
                            无法加载更多资源，请稍后重试
                          </Typography.Text>
                        ) : null}
                        <Button
                          type="link"
                          size="small"
                          loading={resources.isFetchingNextPage}
                          // 阻止按下按钮时抢走搜索框焦点，加载后仍保留用户输入。
                          onMouseDown={(event) => event.preventDefault()}
                          onClick={() => {
                            resources.fetchNextPage().catch(() => undefined);
                          }}
                        >
                          {resources.isFetchingNextPage
                            ? "正在加载更多资源…"
                            : "加载更多资源"}
                        </Button>
                      </div>
                    ) : null}
                  </>
                )}
              />
            </Form.Item>
            <Form.Item
              label="日期"
              name="blockDate"
              rules={[{ required: true }]}
            >
              <Input
                placeholder="2026-05-02"
                maxLength={10}
                style={{ width: 120 }}
                disabled={factFieldsDisabled}
              />
            </Form.Item>
            <Form.Item
              label="开始"
              name="startsAt"
              rules={[{ required: true }]}
            >
              <Input
                placeholder="09:00"
                maxLength={5}
                style={{ width: 80 }}
                disabled={factFieldsDisabled}
              />
            </Form.Item>
            <Form.Item label="结束" name="endsAt" rules={[{ required: true }]}>
              <Input
                placeholder="18:00"
                maxLength={5}
                style={{ width: 80 }}
                disabled={factFieldsDisabled}
              />
            </Form.Item>
            <Form.Item label="原因" name="reason">
              <Input
                maxLength={100}
                style={{ width: 160 }}
                disabled={factFieldsDisabled}
              />
            </Form.Item>
            <Button
              type="primary"
              onClick={() => void save()}
              loading={busy}
              disabled={busy || Boolean(retryBody)}
            >
              {kind === "ROOM" ? "预览教室预订影响" : "新增"}
            </Button>
          </Space>
        </Form>
      ) : null}
      {canMaintain && previewState ? (
        <div style={{ marginTop: 12 }}>
          <Typography.Title level={5}>教室预订影响预览</Typography.Title>
          {showPreviewDetails ? (
            <>
              <Space wrap>
                <Typography.Text>
                  受影响未来课次：
                  {previewState.preview.affectedLessonCount}
                </Typography.Text>
                {previewState.preview.truncated ? (
                  <Typography.Text type="warning">
                    仅展示前 {previewState.preview.lessons?.length ?? 0} 条，
                    影响总数以计数为准
                  </Typography.Text>
                ) : null}
              </Space>
              <Table<AffectedLesson>
                rowKey={(lesson) => lesson.lessonId ?? ""}
                size="small"
                style={{ marginTop: 8 }}
                pagination={false}
                dataSource={previewState.preview.lessons ?? []}
                locale={{ emptyText: "没有受影响的未来课次" }}
                columns={[
                  {
                    title: "课次日期/时段",
                    key: "lessonTime",
                    render: (_: unknown, lesson: AffectedLesson) =>
                      `${lesson.lessonDate ?? "—"} ${lesson.startsAt ?? ""}-${lesson.endsAt ?? ""}`,
                  },
                  {
                    title: "班级",
                    dataIndex: "className",
                    render: (value?: string) => value ?? "—",
                  },
                  {
                    title: "状态",
                    dataIndex: "status",
                    render: (value?: string) =>
                      value ? (LESSON_STATUS_LABEL[value] ?? value) : "—",
                  },
                ]}
              />
            </>
          ) : (
            <Alert
              type="info"
              showIcon
              title="当前账号无教务读取明细权限，请按本次令牌确认"
            />
          )}
          <Space wrap style={{ marginTop: 8 }}>
            <Button
              type="primary"
              onClick={() => void confirmRoom()}
              loading={busy}
              disabled={busy || Boolean(retryBody)}
            >
              确认登记教室预订
            </Button>
            <Button
              onClick={invalidatePreview}
              disabled={busy || Boolean(retryBody)}
              title={
                retryBody
                  ? "请求结果未确定时不能取消预览，请先原样重试"
                  : undefined
              }
            >
              取消预览
            </Button>
          </Space>
        </div>
      ) : null}
      {canMaintain && retryBody ? (
        <Space wrap style={{ marginTop: 8 }}>
          <Alert
            type="warning"
            showIcon
            title="请求结果未确定：请用同一请求号和原始提交内容原样重试。"
            description="重试前事实输入已锁定；取消预览不会清除本次请求身份。"
          />
          <Button
            type="primary"
            onClick={() => void retryRoom()}
            loading={busy}
            disabled={busy}
          >
            原样重试
          </Button>
        </Space>
      ) : null}
      <Space wrap style={{ marginTop: 12, marginBottom: 8 }}>
        <Switch
          aria-label="包含已撤销记录"
          checked={includeRevoked}
          onChange={setIncludeRevoked}
          disabled={busy}
        />
        <Typography.Text>包含已撤销记录</Typography.Text>
      </Space>
      <Table
        rowKey="id"
        size="small"
        loading={blocks.isPending}
        dataSource={visibleBlocks}
        pagination={false}
        columns={[
          { title: "日期", dataIndex: "blockDate" },
          {
            title: "时段",
            render: (_: unknown, block: ResourceBlockView) =>
              `${block.startsAt}-${block.endsAt}`,
          },
          {
            title: "资源",
            render: (_: unknown, block: ResourceBlockView) =>
              block.teacherId
                ? `教师：${block.teacherName}`
                : `教室：${block.roomName}`,
          },
          {
            title: "原因",
            dataIndex: "reason",
            render: (value?: string) => value ?? "—",
          },
          {
            title: "状态",
            key: "revoked",
            render: (_: unknown, block: ResourceBlockView) =>
              block.revoked
                ? `已撤销${block.revokedAt ? ` · ${block.revokedAt}` : ""}`
                : "未撤销",
          },
          {
            title: "操作",
            key: "actions",
            render: (_: unknown, block: ResourceBlockView) =>
              canMaintain && !block.revoked ? (
                <Popconfirm
                  title="撤销这条不可用时间？"
                  description={`${block.blockDate} ${block.startsAt}-${block.endsAt}`}
                  okText="撤销"
                  cancelText="取消"
                  onConfirm={() => void remove(block)}
                >
                  <Button size="small" danger loading={busy}>
                    撤销
                  </Button>
                </Popconfirm>
              ) : null,
          },
        ]}
        locale={{ emptyText: "没有不可用时间：排课只按课程与资源占用判断" }}
      />
    </>
  );
}

/** 学校排课策略：先预览规则变化，再由管理员确认保存。 */
export function PolicyTab({
  schoolId,
  canMaintain,
  policy,
  onError,
  onMessage,
  onSaved,
}: {
  schoolId: string;
  canMaintain: boolean;
  policy: SchedulePolicyView | undefined;
  onError: (message: string) => void;
  onMessage: (message: string) => void;
  onSaved: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [previewed, setPreviewed] = useState<{
    version: number;
    values: SchedulePolicyValues;
  } | null>(null);
  const [form] = Form.useForm();
  // 策略是异步读回来的：initialValues 只在首次挂载生效，数据晚到会让表单停在硬编码默认值，
  // 用户直接点保存就把“默认策略”当成现状写回服务端。
  useEffect(() => {
    if (!policy) return;
    form.setFieldsValue(policyValues(policy));
    setPreviewed(null);
  }, [policy, form]);

  async function previewImpact() {
    if (!policy || !canMaintain || busy) return;
    if (policy.version === undefined) {
      onError("排课策略版本缺失，请刷新后重试。");
      return;
    }
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setPreviewed({
      version: policy.version ?? 0,
      values: {
        blockTeacherUnavailable: values.blockTeacherUnavailable,
        blockRoomUnavailable: values.blockRoomUnavailable,
        minGapMinutes: Number(values.minGapMinutes ?? 0),
        minutesPerHour: Number(values.minutesPerHour ?? 60),
        requireCampusDistance: values.requireCampusDistance,
      },
    });
    onError("");
  }

  async function save() {
    // 没有读到版本号或本轮预览时不能提交，避免绕过影响确认与乐观锁。
    if (!policy || policy.version === undefined || !previewed) {
      onError("请先预览策略影响，再确认保存。");
      return;
    }
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    const next: SchedulePolicyValues = {
      blockTeacherUnavailable: values.blockTeacherUnavailable,
      blockRoomUnavailable: values.blockRoomUnavailable,
      minGapMinutes: Number(values.minGapMinutes ?? 0),
      minutesPerHour: Number(values.minutesPerHour ?? 60),
      requireCampusDistance: values.requireCampusDistance,
    };
    if (
      previewed.version !== (policy.version ?? 0) ||
      !samePolicyValues(previewed.values, next)
    ) {
      setPreviewed(null);
      onError("策略或输入已变化，请重新预览影响。");
      return;
    }
    if (policyImpactLines(policyValues(policy), next).length === 0) {
      onError("策略没有变化，无需保存。");
      return;
    }
    setBusy(true);
    try {
      const token = await csrf();
      const { response } = await api.POST("/api/teaching/schedule-policy", {
        params: { query: { schoolId } },
        headers: { [token.headerName!]: token.token! },
        body: {
          blockTeacherUnavailable: values.blockTeacherUnavailable,
          blockRoomUnavailable: values.blockRoomUnavailable,
          minGapMinutes: Number(values.minGapMinutes ?? 0),
          minutesPerHour: Number(values.minutesPerHour ?? 60),
          expectedVersion: policy.version,
          requireCampusDistance: values.requireCampusDistance,
        },
      });
      if (response.status === 409) {
        onError("策略已被他人修改，请刷新后重试。");
        return;
      }
      if (!response.ok) {
        onError("保存失败：请核对课次维护权限。");
        return;
      }
      onMessage("策略已保存");
      onSaved();
    } catch {
      onError("无法获取安全令牌或网络中断，请重试。");
    } finally {
      setBusy(false);
    }
  }

  const impactLines =
    policy && previewed
      ? policyImpactLines(policyValues(policy), previewed.values)
      : [];

  return (
    <Form
      form={form}
      layout="vertical"
      onValuesChange={() => setPreviewed(null)}
      initialValues={{
        blockTeacherUnavailable: policy?.blockTeacherUnavailable ?? true,
        blockRoomUnavailable: policy?.blockRoomUnavailable ?? true,
        minGapMinutes: policy?.minGapMinutes ?? 0,
        minutesPerHour: policy?.minutesPerHour ?? 60,
        requireCampusDistance: policy?.requireCampusDistance ?? false,
      }}
    >
      <Form.Item
        label="教师不可用（活动/休假）时"
        name="blockTeacherUnavailable"
        valuePropName="checked"
      >
        <Switch
          checkedChildren="阻断"
          unCheckedChildren="仅警告"
          disabled={!canMaintain || busy}
        />
      </Form.Item>
      <Form.Item
        label="教室被预订时"
        name="blockRoomUnavailable"
        valuePropName="checked"
      >
        <Switch
          checkedChildren="阻断"
          unCheckedChildren="仅警告"
          disabled={!canMaintain || busy}
        />
      </Form.Item>
      <Form.Item
        label="已维护的跨校区通勤时间不足时（发布阶段）"
        name="requireCampusDistance"
        valuePropName="checked"
      >
        <Switch
          checkedChildren="阻断发布"
          unCheckedChildren="仅提示"
          disabled={!canMaintain || busy}
        />
      </Form.Item>
      <Form.Item
        label="教师两节课之间最小间隔（分钟，0 表示不限制）"
        name="minGapMinutes"
      >
        <InputNumber
          min={0}
          max={240}
          step={5}
          style={{ width: 160 }}
          disabled={!canMaintain || busy}
        />
      </Form.Item>
      <Form.Item
        label="每课时折算分钟数（15–240，默认 60）"
        name="minutesPerHour"
        tooltip="课次课时数 = 课次时长 / 该值。例如 90 分钟课次按 45 分钟/课时折算为 2 课时。只影响之后新建的课次。"
      >
        <InputNumber
          min={15}
          max={240}
          step={5}
          style={{ width: 160 }}
          disabled={!canMaintain || busy}
        />
      </Form.Item>
      <Typography.Text type="secondary">
        不可用时段开关控制排课提示或阻断；跨校区距离开关只控制已维护距离不足时是否阻断发布。距离未维护始终仅提示，不阻断。
      </Typography.Text>
      {canMaintain ? (
        <div style={{ display: "grid", gap: 12, marginTop: 12 }}>
          <Button
            onClick={() => void previewImpact()}
            disabled={busy || !policy}
          >
            预览影响
          </Button>
          {previewed ? (
            <Alert
              type={impactLines.length > 0 ? "info" : "success"}
              showIcon
              title="排课策略影响预览"
              description={
                <>
                  {impactLines.length > 0 ? (
                    <ul style={{ margin: "8px 0", paddingLeft: 20 }}>
                      {impactLines.map((line) => (
                        <li key={line}>{line}</li>
                      ))}
                    </ul>
                  ) : (
                    <div>策略没有变化，无需保存。</div>
                  )}
                  <div>
                    新的占用、间隔和通勤规则用于后续排课与发布校验；课时折算只用于之后的新建课次。不会自动删除或重排既有课次，也不会重算已有课时与历史消费。
                  </div>
                  <div>
                    教师资质开关和取消、缺勤、补课规则由各自的学校级配置单独预览与管理，不在本次修改范围内。
                  </div>
                </>
              }
            />
          ) : null}
          <Button
            type="primary"
            onClick={() => void save()}
            loading={busy}
            disabled={busy || !policy || !previewed || impactLines.length === 0}
          >
            确认保存策略
          </Button>
        </div>
      ) : null}
    </Form>
  );
}

/**
 * 读取当前学校、当前资源种类的资源下拉选项。
 *
 * 组织选项接口的 type 表示组织层级（SCHOOL/CAMPUS/...），不是资源种类；用它取 ROOM/TEACHER
 * 只会得到可读学校。这里改用组织资源列表，但不在挂载时循环取完所有页：首次只读第 0 页
 * （size 最大 100），之后仅由用户点击“加载更多资源”再读下一页。这样大校区不会因为打开表单
 * 就串行发起大量 HTTP 请求并把全部资源留在内存里。
 *
 * 是否还有下一页：已知 total 时看是否取满；total 缺失时只有上一页为满页才允许继续。
 * 已知 total 未取满却返回短页/空页、或到达服务端页号上限仍有下一页时抛出错误，
 * 不把不完整结果静默当成完整列表。
 */
function useResourceOptions(schoolId: string, kind: BlockKind) {
  return useInfiniteQuery({
    // 缓存区分学校与资源种类；切换后各自从第 0 页开始。
    queryKey: ["resource-options", schoolId, kind],
    initialPageParam: {
      page: 0,
      fetchedBefore: 0,
    } as ResourcePageParam,
    queryFn: async ({ pageParam, signal }): Promise<ResourcePage> => {
      if (pageParam.page > RESOURCE_PAGE_LIMIT) {
        throw new Error("资源列表分页超过接口上限，无法确认结果完整");
      }
      const { data, response } = await api.GET(
        "/api/organization/resources/{kind}",
        {
          params: {
            path: { kind },
            query: {
              schoolId,
              page: pageParam.page,
              size: RESOURCE_PAGE_SIZE,
            },
          },
          signal,
        },
      );
      if (!response.ok || !data) {
        throw new Error("无法读取资源列表");
      }
      const items = data.items ?? [];
      const total = typeof data.total === "number" ? data.total : undefined;
      const knownTotal = total ?? pageParam.knownTotal;
      const fetched = pageParam.fetchedBefore + items.length;
      // 已知总数尚未取满，服务端却返回短页/空页：不能把不完整结果当成功。
      if (
        knownTotal !== undefined &&
        fetched < knownTotal &&
        items.length < RESOURCE_PAGE_SIZE
      ) {
        throw new Error("资源列表未取满已知总数，无法确认结果完整");
      }
      // 已到页号上限但确定还有下一页：宁可报错，也不静默截断。
      if (
        pageParam.page >= RESOURCE_PAGE_LIMIT &&
        knownTotal !== undefined &&
        fetched < knownTotal
      ) {
        throw new Error("资源列表分页超过接口上限，无法确认结果完整");
      }
      const pageItems: ResourceOption[] = [];
      for (const item of items) {
        if (!item.id || !item.name) continue;
        // 请求已限定 schoolId；这里再排除其他学校资源，确保不跨学校显示。
        if (item.schoolId && item.schoolId !== schoolId) continue;
        pageItems.push({ id: item.id, name: item.name });
      }
      return {
        page: pageParam.page,
        items: pageItems,
        received: items.length,
        fetched,
        total: knownTotal,
      };
    },
    getNextPageParam: (lastPage) => {
      // total 缺失时不能把 fetched 当成权威总数，只有满页才允许继续。
      const hasMore =
        lastPage.total !== undefined
          ? lastPage.fetched < lastPage.total
          : lastPage.received >= RESOURCE_PAGE_SIZE;
      if (!hasMore) return undefined;
      return {
        page: lastPage.page + 1,
        knownTotal: lastPage.total,
        fetchedBefore: lastPage.fetched,
      } as ResourcePageParam;
    },
    // 无限查询的自动重取（重新挂载、窗口聚焦、重连）会串行重放所有已加载页；
    // 关闭这些自动重取，保证只有用户点击“加载更多资源”才继续请求下一页。
    refetchOnMount: false,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
}
