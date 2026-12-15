import type { CurrentPermissions } from "./session";
import type { ActionGrant } from "../shared/permissions";
import { createContext, useContext, useState } from "react";

type Selection = [string | undefined, (id: string | undefined) => void];
export const SchoolContext = createContext<Selection | null>(null);

// 独立弹窗、嵌入学员档案的子面板仍受其所属记录约束。
export function useSchoolId(fixed?: string): [...Selection, boolean] {
  const scope = useContext(SchoolContext);
  const [local, setLocal] = useState(fixed);
  return fixed || !scope ? [local, setLocal, false] : [...scope, true];
}
export const schoolKey = "teraschool.active-school";
export function savedSchool(identity: string): string | undefined {
  try {
    const saved = JSON.parse(sessionStorage.getItem(schoolKey) ?? "null");
    return saved?.identity === identity ? saved.id : undefined;
  } catch {
    return undefined;
  }
}
export function rememberSchool(identity: string, id?: string) {
  try {
    if (id) sessionStorage.setItem(schoolKey, JSON.stringify({ identity, id }));
    else sessionStorage.removeItem(schoolKey);
  } catch {
    /* 禁用存储时只保留当前页面状态 */
  }
}

// 仅功能授权没有学校数据范围，不能据此打开任意学校的业务。
export function permissionsAtSchool(
  permissions: CurrentPermissions,
  grants: ActionGrant[],
  id: string,
): CurrentPermissions {
  return {
    ...permissions,
    grantedActions: grants
      .filter((g) => !g.functionalOnly && g.schoolIds?.includes(id))
      .flatMap((g) => (g.action ? [g.action] : [])),
    readableSchoolIds: permissions.readableSchoolIds?.filter((v) => v === id),
    maintainableSchoolIds: permissions.maintainableSchoolIds?.filter(
      (v) => v === id,
    ),
    manageableSchoolIds: permissions.manageableSchoolIds?.filter(
      (v) => v === id,
    ),
    canReadOrganizations: permissions.readableSchoolIds?.includes(id) ?? false,
    canMaintainOrganizations:
      permissions.maintainableSchoolIds?.includes(id) ?? false,
  };
}
