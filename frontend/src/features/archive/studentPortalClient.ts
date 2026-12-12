import { SessionExpired, csrf } from "../../shared/http";

/**
 * 学员档案里「账号与家长」「学习跟进」两块用到的接口客户端。
 *
 * <p>这些端点较新，还没进生成式 api.ts，类型就地声明；权限判定在服务端，页面只负责把
 * 403 的 code 转成说明，避免用户以为按钮坏了。
 */
export interface StudentAccountView {
  bindingId: string;
  accountId: string;
  login: string;
  accountActive: boolean;
  status: string;
  accountKind: string;
  accountVersion: number;
  boundAt: string;
  unboundAt: string | null;
}

export interface GuardianLinkView {
  bindingId: string;
  guardianId: string;
  name: string;
  relation: string;
  phone: string;
  email: string | null;
  primary: boolean;
  accountId: string | null;
  accountLogin: string | null;
  version: number;
  boundAt: string;
}

export interface StudentPortalView {
  account: StudentAccountView | null;
  guardians: GuardianLinkView[];
}

export interface StudentFollowupView {
  id: string;
  studentId: string;
  schoolId: string;
  kind: string;
  summary: string;
  followedOn: string;
  nextFollowUpOn: string | null;
  createdAt: string;
}

export interface DueFollowupView {
  studentId: string;
  studentNo: string;
  studentName: string;
  schoolId: string;
  nextFollowUpOn: string;
  lastSummary: string | null;
}

export class ArchivePortalProblem extends Error {
  constructor(
    readonly code: string,
    message: string,
    readonly status: number,
  ) {
    super(message);
  }
}

const MESSAGES: Record<string, string> = {
  ACCESS_DENIED: "缺少该动作权限，请联系管理员授权。",
  IDEMPOTENCY_MISMATCH: "同一请求编号已用于另一次提交，请刷新后重试。",
  ACCOUNT_VERSION_CONFLICT: "账号已被他人改动，请刷新后重试。",
  STUDENT_ACCOUNT_EXISTS: "该学员已有生效中的门户账号。",
  STUDENT_ACCOUNT_NOT_FOUND: "该学员还没有门户账号。",
  ACCOUNT_LOGIN_UNAVAILABLE: "登录名已被占用，请换一个。",
  GUARDIAN_ALREADY_BOUND: "该家长已绑定此学员。",
  GUARDIAN_PRIMARY_EXISTS: "该学员已有主联系人，请先解除原主联系人。",
  GUARDIAN_NOT_FOUND: "家长档案不存在或不在可维护范围。",
  GUARDIAN_BINDING_NOT_FOUND: "监护关系不存在。",
};

async function request<T>(
  method: "GET" | "POST" | "DELETE",
  path: string,
  body?: unknown,
): Promise<T> {
  const headers: Record<string, string> = {};
  if (method !== "GET") {
    const token = await csrf();
    headers[token.headerName!] = token.token!;
    if (body !== undefined) headers["Content-Type"] = "application/json";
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
    throw new ArchivePortalProblem(
      code,
      problem?.detail || MESSAGES[code] || "操作没有完成，请稍后重试。",
      response.status,
    );
  }
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

export function loadStudentPortal(studentId: string) {
  return request<StudentPortalView>(
    "GET",
    `/api/archive/students/${studentId}/portal`,
  );
}

export function openStudentAccount(
  studentId: string,
  body: { login: string; password: string; requestId: string },
) {
  return request<StudentAccountView>(
    "POST",
    `/api/archive/students/${studentId}/account`,
    body,
  );
}

export function resetStudentAccountPassword(
  studentId: string,
  body: { expectedVersion: number; password: string; requestId: string },
) {
  return request<StudentAccountView>(
    "POST",
    `/api/archive/students/${studentId}/account/reset`,
    body,
  );
}

export function unbindStudentAccount(studentId: string) {
  return request<StudentAccountView>(
    "DELETE",
    `/api/archive/students/${studentId}/account`,
  );
}

export function createGuardian(body: {
  schoolId: string;
  name: string;
  relation: string;
  phone: string;
  email?: string;
  login?: string;
  password?: string;
  requestId: string;
}) {
  return request<GuardianLinkView>("POST", "/api/archive/guardians", body);
}

export function bindGuardian(
  guardianId: string,
  body: { studentId: string; primary: boolean; requestId: string },
) {
  return request<GuardianLinkView>(
    "POST",
    `/api/archive/guardians/${guardianId}/bind`,
    body,
  );
}

export function unbindGuardian(bindingId: string, requestId: string) {
  return request<void>(
    "POST",
    `/api/archive/bindings/${bindingId}/unbind`,
    { requestId },
  );
}

export function listStudentFollowups(studentId: string, limit = 50) {
  return request<StudentFollowupView[]>(
    "GET",
    `/api/archive/students/${studentId}/followups?limit=${limit}`,
  );
}

export function createStudentFollowup(
  studentId: string,
  body: {
    kind: string;
    summary: string;
    followedOn: string;
    nextFollowUpOn?: string;
    requestId: string;
  },
) {
  return request<StudentFollowupView>(
    "POST",
    `/api/archive/students/${studentId}/followups`,
    body,
  );
}

export const RELATION_LABELS: Record<string, string> = {
  FATHER: "父亲",
  MOTHER: "母亲",
  GUARDIAN: "监护人",
  OTHER: "其他",
};

export const FOLLOWUP_KIND_LABELS: Record<string, string> = {
  PHONE: "电话回访",
  VISIT: "上门家访",
  ONLINE: "线上沟通",
  OTHER: "其他",
};
