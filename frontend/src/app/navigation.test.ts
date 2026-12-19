import { classBatchAccess, classBatchMode } from "../shared/classBatchAccess";
import { permissionsAtSchool, savedSchool, rememberSchool } from "./school";
import { expect, it } from "vitest";
import {
  activeSection,
  isSurveyResponse,
  findNav,
  navigationTree,
  TENANT_NAV,
  PORTAL_NAV,
  startPath,
  visibleNavigation,
  workbenchLinks,
} from "./navigation";
import type { CurrentPermissions } from "./session";

function permissions(grantedActions: string[]): CurrentPermissions {
  return {
    accountId: "account",
    tenantId: "tenant",
    canReadOrganizations: true,
    canMaintainOrganizations: true,
    readableSchoolIds: ["school"],
    maintainableSchoolIds: ["school"],
    canManageAuthorizations: false,
    manageableSchoolIds: [],
    tenantAdmin: false,
    passwordChangeRequired: false,
    canWriteBranding: false,
    grantedActions,
  };
}

it("菜单只显示功能已开启的入口，不把无权限页面伪装成可用", () => {
  const paths = visibleNavigation(permissions(["CUSTOMER_READ"]), false).map(
    (item) => item.path,
  );
  expect(paths).toContain("/customers");
  // 没有 CHANNEL_READ 时不显示招生渠道，避免点进去直接 403。
  expect(paths).not.toContain("/channels");
  expect(paths).not.toContain("/admission-sources");
  expect(paths).toContain("/permissions");
  expect(paths).toContain("/business-numbers");
});

it("租户管理员与品牌写入分别控制品牌入口", () => {
  const viewer = visibleNavigation(permissions([]), false).map(
    (item) => item.path,
  );
  expect(viewer).not.toContain("/settings/branding");
  const admin = visibleNavigation(permissions([]), true).map(
    (item) => item.path,
  );
  expect(admin).toContain("/settings/branding");
});

it("业务菜单按动作显隐，教务与财务在没权限时不再出现", () => {
  const none = visibleNavigation(permissions([]), false).map(
    (item) => item.path,
  );
  for (const path of [
    "/students",
    "/products",
    "/enrollment",
    "/teaching",
    "/timetable",
    "/progress",
    "/approval",
    "/employees",
    "/teachers",
    "/rooms",
    "/finance",
    "/migration",
  ]) {
    expect(none, `${path} 不应在没有动作时显示`).not.toContain(path);
  }
  // 管理入口保留：权限管理用于自查，组织目录用于建第一所学校。
  expect(none).toContain("/permissions");
  expect(none).toContain("/organization");

  const granted = visibleNavigation(
    permissions(["TEACHING_READ", "PERIOD_READ"]),
    false,
  ).map((item) => item.path);
  expect(granted).toContain("/teaching");
  expect(granted).toContain("/timetable");
  expect(granted).toContain("/progress");
  expect(granted).toContain("/finance");
  expect(granted).not.toContain("/students");
});

it("登录落点按能力选择，没有业务权限时去说明页", () => {
  expect(startPath(permissions(["STUDENT_READ"]))).toBe("/students");
  // 只有组织权限（例如刚建完学校的机构管理员）时先去组织目录，不落到学员档案。
  expect(startPath(permissions([]))).toBe("/organization");
  // 租户管理员即使已开通全部动作，没有学校时也先去建校。
  expect(
    startPath({
      ...permissions(["STUDENT_READ"]),
      tenantAdmin: true,
      readableSchoolIds: [],
    }),
  ).toBe("/organization");
  // 有了学校就可以落到学员档案。
  expect(
    startPath({ ...permissions(["STUDENT_READ"]), tenantAdmin: true }),
  ).toBe("/students");
  expect(startPath({ ...permissions([]), canReadOrganizations: false })).toBe(
    "/start",
  );
  expect(startPath(null)).toBe("/start");
});

it("课酬与顾问业绩入口按动作显隐", () => {
  const payroll = visibleNavigation(
    permissions(["PAYROLL_READ", "PAYROLL_MAINTAIN"]),
    false,
  ).map((item) => item.path);
  expect(payroll).toContain("/teaching/payroll");
  expect(payroll).not.toContain("/teaching/my-payroll");
  expect(payroll).not.toContain("/reports/advisor-performance");

  const teacher = visibleNavigation(
    permissions(["TEACHING_SELF_READ"]),
    false,
  ).map((item) => item.path);
  expect(teacher).toContain("/teaching/my-payroll");
  expect(teacher).not.toContain("/teaching/payroll");

  const advisor = visibleNavigation(
    permissions(["ENROLLMENT_READ"]),
    false,
  ).map((item) => item.path);
  expect(advisor).toContain("/reports/advisor-performance");
  expect(advisor).not.toContain("/teaching/payroll");
});

it("教师本人权限可进入教务入口且无法进入全校排课和收入页面", () => {
  const teacher = {
    ...permissions(["TEACHING_SELF_READ"]),
    canReadOrganizations: false,
  };
  const paths = visibleNavigation(teacher, false).map((item) => item.path);
  expect(startPath(teacher)).toBe("/teaching");
  expect(paths).toContain("/teaching");
  expect(paths).not.toContain("/timetable");
  expect(paths).not.toContain("/progress");
  expect(paths).not.toContain("/revenue");
});

it("月度运营报告与销售额报表按 REPORT_READ 显隐", () => {
  const read = visibleNavigation(permissions(["REPORT_READ"]), false).map(
    (item) => item.path,
  );
  expect(read).toContain("/reports/monthly");
  expect(read).toContain("/reports/sales");

  const none = visibleNavigation(permissions([]), false).map(
    (item) => item.path,
  );
  expect(none).not.toContain("/reports/monthly");
  expect(none).not.toContain("/reports/sales");
});

it("月结与成本入口按新动作显隐，不复用其它财务动作", () => {
  const billing = visibleNavigation(
    permissions(["FINANCE_SETTLEMENT_READ"]),
    false,
  ).map((item) => item.path);
  expect(billing).toContain("/finance/month-settlements");
  // 只有维护或重开动作、没有查看动作时也不显示：入口代表能否打开页面。
  const maintainOnly = visibleNavigation(
    permissions(["FINANCE_SETTLEMENT_MAINTAIN", "FINANCE_SETTLEMENT_REOPEN"]),
    false,
  ).map((item) => item.path);
  expect(maintainOnly).not.toContain("/finance/month-settlements");

  const expenses = visibleNavigation(permissions(["EXPENSE_READ"]), false).map(
    (item) => item.path,
  );
  expect(expenses).toContain("/finance/expenses");
  const expenseMaintainOnly = visibleNavigation(
    permissions(["EXPENSE_MAINTAIN"]),
    false,
  ).map((item) => item.path);
  expect(expenseMaintainOnly).not.toContain("/finance/expenses");
});

it("后台 76 项与门户各自唯一匹配，详情只归属登记的页面", () => {
  const groups = navigationTree(TENANT_NAV);
  expect(groups).toHaveLength(9);
  expect(groups.flatMap((g) => g.sections)).toHaveLength(36);
  expect(TENANT_NAV).toHaveLength(76);
  for (const item of [...TENANT_NAV, ...PORTAL_NAV]) {
    expect(findNav(item.path + "/")).toBe(item);
    expect(
      navigationTree([...TENANT_NAV, ...PORTAL_NAV])
        .flatMap((g) => g.sections)
        .filter((s) => s.pages.includes(item)),
    ).toHaveLength(1);
  }
  expect(findNav("/surveys/abc")?.path).toBe("/surveys");
  expect(findNav("/finance/unknown")).toBeUndefined();
});
it("仅资金查看不显示结算工作台，只有客户权限也能登录", () => {
  expect(
    visibleNavigation(permissions(["FUNDS_READ"]), false).some(
      (i) => i.path === "/finance/settlement",
    ),
  ).toBe(false);
  expect(
    startPath({
      ...permissions(["CUSTOMER_READ"]),
      canReadOrganizations: false,
    }),
  ).toBe("/workbench");
  expect(startPath(permissions(["ADVISOR_WORKBENCH_READ"]))).toBe(
    "/advisor-workbench",
  );
});

it("学校范围排除其他校和纯功能授权，切换账号不继承学校", () => {
  const mine = permissions(["FUNDS_READ", "CUSTOMER_READ", "REPORT_READ"]);
  const scoped = permissionsAtSchool(
    mine,
    [
      { action: "FUNDS_READ", schoolIds: ["school"] },
      { action: "CUSTOMER_READ", schoolIds: ["other"] },
      { action: "REPORT_READ", functionalOnly: true, schoolIds: [] },
    ],
    "school",
  );
  expect(scoped.grantedActions).toEqual(["FUNDS_READ"]);
  expect(findNav("/STUDENTS/")?.path).toBe("/students");
  rememberSchool("tenant/account", "school");
  expect(savedSchool("tenant/account")).toBe("school");
  expect(savedSchool("tenant/other")).toBeUndefined();
  rememberSchool("tenant/account");
  expect(savedSchool("tenant/account")).toBeUndefined();
});

it("教务兼顾问优先进入工作台，仍能办理顾问业务", () => {
  const p = permissions([
    "TEACHING_READ",
    "CLASS_PREASSIGN",
    "TEACHING_MAINTAIN",
    "ADVISOR_WORKBENCH_READ",
  ]);
  expect(startPath(p)).toBe("/workbench");
  const paths = workbenchLinks(p).map((i) => i.path);
  expect(paths[0]).toBe("/timetable");
  expect(paths).toContain("/advisor-workbench");
});
it.each([
  [["RECEIPT_REVIEW", "REPORT_READ", "FUNDS_READ"], "/finance/receipt-reviews"],
  [["TEACHING_READ", "REPORT_READ", "ENROLLMENT_READ"], "/reports"],
  [["STUDENT_MAINTAIN", "CUSTOMER_READ", "ENROLLMENT_READ"], "/enrollment"],
  [["CUSTOMER_MAINTAIN", "CUSTOMER_READ", "ENROLLMENT_READ"], "/customers"],
  [["CUSTOMER_MAINTAIN", "CAMPAIGN_MAINTAIN", "CAMPAIGN_READ"], "/campaigns"],
] as [string[], string][])("岗位入口遵循当前学校授权 %j", (actions, first) => {
  const p = permissions(actions);
  const links = workbenchLinks(p);
  expect(links[0]?.path).toBe(first);
  expect(new Set(links.map((i) => i.path)).size).toBe(links.length);
  expect(visibleNavigation(p, false)).toEqual(expect.arrayContaining(links));
});
it("换校后仅保留该校可办理的入口", () => {
  const p = permissionsAtSchool(
    permissions(["RECEIPT_REVIEW", "CUSTOMER_READ"]),
    [
      { action: "RECEIPT_REVIEW", schoolIds: ["other"] },
      { action: "CUSTOMER_READ", schoolIds: ["school"] },
    ],
    "school",
  );
  expect(workbenchLinks(p).map((i) => i.path)).toEqual([
    "/customers",
    "/customers/followup-plans",
    "/customers/statistics",
  ]);
});

it("资金课时对账同时要求资金和财务报表读取权限", () => {
  const hasEntry = (actions: string[]) =>
    visibleNavigation(permissions(actions), false).some(
      (item) => item.path === "/finance/balance-check",
    );
  expect(hasEntry(["FINANCE_REPORT_READ"])).toBe(false);
  expect(hasEntry(["FUNDS_READ"])).toBe(false);
  expect(hasEntry(["FUNDS_READ", "FINANCE_REPORT_READ"])).toBe(true);
});

it("收入和学员消费只在具备关联数据读取权限的学校展示", () => {
  const paths = (...extra: string[]) =>
    visibleNavigation(
      permissions(["FINANCE_REPORT_READ", ...extra]),
      false,
    ).map((item) => item.path);
  expect(paths()).not.toContain("/finance/class-revenue");
  expect(paths()).not.toContain("/finance/school-revenue");
  expect(paths("PERIOD_READ")).toContain("/finance/school-revenue");
  expect(paths("PERIOD_READ")).not.toContain("/finance/class-revenue");
  expect(paths("PERIOD_READ", "TEACHING_READ")).toContain(
    "/finance/class-revenue",
  );
  expect(paths("TEACHING_READ")).not.toContain("/finance/consumption");
  expect(paths("TEACHING_READ", "FUNDS_READ")).toContain(
    "/finance/consumption",
  );
});

it("无权深链接不会把同组菜单指向不可进入的页面", () => {
  const groups = navigationTree(
    visibleNavigation(permissions(["CUSTOMER_READ"]), false),
  );
  expect(
    activeSection(groups, findNav("/customers"))?.pages.map((p) => p.path),
  ).toContain("/customers");
  expect(activeSection(groups, findNav("/customers/import"))).toBeUndefined();
});
it("所有菜单链接只有一个对应分组，问卷填写支持尾斜杠", () => {
  const groups = navigationTree([...TENANT_NAV, ...PORTAL_NAV]);
  for (const item of [...TENANT_NAV, ...PORTAL_NAV].filter((i) => i.enabled)) {
    const sections = groups
      .flatMap((g) => g.sections)
      .filter((s) => s.pages.includes(item));
    expect(sections).toHaveLength(1);
    expect(activeSection(groups, findNav(item.path))).toBe(sections[0]);
  }
  expect(isSurveyResponse("/SURVEYS/abc/")).toBe(true);
  expect(isSurveyResponse("/surveys/")).toBe(false);
  expect(isSurveyResponse("/surveys/abc/details")).toBe(false);
});

it("财务具备报名查看、收款和分配时可打开收费批次，不能新建报名", () => {
  const actions = ["ENROLLMENT_READ", "FUNDS_RECEIPT", "FUNDS_ALLOCATE"];
  const allowed = (list: string[]) =>
    visibleNavigation(permissions(list), false).some(
      (item) => item.path === "/enrollment/class-batches",
    );
  expect(allowed(actions)).toBe(true);
  expect(classBatchMode(actions, "").title).toBe("按班逐条收费");
  expect(classBatchMode([...actions, "ENROLLMENT_MAINTAIN"], "").title).toBe(
    "按班报名",
  );
  expect(
    classBatchMode([...actions, "ENROLLMENT_MAINTAIN"], "?intent=collect")
      .title,
  ).toBe("按班逐条收费");
  expect(classBatchAccess(actions)).toMatchObject({
    create: false,
    collect: true,
  });
  for (const action of actions)
    expect(allowed(actions.filter((item) => item !== action))).toBe(false);
  expect(allowed(["ENROLLMENT_MAINTAIN"])).toBe(true);
  expect(
    classBatchAccess([
      "ENROLLMENT_MAINTAIN",
      "FUNDS_RECEIPT",
      "ENROLLMENT_READ",
    ]).collect,
  ).toBe(false);
});
