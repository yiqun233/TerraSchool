import { TransferPlans } from "./TransferPlans";
import { EmbeddedServiceRecords } from "../service-records/EmbeddedServiceRecords";
import { usePageActions } from "../../app/session";
import { useSchoolId } from "../../app/school";
import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Drawer,
  Dropdown,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tabs,
  Tag,
  Typography,
} from "antd";
import { api, csrf } from "../../shared/http";
import { SeatHoldsDialog } from "./SeatHoldsDialog";
import { GuestMakeupDialog } from "./GuestMakeupDialog";
import { ClassMergeDialog } from "./ClassMergeDialog";
import {
  LessonCorrectionDialog,
  LessonCorrectionQueue,
} from "./LessonCorrectionDialogs";
import {
  LessonCancellationDialog,
  LessonExceptionPolicyDialog,
} from "./LessonExceptionDialogs";
import { businessError } from "../shared/commercial";
import {
  Page,
  QueryContent,
  PageHeader,
  PageState,
  StatusTag,
  Toolbar,
  type StatusTone,
} from "../../shared/ui/Page";
import { PersistentCsvExportButton } from "../shared/PersistentCsvExportButton";
import { SCHEDULABLE_CLASS_STATUS } from "./teachingTypes";
import { UnassignedEnrollmentsPanel } from "./UnassignedEnrollmentsPage";
import { TeachingCalendarPanel } from "./TeachingCalendarPanel";
import { SchedulePlanner } from "./SchedulePlanner";
import { BatchSchedulePlanner } from "./BatchSchedulePlanner";
import { Support } from "./Support";
import { SchedulingSettings } from "./SchedulingSettings";
import {
  AttendanceModal,
  ClassCapacityEditor,
  ClassCreator,
  ClassPlanEditor,
  CloseLessonButton,
  LessonCreator,
  MakeupLessonModal,
  PublishLessonButton,
  ReconciliationDrawer,
  RescheduleLessonModal,
  SwapLessonModal,
} from "./TeachingDialogs";
import {
  CLASS_STATUS,
  LESSON_STATUS,
  TeacherWorkbenchPanel,
} from "./TeachingPanels";
import { storedClashNotes } from "./clashNotes";
import { ClassRestDayTab } from "./ClassRestDayTab";
import { ClassSettingsPanel } from "./ClassSettingsPanel";
import {
  AttendanceReportPanel,
  ResourceDailyPanel,
  TeachingOverviewPanel,
} from "./TeachingReportPanels";
import { LessonSwapPanel } from "./LessonSwapPanel";
import {
  TeacherAttendancePanel,
  TeacherCheckInPanel,
} from "./TeacherAttendancePanels";
import { LessonContentDrawer } from "./LessonContentDrawer";
import { HomeworkDrawer } from "./HomeworkDrawer";
import { LessonFeedbackDrawer } from "./LessonFeedbackDrawer";
import type { components } from "../../shared/generated/api";
import type {
  LessonView,
  ClassMemberView,
  EnrollmentView,
  TeacherWorkbench,
  TeacherClassWorkbench,
  TeacherWorkbenchLesson,
  DailyResourceSchedule,
  StudentConsumptionPage,
  AttendanceReport,
  TeachingOverviewReport,
} from "./teachingTypes";
import { newRequestId } from "../../shared/ids";
import { useSchoolDictionaryLabels } from "../shared/schoolDictionaryLabels";

/** 生命周期动作的确认文案与错误提示。 */
const LIFECYCLE_ACTIONS = {
  review: {
    title: "确认审核通过？",
    content: "审核后班级从待定班变为新班，可继续加学员与排课。",
    okText: "确认审核",
    conflict: "班级状态已变化，请刷新后核对。",
  },
  open: {
    title: "确认开班？",
    content:
      "开班要求至少 1 名在读学员与至少 1 个已发布课次；开班后自动锁定课表，改排课前需先解锁。",
    okText: "确认开班",
    conflict:
      "开班条件不足或班级状态已变化：需要至少 1 名在读学员与至少 1 个已发布课次。",
  },
  unlock: {
    title: "确认解锁课表？",
    content: "解锁后允许调整课次；班级仍为已开班，请谨慎操作。",
    okText: "确认解锁",
    conflict: "班级状态已变化或课表未锁定，请刷新后核对。",
  },
} as const;

// 原有导入路径保持不变：外部（含测试）仍可从本文件取这些组件。
export {
  AttendanceModal,
  ClassCapacityEditor,
  ClassCreator,
  CloseLessonButton,
  LessonCreator,
  MakeupLessonModal,
  PublishLessonButton,
  ReconciliationDrawer,
  RescheduleLessonModal,
  SwapLessonModal,
} from "./TeachingDialogs";

function localDate(offsetDays: number) {
  const date = new Date();
  date.setDate(date.getDate() + offsetDays);
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

/**
 * 教务工作台：班级 → 课次 → 发布 → 考勤确认 → 关闭课次（唯一消费固化点）。
 *
 * 页面对话只提交状态与版本；消费金额由服务端按报名冻结单价计算，页面只展示对账结果。
 */
export function TeachingWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const [schoolId, setSchoolId, globalSchool] = useSchoolId();
  const [classSearch, setClassSearch] = useState("");
  const [classId, setClassId] = useState<string>();
  const [transferMember, setTransferMember] = useState<ClassMemberView>();
  const [transferReason, setTransferReason] = useState("");
  const [transferBusy, setTransferBusy] = useState(false);
  const [transferTargetClassId, setTransferTargetClassId] = useState<string>();
  const [transferApprovalId, setTransferApprovalId] = useState("");
  const [transferPriceVersionId, setTransferPriceVersionId] = useState("");
  const [withdrawalTarget, setWithdrawalTarget] = useState<string>();
  const [withdrawalApprovalId, setWithdrawalApprovalId] = useState("");
  const [withdrawalReasonCode, setWithdrawalReasonCode] = useState("");
  const [withdrawalReasonText, setWithdrawalReasonText] = useState("");
  const [withdrawalError, setWithdrawalError] = useState("");
  const [withdrawalBusy, setWithdrawalBusy] = useState(false);
  const [addingMembersOpen, setAddingMembersOpen] = useState(false);
  const [memberEnrollmentId, setMemberEnrollmentId] = useState<string>();
  const [memberClassIds, setMemberClassIds] = useState<string[]>([]);
  const [enrollmentPage, setEnrollmentPage] = useState(0);
  const [addingMemberBusy, setAddingMemberBusy] = useState(false);
  const [creatingClass, setCreatingClass] = useState(false);
  const [capacityFor, setCapacityFor] = useState<
    components["schemas"]["ClassView"] | null
  >(null);
  const [planFor, setPlanFor] = useState<
    components["schemas"]["ClassView"] | null
  >(null);
  const [mergeFor, setMergeFor] = useState<
    components["schemas"]["ClassView"] | null
  >(null);
  const [copyFor, setCopyFor] = useState<
    components["schemas"]["ClassView"] | null
  >(null);
  const [copyName, setCopyName] = useState("");
  const [copyBusy, setCopyBusy] = useState(false);
  const closeRequests = useRef(new Map<string, string>());
  const lifecycleRequests = useRef(new Map<string, string>());
  const copyRequests = useRef(new Map<string, string>());
  const [creatingLesson, setCreatingLesson] = useState(false);
  const [scheduling, setScheduling] = useState(false);
  const [batchScheduling, setBatchScheduling] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [attendanceOpen, setAttendanceOpen] = useState(false);
  const [attendanceFor, setAttendanceFor] = useState<LessonView | null>(null);
  const [seatHoldsOpen, setSeatHoldsOpen] = useState(false);
  const [personalAttendance, setPersonalAttendance] = useState(false);
  const [rescheduleFor, setRescheduleFor] = useState<LessonView | null>(null);
  const [swapFor, setSwapFor] = useState<LessonView | null>(null);
  const [makeupFor, setMakeupFor] = useState<LessonView | null>(null);
  const [guestMakeupFor, setGuestMakeupFor] = useState<LessonView | null>(null);

  const [contentFor, setContentFor] = useState<LessonView | null>(null);
  const [homeworkFor, setHomeworkFor] = useState<LessonView | null>(null);
  const [feedbackFor, setFeedbackFor] = useState<LessonView | null>(null);
  const [correctionQueue, setCorrectionQueue] = useState(false);
  const [correctionFor, setCorrectionFor] = useState<{
    id: string;
    date?: string;
  } | null>(null);
  const [exceptionPolicySchool, setExceptionPolicySchool] = useState<string>();
  const [cancellationFor, setCancellationFor] = useState<LessonView | null>(
    null,
  );
  const [reconcileFor, setReconcileFor] = useState<string | null>(null);
  const [teacherClassId, setTeacherClassId] = useState<string | null>(null);
  const [error, setError] = useState("");
  const [workbenchFrom, setWorkbenchFrom] = useState(() => localDate(0));
  const [workbenchTo, setWorkbenchTo] = useState(() => localDate(30));
  const [resourceDay, setResourceDay] = useState(() => localDate(0));
  const [attendanceFrom, setAttendanceFrom] = useState(() => localDate(-30));
  const [attendanceTo, setAttendanceTo] = useState(() => localDate(0));
  const [attendanceReasonCode, setAttendanceReasonCode] = useState("");
  const [section, setSection] = useState("classes");
  const overviewOpen = section === "overview";
  const [resourcePage, setResourcePage] = useState(1);
  const [resourceFilter, setResourceFilter] = useState({
    teacher: "",
    room: "",
  });
  const filteringResources = !!(resourceFilter.teacher || resourceFilter.room);
  const [consumptionPage, setConsumptionPage] = useState(1);
  const cancelRequests = useRef(
    new Map<string, { reason: string; version: number; requestId: string }>(),
  );
  const transferRequests = useRef(
    new Map<string, { fingerprint: string; requestId: string }>(),
  );
  const withdrawalRequests = useRef(
    new Map<string, { fingerprint: string; requestId: string }>(),
  );
  const queryClient = useQueryClient();

  const capabilities = useQuery({
    queryKey: ["teaching-capabilities"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/capabilities", {
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教务权限");
      return data;
    },
  });
  const current = schoolId ?? capabilities.data?.schools?.[0]?.id;
  const school = capabilities.data?.schools?.find(
    (item) => item.id === current,
  );
  const withdrawalReasons = useSchoolDictionaryLabels(
    school ? (current ?? "") : "",
    "ENROLLMENT_REASON",
    [],
  );
  const classes = useQuery({
    queryKey: ["teaching-classes", current],
    enabled: !!current && !!school && !!capabilities.data?.canRead,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/classes", {
        params: { query: { schoolId: current! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data)
        throw new Error("无法读取班级列表，请核对当前权限");
      return data;
    },
  });
  const selectedClass = classes.data?.find((item) => item.id === classId);
  // 仅在当前学校选班，跨课程需指定目标价格版本。
  const transferTargets =
    classes.data?.filter(
      (item) =>
        item.id !== classId && SCHEDULABLE_CLASS_STATUS.has(item.status ?? ""),
    ) ?? [];
  const curricula = useQuery({
    queryKey: ["teaching-curricula", current],
    enabled: !!current && !!school?.maintainable,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/product/catalog", {
        params: { query: { schoolId: current! } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      // 读不到课程不能当成“没有课程”：建班下拉会因此空白，用户会以为是数据缺失。
      if (!response.ok || !data)
        throw new Error("无法读取课程目录，请稍后重试");
      return data.curricula ?? [];
    },
  });
  const lessons = useQuery({
    queryKey: ["teaching-lessons", classId],
    enabled: !!classId,
    queryFn: async ({ signal }) => {
      if (!classId) return [];
      const { data, response } = await api.GET("/api/teaching/lessons", {
        params: { query: { classId: classId! } },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取课次");
      return data;
    },
  });
  const members = useQuery({
    queryKey: ["teaching-members", classId],
    enabled: !!classId,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/classes/{id}/members",
        {
          params: { path: { id: classId! } },
          signal,
        },
      );
      if (!response.ok || !data) return [];
      return data;
    },
  });
  const enrollments = useQuery({
    queryKey: ["teaching-add-member-enrollments", current, enrollmentPage],
    enabled: addingMembersOpen && !!current && !!selectedClass?.id,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/enrollment/enrollments", {
        params: {
          query: {
            schoolId: current!,
            status: "ACTIVE",
            page: enrollmentPage,
            size: 100,
          },
        },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403)
        throw new Error(
          "需要报名读取权限才能选择已有报名；请联系管理员开通 ENROLLMENT 读取权限。",
        );
      if (!response.ok || !data) throw new Error("无法读取有效报名列表");
      return data;
    },
  });
  const joinedEnrollmentIds = new Set(
    (members.data ?? []).map((item) => item.enrollmentId).filter(Boolean),
  );
  const availableEnrollments = (enrollments.data?.items ?? []).filter(
    (item) => item.id && !joinedEnrollmentIds.has(item.id),
  );
  const teacherWorkbench = useQuery({
    queryKey: ["teacher-workbench", workbenchFrom, workbenchTo],
    enabled: capabilities.data?.canRead
      ? section === "mine"
      : !!capabilities.data?.canReadMySchedule,
    queryFn: async ({ signal }): Promise<TeacherWorkbench> => {
      const { data, response } = await api.GET("/api/teaching/me/workbench", {
        params: { query: { from: workbenchFrom, to: workbenchTo } },
        signal,
      });
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教师本人课表");
      return data;
    },
  });
  const teacherClassWorkbench = useQuery({
    queryKey: ["teacher-class-workbench", teacherClassId],
    enabled: !!teacherClassId,
    queryFn: async ({ signal }): Promise<TeacherClassWorkbench> => {
      const { data, response } = await api.GET(
        "/api/teaching/me/classes/{id}",
        { params: { path: { id: teacherClassId! } }, signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取本人班级工作台");
      return data;
    },
  });
  const savedAttendance = useQuery({
    queryKey: ["lesson-attendance", attendanceFor?.id],
    enabled: !!attendanceFor?.id,
    staleTime: 0,
    gcTime: 0,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/lessons/{id}/attendance",
        { params: { path: { id: attendanceFor!.id! } }, signal },
      );
      if (response.status === 401) onUnauthorized();
      if (!response.ok || !data) throw new Error("无法读取已登记的考勤");
      return data;
    },
  });
  const resourceSchedule = useQuery({
    queryKey: [
      "teaching-resource-daily-schedule",
      current,
      resourceDay,
      filteringResources ? "day" : resourcePage,
    ],
    enabled:
      section === "resources" && !!current && !!capabilities.data?.canRead,
    queryFn: async ({ signal }): Promise<DailyResourceSchedule> => {
      const readPage = async (page: number) => {
        const { data, response } = await api.GET(
          "/api/teaching/reports/resource-daily-schedule",
          {
            params: {
              query: {
                schoolId: current!,
                day: resourceDay,
                page,
                pageSize: filteringResources ? 200 : 100,
              },
            },
            signal,
          },
        );
        if (response.status === 401) {
          onUnauthorized();
          throw new Error("登录已失效，请重新登录");
        }
        if (!response.ok || !data) throw new Error("无法读取资源日程");
        return data;
      };
      if (!filteringResources) return readPage(resourcePage - 1);
      // 日报接口按页返回，筛选时按学校与日期缓存全天课次，避免遗漏后续页。
      const first = await readPage(0);
      const lessons = [...(first.lessons ?? [])];
      const pages = Math.ceil((first.total ?? 0) / 200);
      for (let page = 1; page < pages; page++) {
        const next = await readPage(page);
        lessons.push(...(next.lessons ?? []));
      }
      return { ...first, lessons };
    },
  });
  const actions = usePageActions();
  const canReadConsumption =
    actions === undefined ||
    (actions.includes("FUNDS_READ") && actions.includes("FINANCE_REPORT_READ"));
  const studentConsumption = useQuery<StudentConsumptionPage | null>({
    queryKey: ["teaching-student-consumption", current, consumptionPage],
    enabled:
      section === "consumption" &&
      canReadConsumption &&
      !!current &&
      !!capabilities.data?.canRead,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/student-consumption",
        {
          params: {
            query: { schoolId: current!, page: consumptionPage - 1, size: 50 },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (response.status === 403) return null;
      if (!response.ok || !data) throw new Error("无法读取学员消费对账");
      return data;
    },
  });
  const attendanceReport = useQuery({
    queryKey: [
      "teaching-attendance-report",
      current,
      attendanceFrom,
      attendanceTo,
      attendanceReasonCode,
    ],
    enabled:
      section === "attendance" && !!current && !!capabilities.data?.canRead,
    queryFn: async ({ signal }): Promise<AttendanceReport> => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/attendance",
        {
          params: {
            query: {
              schoolId: current!,
              from: attendanceFrom,
              to: attendanceTo,
              reasonCode: attendanceReasonCode || undefined,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取考勤统计");
      return data;
    },
  });
  const teachingOverview = useQuery({
    queryKey: [
      "teaching-overview-report",
      current,
      attendanceFrom,
      attendanceTo,
    ],
    enabled: overviewOpen && !!current && !!capabilities.data?.canRead,
    queryFn: async ({ signal }): Promise<TeachingOverviewReport> => {
      const { data, response } = await api.GET(
        "/api/teaching/reports/overview",
        {
          params: {
            query: {
              schoolId: current!,
              from: attendanceFrom,
              to: attendanceTo,
            },
          },
          signal,
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效，请重新登录");
      }
      if (!response.ok || !data) throw new Error("无法读取教务综合情况");
      return data;
    },
  });

  async function closeClass(row: components["schemas"]["ClassView"]) {
    const classId = row.id;
    if (!classId) return;
    const version = row.version ?? 0;
    Modal.confirm({
      title: "确认结班？",
      content: "结班会结束该班的在班关系；存在未关闭课次时操作会被拒绝。",
      okText: "确认结班",
      cancelText: "取消",
      onOk: async () => {
        let requestId = closeRequests.current.get(classId);
        if (!requestId) {
          requestId = newRequestId();
          closeRequests.current.set(classId, requestId);
        }
        setError("");
        try {
          const token = await csrf();
          const { response } = await api.POST(
            "/api/teaching/classes/{id}/close",
            {
              params: { path: { id: classId } },
              headers: { [token.headerName!]: token.token! },
              body: { requestId, expectedVersion: version },
            },
          );
          if (response.status === 401) {
            onUnauthorized();
            return;
          }
          if (!response.ok) {
            setError(
              response.status === 409
                ? "班级版本或课次状态已变化，请刷新后核对。"
                : "结班失败，请核对权限及未关闭课次。",
            );
            return;
          }
          closeRequests.current.delete(classId);
          await Promise.all([
            queryClient.invalidateQueries({ queryKey: ["teaching-classes"] }),
            queryClient.invalidateQueries({
              queryKey: ["teaching-members", classId],
            }),
          ]);
        } catch {
          setError("结班结果未确认，请刷新班级和课次后核对。");
        }
      },
    });
  }

  /** 审核、开班、解锁共用一次请求；请求标识按「动作 + 版本」复用，重试不会重复执行。 */
  async function runClassLifecycle(
    row: components["schemas"]["ClassView"],
    action: keyof typeof LIFECYCLE_ACTIONS,
  ) {
    const classId = row.id;
    if (!classId) return;
    const version = row.version ?? 0;
    const meta = LIFECYCLE_ACTIONS[action];
    const key = `${classId}:${action}:${version}`;
    Modal.confirm({
      title: meta.title,
      content: meta.content,
      okText: meta.okText,
      cancelText: "返回",
      onOk: async () => {
        let requestId = lifecycleRequests.current.get(key);
        if (!requestId) {
          requestId = newRequestId();
          lifecycleRequests.current.set(key, requestId);
        }
        setError("");
        try {
          const token = await csrf();
          const headers = { [token.headerName!]: token.token! };
          const body = { requestId, expectedVersion: version };
          const { response } =
            action === "review"
              ? await api.POST("/api/teaching/classes/{id}/review", {
                  params: { path: { id: classId } },
                  headers,
                  body,
                })
              : action === "open"
                ? await api.POST("/api/teaching/classes/{id}/open", {
                    params: { path: { id: classId } },
                    headers,
                    body,
                  })
                : await api.POST("/api/teaching/classes/{id}/unlock", {
                    params: { path: { id: classId } },
                    headers,
                    body,
                  });
          if (response.status === 401) {
            onUnauthorized();
            return;
          }
          if (!response.ok) {
            setError(
              response.status === 409
                ? meta.conflict
                : `${meta.okText}失败，请核对权限后重试。`,
            );
            return;
          }
          lifecycleRequests.current.delete(key);
          await queryClient.invalidateQueries({
            queryKey: ["teaching-classes", current],
          });
        } catch {
          setError(`${meta.okText}结果未确认；重试会复用同一请求标识。`);
        }
      },
    });
  }

  /** 复制班级设置；新班级为待定班，需审核后再使用。 */
  async function submitCopy() {
    const classId = copyFor?.id;
    if (!classId) return;
    const name = copyName.trim();
    let requestId = copyRequests.current.get(classId);
    if (!requestId) {
      requestId = newRequestId();
      copyRequests.current.set(classId, requestId);
    }
    setCopyBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/teaching/classes/{id}/copy",
        {
          params: { path: { id: classId } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId, name: name || undefined },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok || !data) {
        setError(
          response.status === 409
            ? "班级名称已存在或源班状态已变化，请改名后重试。"
            : "复制班级失败，请核对班级复制权限。",
        );
        return;
      }
      copyRequests.current.delete(classId);
      setCopyFor(null);
      setCopyName("");
      await queryClient.invalidateQueries({
        queryKey: ["teaching-classes", current],
      });
      if (data.id) setClassId(data.id);
    } catch {
      setError("复制结果未确认；重试会复用同一请求标识。");
    } finally {
      setCopyBusy(false);
    }
  }

  async function transferClassMember(enrollmentId: string) {
    if (!classId || !transferTargetClassId) return;
    const reason = transferReason.trim();
    if (!reason || transferBusy) return;
    setTransferBusy(true);
    const fingerprint = `${classId}|${transferTargetClassId}|${transferPriceVersionId.trim()}|${transferApprovalId.trim()}|${reason}`;
    const previous = transferRequests.current.get(enrollmentId);
    const requestId =
      previous?.fingerprint === fingerprint
        ? previous.requestId
        : newRequestId();
    transferRequests.current.set(enrollmentId, { fingerprint, requestId });
    setError("");
    try {
      const token = await csrf();
      const { response, error: problem } = await api.POST(
        "/api/teaching/enrollments/{id}/transfer",
        {
          params: { path: { id: enrollmentId } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            expectedFromClassId: classId,
            toClassId: transferTargetClassId,
            toPriceVersionId: transferPriceVersionId.trim() || undefined,
            approvalId: transferApprovalId.trim() || undefined,
            reason,
          },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        const code = problem as { code?: string; title?: string } | undefined;
        const messages: Record<string, string> = {
          TRANSFER_SCHEDULE_CONFLICT:
            "目标班与学员其他班级的课次冲突，请重新选班。",
          TRANSFER_ENROLLMENT_EXPIRED: "报名已过有效期，请先核对报名状态。",
          TRANSFER_NO_REMAINING_HOURS: "报名已无可转课时。",
          TRANSFER_INVALID_REMAINING_VALUE:
            "剩余价值异常，请核对优惠、已消及已退金额。",
          TRANSFER_COURSE_SCOPE_REQUIRED:
            "原课时或金额无法按课程核对，请先补齐课程归属。",
          TRANSFER_INTERSCHOOL_CONFIRMATION_REQUIRED:
            "跨校须双方审批和财务核实，不能直接转班。",
          TRANSFER_TARGET_ENROLLMENT_REQUIRED:
            "请使用预约或权益转班，并关联目标报名。",
          TRANSFER_PRICE_VERSION_REQUIRED: "跨课程转班需填写目标价格版本。",
          TRANSFER_PRICE_VERSION_MISMATCH:
            "请核对价格版本所属学校、课程及发布状态。",
          CLASS_CAPACITY_REACHED: "目标班已满，请重新选班。",
          APPROVAL_REQUIRED: "请填写已批准的转班审批单号。",
        };
        setError(
          messages[code?.code ?? code?.title ?? ""] ??
            "转班失败，请核对班级状态、价格版本与审批金额。",
        );
        return;
      }
      transferRequests.current.delete(enrollmentId);
      setTransferMember(undefined);
      setTransferReason("");
      setTransferTargetClassId(undefined);
      setTransferApprovalId("");
      setTransferPriceVersionId("");
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["teaching-members"] }),
        queryClient.invalidateQueries({ queryKey: ["teaching-classes"] }),
      ]);
    } catch {
      setError("转班结果暂时未知，请以相同参数重试或刷新核对班级名册。");
    } finally {
      setTransferBusy(false);
    }
  }

  function withdrawClassMember(enrollmentId: string) {
    setWithdrawalTarget(enrollmentId);
    setWithdrawalApprovalId("");
    setWithdrawalReasonCode("");
    setWithdrawalReasonText("");
    setWithdrawalError("");
  }

  async function submitClassWithdrawal() {
    if (!classId) return;
    const enrollmentId = withdrawalTarget;
    const approvalId = withdrawalApprovalId.trim();
    const reasonCode = withdrawalReasonCode || undefined;
    const reason = reasonCode ? "" : withdrawalReasonText.trim();
    if (!enrollmentId || !approvalId || (!reasonCode && !reason)) return;
    const fingerprint = `${classId}|${approvalId}|${reasonCode ? `CODE:${reasonCode}` : `TEXT:${reason}`}`;
    const previous = withdrawalRequests.current.get(enrollmentId);
    const requestId =
      previous?.fingerprint === fingerprint
        ? previous.requestId
        : newRequestId();
    withdrawalRequests.current.set(enrollmentId, { fingerprint, requestId });
    setWithdrawalBusy(true);
    setWithdrawalError("");
    try {
      const token = await csrf();
      const { response } = await api.POST(
        "/api/teaching/enrollments/{id}/withdraw",
        {
          params: { path: { id: enrollmentId } },
          headers: { [token.headerName!]: token.token! },
          body: { requestId, classId, approvalId, reason, reasonCode },
        },
      );
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setWithdrawalError(
          "退班失败：请核对班级、在班关系和已批准的退班审批单。原请求可重试。",
        );
        return;
      }
      withdrawalRequests.current.delete(enrollmentId);
      setWithdrawalTarget(undefined);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["teaching-members"] }),
        queryClient.invalidateQueries({ queryKey: ["teaching-classes"] }),
      ]);
    } catch {
      setWithdrawalError(
        "退班结果暂时未知，请使用相同参数重试或刷新名册核对。",
      );
    } finally {
      setWithdrawalBusy(false);
    }
  }

  async function addClassMember() {
    if (!memberClassIds.length || !memberEnrollmentId || addingMemberBusy)
      return;
    setAddingMemberBusy(true);
    setError("");
    try {
      const token = await csrf();
      const response = await fetch("/api/teaching/classes/members/batch", {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          [token.headerName!]: token.token!,
        },
        body: JSON.stringify({
          enrollmentId: memberEnrollmentId,
          classIds: memberClassIds,
        }),
      });
      if (response.status === 401) {
        onUnauthorized();
        return;
      }
      if (!response.ok) {
        setError(
          response.status === 403
            ? "加入班级失败：需要教务维护权限；同时请确认报名读取权限和审批要求。"
            : businessError(
                await response.json().catch(() => null),
                "加入班级失败，请确认报名状态、课程、名额与审批。",
              ),
        );
        return;
      }
      setAddingMembersOpen(false);
      setMemberEnrollmentId(undefined);
      setMemberClassIds([]);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["unassigned-enrollments"] }),
        queryClient.invalidateQueries({ queryKey: ["teaching-members"] }),
        queryClient.invalidateQueries({ queryKey: ["teaching-classes"] }),
      ]);
    } catch {
      setError(
        "加入班级结果暂时未知；刷新名册核对后可使用相同报名重试。重复加入由服务端按报名和班级幂等处理。",
      );
    } finally {
      setAddingMemberBusy(false);
    }
  }

  async function cancelClass(row: components["schemas"]["ClassView"]) {
    if (!row.id) return;
    const classId = row.id;
    const version = row.version ?? 0;
    Modal.confirm({
      title: "确认取消班级？",
      content: "待定班与新班可以取消；取消会结束该班的在班关系并保留取消记录。",
      okText: "确认取消",
      cancelText: "返回",
      onOk: async () => {
        const reason = window.prompt("请输入取消原因")?.trim();
        if (!reason) return;
        let request = cancelRequests.current.get(classId);
        if (
          !request ||
          request.reason !== reason ||
          request.version !== version
        ) {
          request = { reason, version, requestId: newRequestId() };
          cancelRequests.current.set(classId, request);
        }
        setError("");
        try {
          const token = await csrf();
          const { response } = await api.POST(
            "/api/teaching/classes/{id}/cancel",
            {
              params: { path: { id: classId } },
              headers: { [token.headerName!]: token.token! },
              body: {
                requestId: request.requestId,
                expectedVersion: version,
                reason,
              },
            },
          );
          if (response.status === 401) {
            onUnauthorized();
            return;
          }
          if (!response.ok) {
            setError(
              response.status === 409
                ? "班级状态已变化或已开班不能取消，请刷新后核对。"
                : "取消班级失败，请核对维护权限。",
            );
            return;
          }
          cancelRequests.current.delete(classId);
          await queryClient.invalidateQueries({
            queryKey: ["teaching-classes", current],
          });
        } catch {
          setError(
            "取消结果未确认；可用相同原因重试，系统会按请求标识防止重复执行。",
          );
        }
      },
    });
  }

  if (capabilities.error)
    return (
      <PageState
        title="教务与考勤"
        description="正在确认当前账号的教务权限。"
        stateTitle="无法读取教务权限"
        stateHint={capabilities.error.message}
        action={
          <Button onClick={() => void capabilities.refetch()}>重试</Button>
        }
      />
    );
  if (capabilities.isPending)
    return (
      <PageState
        title="教务与考勤"
        description="正在确认当前账号的教务权限。"
        loading
      />
    );
  const teacherPanels = (
    <>
      <TeacherWorkbenchPanel
        from={workbenchFrom}
        to={workbenchTo}
        onFromChange={setWorkbenchFrom}
        onToChange={setWorkbenchTo}
        data={teacherWorkbench.data}
        error={teacherWorkbench.error}
        fetching={teacherWorkbench.isFetching}
        onRefresh={() => void teacherWorkbench.refetch()}
        onOpenClass={setTeacherClassId}
      />
      <Drawer
        title={teacherClassWorkbench.data?.classInfo?.name ?? "本人班级工作台"}
        open={!!teacherClassId}
        size="large"
        onClose={() => setTeacherClassId(null)}
      >
        {teacherClassWorkbench.error ? (
          <Alert
            type="error"
            title={teacherClassWorkbench.error.message}
            showIcon
          />
        ) : null}
        <Descriptions
          size="small"
          column={2}
          items={[
            {
              key: "curriculum",
              label: "课程",
              children: teacherClassWorkbench.data?.classInfo?.curriculumName,
            },
            {
              key: "status",
              label: "班级状态",
              children:
                CLASS_STATUS[
                  teacherClassWorkbench.data?.classInfo?.status ?? ""
                ]?.label ?? "—",
            },
            {
              key: "group",
              label: "团培",
              children: teacherClassWorkbench.data?.classInfo?.groupTraining
                ? "是"
                : "否",
            },
          ]}
        />
        <Typography.Title level={5}>班级名册</Typography.Title>
        <Table
          rowKey="enrollmentId"
          size="small"
          loading={teacherClassWorkbench.isFetching}
          dataSource={teacherClassWorkbench.data?.members ?? []}
          scroll={{ x: 580 }}
          pagination={false}
          columns={[
            { title: "学员", dataIndex: "studentName" },
            { title: "入班日期", dataIndex: "joinedOn" },
            {
              title: "状态",
              dataIndex: "status",
              render: (status: string) =>
                status === "ACTIVE" ? "在班" : status,
            },
          ]}
        />
        <Typography.Title level={5}>本人授课课次</Typography.Title>
        <Table
          rowKey="id"
          size="small"
          loading={teacherClassWorkbench.isFetching}
          dataSource={teacherClassWorkbench.data?.lessons ?? []}
          scroll={{ x: 760 }}
          pagination={false}
          columns={[
            { title: "日期", dataIndex: "lessonDate" },
            {
              title: "时间",
              render: (_: unknown, row: TeacherWorkbenchLesson) =>
                `${row.startsAt}–${row.endsAt}`,
            },
            {
              title: "教学记录",
              render: (_: unknown, row: TeacherWorkbenchLesson) =>
                row.status !== "CANCELLED" && (
                  <Space>
                    {actions?.includes("TEACHING_CONTENT_MAINTAIN") && (
                      <Button onClick={() => setContentFor(row)}>
                        课堂内容
                      </Button>
                    )}
                    {actions?.includes("HOMEWORK_MAINTAIN") && (
                      <Button onClick={() => setHomeworkFor(row)}>作业</Button>
                    )}
                    {actions?.includes("FEEDBACK_MAINTAIN") && (
                      <Button onClick={() => setFeedbackFor(row)}>反馈</Button>
                    )}
                  </Space>
                ),
            },
            { title: "课题", dataIndex: "topic" },
            { title: "教室", dataIndex: "roomName" },
            {
              title: "状态",
              dataIndex: "status",
              render: (status: string) => LESSON_STATUS[status] ?? status,
            },
            ...(teacherClassWorkbench.data?.canRecordAttendance
              ? [
                  {
                    title: "操作",
                    key: "recordAttendance",
                    render: (_: unknown, row: TeacherWorkbenchLesson) =>
                      row.status === "PUBLISHED" ? (
                        <Button
                          size="small"
                          onClick={() => {
                            setPersonalAttendance(true);
                            setAttendanceFor(row);
                          }}
                        >
                          登记考勤
                        </Button>
                      ) : null,
                  },
                ]
              : []),
          ]}
        />
      </Drawer>
    </>
  );
  const attendanceEditor = attendanceFor ? (
    savedAttendance.isSuccess ? (
      <AttendanceModal
        lesson={attendanceFor}
        schoolId={schoolId ?? ""}
        members={[
          ...(personalAttendance
            ? (teacherClassWorkbench.data?.members ?? [])
            : (members.data ?? [])
          ).filter((item) => item.status === "ACTIVE"),
          ...(attendanceFor.makeupGuests ?? []).filter(
            (guest) =>
              !(
                personalAttendance
                  ? teacherClassWorkbench.data?.members
                  : members.data
              )?.some(
                (member) =>
                  member.status === "ACTIVE" &&
                  member.enrollmentId === guest.enrollmentId,
              ),
          ),
        ]}
        records={savedAttendance.data}
        draftOnly={personalAttendance || !school?.maintainable}
        onCancel={() => setAttendanceFor(null)}
        onDone={() => {
          setAttendanceFor(null);
          if (personalAttendance) void teacherClassWorkbench.refetch();
          else void lessons.refetch();
        }}
        onError={setError}
      />
    ) : (
      <Modal
        open
        title="读取考勤"
        onCancel={() => setAttendanceFor(null)}
        footer={null}
      >
        {savedAttendance.error ? (
          <Alert type="error" title={savedAttendance.error.message} />
        ) : (
          <Typography.Text>正在读取已登记的考勤…</Typography.Text>
        )}
      </Modal>
    )
  ) : null;
  const teachingDrawers = (
    <>
      {" "}
      {contentFor ? (
        <LessonContentDrawer
          lesson={contentFor}
          canMaintain={!!actions?.includes("TEACHING_CONTENT_MAINTAIN")}
          onClose={() => setContentFor(null)}
          onError={setError}
          onUnauthorized={() => void onUnauthorized()}
        />
      ) : null}
      {homeworkFor ? (
        <HomeworkDrawer
          lesson={homeworkFor}
          canMaintain={!!actions?.includes("HOMEWORK_MAINTAIN")}
          onClose={() => setHomeworkFor(null)}
          onError={setError}
          onUnauthorized={() => void onUnauthorized()}
        />
      ) : null}
      {feedbackFor ? (
        <LessonFeedbackDrawer
          lesson={feedbackFor}
          canMaintain={!!actions?.includes("FEEDBACK_MAINTAIN")}
          onClose={() => setFeedbackFor(null)}
          onError={setError}
          onUnauthorized={() => void onUnauthorized()}
        />
      ) : null}
    </>
  );
  if (!capabilities.data?.canRead && capabilities.data?.canReadMySchedule)
    return (
      <Page>
        <PageHeader title="我的课表" actions={<Support />} />
        {error && !addingMembersOpen ? (
          <Alert title={error} type="error" showIcon />
        ) : null}
        {teacherPanels}
        <TeacherCheckInPanel
          schoolId={current ?? ""}
          onUnauthorized={onUnauthorized}
        />
        {attendanceEditor}
        {teachingDrawers}
      </Page>
    );
  if (!capabilities.data?.canRead)
    return (
      <PageState
        title="教务与考勤"
        stateTitle="没有教务读取权限"
        stateHint="需要 TEACHING_READ 权限；请联系机构管理员在“账号与权限”中开通。"
      />
    );
  const schools = capabilities.data.schools ?? [];
  if (schools.length === 0)
    return (
      <PageState
        title="教务与考勤"
        stateTitle="当前范围内没有可查看的学校"
        stateHint="请先建校并给账号分配学校范围，班级与课次才会可用。"
      />
    );

  return (
    <Page>
      <PageHeader
        title="教务与考勤"
        description="选择班级查看课次和在班学员。关闭课次后才扣课时，草稿和已发布课次不扣课时。"
        actions={
          <>
            {school?.maintainable ? (
              <>
                <Button type="primary" onClick={() => setCreatingClass(true)}>
                  新建班级
                </Button>
                <Button onClick={() => setBatchScheduling(true)}>
                  多班自动排课
                </Button>
              </>
            ) : null}
            {capabilities.data?.canRead && current && school ? (
              <>
                <Support key={current} schoolId={current} />
                {school.maintainable && (
                  <Support key={current + "sms"} schoolId={current} sms />
                )}
                <Button onClick={() => setSettingsOpen(true)}>排课设置</Button>
                <Button onClick={() => setAttendanceOpen(true)}>
                  教师考勤
                </Button>
              </>
            ) : null}
            {current ? (
              <Button onClick={() => setExceptionPolicySchool(current)}>
                取消与补课规则
              </Button>
            ) : null}
            {school?.canCloseLesson ? (
              <Button onClick={() => setCorrectionQueue(true)}>
                待复核的更正
              </Button>
            ) : null}
            {overviewOpen && (
              <Button
                onClick={() => void teachingOverview.refetch()}
                loading={teachingOverview.isFetching}
              >
                刷新教务汇总
              </Button>
            )}{" "}
            {section === "classes" && (
              <Button
                onClick={() => {
                  void classes.refetch();
                  if (classId) {
                    void lessons.refetch();
                    void members.refetch();
                  }
                }}
                loading={
                  classes.isFetching || lessons.isFetching || members.isFetching
                }
              >
                刷新
              </Button>
            )}
          </>
        }
      />
      {!globalSchool && (
        <Toolbar>
          {current && school?.maintainable && (
            <TransferPlans key={current} schoolId={current} />
          )}
          <Select
            aria-label="归属学校"
            style={{ width: 200 }}
            value={current}
            options={schools.map((item) => ({
              value: item.id,
              label: item.name,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              setClassSearch("");
              setClassId(undefined);
            }}
          />
        </Toolbar>
      )}
      {error ? <Alert title={error} type="error" showIcon /> : null}
      <Tabs
        aria-label="教务工作区"
        activeKey={section}
        onChange={setSection}
        items={[
          { key: "classes", label: "班级与课次" },
          { key: "planner", label: "教学规划工作台" },
          { key: "calendar", label: "工作日历" },
          { key: "optimize", label: "班级资源优化" },
          { key: "mine", label: "本人课表" },
          { key: "resources", label: "资源日程" },
          { key: "attendance", label: "考勤统计" },
          ...(canReadConsumption
            ? [{ key: "consumption", label: "消费对账" }]
            : []),
          { key: "swaps", label: "换课记录" },
          { key: "overview", label: "教务汇总" },
        ]}
      />
      {current &&
        (section === "calendar" ||
          section === "optimize" ||
          section === "planner") && (
          <TeachingCalendarPanel
            key={current}
            schoolId={current}
            planner={section === "planner"}
            optimize={section === "optimize"}
            maintainable={!!school?.maintainable}
            onOpen={(row, action) => {
              setClassSearch("");
              setClassId(row.id);
              setSection("classes");
              if (action === "merge") setMergeFor(row);
              if (action === "assign") {
                setMemberEnrollmentId(undefined);
                setMemberClassIds(row.id ? [row.id] : []);
                setAddingMembersOpen(true);
              }
            }}
          />
        )}
      {section === "optimize" && current && school?.maintainable && (
        <UnassignedEnrollmentsPanel
          key={current}
          embeddedSchool={current}
          onUnauthorized={onUnauthorized}
          onAssign={(id, enrollment) => {
            const target = classes.data?.find((item) => item.id === id);
            if (!target || target.classType === "ONE_ON_ONE") {
              setError("请在对应班级中核对班型和分班权限");
              return;
            }
            setError("");
            setClassId(id);
            setMemberEnrollmentId(enrollment);
            setMemberClassIds([id]);
            setAddingMembersOpen(true);
          }}
        />
      )}
      {section === "classes" && (
        <>
          <Card
            title="班级"
            size="small"
            extra={
              <Input
                aria-label="搜索班级或课程"
                style={{ width: 200 }}
                placeholder="搜索班级或课程"
                allowClear
                value={classSearch}
                onChange={(e) => setClassSearch(e.target.value)}
              />
            }
          >
            <QueryContent
              embedded
              errorTitle="班级加载失败"
              error={classes.error}
              loading={classes.isLoading}
              onRetry={() => void classes.refetch()}
            >
              <Table
                rowKey="id"
                size="small"
                loading={classes.isPending}
                dataSource={(classes.data ?? []).filter((row) =>
                  [row.name, row.curriculumName].some(
                    (text) =>
                      !classSearch.trim() ||
                      text
                        ?.toLowerCase()
                        .includes(classSearch.trim().toLowerCase()),
                  ),
                )}
                scroll={{ x: 760 }}
                pagination={false}
                onRow={(row) => ({
                  onClick: () => setClassId(row.id ?? undefined),
                  tabIndex: 0,
                  className: "ts-row-clickable",
                  "aria-label": `打开${row.name ?? "班级"}的课次`,
                  onKeyDown: (event) => {
                    if (event.target !== event.currentTarget) return;
                    if (event.key === "Enter" || event.key === " ") {
                      event.preventDefault();
                      setClassId(row.id ?? undefined);
                    }
                  },
                })}
                columns={[
                  { title: "班级", dataIndex: "name" },
                  { title: "课程", dataIndex: "curriculumName" },
                  {
                    title: "计划日期",
                    render: (_, row) =>
                      row.beginsOn || row.endsOn
                        ? `${row.beginsOn ?? "待定"} 至 ${row.endsOn ?? "待定"}`
                        : "待定",
                  },
                  {
                    title: "名额上限",
                    dataIndex: "capacity",
                    render: (capacity: number | undefined) =>
                      capacity == null ? "不限" : capacity,
                  },
                  {
                    title: "类型",
                    dataIndex: "groupTraining",
                    render: (
                      groupTraining: boolean,
                      row: components["schemas"]["ClassView"],
                    ) =>
                      row.classType === "ONE_ON_ONE" ? (
                        <Tag color="purple">一对一</Tag>
                      ) : groupTraining ? (
                        <Tag color="blue">团培</Tag>
                      ) : (
                        <Tag>普通</Tag>
                      ),
                  },
                  { title: "在班人数", dataIndex: "memberCount" },
                  {
                    title: "状态",
                    dataIndex: "status",
                    render: (
                      status: string,
                      row: components["schemas"]["ClassView"],
                    ) => {
                      const meta = CLASS_STATUS[status] ?? {
                        label: status,
                        tone: "neutral" as StatusTone,
                      };
                      const locked =
                        (row as { scheduleLocked?: boolean }).scheduleLocked ===
                        true;
                      return (
                        <Space size={4} wrap>
                          <StatusTag tone={meta.tone}>{meta.label}</StatusTag>
                          {locked ? (
                            <StatusTag tone="warn">课表锁定</StatusTag>
                          ) : null}
                        </Space>
                      );
                    },
                  },
                  {
                    title: "操作",
                    render: (
                      _: unknown,
                      row: components["schemas"]["ClassView"],
                    ) => {
                      const status = row.status ?? "";
                      const locked =
                        (row as { scheduleLocked?: boolean }).scheduleLocked ===
                        true;
                      const caps = capabilities.data as
                        | {
                            canReview?: boolean;
                            canLifecycle?: boolean;
                            canCopy?: boolean;
                          }
                        | undefined;
                      const items = [
                        school?.maintainable &&
                        SCHEDULABLE_CLASS_STATUS.has(status)
                          ? { key: "plan", label: "计划日期" }
                          : null,
                        school?.maintainable &&
                        SCHEDULABLE_CLASS_STATUS.has(status)
                          ? { key: "capacity", label: "调整名额" }
                          : null,
                        school?.maintainable && status === "ACTIVE"
                          ? { key: "merge", label: "合并" }
                          : null,
                        caps?.canReview && status === "DRAFT"
                          ? { key: "review", label: "审核" }
                          : null,
                        caps?.canLifecycle && status === "ACTIVE"
                          ? { key: "open", label: "开班" }
                          : null,
                        caps?.canLifecycle && status === "STARTED" && locked
                          ? { key: "unlock", label: "解锁课表" }
                          : null,
                        caps?.canLifecycle && status === "STARTED"
                          ? { key: "close", label: "结班" }
                          : null,
                        caps?.canLifecycle &&
                        (status === "DRAFT" || status === "ACTIVE")
                          ? { key: "cancel", label: "取消班级" }
                          : null,
                        caps?.canCopy
                          ? { key: "copy", label: "复制班级" }
                          : null,
                      ].filter(
                        (item): item is { key: string; label: string } =>
                          item !== null,
                      );
                      if (items.length === 0) return null;
                      return (
                        <Dropdown
                          trigger={["click"]}
                          menu={{
                            items,
                            onClick: ({ key, domEvent }) => {
                              domEvent.stopPropagation();
                              if (key === "plan") setPlanFor(row);
                              else if (key === "capacity") setCapacityFor(row);
                              else if (key === "merge") setMergeFor(row);
                              else if (key === "review")
                                void runClassLifecycle(row, "review");
                              else if (key === "open")
                                void runClassLifecycle(row, "open");
                              else if (key === "unlock")
                                void runClassLifecycle(row, "unlock");
                              else if (key === "close") closeClass(row);
                              else if (key === "cancel") cancelClass(row);
                              else if (key === "copy") {
                                setCopyName("");
                                setCopyFor(row);
                              }
                            },
                          }}
                        >
                          <Button
                            size="small"
                            aria-label="班级操作"
                            onClick={(event) => event.stopPropagation()}
                          >
                            操作
                          </Button>
                        </Dropdown>
                      );
                    },
                  },
                ]}
                locale={{
                  emptyText: classSearch.trim()
                    ? "没有匹配的班级或课程"
                    : "该学校还没有班级",
                }}
              />
            </QueryContent>
          </Card>
          {classId ? (
            <Card
              title={`课次：${classes.data?.find((item) => item.id === classId)?.name ?? ""}`}
              size="small"
              style={{ marginTop: 16 }}
            >
              <Tabs
                defaultActiveKey="lessons"
                items={[
                  {
                    key: "lessons",
                    label: "课次",
                    children: (
                      <>
                        <Space wrap style={{ marginBottom: 12 }}>
                          {school?.maintainable ? (
                            <>
                              <Button onClick={() => setCreatingLesson(true)}>
                                新建课次
                              </Button>
                              <Button onClick={() => setScheduling(true)}>
                                自动排课
                              </Button>
                            </>
                          ) : null}
                          <Button
                            onClick={() => void lessons.refetch()}
                            loading={lessons.isFetching}
                          >
                            刷新课次
                          </Button>
                          <PersistentCsvExportButton
                            exportType="LESSONS"
                            schoolId={current}
                          />
                          <Typography.Text type="secondary">
                            在班 {members.data?.length ?? 0} 人
                          </Typography.Text>
                          {school?.maintainable ? (
                            <>
                              {SCHEDULABLE_CLASS_STATUS.has(
                                selectedClass?.status ?? "",
                              ) ? (
                                <Button
                                  onClick={() => {
                                    setError("");
                                    setEnrollmentPage(0);
                                    setMemberEnrollmentId(undefined);
                                    setMemberClassIds(classId ? [classId] : []);
                                    setAddingMembersOpen(true);
                                  }}
                                >
                                  加入已有报名
                                </Button>
                              ) : (
                                <Typography.Text type="secondary">
                                  {selectedClass?.status === "DRAFT"
                                    ? "待定班需先通过审核才能加入学员。"
                                    : "当前班级状态不允许加入学员。"}
                                </Typography.Text>
                              )}
                              {selectedClass?.classType !== "ONE_ON_ONE" ? (
                                <Button onClick={() => setSeatHoldsOpen(true)}>
                                  班级留位
                                </Button>
                              ) : null}
                              <select
                                aria-label="转入目标班级"
                                className="ant-input"
                                value={transferTargetClassId ?? ""}
                                onChange={(event) =>
                                  setTransferTargetClassId(
                                    event.target.value || undefined,
                                  )
                                }
                                style={{ width: 220 }}
                              >
                                <option value="">选择目标班级</option>
                                {transferTargets.map((item) => (
                                  <option key={item.id} value={item.id!}>
                                    {item.name}
                                    {item.curriculumName
                                      ? `（${item.curriculumName}）`
                                      : ""}
                                  </option>
                                ))}
                              </select>
                              <Input
                                aria-label="已批准转班审批单号"
                                placeholder="审批策略要求时填写审批单号"
                                value={transferApprovalId}
                                onChange={(event) =>
                                  setTransferApprovalId(event.target.value)
                                }
                                style={{ width: 260 }}
                              />
                              <Input
                                aria-label="目标价格版本编号"
                                placeholder="跨课程转班填写目标价格版本"
                                value={transferPriceVersionId}
                                onChange={(event) =>
                                  setTransferPriceVersionId(event.target.value)
                                }
                                style={{ width: 260 }}
                              />
                            </>
                          ) : null}
                        </Space>
                        <QueryContent
                          embedded
                          errorTitle="课次加载失败"
                          error={lessons.error}
                          loading={lessons.isLoading}
                          onRetry={() => void lessons.refetch()}
                        >
                          {" "}
                          <Table
                            rowKey="id"
                            size="small"
                            loading={lessons.isPending}
                            dataSource={lessons.data ?? []}
                            scroll={{ x: 900 }}
                            pagination={false}
                            columns={[
                              { title: "日期", dataIndex: "lessonDate" },
                              {
                                title: "时间",
                                render: (_: unknown, row: LessonView) =>
                                  `${row.startsAt}–${row.endsAt}`,
                              },
                              {
                                title: "课题与备注",
                                render: (
                                  _,
                                  row: components["schemas"]["LessonView"],
                                ) => (
                                  <div>
                                    {row.topic}
                                    {row.memo && <div>计划 · {row.memo}</div>}
                                    {row.actualMemo && (
                                      <div>实际 · {row.actualMemo}</div>
                                    )}
                                  </div>
                                ),
                              },
                              { title: "课时", dataIndex: "hours" },
                              {
                                title: "状态",
                                dataIndex: "status",
                                render: (status: string) => (
                                  <Tag>{LESSON_STATUS[status] ?? status}</Tag>
                                ),
                              },
                              {
                                title: "冲突",
                                key: "clash",
                                render: (_: unknown, row: LessonView) => {
                                  const notes = storedClashNotes(
                                    row.clashFlags,
                                  );
                                  return notes.length ? (
                                    <Tag color="red">{notes.join("；")}</Tag>
                                  ) : (
                                    "—"
                                  );
                                },
                              },
                              { title: "考勤", dataIndex: "attendanceCount" },
                              {
                                title: "操作",
                                key: "actions",
                                render: (_: unknown, row: LessonView) => (
                                  <Space>
                                    {row.status === "DRAFT" &&
                                    school?.maintainable ? (
                                      <PublishLessonButton
                                        lesson={row}
                                        onDone={() => void lessons.refetch()}
                                        onError={setError}
                                      />
                                    ) : null}
                                    {row.status === "PUBLISHED" ? (
                                      <>
                                        {school?.maintainable ? (
                                          <>
                                            <Button
                                              size="small"
                                              onClick={() =>
                                                setRescheduleFor(row)
                                              }
                                            >
                                              调课
                                            </Button>
                                            <Button
                                              size="small"
                                              onClick={() => setSwapFor(row)}
                                            >
                                              换课
                                            </Button>
                                            <Button
                                              size="small"
                                              onClick={() =>
                                                setCancellationFor(row)
                                              }
                                            >
                                              取消课次
                                            </Button>
                                          </>
                                        ) : null}
                                        {school?.canRecordAttendance ? (
                                          <Button
                                            size="small"
                                            onClick={() => {
                                              setPersonalAttendance(false);
                                              setAttendanceFor(row);
                                            }}
                                          >
                                            {school.maintainable
                                              ? "考勤确认"
                                              : "登记考勤"}
                                          </Button>
                                        ) : null}
                                      </>
                                    ) : null}
                                    {row.status === "CANCELLED" ? (
                                      <Button
                                        size="small"
                                        onClick={() => setCancellationFor(row)}
                                      >
                                        取消详情
                                      </Button>
                                    ) : null}
                                    {row.status !== "CANCELLED" ? (
                                      <>
                                        <Button
                                          size="small"
                                          onClick={() => setContentFor(row)}
                                        >
                                          课堂内容
                                        </Button>
                                        <Button
                                          size="small"
                                          onClick={() => setHomeworkFor(row)}
                                        >
                                          作业
                                        </Button>
                                        <Button
                                          size="small"
                                          onClick={() => setFeedbackFor(row)}
                                        >
                                          反馈
                                        </Button>
                                      </>
                                    ) : null}
                                    {(row.status === "CONFIRMED" ||
                                      row.cancellationSettlementPending) &&
                                    school?.canCloseLesson ? (
                                      <CloseLessonButton
                                        lesson={row}
                                        onDone={() => {
                                          void lessons.refetch();
                                          for (const key of [
                                            "teaching-student-consumption",
                                            "reconciliation",
                                            "enrollment-reconciliation",
                                          ])
                                            void queryClient.invalidateQueries({
                                              queryKey: [key],
                                            });
                                        }}
                                        onError={setError}
                                      />
                                    ) : null}
                                    {row.makeupAvailable &&
                                    school?.maintainable ? (
                                      <>
                                        <Button
                                          size="small"
                                          onClick={() => setMakeupFor(row)}
                                        >
                                          安排补课
                                        </Button>
                                        <Button
                                          size="small"
                                          onClick={() => setGuestMakeupFor(row)}
                                        >
                                          换课
                                        </Button>
                                      </>
                                    ) : null}
                                    {row.id &&
                                    (row.status === "CLOSED" ||
                                      (row.status === "CANCELLED" &&
                                        !row.cancellationSettlementPending)) &&
                                    (school?.maintainable ||
                                      school?.canCloseLesson) ? (
                                      <Button
                                        size="small"
                                        onClick={() =>
                                          setCorrectionFor({
                                            id: row.id!,
                                            date: row.lessonDate,
                                          })
                                        }
                                      >
                                        课次更正
                                      </Button>
                                    ) : null}
                                  </Space>
                                ),
                              },
                            ]}
                            locale={{ emptyText: "该班级还没有课次" }}
                          />
                        </QueryContent>
                        <Typography.Title level={5} style={{ marginTop: 16 }}>
                          在班报名与对账
                        </Typography.Title>
                        <QueryContent
                          embedded
                          errorTitle="在班报名加载失败"
                          error={members.error}
                          loading={members.isLoading}
                          onRetry={() => void members.refetch()}
                        >
                          {" "}
                          <Table
                            rowKey="enrollmentId"
                            size="small"
                            dataSource={members.data ?? []}
                            scroll={{ x: 680 }}
                            pagination={false}
                            columns={[
                              { title: "学员", dataIndex: "studentName" },
                              { title: "入班日期", dataIndex: "joinedOn" },
                              {
                                title: "操作",
                                key: "actions",
                                render: (
                                  _: unknown,
                                  member: ClassMemberView,
                                ) => (
                                  <Space>
                                    <Button
                                      size="small"
                                      onClick={() =>
                                        setReconcileFor(
                                          member.enrollmentId ?? null,
                                        )
                                      }
                                    >
                                      课时对账
                                    </Button>
                                    {school?.maintainable &&
                                      current &&
                                      classId &&
                                      member.enrollmentId && (
                                        <TransferPlans
                                          key={classId + member.enrollmentId}
                                          schoolId={current}
                                          source={{
                                            id: member.enrollmentId,
                                            classId,
                                            group: selectedClass?.groupTraining,
                                            to: transferTargetClassId,
                                            price: transferPriceVersionId,
                                            approval: transferApprovalId,
                                          }}
                                        />
                                      )}
                                    <Button
                                      size="small"
                                      disabled={
                                        !school?.maintainable ||
                                        !transferTargetClassId ||
                                        !member.enrollmentId
                                      }
                                      onClick={() => {
                                        setError("");
                                        setTransferReason("");
                                        setTransferMember(member);
                                      }}
                                    >
                                      转班
                                    </Button>
                                    <Button
                                      size="small"
                                      danger
                                      disabled={
                                        !school?.maintainable ||
                                        !member.enrollmentId
                                      }
                                      onClick={() =>
                                        void withdrawClassMember(
                                          member.enrollmentId!,
                                        )
                                      }
                                    >
                                      退班
                                    </Button>
                                  </Space>
                                ),
                              },
                            ]}
                            locale={{ emptyText: "该班级还没有报名" }}
                          />
                        </QueryContent>
                      </>
                    ),
                  },
                  {
                    key: "rest-days",
                    label: "休息日",
                    children: (
                      <ClassRestDayTab
                        classId={classId}
                        canMaintain={Boolean(school?.maintainable)}
                        onError={setError}
                        onUnauthorized={onUnauthorized}
                      />
                    ),
                  },
                  ...(classId &&
                  (actions?.includes("SERVICE_INTERVIEW_READ") ||
                    actions?.includes("EXAM_READ"))
                    ? [
                        {
                          key: "service-records",
                          label: "服务记录",
                          children: (
                            <EmbeddedServiceRecords
                              classId={classId}
                              schoolId={current}
                              onUnauthorized={onUnauthorized}
                            />
                          ),
                        },
                      ]
                    : []),
                  {
                    key: "class-settings",
                    label: "班级设置",
                    children: (
                      <ClassSettingsPanel
                        classId={classId}
                        canMaintain={Boolean(school?.maintainable)}
                        onError={setError}
                        onUnauthorized={onUnauthorized}
                      />
                    ),
                  },
                ]}
              />
            </Card>
          ) : null}
        </>
      )}
      {section === "mine" && teacherPanels}
      {section === "resources" && (
        <ResourceDailyPanel
          filter={resourceFilter}
          onFilter={(value) => {
            setResourceFilter(value);
            setResourcePage(1);
          }}
          day={resourceDay}
          onDayChange={(value) => {
            setResourceDay(value);
            setResourcePage(1);
          }}
          data={resourceSchedule.data}
          error={resourceSchedule.error}
          fetching={resourceSchedule.isFetching}
          onRefresh={() => void resourceSchedule.refetch()}
          page={resourcePage}
          onPageChange={setResourcePage}
        />
      )}
      {section === "attendance" && (
        <AttendanceReportPanel
          schoolId={current ?? ""}
          from={attendanceFrom}
          to={attendanceTo}
          onFromChange={setAttendanceFrom}
          onToChange={setAttendanceTo}
          reasonCode={attendanceReasonCode}
          onReasonCodeChange={setAttendanceReasonCode}
          data={attendanceReport.data}
          error={attendanceReport.error}
          fetching={attendanceReport.isFetching}
        />
      )}
      {section === "consumption" && canReadConsumption && (
        <Card
          title="学员消费与课时对账"
          size="small"
          loading={studentConsumption.isFetching}
          style={{ marginBottom: 12 }}
        >
          <Typography.Text type="secondary">
            按报名列示累计购买、已消费、已退与剩余课时；金额为实际已固化消费金额。需要同时具备教务、资金与财务报表读取权限。
          </Typography.Text>
          {studentConsumption.error ? (
            <Alert
              type="error"
              action={
                <Button onClick={() => void studentConsumption.refetch()}>
                  重试
                </Button>
              }
              title={studentConsumption.error.message}
              showIcon
              style={{ marginTop: 12 }}
            />
          ) : !canReadConsumption || studentConsumption.data === null ? (
            <Typography.Paragraph type="secondary" style={{ marginTop: 12 }}>
              当前账号没有该校学员消费对账权限
            </Typography.Paragraph>
          ) : (
            <Table
              style={{ marginTop: 12 }}
              size="small"
              rowKey="enrollmentId"
              dataSource={studentConsumption.data?.items ?? []}
              scroll={{ x: 760 }}
              pagination={{
                current: consumptionPage,
                pageSize: 50,
                total: studentConsumption.data?.total ?? 0,
                showTotal: (total) => `共 ${total} 条报名`,
                onChange: (page) => setConsumptionPage(page),
              }}
              columns={[
                { title: "学员", dataIndex: "studentName" },
                { title: "报名状态", dataIndex: "enrollmentStatus" },
                { title: "结算模式", dataIndex: "settlementMode" },
                { title: "原始课程价", dataIndex: "price" },
                { title: "购买课时", dataIndex: "purchasedHours" },
                { title: "已消费课时", dataIndex: "consumedHours" },
                { title: "已消费金额", dataIndex: "consumedAmount" },
                { title: "已退课时", dataIndex: "cancelledHours" },
                { title: "剩余课时", dataIndex: "remainingHours" },
              ]}
            />
          )}
        </Card>
      )}
      {section === "swaps" && (
        <LessonSwapPanel
          schoolId={current ?? ""}
          onUnauthorized={onUnauthorized}
        />
      )}
      {overviewOpen ? (
        <TeachingOverviewPanel
          data={teachingOverview.data}
          error={teachingOverview.error}
        />
      ) : null}
      {seatHoldsOpen && classId && current ? (
        <SeatHoldsDialog
          classId={classId}
          schoolId={current}
          curriculumId={selectedClass?.curriculumId}
          onClose={() => setSeatHoldsOpen(false)}
          onChanged={() => void classes.refetch()}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      <Modal
        title="办理转班"
        open={!!transferMember}
        okText="确认转班"
        cancelText="取消"
        onCancel={() => setTransferMember(undefined)}
        onOk={() =>
          transferMember?.enrollmentId &&
          void transferClassMember(transferMember.enrollmentId)
        }
        confirmLoading={transferBusy}
        closable={!transferBusy}
        keyboard={!transferBusy}
        mask={{ closable: false }}
        cancelButtonProps={{ disabled: transferBusy }}
        okButtonProps={{
          disabled: !transferReason.trim() || !transferTargetClassId,
        }}
      >
        {error && <Alert type="error" title={error} />}
        <Typography.Paragraph>
          {transferMember?.studentName} · {selectedClass?.name} →{" "}
          {
            transferTargets.find((item) => item.id === transferTargetClassId)
              ?.name
          }
        </Typography.Paragraph>
        <Typography.Paragraph type="secondary">
          本入口办理本校同课程即时转班。跨校区、跨班型需审批。换价或跨课程请使用“预约或权益转班”。
        </Typography.Paragraph>
        <label>
          转班原因（必填）
          <Input.TextArea
            aria-label="转班原因"
            rows={3}
            value={transferReason}
            disabled={transferBusy}
            onChange={(event) => setTransferReason(event.target.value)}
          />
        </label>
      </Modal>
      <Modal
        title="办理退班"
        open={!!withdrawalTarget}
        onCancel={() => {
          if (!withdrawalBusy) setWithdrawalTarget(undefined);
        }}
        onOk={() => void submitClassWithdrawal()}
        okText="确认退班"
        cancelText="取消"
        confirmLoading={withdrawalBusy}
        okButtonProps={{
          disabled:
            !withdrawalApprovalId.trim() ||
            withdrawalReasons.loading ||
            withdrawalReasons.failed ||
            (withdrawalReasons.options.length
              ? !withdrawalReasonCode
              : withdrawalReasons.allOptions.length > 0 ||
                !withdrawalReasonText.trim()),
        }}
        destroyOnHidden
      >
        <Typography.Paragraph type="secondary">
          仅结束学员与当前班级的关系；请填写已批准的退班审批单号。
        </Typography.Paragraph>
        {withdrawalError ? (
          <Alert
            type="error"
            showIcon
            message={withdrawalError}
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Input
          aria-label="已批准的退班审批单号"
          placeholder="已批准的退班审批单号"
          value={withdrawalApprovalId}
          onChange={(event) => setWithdrawalApprovalId(event.target.value)}
          style={{ marginBottom: 12 }}
        />
        {withdrawalReasons.loading ? (
          <Alert type="info" showIcon message="正在读取退班原因…" />
        ) : withdrawalReasons.failed ? (
          <Alert
            type="error"
            showIcon
            message="无法读取退班原因，请刷新后重试。"
          />
        ) : withdrawalReasons.options.length ? (
          <Select
            aria-label="退班原因"
            placeholder="选择退班原因"
            value={withdrawalReasonCode || undefined}
            options={withdrawalReasons.options}
            onChange={setWithdrawalReasonCode}
            style={{ width: "100%" }}
          />
        ) : withdrawalReasons.allOptions.length ? (
          <Alert
            type="warning"
            showIcon
            message="已配置的退班原因均已停用，请先在字典中启用原因。"
          />
        ) : (
          <Input.TextArea
            aria-label="退班原因"
            placeholder="请输入退班原因"
            value={withdrawalReasonText}
            onChange={(event) => setWithdrawalReasonText(event.target.value)}
            maxLength={200}
          />
        )}
      </Modal>
      <Modal
        title={`加入已有报名${selectedClass?.name ? ` · ${selectedClass.name}` : ""}`}
        open={addingMembersOpen}
        onCancel={() => setAddingMembersOpen(false)}
        onOk={() => void addClassMember()}
        okText="加入班级"
        cancelText="取消"
        okButtonProps={{
          disabled:
            !memberEnrollmentId ||
            !memberClassIds.length ||
            !school?.maintainable ||
            addingMemberBusy,
        }}
        confirmLoading={addingMemberBusy}
        destroyOnHidden
      >
        <Typography.Paragraph type="secondary">
          选择本校有效报名加入当前班级。现有规则与审批要求仍以服务端校验为准。
        </Typography.Paragraph>
        {error && <Alert type="error" showIcon title={error} />}
        {enrollments.error ? (
          <Alert
            type="error"
            showIcon
            message={enrollments.error.message}
            style={{ marginBottom: 12 }}
          />
        ) : null}
        <Select
          showSearch
          optionFilterProp="label"
          placeholder="搜索并选择有效报名"
          loading={enrollments.isLoading}
          value={memberEnrollmentId}
          onChange={setMemberEnrollmentId}
          options={availableEnrollments.map((item: EnrollmentView) => ({
            value: item.id!,
            label: `${item.enrollmentNo ? item.enrollmentNo + " · " : ""}${item.studentName ?? "未命名学员"} · ${item.productName ?? "产品未命名"} · ${item.curriculumName ?? "课程未命名"}`,
          }))}
          style={{ width: "100%" }}
          notFoundContent={
            enrollments.isLoading ? "正在读取…" : "本页没有可加入的有效报名"
          }
        />
        <Typography.Paragraph style={{ marginTop: 16, marginBottom: 6 }}>
          目标班级（可多选）
        </Typography.Paragraph>
        <Select
          mode="multiple"
          aria-label="目标班级"
          placeholder="选择本校进行中的课程班级"
          value={memberClassIds}
          onChange={setMemberClassIds}
          options={(classes.data ?? [])
            .filter((item) => SCHEDULABLE_CLASS_STATUS.has(item.status ?? ""))
            .map((item) => ({
              value: item.id!,
              label: `${item.name} · ${item.curriculumName} · ${item.memberCount ?? 0}/${item.capacity ?? "不限"}${item.capacity != null && (item.memberCount ?? 0) >= item.capacity ? "（已满）" : ""}`,
            }))}
          style={{ width: "100%" }}
        />
        <Typography.Text type="secondary">
          服务端会校验报名课程与班级课程匹配和名额；容量未设置视为不限，满班不能新增，暂不支持候补。
        </Typography.Text>
        <Space style={{ marginTop: 12 }}>
          <Button
            size="small"
            disabled={enrollmentPage === 0}
            onClick={() => setEnrollmentPage((page) => Math.max(0, page - 1))}
          >
            上一页
          </Button>
          <Typography.Text type="secondary">
            第 {enrollmentPage + 1} 页 · 共 {enrollments.data?.total ?? 0} 条
          </Typography.Text>
          <Button
            size="small"
            disabled={
              (enrollmentPage + 1) * 100 >= (enrollments.data?.total ?? 0)
            }
            onClick={() => setEnrollmentPage((page) => page + 1)}
          >
            下一页
          </Button>
        </Space>
      </Modal>
      {creatingClass && current ? (
        <ClassCreator
          schoolId={current}
          curricula={curricula.data ?? []}
          onCancel={() => setCreatingClass(false)}
          onCreated={() => {
            setCreatingClass(false);
            void classes.refetch();
          }}
        />
      ) : null}
      {capacityFor ? (
        <ClassCapacityEditor
          key={capacityFor.id}
          classView={capacityFor}
          onCancel={() => setCapacityFor(null)}
          onUpdated={() => {
            setCapacityFor(null);
            void classes.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {planFor ? (
        <ClassPlanEditor
          key={planFor.id}
          classView={planFor}
          onCancel={() => setPlanFor(null)}
          onUpdated={() => {
            setPlanFor(null);
            void classes.refetch();
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {mergeFor ? (
        <ClassMergeDialog
          key={mergeFor.id}
          sourceClass={mergeFor}
          classes={classes.data ?? []}
          onClose={() => setMergeFor(null)}
          onMerged={() => {
            void classes.refetch();
            void queryClient.invalidateQueries({
              queryKey: ["teaching-lessons"],
            });
            void queryClient.invalidateQueries({
              queryKey: ["teaching-members"],
            });
          }}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {creatingLesson && classId ? (
        <LessonCreator
          classId={classId}
          onCancel={() => setCreatingLesson(false)}
          onCreated={() => {
            setCreatingLesson(false);
            void lessons.refetch();
          }}
        />
      ) : null}
      {settingsOpen && current ? (
        <SchedulingSettings
          schoolId={current}
          canMaintain={!!school?.maintainable}
          onClose={() => setSettingsOpen(false)}
          onUnauthorized={() => void onUnauthorized()}
        />
      ) : null}
      {attendanceOpen && current ? (
        <Drawer
          title="教师考勤"
          open
          size="large"
          onClose={() => setAttendanceOpen(false)}
        >
          <Tabs
            defaultActiveKey="attendance"
            items={[
              {
                key: "attendance",
                label: "考勤台账与申诉",
                children: (
                  <TeacherAttendancePanel
                    schoolId={current}
                    canMaintain={Boolean(school?.maintainable)}
                    onUnauthorized={() => void onUnauthorized()}
                  />
                ),
              },
              {
                key: "mine",
                label: "我的签到",
                children: (
                  <TeacherCheckInPanel
                    schoolId={current}
                    onUnauthorized={() => void onUnauthorized()}
                  />
                ),
              },
            ]}
          />
        </Drawer>
      ) : null}
      {teachingDrawers}
      {scheduling && classId ? (
        <SchedulePlanner
          classId={classId}
          schoolId={current}
          onClose={() => setScheduling(false)}
          onScheduled={() => void lessons.refetch()}
          onUnauthorized={() => void onUnauthorized()}
        />
      ) : null}
      {batchScheduling ? (
        <BatchSchedulePlanner
          classes={classes.data ?? []}
          schoolId={current}
          onClose={() => setBatchScheduling(false)}
          onScheduled={() => {
            void classes.refetch();
            void queryClient.invalidateQueries({
              queryKey: ["teaching-lessons"],
            });
          }}
          onUnauthorized={() => void onUnauthorized()}
        />
      ) : null}
      {attendanceEditor}
      {rescheduleFor ? (
        <RescheduleLessonModal
          lesson={rescheduleFor}
          onCancel={() => setRescheduleFor(null)}
          onDone={() => {
            setRescheduleFor(null);
            void lessons.refetch();
          }}
          onError={setError}
        />
      ) : null}
      {swapFor ? (
        <SwapLessonModal
          lesson={swapFor}
          candidates={(lessons.data ?? []).filter(
            (item) =>
              item.id !== swapFor.id &&
              item.status === "PUBLISHED" &&
              item.classId === swapFor.classId,
          )}
          onCancel={() => setSwapFor(null)}
          onDone={() => {
            setSwapFor(null);
            void lessons.refetch();
          }}
          onError={setError}
        />
      ) : null}
      {exceptionPolicySchool ? (
        <LessonExceptionPolicyDialog
          key={exceptionPolicySchool}
          schoolId={exceptionPolicySchool}
          onClose={() => setExceptionPolicySchool(undefined)}
          onUnauthorized={onUnauthorized}
        />
      ) : null}
      {cancellationFor ? (
        <LessonCancellationDialog
          key={cancellationFor.id}
          lesson={cancellationFor}
          oneOnOne={selectedClass?.classType === "ONE_ON_ONE"}
          onClose={() => setCancellationFor(null)}
          onUnauthorized={onUnauthorized}
          onChanged={() => {
            setCancellationFor(null);
            void lessons.refetch();
            void queryClient.invalidateQueries({
              queryKey: ["teaching-notifications", current],
            });
            void queryClient.invalidateQueries({
              queryKey: ["teaching-resource-daily-schedule"],
            });
          }}
        />
      ) : null}
      {guestMakeupFor?.id ? (
        <GuestMakeupDialog
          key={guestMakeupFor.id}
          lessonId={guestMakeupFor.id}
          onClose={() => setGuestMakeupFor(null)}
          onUnauthorized={onUnauthorized}
          onChanged={() => {
            setGuestMakeupFor(null);
            void queryClient.invalidateQueries({
              queryKey: ["teaching-lessons"],
            });
            void queryClient.invalidateQueries({
              queryKey: ["lesson-swaps", current],
            });
            void queryClient.invalidateQueries({
              queryKey: ["teaching-notifications", current],
            });
          }}
        />
      ) : null}
      {correctionQueue && current && !correctionFor ? (
        <LessonCorrectionQueue
          schoolId={current}
          onClose={() => setCorrectionQueue(false)}
          onOpen={(item) =>
            item.lessonId &&
            setCorrectionFor({ id: item.lessonId, date: item.lessonDate })
          }
        />
      ) : null}
      {correctionFor ? (
        <LessonCorrectionDialog
          key={correctionFor.id}
          lessonId={correctionFor.id}
          date={correctionFor.date}
          onClose={() => setCorrectionFor(null)}
          onUnauthorized={onUnauthorized}
          onChanged={() => {
            void lessons.refetch();
            if (attendanceReport.isFetched) void attendanceReport.refetch();
            if (canReadConsumption && studentConsumption.isFetched)
              void studentConsumption.refetch();
          }}
        />
      ) : null}
      {makeupFor ? (
        <MakeupLessonModal
          lesson={makeupFor}
          onCancel={() => setMakeupFor(null)}
          onDone={() => {
            setMakeupFor(null);
            void lessons.refetch();
          }}
          onError={setError}
        />
      ) : null}
      {reconcileFor ? (
        <ReconciliationDrawer
          id={reconcileFor}
          onClose={() => setReconcileFor(null)}
        />
      ) : null}
      <Modal
        title="复制班级"
        open={!!copyFor}
        onCancel={() => {
          if (!copyBusy) setCopyFor(null);
        }}
        onOk={() => void submitCopy()}
        okText="确认复制"
        cancelText="取消"
        confirmLoading={copyBusy}
        destroyOnHidden
      >
        <Typography.Paragraph type="secondary">
          仅复制班级设置（课程、班型、容量、计划日期与班级课程设置），不带学员与课次；
          新班级为待定班，需审核后才能继续使用。留空时按「原班名-副本」命名。
        </Typography.Paragraph>
        <Input
          aria-label="新班级名称"
          placeholder={copyFor?.name ? `${copyFor.name}-副本` : "新班级名称"}
          value={copyName}
          maxLength={100}
          onChange={(event) => setCopyName(event.target.value)}
        />
      </Modal>
    </Page>
  );
}
