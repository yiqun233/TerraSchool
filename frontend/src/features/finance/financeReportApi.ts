import { csrf, SessionExpired } from "../../shared/http";

/**
 * 收入报表与结算相关接口。
 *
 * 这些端点晚于当前版本的生成客户端，类型在这里就地声明：
 * 后端返回的金额一律是两位小数字符串，前端只做展示，不再自行四舍五入。
 */
export interface RevenueCategory {
  code: string;
  label: string;
  count: number;
  amount: string;
}

export interface RevenueDetailRow {
  category: string;
  categoryLabel: string;
  enrollmentId?: string;
  studentId?: string;
  studentName?: string;
  sourceType: string;
  sourceTypeLabel: string;
  sourceId?: string;
  sourceLabel?: string;
  financePeriod?: string;
  occurredOn?: string;
  campusId?: string;
  campusName?: string;
  classId?: string;
  className?: string;
  amount: string;
}

export interface ClassRevenueReport {
  schoolId: string;
  classId: string;
  className: string;
  from: string;
  to: string;
  count: number;
  total: string;
  categories: RevenueCategory[];
  details: RevenueDetailRow[];
}

export interface SchoolRevenueGroup {
  key: string;
  label: string;
  count: number;
  total: string;
  categories: RevenueCategory[];
}

export interface SchoolRevenueReport {
  schoolId: string;
  from: string;
  to: string;
  groupBy: string;
  count: number;
  total: string;
  categories: RevenueCategory[];
  groups: SchoolRevenueGroup[];
  details: RevenueDetailRow[];
}

/** 结算试算里一门课程的折算依据。 */
export interface SettlementCourseBasis {
  curriculumId?: string;
  curriculumName?: string;
  hours: string;
  amount: string;
  cancelledHours: string;
  cancelledAmount: string;
  netHours: string;
  netAmount: string;
  unitPrice: string;
}

/** 结算试算里一笔退课时金额的来源与算式依据。 */
export interface SettlementRefundBasis {
  cancellationId: string;
  appliedOn?: string;
  hours: string;
  amount: string;
  reason?: string;
  basis: string;
  unitPrice: string;
  amountBefore: string;
  amountAfter: string;
}

export interface SettlementPreview {
  enrollmentId: string;
  schoolId: string;
  studentId?: string;
  mode: number;
  modeLabel: string;
  originalPrice: string;
  discount: string;
  netPrice: string;
  purchasedHours: string;
  cancelledHours: string;
  consumedHours: string;
  remainingHours: string;
  consumedAmount: string;
  refundedAmount: string;
  unitPrice: string;
  actualFee: string;
  receivable: string;
  difference: string;
  serviceFee: string;
  serviceFeeRefunded: string;
  periodLocked: boolean;
  financePeriod?: string;
  courses: SettlementCourseBasis[];
  refunds: SettlementRefundBasis[];
}

export interface SettlementAdjustmentView {
  id: string;
  enrollmentId: string;
  mode: number;
  modeLabel: string;
  sourceCancellationId: string;
  cancelledHours: string;
  refundAmount: string;
  unitPriceBefore: string;
  unitPriceAfter: string;
  amountBefore: string;
  amountAfter: string;
  difference: string;
  financePeriod: string;
  createdBy?: string;
  createdAt?: string;
}

export interface GroupAllocationView {
  id: string;
  paymentId: string;
  enrollmentId: string;
  studentId?: string;
  studentName?: string;
  amount: string;
  method: string;
  methodLabel: string;
  allocatedAt?: string;
}

export interface GroupPaymentView {
  contractingParty?: string;
  costBearer?: string;
  revision: number;
  id: string;
  schoolId: string;
  classId: string;
  payerName: string;
  amount: string;
  method: string;
  methodLabel: string;
  occurredOn: string;
  receiptId?: string;
  status: string;
  statusLabel: string;
  allocatedAmount: string;
  unallocatedAmount: string;
  memberCount: number;
  createdAt?: string;
  allocations: GroupAllocationView[];
}

export interface GroupMemberImpact {
  lockedAmount: string;
  enrollmentId: string;
  studentId?: string;
  studentName?: string;
  weight: string;
  currentAmount: string;
  nextAmount: string;
  change: string;
  newcomer: boolean;
  left: boolean;
}

export interface GroupImpactPreview {
  previewToken: string;
  paymentId: string;
  classId: string;
  method: string;
  methodLabel: string;
  paymentAmount: string;
  members: GroupMemberImpact[];
}

export interface RecordGroupPaymentCommand {
  contractingParty?: string;
  costBearer?: string;
  requestId: string;
  payerName: string;
  amount: string;
  method: string;
  occurredOn: string;
  receiptId?: string;
  allocationMethod: string;
}

interface Problem {
  code?: string;
  detail?: string;
  title?: string;
}

async function problem(response: Response, fallback: string) {
  const detail = (await response.json().catch(() => null)) as Problem | null;
  const explanations: Record<string, string> = {
    GROUP_ZERO_WEIGHT: "当前总权重为零，请财务核对后明确选择其他分摊方式。",
    GROUP_LIMIT_REVIEW_REQUIRED:
      "各来源须由独立财务人员核定合同上限，核定人不能代为申请。",
    GROUP_RETURN_LOCKED: "本付款单已有冻结或已付退款，不能直接调账或换人。",
    GROUP_RETURN_SOURCE_INVALID: "原付款失效或已冲正，请核查来源。",
    GROUP_RETURN_OVER_LIMIT: "拟退金额超过未消费的来源合计，请核对原付款。",
    GROUP_PREVIEW_CHANGED: "成员、课消或分摊版本已变化，请刷新预览后重新确认。",
    GROUP_RECEIPT_NOT_FOUND: "请核对原收款的学校、确认状态和金额。",
  };
  return (
    explanations[detail?.code ?? ""] ??
    detail?.detail ??
    detail?.title ??
    fallback
  );
}

/** 读取 JSON：401 交给调用方回登录页，403 直接用后端中文说明。 */
export async function getJson<T>(path: string): Promise<T> {
  const response = await fetch(path, {
    credentials: "same-origin",
    headers: { Accept: "application/json" },
  });
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) throw new Error(await problem(response, "无法读取数据"));
  return (await response.json()) as T;
}

/** 写 JSON：先取 CSRF 头，再带 request_id 提交，供幂等重放使用。 */
export async function postJson<T>(path: string, body: unknown): Promise<T> {
  const token = await csrf();
  const response = await fetch(path, {
    method: "POST",
    credentials: "same-origin",
    headers: {
      "Content-Type": "application/json",
      [token.headerName!]: token.token!,
    },
    body: JSON.stringify(body),
  });
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) throw new Error(await problem(response, "操作失败"));
  return (await response.json()) as T;
}

/** 用当前时间生成幂等请求号；同一表单重复提交不会产生第二笔。 */
export function requestId() {
  return crypto.randomUUID();
}
