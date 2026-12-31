/**
 * 教师休假与活动酬劳的接口客户端。
 *
 * 这两组端点是本路新增的，尚未进入共享的 generated/api.ts，因此在这里就地声明请求与响应类型，
 * 直接用 fetch 调用；读取教师下拉仍复用已生成的 /api/teaching/schools/{schoolId}/teachers。
 */
import { api, csrf, SessionExpired } from "../../shared/http";

/** 休假/活动的类型与状态取值，和后端 CHECK 约束一一对应。 */
export const LEAVE_TYPE_OPTIONS = [
  { value: "PERSONAL", label: "事假" },
  { value: "SICK", label: "病假" },
  { value: "ANNUAL", label: "年假" },
  { value: "OTHER", label: "其他" },
];

export const LEAVE_STATUS_OPTIONS = [
  { value: "PENDING", label: "待审批" },
  { value: "APPROVED", label: "已批准" },
  { value: "REJECTED", label: "已驳回" },
  { value: "CANCELLED", label: "已撤销" },
];

export const ACTIVITY_TYPE_OPTIONS = [
  { value: "TRAINING", label: "培训" },
  { value: "MEETING", label: "会议" },
  { value: "DUTY", label: "值勤" },
  { value: "OTHER", label: "其他" },
];

export function labelOf(
  options: { value: string; label: string }[],
  value?: string,
) {
  return options.find((item) => item.value === value)?.label ?? value ?? "—";
}

/** 一条休假申请；时间为空表示整日假，occupancyBlockIds 是审批时生成的不可用时间。 */
export type LeaveView = {
  id: string;
  schoolId: string;
  teacherId: string;
  teacherName: string;
  leaveType: string;
  startsOn: string;
  endsOn: string;
  startsAt?: string | null;
  endsAt?: string | null;
  reason: string;
  status: string;
  decidedBy?: string | null;
  decidedAt?: string | null;
  decisionNote?: string | null;
  occupancyBlockIds: string[];
  createdAt: string;
  version: number;
};

/** 一类假的年度用量；未维护额度时 quotaMaintained=false，结余为空。 */
export type LeaveBalanceRow = {
  leaveType: string;
  quotaMaintained: boolean;
  allottedDays?: number | null;
  approvedDays: number;
  pendingDays: number;
  remainingDays?: number | null;
};

export type LeaveBalanceView = {
  teacherId: string;
  teacherName: string;
  leaveYear: number;
  rows: LeaveBalanceRow[];
};

export type LeaveEntitlementView = {
  id: string;
  schoolId: string;
  teacherId: string;
  teacherName: string;
  leaveYear: number;
  leaveType: string;
  allottedDays: number;
  note?: string | null;
  version: number;
};

/** 一条教师活动或非教务课时；payMode=HOURLY 按小时计酬，FLAT 取固定额。 */
export type ActivityView = {
  id: string;
  schoolId: string;
  teacherId: string;
  teacherName: string;
  activityType: string;
  title: string;
  activityDate: string;
  startsAt: string;
  endsAt: string;
  countsAsTeaching: boolean;
  payMode: string;
  hourlyRate?: number | null;
  flatAmount?: number | null;
  payAmount: number;
  hours: number;
  note?: string | null;
  status: string;
  occupancyBlockId?: string | null;
  createdAt: string;
  version: number;
};

export type PayrollRow = {
  teacherId: string;
  teacherName: string;
  activityCount: number;
  payTotal: number;
  teachingHours: number;
  leaveDays: number;
};

export type PayrollReport = {
  schoolId: string;
  from: string;
  to: string;
  rows: PayrollRow[];
  totalPay: number;
  totalTeachingHours: number;
};

export type TeacherBrief = { id: string; name: string };

/** 后端业务拒绝：code 用于区分提示文案，status 供调用方判断是否属于确定失败。 */
export class TeacherLeaveProblem extends Error {
  readonly code: string;
  readonly status: number;

  constructor(code: string, message: string, status: number) {
    super(message);
    this.code = code;
    this.status = status;
  }
}

const PROBLEM_TEXT: Record<string, string> = {
  IDEMPOTENCY_MISMATCH:
    "同一请求号已提交过不同内容，请放弃本次提交后重新填写。",
  TEACHER_NOT_FOUND: "找不到该教师，请刷新后重试。",
  TEACHER_INACTIVE: "该教师已停用，不能登记休假或活动。",
  TEACHER_LEAVE_TYPE_INVALID: "休假类型不正确，请重新选择。",
  TEACHER_LEAVE_OVERLAP: "该教师这几天已有待审批或已批准的休假，请核对日期。",
  TEACHER_LEAVE_OCCUPIED:
    "这些日期已有教师不可用时间（活动或其他占用），请先处理占用再批准。",
  TEACHER_LEAVE_QUOTA_EXCEEDED:
    "批准后超出该类型年度额度，请先调整额度或驳回申请。",
  TEACHER_LEAVE_NOT_PENDING: "这条休假已经处理过，不能再审批或撤销。",
  TEACHER_LEAVE_NOT_FOUND: "找不到这条休假申请，请刷新后重试。",
  TEACHER_ACTIVITY_TYPE_INVALID: "活动类型不正确，请重新选择。",
  TEACHER_ACTIVITY_LESSON_CONFLICT: "该教师在此时段已有课次，请先核对课表。",
  TEACHER_ACTIVITY_OCCUPIED: "该时段已有不可用时间，请调整时间后再登记。",
  TEACHER_ACTIVITY_NOT_FOUND: "找不到这条活动，请刷新后重试。",
  ACCESS_DENIED: "当前账号没有该学校的教务维护权限。",
  TEACHER_SELF_NOT_LINKED:
    "当前账号未关联教师档案，不能登记或查看本人休假；请联系教务代录。",
  TEACHER_SELF_ONLY: "只能登记或查看本人休假；代其他教师登记请由教务操作。",
  TEACHING_BLOCK_DERIVED_BY_LEAVE:
    "该不可用时间由教师休假或活动生成，请在休假/活动页撤销。",
};

/** 把任意异常转成页面可直接展示的中文提示。 */
export function problemMessage(error: unknown) {
  if (error instanceof TeacherLeaveProblem)
    return PROBLEM_TEXT[error.code] ?? error.message;
  if (error instanceof SessionExpired) return "登录已失效，请重新登录";
  return error instanceof Error ? error.message : "操作失败，请稍后重试";
}

type JsonBody = Record<string, unknown>;

async function request<T>(
  method: "GET" | "POST" | "DELETE",
  path: string,
  body?: JsonBody,
): Promise<T> {
  let token: { headerName?: string; token?: string } | undefined;
  // 写请求必须带会话安全令牌；GET 只读不需要。
  if (method !== "GET") token = await csrf();
  const headers: Record<string, string> = {};
  if (body) headers["Content-Type"] = "application/json";
  if (token?.headerName && token.token) headers[token.headerName] = token.token;
  let response: Response;
  try {
    response = await fetch(path, {
      method,
      credentials: "same-origin",
      headers,
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new Error("网络中断，请求结果未知；请核对列表后用同一内容重试。");
  }
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  const text = await response.text();
  let data: { code?: string; detail?: string } | null = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = null;
    }
  }
  if (!response.ok)
    throw new TeacherLeaveProblem(
      data?.code ?? "",
      data?.detail ?? `请求失败（${response.status}）`,
      response.status,
    );
  return data as T;
}

function query(params: Record<string, string | number | boolean | undefined>) {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params))
    if (value !== undefined && value !== "") search.set(key, String(value));
  const text = search.toString();
  return text ? `?${text}` : "";
}

export async function listTeachers(schoolId: string): Promise<TeacherBrief[]> {
  const { data, response } = await api.GET(
    "/api/teaching/schools/{schoolId}/teachers",
    { params: { path: { schoolId } } },
  );
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok || !data) throw new Error("无法读取教师列表");
  return data.map((item) => ({ id: item.id!, name: item.name ?? "" }));
}

export function listLeaves(
  schoolId: string,
  from: string,
  to: string,
  status?: string,
  teacherId?: string,
) {
  return request<LeaveView[]>(
    "GET",
    `/api/teaching/teacher-leaves${query({ schoolId, from, to, status, teacherId })}`,
  );
}

export function submitLeave(body: JsonBody) {
  return request<LeaveView>("POST", "/api/teaching/teacher-leaves", body);
}

export function decideLeave(
  id: string,
  decision: string,
  note: string,
  requestId: string,
) {
  return request<LeaveView>(
    "POST",
    `/api/teaching/teacher-leaves/${id}/decide`,
    {
      decision,
      note,
      requestId,
    },
  );
}

/** 余额：教师本人可省略 teacherId，由服务端按登录账号解析。 */
export function leaveBalance(
  schoolId: string,
  teacherId: string | undefined,
  year: number,
) {
  return request<LeaveBalanceView>(
    "GET",
    `/api/teaching/teacher-leave-balance${query({ schoolId, teacherId, year })}`,
  );
}

export function listEntitlements(
  schoolId: string,
  year: number,
  teacherId?: string,
) {
  return request<LeaveEntitlementView[]>(
    "GET",
    `/api/teaching/teacher-leave-entitlements${query({ schoolId, year, teacherId })}`,
  );
}

export function setEntitlement(body: JsonBody) {
  return request<LeaveEntitlementView>(
    "POST",
    "/api/teaching/teacher-leave-entitlements",
    body,
  );
}

export function listActivities(
  schoolId: string,
  from: string,
  to: string,
  teacherId?: string,
) {
  return request<ActivityView[]>(
    "GET",
    `/api/teaching/teacher-activities${query({ schoolId, from, to, teacherId })}`,
  );
}

export function recordActivity(body: JsonBody) {
  return request<ActivityView>(
    "POST",
    "/api/teaching/teacher-activities",
    body,
  );
}

export function cancelActivity(id: string) {
  return request<void>("DELETE", `/api/teaching/teacher-activities/${id}`);
}

export function payrollReport(schoolId: string, from: string, to: string) {
  return request<PayrollReport>(
    "GET",
    `/api/teaching/teacher-payroll${query({ schoolId, from, to })}`,
  );
}

/** 当前日期（本地时区）的 YYYY-MM-DD。 */
export function isoDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
}

export function todayIso() {
  return isoDate(new Date());
}

export function addDaysIso(iso: string, days: number) {
  const date = new Date(`${iso}T00:00:00`);
  date.setDate(date.getDate() + days);
  return isoDate(date);
}

export const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;
export const TIME_PATTERN = /^([01]\d|2[0-3]):[0-5]\d$/;
