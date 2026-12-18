/**
 * 教室预订（F15-01）的接口客户端。
 *
 * 端点属于本路新增、尚未进入共享的 generated/api.ts，因此在这里就地声明类型并用 fetch 调用；
 * 教室与部门下拉复用既有接口：教室取 /api/teaching/rooms，部门取 /api/organization/departments。
 */
import { csrf, SessionExpired } from "../../shared/http";

export const BOOKING_STATUS_OPTIONS = [
  { value: "ACTIVE", label: "有效" },
  { value: "CANCELED", label: "已撤销" },
  { value: "ALL", label: "全部" },
];

export function labelOf(
  options: { value: string; label: string }[],
  value?: string,
) {
  return options.find((item) => item.value === value)?.label ?? value ?? "—";
}

/** 一条教室预订；时间均为 HH:mm，status 取 ACTIVE 或 CANCELED。 */
export type RoomBookingView = {
  id: string;
  schoolId: string;
  schoolName: string;
  roomId: string;
  roomName: string;
  roomCode?: string | null;
  campusName?: string | null;
  bookDate: string;
  startsAt: string;
  endsAt: string;
  purpose: string;
  reservedBy: string;
  contact?: string | null;
  departmentId?: string | null;
  departmentName?: string | null;
  source: string;
  status: string;
  memo?: string | null;
  createdBy: string;
  createdByLogin?: string | null;
  createdAt: string;
  canceledByLogin?: string | null;
  canceledAt?: string | null;
  version: number;
};

export type RoomBrief = {
  id: string;
  name: string;
  code?: string | null;
  campusName?: string | null;
  capacity?: number | null;
};

export type DepartmentBrief = { id: string; name: string };

/** 后端业务拒绝：code 用于区分提示文案，status 供调用方判断是否属于确定失败。 */
export class RoomBookingProblem extends Error {
  readonly code: string;
  readonly status: number;

  constructor(code: string, message: string, status: number) {
    super(message);
    this.code = code;
    this.status = status;
  }
}

const PROBLEM_TEXT: Record<string, string> = {
  ROOM_BOOKING_OVERLAP:
    "该教室当天这段时间已有有效预订，请换时段或先撤销原预订。",
  ROOM_BOOKING_LESSON_CONFLICT:
    "该教室这段时间已排了课次，请先调整课次再登记预订。",
  ROOM_BOOKING_BLOCK_CONFLICT:
    "该教室这段时间已登记不可用时间，请先撤销不可用再预订。",
  ROOM_BOOKED: "该教室这段时间已被预订，排课需先撤销预订。",
  ROOM_BOOKING_CONFLICT: "该教室这段时间已有预订，请先撤销预订再登记不可用。",
  ROOM_BOOKING_NOT_FOUND: "找不到这条预订，请刷新后重试。",
  ROOM_NOT_FOUND: "找不到该教室，请刷新后重试。",
  ROOM_INACTIVE: "该教室已停用，不能登记预订。",
  DEPARTMENT_NOT_FOUND: "找不到所选部门，请重新选择。",
  IDEMPOTENCY_MISMATCH:
    "同一请求号已提交过不同内容，请放弃本次提交后重新填写。",
  ACCESS_DENIED: "当前账号没有该学校的教务维护权限。",
};

/** 把任意异常转成页面可直接展示的中文提示。 */
export function problemMessage(error: unknown) {
  if (error instanceof RoomBookingProblem)
    return PROBLEM_TEXT[error.code] ?? error.message;
  if (error instanceof SessionExpired) return "登录已失效，请重新登录";
  return error instanceof Error ? error.message : "操作失败，请稍后重试";
}

type JsonBody = Record<string, unknown>;

async function request<T>(
  method: "GET" | "POST",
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
    throw new RoomBookingProblem(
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

export function listRoomBookings(
  schoolId: string,
  from: string,
  to: string,
  roomId?: string,
  status?: string,
) {
  return request<RoomBookingView[]>(
    "GET",
    `/api/teaching/room-bookings${query({ schoolId, from, to, roomId, status })}`,
  );
}

export function createRoomBooking(body: JsonBody) {
  return request<RoomBookingView>("POST", "/api/teaching/room-bookings", body);
}

export function cancelRoomBooking(id: string) {
  return request<RoomBookingView>(
    "POST",
    `/api/teaching/room-bookings/${id}/cancel`,
  );
}

export function exportRoomBookingsUrl(
  schoolId: string,
  from: string,
  to: string,
  roomId?: string,
  status?: string,
) {
  return `/api/teaching/room-bookings/export${query({ schoolId, from, to, roomId, status })}`;
}

/** 教室下拉：复用排课的教室列表（含校区与容量），失败时由调用方降级为空列表。 */
export async function listRooms(schoolId: string): Promise<RoomBrief[]> {
  let response: Response;
  try {
    response = await fetch(
      `/api/teaching/rooms?schoolId=${encodeURIComponent(schoolId)}`,
      { credentials: "same-origin" },
    );
  } catch {
    throw new Error("无法读取教室列表");
  }
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) throw new Error("无法读取教室列表");
  const data = await response.json();
  return Array.isArray(data) ? (data as RoomBrief[]) : [];
}

/** 部门下拉：部门选填，接口失败时允许重试。 */
export async function listDepartments(
  schoolId: string,
): Promise<DepartmentBrief[]> {
  let response: Response;
  try {
    response = await fetch(
      `/api/organization/departments?schoolId=${encodeURIComponent(schoolId)}&size=200`,
      { credentials: "same-origin" },
    );
  } catch {
    throw new Error("无法读取部门列表");
  }
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (response.status === 403) return [];
  if (!response.ok) throw new Error("无法读取部门列表");
  const data = await response.json();
  const items = Array.isArray(data?.items) ? data.items : [];
  return items.map((item: { id: string; name: string }) => ({
    id: item.id,
    name: item.name,
  }));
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

/** 两个日期之间相差的天数（含首尾）；用于提示 62 天上限。 */
export function spanDays(from: string, to: string) {
  const start = new Date(`${from}T00:00:00`);
  const end = new Date(`${to}T00:00:00`);
  if (Number.isNaN(start.getTime()) || Number.isNaN(end.getTime())) return 0;
  return Math.round((end.getTime() - start.getTime()) / 86400000) + 1;
}

/** 日期字符串对应的周内序号（1=周一），只用于展示。 */
const WEEKDAYS = ["周日", "周一", "周二", "周三", "周四", "周五", "周六"];

export function weekdayLabel(dateText: string) {
  const date = new Date(`${dateText}T12:00:00`);
  if (Number.isNaN(date.getTime())) return "";
  return WEEKDAYS[date.getDay()] ?? "";
}

export const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;
export const TIME_PATTERN = /^([01]\d|2[0-3]):[0-5]\d$/;

export function teachingRangeError(from: string, to: string) {
  if (!from || !to) return "请选择开始和结束日期";
  const span = spanDays(from, to);
  if (span < 1) return "结束日期不能早于开始日期。";
  if (span > 62) return "一次最多查看 62 天，请缩小日期范围。";
}
