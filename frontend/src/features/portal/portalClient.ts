import { SessionExpired, csrf } from "../../shared/http";

/**
 * 学员/家长门户的接口客户端。
 *
 * <p>门户账号没有任何后台动作权限，接口只按“本人或本人绑定学员”返回数据；这里不声明任何
 * 权限判断，页面拿到的就是要展示的范围。类型就地声明，是因为生成式 api.ts 随构建产出，
 * 新增端点还没进生成物。
 */
export interface PortalStudentRef {
  id: string;
  schoolId: string;
  studentNo: string;
  name: string;
}

export interface PortalLesson {
  lessonId?: string;
  enrollmentId?: string;
  studentId: string;
  studentName: string;
  classId: string;
  className: string;
  lessonDate: string;
  startsAt: string;
  endsAt: string;
  topic: string | null;
  teacherName: string | null;
  roomName: string | null;
  status: string;
}

export interface PortalNotification {
  studentId?: string | null;
  id: string;
  kind: string;
  title: string;
  body: string | null;
  createdAt: string;
  read: boolean;
  businessUrl: string | null;
  todoStatus: string | null;
}

/** 页面直接展示给用户看的错误：带上后端 code，便于提示“能不能自己解决”。 */
export class PortalProblem extends Error {
  constructor(
    readonly code: string,
    message: string,
    readonly status: number,
  ) {
    super(message);
  }
}

const MESSAGES: Record<string, string> = {
  ACCESS_DENIED: "没有查看该学员的权限。",
  PASSWORD_CHANGE_REQUIRED: "请先用新密码重新登录。",
  AUTHENTICATION_REQUIRED: "登录已失效，请重新登录。",
};

export async function request<T>(
  method: "GET" | "POST",
  path: string,
  body?: unknown,
): Promise<T> {
  const headers: Record<string, string> = {};
  if (body !== undefined) {
    const token = await csrf();
    headers["Content-Type"] = "application/json";
    headers[token.headerName!] = token.token!;
  }
  const response = await fetch(path, {
    method,
    credentials: "same-origin",
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as {
      code?: string;
      detail?: string;
    } | null;
    const code = problem?.code ?? "OPERATION_FAILED";
    throw new PortalProblem(
      code,
      problem?.detail || MESSAGES[code] || "操作没有完成，请稍后重试。",
      response.status,
    );
  }
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

export function portalStudents() {
  return request<PortalStudentRef[]>("GET", "/api/portal/students");
}

export function portalTimetable(query: {
  studentId?: string;
  from: string;
  to: string;
}) {
  const params = new URLSearchParams({ from: query.from, to: query.to });
  if (query.studentId) params.set("studentId", query.studentId);
  return request<PortalLesson[]>("GET", `/api/portal/timetable?${params}`);
}

export function portalNotifications(unreadOnly: boolean) {
  return request<PortalNotification[]>(
    "GET",
    `/api/portal/notifications?unreadOnly=${unreadOnly}`,
  );
}

export function markPortalNotificationRead(id: string) {
  return request<void>("POST", `/api/portal/notifications/${id}/read`, {});
}

const LESSON_STATUS: Record<string, string> = {
  PUBLISHED: "已排定",
  CONFIRMED: "已确认",
  CLOSED: "已结束",
  DRAFT: "草稿",
};

export function lessonStatusLabel(status: string) {
  return LESSON_STATUS[status] ?? status;
}
