/**
 * 教师课酬（H10-01）的接口客户端。
 *
 * 端点属于本路新增、尚未进入共享的 generated/api.ts，因此在这里就地声明类型并用 fetch 调用；
 * 学校与能力取 /api/teaching/capabilities，教师取 /api/teaching/schools/{id}/teachers，
 * 班型目录取 /api/product/class-models。
 */
import { csrf, SessionExpired } from "../../shared/http";

export type TeachingSchoolOption = {
  id: string;
  name: string;
  maintainable: boolean;
  canRecordAttendance: boolean;
  canCloseLesson: boolean;
};

export type TeachingCapabilities = {
  canRead: boolean;
  canReadMySchedule: boolean;
  canMaintain: boolean;
  canRecordAttendance: boolean;
  canCloseLesson: boolean;
  canReview: boolean;
  canLifecycle: boolean;
  canCopy: boolean;
  schools: TeachingSchoolOption[];
};

export type TeacherBrief = { id: string; name: string };

/** 班型目录（product.class_model）；code 即计酬规则里的班型码。 */
export type ClassModel = {
  id: string;
  schoolId: string;
  schoolName: string;
  code: string;
  name: string;
  defaultCapacity: number;
  settlementMode: number;
  active: boolean;
  memo?: string | null;
  version: number;
};

/** 一条计酬规则；teacherId 为空表示不限教师，classModelCode 为空表示不限班型。 */
export type PayRuleView = {
  id: string;
  schoolId: string;
  schoolName: string;
  teacherId: string | null;
  teacherName: string | null;
  classModelCode: string | null;
  lessonRate: string;
  activityRate: string;
  effectiveFrom: string;
  createdBy: string;
  createdByLogin: string | null;
  createdAt: string;
  version: number;
};

/** 一条课酬明细；sourceType 取 LESSON 或 ACTIVITY，amountStatus 取 OK 或 NO_RULE。 */
export type PayrollItemView = {
  id: string;
  teacherId: string;
  teacherName: string;
  sourceType: string;
  sourceId: string;
  occurredOn: string;
  hours: string;
  rate: string;
  amount: string;
  amountStatus: string;
  status: string;
};

/** 一张月度课酬单；period 为 YYYY-MM，合计与未命中规则条数在生成时固化。 */
export type PayrollRunView = {
  id: string;
  schoolId: string;
  schoolName: string;
  period: string;
  status: string;
  generatedBy: string;
  generatedAt: string;
  confirmedBy: string | null;
  confirmedAt: string | null;
  totalAmount: string;
  itemCount: number;
  noRuleCount: number;
  items: PayrollItemView[];
  version: number;
};

/** 教师本人的月度课酬；没有课酬单时 status 为 MISSING。 */
export type MyPayrollView = {
  period: string;
  teacherId: string | null;
  teacherName: string | null;
  status: string;
  totalAmount: string;
  confirmedAmount: string;
  items: PayrollItemView[];
};

export type SavePayRuleBody = {
  schoolId: string;
  teacherId: string | null;
  classModelCode: string | null;
  lessonRate: string;
  activityRate: string;
  effectiveFrom: string;
  requestId?: string;
  expectedVersion?: number;
};

/** 后端业务拒绝：code 用于区分提示文案，status 供调用方判断是否属于确定失败。 */
export class PayrollProblem extends Error {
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
  VERSION_CONFLICT: "这条记录已被他人修改，请刷新后重新编辑。",
  PAY_RULE_EXISTS: "该教师与班型组合已有生效规则，请改为编辑既有规则。",
  PAY_RULE_NOT_FOUND: "找不到这条计酬规则，请刷新后重试。",
  PAYROLL_NOT_FOUND: "找不到这张课酬单，请刷新后重试。",
  PAYROLL_ALREADY_CONFIRMED: "课酬单已确认，不能再重新生成。",
  ACCESS_DENIED: "当前账号没有该操作所需的课酬权限。",
  INVALID_INPUT: "填写内容不符合要求，请检查费率、月份与日期。",
};

/** 把任意异常转成页面可直接展示的中文提示。 */
export function problemMessage(error: unknown) {
  if (error instanceof PayrollProblem)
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
    throw new PayrollProblem(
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

export function teachingCapabilities() {
  return request<TeachingCapabilities>("GET", "/api/teaching/capabilities");
}

export function listTeachers(schoolId: string) {
  return request<TeacherBrief[]>(
    "GET",
    `/api/teaching/schools/${schoolId}/teachers`,
  );
}

export function listClassModels(schoolId: string) {
  return request<ClassModel[] | null>(
    "GET",
    `/api/product/class-models${query({ schoolId })}`,
  ).then((models) => (Array.isArray(models) ? models : []));
}

export function listPayRules(schoolId: string, teacherId?: string) {
  return request<PayRuleView[]>(
    "GET",
    `/api/teaching/pay-rules${query({ schoolId, teacherId })}`,
  );
}

export function createPayRule(body: SavePayRuleBody) {
  return request<PayRuleView>("POST", "/api/teaching/pay-rules", body);
}

export function updatePayRule(id: string, body: SavePayRuleBody) {
  return request<PayRuleView>("PUT", `/api/teaching/pay-rules/${id}`, body);
}

export function generatePayroll(
  schoolId: string,
  period: string,
  requestId: string,
) {
  return request<PayrollRunView>("POST", "/api/teaching/payrolls/generate", {
    schoolId,
    period,
    requestId,
  });
}

export function listPayrolls(schoolId: string, period?: string) {
  return request<PayrollRunView[]>(
    "GET",
    `/api/teaching/payrolls${query({ schoolId, period })}`,
  );
}

export function confirmPayroll(id: string) {
  return request<PayrollRunView>(
    "POST",
    `/api/teaching/payrolls/${id}/confirm`,
  );
}

export function myPayroll(period: string) {
  return request<MyPayrollView>(
    "GET",
    `/api/teaching/my-payroll${query({ period })}`,
  );
}

/** 当前月份，格式 YYYY-MM。 */
export function currentPeriod(now = new Date()) {
  const month = String(now.getMonth() + 1).padStart(2, "0");
  return `${now.getFullYear()}-${month}`;
}

const SOURCE_TYPE_LABELS: Record<string, string> = {
  LESSON: "课次",
  ACTIVITY: "教学活动",
};

export function sourceTypeLabel(sourceType: string) {
  return SOURCE_TYPE_LABELS[sourceType] ?? sourceType;
}

const RUN_STATUS_LABELS: Record<string, string> = {
  DRAFT: "草稿",
  CONFIRMED: "已确认",
  MISSING: "未生成",
};

export function runStatusLabel(status: string) {
  return RUN_STATUS_LABELS[status] ?? status;
}

const AMOUNT_STATUS_LABELS: Record<string, string> = {
  OK: "已计酬",
  NO_RULE: "未配置规则",
};

export function amountStatusLabel(amountStatus: string) {
  return AMOUNT_STATUS_LABELS[amountStatus] ?? amountStatus;
}

/** 规则作用域：教师 + 班型 > 教师 > 班型 > 全校默认。 */
export function ruleScopeLabel(rule: {
  teacherName?: string | null;
  classModelCode?: string | null;
}) {
  const teacher = rule.teacherName?.trim();
  const model = rule.classModelCode?.trim();
  if (teacher && model) return `${teacher} · ${model}`;
  if (teacher) return teacher;
  if (model) return `班型 ${model}`;
  return "全校默认";
}
