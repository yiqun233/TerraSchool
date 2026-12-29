import { SessionExpired, csrf } from "../../shared/http";

/** 学员服务记录（访谈、考试、续费意愿）的接口客户端；类型与后端 api record 一一对应。 */
export interface InterviewView {
  id: string;
  schoolId: string;
  studentId: string | null;
  studentName: string | null;
  studentNo: string | null;
  classId: string | null;
  className: string | null;
  targetType: string;
  method: string;
  topic: string;
  content: string;
  nextFollowUpAt: string | null;
  status: string;
  createdBy: string;
  createdByName: string;
  createdAt: string;
  submittedAt: string | null;
  lastRevisedBy: string | null;
  lastRevisedAt: string | null;
  version: number;
}

export interface InterviewRevisionView {
  revisionNo: number;
  beforeTopic: string;
  afterTopic: string;
  beforeContent: string;
  afterContent: string;
  beforeNextFollowUpAt: string | null;
  afterNextFollowUpAt: string | null;
  changedBy: string;
  changedByName: string;
  changedAt: string;
}

export interface InterviewPage {
  items: InterviewView[];
  page: number;
  size: number;
  total: number;
}

export interface ExamView {
  id: string;
  schoolId: string;
  name: string;
  subject: string;
  fullScore: number;
  passScore: number;
  examAt: string;
  status: string;
  createdBy: string;
  createdByName: string;
  createdAt: string;
  publishedAt: string | null;
  resultsPublishedAt: string | null;
  version: number;
  classIds: string[];
}

export interface ExamParticipantView {
  studentId: string;
  studentNo: string;
  studentName: string;
  classId: string | null;
  className: string | null;
  status: string;
  score: number | null;
  comment: string | null;
  recordedBy: string | null;
  recordedAt: string | null;
  version: number;
}

export interface ExamStats {
  participants: number;
  recorded: number;
  absent: number;
  pending: number;
  averageScore: number | null;
  highestScore: number | null;
  lowestScore: number | null;
  passRate: number | null;
}

export interface ExamDetail {
  exam: ExamView;
  participants: ExamParticipantView[];
  stats: ExamStats | null;
}

export interface ExamPage {
  items: ExamView[];
  page: number;
  size: number;
  total: number;
}

export interface RenewalView {
  id: string;
  schoolId: string;
  studentId: string;
  studentNo: string;
  studentName: string;
  level: string;
  intendedCourse: string;
  expectedRenewalOn: string;
  note: string | null;
  status: string;
  createdBy: string;
  createdByName: string;
  createdAt: string;
  handoffCustomerId: string | null;
  handoffFollowupId: string | null;
  handoffAt: string | null;
  version: number;
}

export interface RenewalPage {
  items: RenewalView[];
  page: number;
  size: number;
  total: number;
}

export interface ClassOption {
  id: string;
  name: string;
  status: string;
}

export interface StudentOption {
  id: string;
  studentNo: string;
  name: string;
  schoolId: string;
}

export class ServiceRecordProblem extends Error {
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
  INTERVIEW_ALREADY_SUBMITTED: "访谈已提交，不能重复提交。",
  INTERVIEW_NOT_EDITABLE: "访谈已提交，如确需修改请走修订并说明。",
  INTERVIEW_NOT_SUBMITTED: "仅已提交的访谈可以修订。",
  EXAM_NOT_EDITABLE: "考试已发布，不能再改名单。",
  EXAM_HAS_RESULTS: "已有成绩录入，不能再改考试名单。",
  EXAM_NOT_PUBLISHED: "考试尚未发布，不能录入成绩。",
  EXAM_RESULTS_PUBLISHED: "成绩已发布，不能再改分。",
  EXAM_RESULTS_NOT_PUBLISHED: "成绩尚未发布，暂不能查看。",
  EXAM_ALREADY_PUBLISHED: "考试已发布，不能重复发布。",
  RENEWAL_INTENT_NOT_EDITABLE: "已转招生回访，不能再修改续费意愿。",
  EXAM_RESULTS_ALREADY_PUBLISHED: "成绩已发布，不能再修改。",
  EXAM_PARTICIPANT_REQUIRED: "该学员不在本次考试名单内。",
  RENEWAL_ALREADY_CONVERTED: "该续费意愿已转招生回访。",
  CUSTOMER_LINK_MISSING:
    "该学员尚未关联招生客户，请先核对客户与学员的关联后再转回访。",
  VERSION_CONFLICT: "记录已被他人改动，请刷新后重试。",
};

type Method = "GET" | "POST" | "PUT";

async function request<T>(
  method: Method,
  path: string,
  body?: unknown,
): Promise<T> {
  const headers: Record<string, string> = {};
  if (method !== "GET") {
    const token = await csrf();
    if (token.headerName) headers[token.headerName] = token.token ?? "";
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
    throw new ServiceRecordProblem(
      code,
      problem?.detail || MESSAGES[code] || "操作没有完成，请稍后重试。",
      response.status,
    );
  }
  return (await response.json()) as T;
}

function query(params: Record<string, string | number | undefined>) {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== "") search.set(key, String(value));
  }
  const text = search.toString();
  return text ? `?${text}` : "";
}

export function listInterviews(
  params: Record<string, string | number | undefined>,
) {
  return request<InterviewPage>(
    "GET",
    `/api/service-records/interviews${query(params)}`,
  );
}

export function createInterview(body: {
  requestId: string;
  schoolId: string;
  studentId?: string;
  classId?: string;
  method: string;
  topic: string;
  content: string;
  nextFollowUpAt?: string;
}) {
  return request<InterviewView>(
    "POST",
    "/api/service-records/interviews",
    body,
  );
}

export function updateInterview(
  id: string,
  body: {
    expectedVersion: number;
    studentId?: string;
    classId?: string;
    method: string;
    topic: string;
    content: string;
    nextFollowUpAt?: string;
  },
) {
  return request<InterviewView>(
    "PUT",
    `/api/service-records/interviews/${id}`,
    body,
  );
}

export function submitInterview(id: string, expectedVersion: number) {
  return request<InterviewView>(
    "POST",
    `/api/service-records/interviews/${id}/submit`,
    {
      expectedVersion,
    },
  );
}

export function reviseInterview(
  id: string,
  body: {
    expectedVersion: number;
    topic: string;
    content: string;
    nextFollowUpAt?: string;
  },
) {
  return request<InterviewView>(
    "POST",
    `/api/service-records/interviews/${id}/revise`,
    body,
  );
}

export function interviewRevisions(id: string) {
  return request<InterviewRevisionView[]>(
    "GET",
    `/api/service-records/interviews/${id}/revisions`,
  );
}

export function listExams(params: Record<string, string | number | undefined>) {
  return request<ExamPage>("GET", `/api/service-records/exams${query(params)}`);
}

export function createExam(body: {
  requestId: string;
  schoolId: string;
  name: string;
  subject: string;
  fullScore: number;
  passScore: number;
  examAt: string;
  classIds: string[];
  studentIds: string[];
}) {
  return request<ExamView>("POST", "/api/service-records/exams", body);
}

export function updateExam(
  id: string,
  body: {
    expectedVersion: number;
    name: string;
    subject: string;
    fullScore: number;
    passScore: number;
    examAt: string;
    classIds: string[];
    studentIds: string[];
  },
) {
  return request<ExamView>("PUT", `/api/service-records/exams/${id}`, body);
}

export function getExam(id: string) {
  return request<ExamDetail>("GET", `/api/service-records/exams/${id}`);
}

export function publishExam(id: string, expectedVersion: number) {
  return request<ExamView>("POST", `/api/service-records/exams/${id}/publish`, {
    expectedVersion,
  });
}

export function recordExamResult(
  examId: string,
  body: {
    requestId: string;
    studentId: string;
    status: string;
    score?: number;
    comment?: string;
    expectedVersion: number;
  },
) {
  return request<ExamParticipantView>(
    "POST",
    `/api/service-records/exams/${examId}/results`,
    body,
  );
}

export function publishExamResults(id: string, expectedVersion: number) {
  return request<ExamView>(
    "POST",
    `/api/service-records/exams/${id}/results/publish`,
    {
      expectedVersion,
    },
  );
}

export function listRenewals(
  params: Record<string, string | number | undefined>,
) {
  return request<RenewalPage>(
    "GET",
    `/api/service-records/renewals${query(params)}`,
  );
}

export function createRenewal(body: {
  requestId: string;
  schoolId: string;
  studentId: string;
  level: string;
  intendedCourse: string;
  expectedRenewalOn: string;
  note?: string;
}) {
  return request<RenewalView>("POST", "/api/service-records/renewals", body);
}

export function updateRenewal(
  id: string,
  body: {
    expectedVersion: number;
    level: string;
    intendedCourse: string;
    expectedRenewalOn: string;
    note?: string;
  },
) {
  return request<RenewalView>(
    "PUT",
    `/api/service-records/renewals/${id}`,
    body,
  );
}

export function handoffRenewal(
  id: string,
  body: {
    requestId: string;
    expectedVersion: number;
    content: string;
    occurredOn?: string;
    nextContactOn?: string;
    contactOutcome: string;
    durationSeconds?: number;
    nextFollowupAt?: string;
  },
) {
  return request<RenewalView>(
    "POST",
    `/api/service-records/renewals/${id}/handoff`,
    body,
  );
}

export function listClasses(schoolId: string) {
  return request<ClassOption[]>(
    "GET",
    `/api/service-records/classes?schoolId=${schoolId}`,
  );
}

interface ArchiveStudentPage {
  items: { id: string; studentNo: string; name: string; schoolId: string }[];
}

/** 学员选择复用学员档案的列表接口，不另造一套搜索。 */
export async function searchStudents(
  schoolId: string,
  search: string,
): Promise<StudentOption[]> {
  const response = await fetch(
    `/api/archive/students?page=0&size=20&schoolId=${schoolId}&search=${encodeURIComponent(search)}`,
    { credentials: "same-origin" },
  );
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) return [];
  const page = (await response.json()) as ArchiveStudentPage;
  return (page.items ?? []).map((item) => ({
    id: item.id,
    studentNo: item.studentNo,
    name: item.name,
    schoolId: item.schoolId,
  }));
}

export const INTERVIEW_METHODS = ["IN_PERSON", "PHONE", "WECHAT", "OTHER"];
export const INTERVIEW_METHOD_LABELS: Record<string, string> = {
  IN_PERSON: "面谈",
  PHONE: "电话",
  WECHAT: "微信",
  OTHER: "其他",
};
export const EXAM_RESULT_STATUSES = ["RECORDED", "ABSENT"];
export const FOLLOWUP_OUTCOMES = ["CONTACTED", "NO_ANSWER", "NOTE_ONLY"];
export const FOLLOWUP_OUTCOME_LABELS: Record<string, string> = {
  CONTACTED: "已联系",
  NO_ANSWER: "未接通",
  NOTE_ONLY: "仅备注",
};
export const INTERVIEW_STATUS_LABELS: Record<string, string> = {
  DRAFT: "草稿",
  SUBMITTED: "已提交",
};
export const EXAM_STATUS_LABELS: Record<string, string> = {
  DRAFT: "草稿",
  PUBLISHED: "已发布",
};
export const PARTICIPANT_STATUS_LABELS: Record<string, string> = {
  PENDING: "待录入",
  RECORDED: "已录入",
  ABSENT: "缺考",
};
export const RENEWAL_LEVEL_LABELS: Record<string, string> = {
  STRONG: "强",
  MEDIUM: "中",
  WEAK: "弱",
};
export const RENEWAL_STATUS_LABELS: Record<string, string> = {
  OPEN: "跟进中",
  CONVERTED: "已转回访",
};
