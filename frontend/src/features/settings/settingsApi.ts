/** 设置页共用的接口类型与请求封装；新接口不进入生成类型，页面用本地契约保持可读。 */

export interface SchoolOption {
  id: string;
  name: string;
}

export interface DisplayChoice {
  studentNoAuto: boolean;
  crossCampusEnrollment: boolean;
  guardianPhoneVisible: boolean;
  workbenchModules: string[];
  mobileEntryEnabled: boolean;
}

export interface RoleOption {
  id: string;
  name: string;
  version: number;
}

export interface RoleOverride {
  roleId: string;
  roleName: string;
  choice: DisplayChoice;
  version: number;
}

export interface DisplayOptionsView {
  schoolId: string;
  school: DisplayChoice | null;
  schoolVersion: number | null;
  effective: DisplayChoice;
  effectiveSource: "DEFAULT" | "SCHOOL" | "ROLE" | string;
  overrides: RoleOverride[];
  roles: RoleOption[];
}

export interface EffectiveOptions {
  choice: DisplayChoice;
  version: number;
  source: "DEFAULT" | "SCHOOL" | "ROLE" | string;
}

export interface ExportRule {
  exportType: string;
  roleId: string;
  roleName: string;
  columns: string[];
  version: number;
}

export interface ExportRulesView {
  schoolId: string;
  rules: ExportRule[];
  roles: RoleOption[];
}

export interface ExportColumnDef {
  key: string;
  label: string;
  kind: string;
  sensitiveField?: string | null;
}

export interface ExportTypeCatalog {
  type: string;
  label: string;
  columns: ExportColumnDef[];
}

export interface ApiProblem {
  code?: string;
  title?: string;
  detail?: string;
  traceId?: string;
}

export interface ApiResult<T> {
  ok: boolean;
  status: number;
  data?: T;
  problem?: ApiProblem;
}

export const MODULE_OPTIONS = [
  { value: "TO_AUDIT", label: "待审核报名" },
  { value: "TO_COLLECT", label: "待收款报名" },
  { value: "TO_ASSIGN", label: "待分配班级" },
  { value: "TO_FOLLOW_UP", label: "待跟进客户" },
  { value: "BATCH_ENTRIES", label: "批量办理入口" },
];

export const DEFAULT_CHOICE: DisplayChoice = {
  studentNoAuto: true,
  crossCampusEnrollment: true,
  guardianPhoneVisible: true,
  workbenchModules: MODULE_OPTIONS.map((item) => item.value),
  mobileEntryEnabled: true,
};

export async function requestJson<T>(
  path: string,
  init: RequestInit = {},
): Promise<ApiResult<T>> {
  const headers = new Headers(init.headers);
  if (init.body) headers.set("content-type", "application/json");
  const response = await fetch(path, {
    credentials: "same-origin",
    ...init,
    headers,
  });
  if (!response.ok) {
    const problem = (await response.json().catch(() => undefined)) as
      | ApiProblem
      | undefined;
    return { ok: false, status: response.status, problem };
  }
  if (response.status === 204) return { ok: true, status: response.status };
  return {
    ok: true,
    status: response.status,
    data: (await response.json()) as T,
  };
}

export function problemText(result: ApiResult<unknown>, fallback: string) {
  if (result.status === 403)
    return "没有该设置的维护权限，请联系机构管理员开通。";
  if (result.problem?.code === "DISPLAY_OPTION_VERSION_CONFLICT")
    return "学校选项已被他人修改，请刷新后重新保存。";
  if (result.problem?.code === "EXPORT_COLUMN_RULE_VERSION_CONFLICT")
    return "该角色配置已被他人修改，请刷新后重新保存。";
  return fallback;
}
