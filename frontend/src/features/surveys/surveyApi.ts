import { csrf, downloadCsv, SessionExpired } from "../../shared/http";
import type {
  AnswerInput,
  QuestionInput,
  Survey,
  SurveyCapabilities,
  SurveyForm,
  SurveyPage,
  SurveyPublishRecipient,
  SurveyPublishView,
  SurveyResponseView,
  SurveyResult,
  SurveyStatus,
  TargetType,
} from "./surveyTypes";

const BASE = "/api/organization";

/** 按学员名单下发时的选人数据：复用学员档案列表接口，只取需要的字段。 */
export interface PublishStudentOption {
  id: string;
  studentNo: string;
  name: string;
  schoolId: string;
}

export async function searchPublishStudents(
  schoolId: string,
  search: string,
): Promise<PublishStudentOption[]> {
  const params = new URLSearchParams({ schoolId, search, size: "20" });
  const response = await fetch(`/api/archive/students?${params.toString()}`, {
    credentials: "same-origin",
  });
  if (response.status === 401) throw new SessionExpired();
  if (!response.ok)
    throw new SurveyProblem(
      response.status,
      "SEARCH",
      "无法读取学员名单，请核对权限后重试。",
    );
  const page = (await response.json()) as { items?: PublishStudentOption[] };
  return page.items ?? [];
}

/** 业务错误体（RFC 9457）。Errors.java 只在少数场景带 detail，因此以 code 为准。 */
interface ProblemBody {
  status?: number;
  code?: string;
  detail?: string;
  title?: string;
}

/** 问卷接口失败：携带 HTTP 状态与稳定业务码，供页面按码给中文提示。 */
export class SurveyProblem extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = "SurveyProblem";
    this.status = status;
    this.code = code;
  }
}

/** 业务码 → 中文提示。未知码用调用方给的兜底文案。 */
export function surveyErrorText(code: string | undefined, fallback: string) {
  switch (code) {
    case "SURVEY_NAME_CONFLICT":
      return "同一学校已有同名问卷，请换一个名称后重试。";
    case "SURVEY_ARCHIVED":
      return "问卷已归档，不能再修改或下发。";
    case "SURVEY_PUBLISHED_IMMUTABLE":
      return "问卷已发布，题目不可直接修改；请先新建版本。";
    case "VERSION_CONFLICT":
      return "问卷内容已被其他人修改，请刷新页面后重新编辑。";
    case "IDEMPOTENCY_MISMATCH":
      return "本次提交与先前的请求内容不一致，请刷新页面后重新填写。";
    case "SURVEY_PUBLISH_CLOSED":
      return "问卷已关闭，不能再提交答卷。";
    case "SURVEY_PUBLISH_NOT_OPEN":
      return "问卷还未到开放时间，请在开放时间内填写。";
    case "SURVEY_RESPONSE_DUPLICATE":
      return "你已提交过这份问卷，同一发布只能提交一份。";
    case "ACCESS_DENIED":
      return "没有该学校问卷的操作权限，或问卷只对目标学校的在校人员开放。";
    case "INVALID_INPUT":
      return "提交内容不符合要求，请检查题目与答案后重试。";
    case "EXPORT_LIMIT_EXCEEDED":
      return "答卷超过 5000 份，导出受限，请先缩小范围。";
    case "NETWORK":
      return "无法连接服务器，请检查网络后重试。";
    default:
      return fallback;
  }
}

async function send(path: string, init?: RequestInit): Promise<Response> {
  try {
    return await fetch(`${BASE}${path}`, {
      credentials: "same-origin",
      cache: "no-store",
      ...init,
    });
  } catch {
    throw new SurveyProblem(0, "NETWORK", surveyErrorText("NETWORK", ""));
  }
}

async function read<T>(response: Response, fallback: string): Promise<T> {
  if (response.status === 401)
    throw new SessionExpired("登录已失效，请重新登录");
  if (!response.ok) {
    const problem = (await response
      .json()
      .catch(() => null)) as ProblemBody | null;
    throw new SurveyProblem(
      response.status,
      problem?.code ?? "UNKNOWN",
      surveyErrorText(problem?.code, fallback),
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

export async function loadCapabilities(): Promise<SurveyCapabilities> {
  const response = await send("/surveys/capabilities");
  return read<SurveyCapabilities>(
    response,
    "无法读取学校与班级列表，请核对权限后重试。",
  );
}

export async function listSurveys(query: {
  schoolId?: string;
  keyword?: string;
  status?: SurveyStatus | "";
  page?: number;
  size?: number;
}): Promise<SurveyPage> {
  const params = new URLSearchParams();
  if (query.schoolId) params.set("schoolId", query.schoolId);
  if (query.keyword?.trim()) params.set("keyword", query.keyword.trim());
  if (query.status) params.set("status", query.status);
  params.set("page", String(query.page ?? 0));
  params.set("size", String(query.size ?? 20));
  const response = await send(`/surveys?${params.toString()}`);
  return read<SurveyPage>(response, "无法读取问卷列表，请核对权限后重试。");
}

export async function getSurvey(id: string): Promise<Survey> {
  const response = await send(`/surveys/${id}`);
  return read<Survey>(response, "无法读取问卷详情，请核对权限后重试。");
}

export async function createSurvey(body: {
  requestId: string;
  schoolId: string;
  name: string;
  description: string;
  questions: QuestionInput[];
}): Promise<Survey> {
  return write<Survey>("POST", "/surveys", body, "新建问卷失败，请稍后重试。");
}

export async function updateSurvey(
  id: string,
  body: {
    requestId: string;
    expectedRevision: number;
    name: string;
    description: string;
    questions: QuestionInput[];
  },
): Promise<Survey> {
  return write<Survey>(
    "PUT",
    `/surveys/${id}`,
    { ...body, surveyId: id },
    "保存问卷失败，请稍后重试。",
  );
}

export async function createSurveyVersion(
  id: string,
  requestId: string,
): Promise<Survey> {
  return write<Survey>(
    "POST",
    `/surveys/${id}/versions`,
    { requestId, surveyId: id },
    "新建版本失败，请稍后重试。",
  );
}

export async function publishSurvey(
  id: string,
  body: {
    requestId: string;
    targetType: TargetType;
    classId: string | null;
    studentIds: string[];
    opensAt: string;
    closesAt: string;
    anonymous: boolean;
  },
): Promise<SurveyPublishView> {
  return write<SurveyPublishView>(
    "POST",
    `/surveys/${id}/publishes`,
    { ...body, surveyId: id },
    "下发问卷失败，请稍后重试。",
  );
}

export async function listPublishes(
  surveyId: string,
): Promise<SurveyPublishView[]> {
  const response = await send(`/surveys/${surveyId}/publishes`);
  return read<SurveyPublishView[]>(
    response,
    "无法读取下发记录，请核对权限后重试。",
  );
}

export async function archiveSurvey(
  id: string,
  requestId: string,
): Promise<Survey> {
  return write<Survey>(
    "POST",
    `/surveys/${id}/archive`,
    { requestId, surveyId: id },
    "归档问卷失败，请稍后重试。",
  );
}

export async function getSurveyForm(publishId: string): Promise<SurveyForm> {
  const response = await send(`/survey-publishes/${publishId}`);
  return read<SurveyForm>(response, "无法读取问卷，请核对链接或联系管理员。");
}

export async function submitResponse(
  publishId: string,
  body: { requestId: string; answers: AnswerInput[] },
): Promise<SurveyResponseView> {
  return write<SurveyResponseView>(
    "POST",
    `/survey-publishes/${publishId}/responses`,
    { ...body, publishId },
    "提交答卷失败，请稍后重试。",
  );
}

export async function closePublish(
  publishId: string,
  requestId: string,
): Promise<SurveyPublishView> {
  return write<SurveyPublishView>(
    "POST",
    `/survey-publishes/${publishId}/close`,
    { requestId, publishId },
    "关闭发布失败，请稍后重试。",
  );
}

export async function getSummary(publishId: string): Promise<SurveyResult> {
  const response = await send(`/survey-publishes/${publishId}/summary`);
  return read<SurveyResult>(response, "无法读取答卷结果，请核对权限后重试。");
}

/** 按学员名单下发时的回收名单：谁已答、谁未答；匿名问卷只给总数。 */
export async function getRecipients(
  publishId: string,
): Promise<SurveyPublishRecipient> {
  const response = await send(`/survey-publishes/${publishId}/recipients`);
  return read<SurveyPublishRecipient>(
    response,
    "无法读取回收名单，请核对权限后重试。",
  );
}

/** 导出 CSV：文件名由服务端定（含问卷名与版本），这里只负责浏览器下载。 */
export async function exportSummary(
  publishId: string,
  filename: string,
): Promise<boolean> {
  return downloadCsv(
    `${BASE}/survey-publishes/${publishId}/summary/export`,
    filename,
  );
}

/** 导出文件名与服务端一致：问卷结果-{名称}-v{版本}.csv */
export function exportFilename(surveyName: string, version: number) {
  const safe = surveyName.replace(/[\\/:*?"<>|]/g, "_");
  return `问卷结果-${safe}-v${version}.csv`;
}

const LOCAL_ZONE = "Asia/Shanghai";

interface TimeParts {
  year: string;
  month: string;
  day: string;
  hour: string;
  minute: string;
}

function shanghaiParts(iso: string): TimeParts {
  const formatter = new Intl.DateTimeFormat("zh-CN", {
    timeZone: LOCAL_ZONE,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hourCycle: "h23",
  });
  const found: Record<string, string> = {};
  for (const part of formatter.formatToParts(new Date(iso))) {
    found[part.type] = part.value;
  }
  return {
    year: found.year ?? "0000",
    month: found.month ?? "01",
    day: found.day ?? "01",
    hour: found.hour ?? "00",
    minute: found.minute ?? "00",
  };
}

/** 页面展示用：2026-12-12 14:30 */
export function formatTime(iso: string | null | undefined) {
  if (!iso) return "—";
  const p = shanghaiParts(iso);
  return `${p.year}-${p.month}-${p.day} ${p.hour}:${p.minute}`;
}

/** datetime-local 输入用：2026-12-12T14:30 */
export function toLocalInput(iso: string | null | undefined) {
  if (!iso) return "";
  const p = shanghaiParts(iso);
  return `${p.year}-${p.month}-${p.day}T${p.hour}:${p.minute}`;
}

/** datetime-local 输入 → 服务端可解析的带偏移时间（上海固定 +08:00，无夏令时）。 */
export function fromLocalInput(value: string) {
  if (!value) return "";
  return value.length === 16 ? `${value}:00+08:00` : `${value}+08:00`;
}

/** 默认开放窗口：现在起 7 天，供发布弹窗初始值。 */
export function defaultOpenWindow() {
  const start = new Date();
  const end = new Date(start.getTime() + 7 * 24 * 60 * 60 * 1000);
  return {
    opensAt: toLocalInput(start.toISOString()),
    closesAt: toLocalInput(end.toISOString()),
  };
}
