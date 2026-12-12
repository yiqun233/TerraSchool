/**
 * 顾问业绩对账（K19-01）的接口客户端。
 *
 * 端点属于本路新增、尚未进入共享的 generated/api.ts，因此在这里就地声明类型并用 fetch 调用。
 * 口径：报名金额取报名原价 + 服务费；实收取确认收款（含未分配收款按意向报名归属）；
 * 退费取已确认退款；净实收 = 实收 − 退费；提成 = 净实收（或报名金额，按规则口径）× 提成比例。
 */
import { csrf, SessionExpired } from "../../shared/http";

export type AdvisorSchool = { id: string; name: string };

/** 一行顾问/校区业绩；无规则时 commissionRate 为 null、basis=COLLECTED、noRule=true。 */
export type AdvisorRow = {
  consultantId: string | null;
  consultantName: string | null;
  campusId: string | null;
  campusName: string | null;
  enrollments: number;
  enrollAmount: string;
  collected: string;
  refunded: string;
  netCollected: string;
  commissionRate: string | null;
  commission: string;
  noRule: boolean;
};

export type AdvisorReport = {
  schoolId: string;
  schoolName: string;
  from: string;
  to: string;
  groupBy: string;
  basis: string;
  rows: AdvisorRow[];
  totalEnrollAmount: string;
  totalCollected: string;
  totalRefunded: string;
  totalNetCollected: string;
  totalCommission: string;
  noRule: boolean;
};

export type CommissionRuleView = {
  id: string;
  schoolId: string;
  schoolName: string;
  rate: string;
  basis: string;
  effectiveFrom: string;
  createdBy: string;
  createdByLogin: string | null;
  createdAt: string;
  version: number;
};

export type SaveCommissionRuleBody = {
  schoolId: string;
  rate: string;
  basis: string;
  effectiveFrom: string;
  requestId?: string;
  expectedVersion?: number;
};

/** 后端业务拒绝：code 用于区分提示文案，status 供调用方判断是否属于确定失败。 */
export class AdvisorProblem extends Error {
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
  VERSION_CONFLICT: "这条规则已被他人修改，请刷新后重新编辑。",
  COMMISSION_RULE_EXISTS: "该学校已有提成规则，请改为编辑既有规则。",
  COMMISSION_RULE_NOT_FOUND: "找不到这条提成规则，请刷新后重试。",
  ACCESS_DENIED: "当前账号没有顾问业绩或提成规则所需的权限。",
  INVALID_INPUT: "填写内容不符合要求，请检查提成比例、日期与学校范围。",
};

/** 把任意异常转成页面可直接展示的中文提示。 */
export function problemMessage(error: unknown) {
  if (error instanceof AdvisorProblem)
    return PROBLEM_TEXT[error.code] ?? error.message;
  if (error instanceof SessionExpired) return "登录已失效，请重新登录";
  return error instanceof Error ? error.message : "操作失败，请稍后重试";
}

type JsonBody = Record<string, unknown>;

async function request<T>(
  method: "GET" | "POST" | "PUT",
  path: string,
  body?: JsonBody,
): Promise<T> {
  let token: { headerName?: string; token?: string } | undefined;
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
    throw new AdvisorProblem(
      data?.code ?? "",
      data?.detail ?? `请求失败（${response.status}）`,
      response.status,
    );
  return data as T;
}

function query(params: Record<string, string | undefined>) {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params))
    if (value !== undefined && value !== "") search.set(key, value);
  const text = search.toString();
  return text ? `?${text}` : "";
}

/** 学校下拉：只有 ENROLLMENT_READ 的顾问也能取到本人范围的学校。 */
export function advisorSchools() {
  return request<AdvisorSchool[]>(
    "GET",
    "/api/reports/advisor-performance/schools",
  );
}

export function advisorReport(params: {
  schoolId: string;
  from: string;
  to: string;
  groupBy: string;
}) {
  return request<AdvisorReport>(
    "GET",
    `/api/reports/advisor-performance${query(params)}`,
  );
}

export function advisorExportUrl(params: {
  schoolId: string;
  from: string;
  to: string;
  groupBy: string;
}) {
  return `/api/reports/advisor-performance/export${query(params)}`;
}

export function commissionRules(schoolId: string) {
  return request<CommissionRuleView[]>(
    "GET",
    `/api/reports/advisor-performance/commission-rules${query({ schoolId })}`,
  );
}

export function createCommissionRule(body: SaveCommissionRuleBody) {
  return request<CommissionRuleView>(
    "POST",
    "/api/reports/advisor-performance/commission-rules",
    body,
  );
}

export function updateCommissionRule(id: string, body: SaveCommissionRuleBody) {
  return request<CommissionRuleView>(
    "PUT",
    `/api/reports/advisor-performance/commission-rules/${id}`,
    body,
  );
}

/** 当前月的日期段，lastDay 用下月零日计算，避免 2 月与大小月的边界错误。 */
export function monthRange(now = new Date()) {
  const year = now.getFullYear();
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const lastDay = String(
    new Date(year, now.getMonth() + 1, 0).getDate(),
  ).padStart(2, "0");
  return {
    from: `${year}-${month}-01`,
    to: `${year}-${month}-${lastDay}`,
  };
}

const BASIS_LABELS: Record<string, string> = {
  COLLECTED: "按净实收",
  ENROLLED: "按报名金额",
};

export function basisLabel(basis: string | null | undefined) {
  if (!basis) return "—";
  return BASIS_LABELS[basis] ?? basis;
}

const GROUP_BY_LABELS: Record<string, string> = {
  CONSULTANT: "按顾问",
  CAMPUS: "按校区",
};

export function groupByLabel(groupBy: string) {
  return GROUP_BY_LABELS[groupBy] ?? groupBy;
}

/** 提成比例按后端四位小数字符串显示成百分比；没有规则时显示“未配置”。 */
export function percentText(rate: string | null | undefined) {
  if (rate === null || rate === undefined || rate === "") return "未配置";
  const value = Number(rate);
  if (Number.isNaN(value)) return "未配置";
  return `${(value * 100).toFixed(2)}%`;
}

/** 分组行名：顾问或校区；两者都为空时给出可读占位。 */
export function groupName(row: {
  consultantName?: string | null;
  campusName?: string | null;
  consultantId?: string | null;
  campusId?: string | null;
}) {
  return (
    row.consultantName ||
    row.campusName ||
    (row.consultantId ? "未知顾问" : row.campusId ? "未分校区" : "—")
  );
}
