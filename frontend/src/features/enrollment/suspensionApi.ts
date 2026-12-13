import { csrf, SessionExpired } from "../../shared/http";
import { businessError } from "../shared/commercial";

const BASE = "/api/enrollment";

/** 停课记录：申请与生效是两个时点，顺延前后有效期都要保留可追溯。 */
export interface SuspensionView {
  id?: string;
  enrollmentId?: string;
  suspendFrom?: string;
  plannedResumeOn?: string;
  resumedOn?: string | null;
  reasonKind?: string;
  reason?: string;
  status?: string;
  approvalId?: string | null;
  validUntilBefore?: string | null;
  validUntilAfter?: string | null;
  extensionDays?: number | null;
  appliedAt?: string | null;
  resumedAt?: string | null;
  createdAt?: string | null;
}

export const SUSPENSION_STATUS_LABEL: Record<string, string> = {
  PENDING: "待审批",
  ACTIVE: "停课中",
  RESUMED: "已复课",
  REJECTED: "已驳回",
  CANCELED: "已取消",
};

export const SUSPENSION_REASON_LABEL: Record<string, string> = {
  ILLNESS: "疾病",
  ABROAD: "出国",
  OTHER: "其他",
};

interface ProblemBody {
  status?: number;
  code?: string;
  detail?: string;
  title?: string;
}

/** 停课接口失败：状态码 + 稳定业务码，中文提示走商业错误码表。 */
export class SuspensionProblem extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = "SuspensionProblem";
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
    throw new SuspensionProblem(0, "NETWORK", "网络不可用，请检查连接后重试。");
  }
}

async function read<T>(response: Response, fallback: string): Promise<T> {
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) {
    const problem = (await response
      .json()
      .catch(() => null)) as ProblemBody | null;
    throw new SuspensionProblem(
      response.status,
      problem?.code ?? "UNKNOWN",
      businessError(problem, fallback),
    );
  }
  return (await response.json()) as T;
}

async function write<T>(
  path: string,
  body: unknown,
  fallback: string,
): Promise<T> {
  const token = await csrf();
  const response = await send(path, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      [token.headerName!]: token.token!,
    },
    body: JSON.stringify(body),
  });
  return read<T>(response, fallback);
}

export async function listSuspensions(
  enrollmentId: string,
): Promise<SuspensionView[]> {
  const response = await send(`/enrollments/${enrollmentId}/suspensions`);
  return read<SuspensionView[]>(
    response,
    "无法读取停课记录，请核对权限后重试。",
  );
}

export async function requestSuspension(
  enrollmentId: string,
  body: {
    requestId: string;
    suspendFrom: string;
    plannedResumeOn: string;
    reasonKind: string;
    reason: string;
  },
): Promise<SuspensionView> {
  return write<SuspensionView>(
    `/enrollments/${enrollmentId}/suspensions`,
    body,
    "停课登记失败，请核对停课日期、原因与报名有效期。",
  );
}

export async function applySuspension(
  id: string,
  body: { requestId: string; approvalId: string },
): Promise<SuspensionView> {
  return write<SuspensionView>(
    `/suspensions/${id}/apply`,
    body,
    "停课生效失败，请核对审批单与报名当前有效期。",
  );
}

export async function resumeSuspension(
  id: string,
  body: { requestId: string; resumedOn: string },
): Promise<SuspensionView> {
  return write<SuspensionView>(
    `/suspensions/${id}/resume`,
    body,
    "提前复课失败，请核对复课日期与停课区间。",
  );
}

export async function cancelSuspension(
  id: string,
  body: { requestId: string; reason: string },
): Promise<SuspensionView> {
  return write<SuspensionView>(
    `/suspensions/${id}/cancel`,
    body,
    "撤销停课申请失败，请刷新后重试。",
  );
}
