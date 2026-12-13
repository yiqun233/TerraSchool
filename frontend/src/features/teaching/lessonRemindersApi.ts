import { csrf, SessionExpired } from "../../shared/http";
import { businessError } from "../shared/commercial";

const BASE = "/api/teaching/lesson-reminders";

/** 逐人上课提醒配置：targetKind 为 STUDENT 时提醒学员本人，为 GUARDIAN 时提醒指定家长。 */
export interface ReminderSettingView {
  id: string;
  schoolId: string;
  targetKind: string;
  studentId: string;
  studentNo?: string | null;
  studentName?: string | null;
  guardianId?: string | null;
  guardianName?: string | null;
  leadMinutes: number;
  enabled: boolean;
  version: number;
  updatedAt?: string | null;
}

export interface GuardianOption {
  id: string;
  name: string;
}

/** 一次扫描结果：命中课次行数、新增提醒记录数、实际落库的站内消息数。 */
export interface ReminderRunResult {
  schoolId: string;
  lessons: number;
  reminders: number;
  notifications: number;
}

export interface ReminderStudentOption {
  id: string;
  studentNo: string;
  name: string;
  schoolId: string;
}

interface ProblemBody {
  status?: number;
  code?: string;
  detail?: string;
  title?: string;
}

export class ReminderProblem extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = "ReminderProblem";
    this.status = status;
    this.code = code;
  }
}

async function send(path: string, init?: RequestInit) {
  try {
    return await fetch(`${BASE}${path}`, {
      credentials: "same-origin",
      cache: "no-store",
      ...init,
    });
  } catch {
    throw new ReminderProblem(0, "NETWORK", "网络不可用，请检查连接后重试。");
  }
}

async function read<T>(response: Response, fallback: string): Promise<T> {
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) {
    const problem = (await response
      .json()
      .catch(() => null)) as ProblemBody | null;
    throw new ReminderProblem(
      response.status,
      problem?.code ?? "UNKNOWN",
      businessError(problem, fallback),
    );
  }
  return (await response.json()) as T;
}

async function write<T>(
  method: "POST" | "PUT",
  path: string,
  body: unknown,
  fallback: string,
): Promise<T> {
  const token = await csrf();
  const response = await send(path, {
    method,
    headers: {
      "Content-Type": "application/json",
      [token.headerName!]: token.token!,
    },
    body: JSON.stringify(body),
  });
  return read<T>(response, fallback);
}

export async function listReminderSettings(
  schoolId: string,
): Promise<ReminderSettingView[]> {
  const response = await send(`?schoolId=${encodeURIComponent(schoolId)}`);
  return read<ReminderSettingView[]>(
    response,
    "无法读取提醒配置，请核对权限后重试。",
  );
}

export async function saveReminderSetting(body: {
  requestId: string;
  schoolId: string;
  targetKind: string;
  studentId: string;
  guardianId: string | null;
  leadMinutes: number;
  enabled: boolean;
}): Promise<ReminderSettingView> {
  return write<ReminderSettingView>(
    "POST",
    "",
    body,
    "新增提醒配置失败，请核对学员、家长与提前量。",
  );
}

export async function updateReminderSetting(
  id: string,
  body: {
    requestId: string;
    expectedVersion: number;
    leadMinutes: number | null;
    enabled: boolean | null;
  },
): Promise<ReminderSettingView> {
  return write<ReminderSettingView>(
    "PUT",
    `/${id}`,
    body,
    "修改提醒配置失败，请刷新后重试。",
  );
}

export async function runReminders(
  schoolId: string,
  requestId: string,
): Promise<ReminderRunResult> {
  const token = await csrf();
  const response = await send(
    `/run?schoolId=${encodeURIComponent(schoolId)}&requestId=${encodeURIComponent(requestId)}`,
    { method: "POST", headers: { [token.headerName!]: token.token! } },
  );
  return read<ReminderRunResult>(response, "立即扫描失败，请稍后重试。");
}

export async function listStudentGuardians(
  schoolId: string,
  studentId: string,
): Promise<GuardianOption[]> {
  const params = new URLSearchParams({ schoolId, studentId });
  const response = await send(`/guardians?${params.toString()}`);
  return read<GuardianOption[]>(response, "无法读取该学员的家长，请稍后重试。");
}

/** 复用学员档案列表接口选人，只取提醒配置需要的最小字段。 */
export async function searchReminderStudents(
  schoolId: string,
  search: string,
): Promise<ReminderStudentOption[]> {
  const params = new URLSearchParams({ schoolId, search, size: "20" });
  const response = await fetch(`/api/archive/students?${params.toString()}`, {
    credentials: "same-origin",
  });
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok)
    throw new ReminderProblem(
      response.status,
      "STUDENT_SEARCH",
      "无法读取学员名单，请核对权限后重试。",
    );
  const page = (await response.json()) as { items?: ReminderStudentOption[] };
  return page.items ?? [];
}
