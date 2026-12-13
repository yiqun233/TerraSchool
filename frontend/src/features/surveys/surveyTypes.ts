/**
 * 问卷模板与答卷的前端类型：新端点还没有进共享契约（shared/generated/api 由主仓统一生成），
 * 因此类型就地定义，字段与服务端 record 一一对应。
 */

export type SurveyStatus = "DRAFT" | "PUBLISHED" | "ARCHIVED";
export type QuestionType = "SINGLE" | "MULTI" | "TEXT" | "RATING";
export type PublishStatus = "OPEN" | "CLOSED";
export type TargetType = "SCHOOL" | "CLASS" | "STUDENTS";

export interface SurveyOption {
  code: string;
  label: string;
}

export interface SurveyQuestion {
  id: string;
  seq: number;
  type: QuestionType;
  title: string;
  required: boolean;
  enabled: boolean;
  options: SurveyOption[];
}

export interface SurveyRow {
  id: string;
  schoolId: string;
  schoolName: string;
  name: string;
  status: SurveyStatus;
  version: number;
  revision: number;
  questionCount: number;
  publishCount: number;
  responseCount: number;
  publishedAt: string | null;
  updatedAt: string | null;
}

export interface SurveyPage {
  items: SurveyRow[];
  page: number;
  size: number;
  hasMore: boolean;
}

export interface Survey {
  id: string;
  schoolId: string;
  schoolName: string;
  name: string;
  description: string;
  status: SurveyStatus;
  version: number;
  revision: number;
  publishedAt: string | null;
  publishedBy: string | null;
  publishedByName: string | null;
  questions: SurveyQuestion[];
  createdAt: string | null;
  updatedAt: string | null;
}

/** 按学员名单下发时每名学员的回收状态：匿名问卷不记录作答人，统一为 ANONYMOUS_UNTRACKED。 */
export type AnswerState = "ANSWERED" | "UNANSWERED" | "ANONYMOUS_UNTRACKED";

export interface SurveyPublishStudentState {
  studentId: string;
  studentNo: string;
  studentName: string;
  answerState: AnswerState;
  answeredAt: string | null;
}

export interface SurveyPublishRecipient {
  publishId: string;
  surveyId: string;
  surveyName: string;
  status: PublishStatus;
  targetType: TargetType;
  anonymous: boolean;
  responseCount: number;
  studentCount: number;
  answeredCount: number;
  students: SurveyPublishStudentState[];
}

export interface SurveyPublishView {
  id: string;
  surveyId: string;
  schoolId: string;
  version: number;
  targetType: TargetType;
  classId: string | null;
  className: string | null;
  opensAt: string;
  closesAt: string;
  anonymous: boolean;
  status: PublishStatus;
  linkToken: string;
  responseCount: number;
  studentCount: number;
  closedAt: string | null;
  createdAt: string;
}

export interface SurveyForm {
  publishId: string;
  surveyId: string;
  surveyName: string;
  description: string;
  schoolId: string;
  schoolName: string;
  version: number;
  targetType: TargetType;
  classId: string | null;
  className: string | null;
  opensAt: string;
  closesAt: string;
  anonymous: boolean;
  status: PublishStatus;
  submitted: boolean;
  questions: SurveyQuestion[];
}

export interface OptionCount {
  code: string;
  label: string;
  count: number;
}

export interface QuestionResult {
  questionId: string;
  seq: number;
  type: QuestionType;
  title: string;
  required: boolean;
  answeredCount: number;
  average: number | null;
  distribution: OptionCount[];
}

export interface SurveyResult {
  publishId: string;
  surveyId: string;
  surveyName: string;
  version: number;
  status: PublishStatus;
  targetType: TargetType;
  classId: string | null;
  className: string | null;
  anonymous: boolean;
  opensAt: string;
  closesAt: string;
  responseCount: number;
  questions: QuestionResult[];
}

export interface SchoolClassOption {
  id: string;
  name: string;
  status: string;
}

export interface SurveySchoolOption {
  id: string;
  name: string;
  active: boolean;
  maintainable: boolean;
  classes: SchoolClassOption[];
}

export interface SurveyCapabilities {
  schools: SurveySchoolOption[];
}

export interface SurveyResponseView {
  id: string;
  publishId: string;
  version: number;
  anonymous: boolean;
  submittedAt: string;
}

/** 题目编辑态：序号由数组顺序决定，提交时只发送 type/title/required/enabled/options。 */
export interface QuestionDraft {
  key: string;
  type: QuestionType;
  title: string;
  required: boolean;
  enabled: boolean;
  options: SurveyOption[];
}

export interface QuestionInput {
  type: QuestionType;
  title: string;
  required: boolean;
  enabled: boolean;
  options: SurveyOption[];
}

export interface AnswerInput {
  questionId: string;
  values: string[] | null;
  text: string | null;
  score: number | null;
}

/** 答题态：单选放 values 一个值，多选放多个，评分放 score，文本放 text。 */
export interface AnswerDraft {
  values: string[];
  text: string;
  score: number | null;
}
