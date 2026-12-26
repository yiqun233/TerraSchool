import { classBatchAccess } from "../shared/classBatchAccess";
import type { CurrentPermissions } from "./session";

export const TENANT_GROUPS = [
  "工作台",
  "招生管理",
  "学员管理",
  "报名管理",
  "教务管理",
  "财务管理",
  "统计分析",
  "组织与资源",
  "系统管理",
] as const;
export type NavGroup = (typeof TENANT_GROUPS)[number] | "学员门户";

export interface NavItem {
  path: string;
  label: string;
  group: NavGroup;
  section: string;
  /** 页面尚未实现时仍保留配置，运行时显示“即将开放”，避免死链 */
  enabled: boolean;
  /** 只有具备对应权限才显示；不把“无权限”伪装成“没数据” */
  visible?: (
    permissions: CurrentPermissions | null,
    tenantAdmin: boolean,
  ) => boolean;
  /** 页面说明用于面包屑与浏览器标题 */
  title: string;
}

const admin = (permissions: CurrentPermissions | null) =>
  !!permissions?.canMaintainOrganizations;

/**
 * 菜单显隐只按“功能是否开启”判断，不猜学校范围：
 * 范围为空时页面自己给四态说明，菜单不因此消失。
 */
const granted = (permissions: CurrentPermissions | null, action: string) =>
  !!permissions?.grantedActions?.includes(action);

/**
 * 租户端导航的唯一配置。
 *
 * 新增页面只改这里与路由表；未实现项 enabled=false，壳层渲染为禁用并标“即将开放”。
 * 不与平台端共用配置（两端权限与入口独立）。
 */
export const TENANT_NAV: NavItem[] = [
  {
    path: "/workbench",
    label: "工作台",
    group: "工作台",
    section: "我的工作台",
    enabled: true,
    title: "工作台",
    // 岗位待办按分区各自校验权限：任一业务读权限即可进入，缺权限的分区显示原因。
    visible: (permissions) =>
      granted(permissions, "ENROLLMENT_READ") ||
      granted(permissions, "TEACHING_READ") ||
      granted(permissions, "FUNDS_READ") ||
      granted(permissions, "CUSTOMER_READ"),
  },
  {
    path: "/advisor-workbench",
    label: "学习顾问工作台",
    group: "工作台",
    section: "顾问工作台",
    enabled: true,
    title: "学习顾问工作台",
    // 我的班级/专属学员/待办入口；主管看板另需 ADVISOR_TEAM_READ，缺权限时页面不给团队页签。
    visible: (permissions) =>
      granted(permissions, "ADVISOR_WORKBENCH_READ") ||
      granted(permissions, "ADVISOR_TEAM_READ"),
  },
  {
    path: "/channels",
    label: "招生渠道",
    group: "招生管理",
    section: "渠道与来源",
    enabled: true,
    title: "招生渠道",
    visible: (permissions) => granted(permissions, "CHANNEL_READ"),
  },
  {
    path: "/admission-sources",
    label: "客户来源分类",
    group: "招生管理",
    section: "渠道与来源",
    enabled: true,
    title: "客户来源分类",
    visible: (permissions) => granted(permissions, "CHANNEL_READ"),
  },
  {
    path: "/customers",
    label: "本人客户",
    group: "招生管理",
    section: "客户管理",
    enabled: true,
    title: "本人客户",
    visible: (permissions) => granted(permissions, "CUSTOMER_READ"),
  },
  {
    path: "/customers/import",
    label: "客户导入",
    group: "招生管理",
    section: "客户管理",
    enabled: true,
    title: "客户导入",
    visible: (permissions) => granted(permissions, "CUSTOMER_IMPORT"),
  },
  {
    path: "/customers/requests",
    label: "公转私与共享",
    group: "招生管理",
    section: "客户管理",
    enabled: true,
    title: "公转私与共享申请",
    visible: (permissions) =>
      granted(permissions, "CUSTOMER_TRANSFER_APPLY") ||
      granted(permissions, "CUSTOMER_SHARE_APPLY") ||
      granted(permissions, "CUSTOMER_ACCESS_AUDIT"),
  },
  {
    path: "/customers/statistics",
    label: "转化统计",
    group: "统计分析",
    section: "招生与业绩",
    enabled: true,
    title: "客户转化统计",
    visible: (permissions) => granted(permissions, "CUSTOMER_READ"),
  },
  {
    path: "/deposits",
    label: "定金单",
    group: "报名管理",
    section: "优惠与定金",
    enabled: true,
    title: "定金单与到期提醒",
    visible: (permissions) => granted(permissions, "ENROLLMENT_READ"),
  },
  {
    path: "/customers/followup-plans",
    label: "跟进计划",
    group: "招生管理",
    section: "跟进计划",
    enabled: true,
    title: "跟进计划与到期提醒",
    visible: (permissions) => granted(permissions, "CUSTOMER_READ"),
  },
  {
    path: "/promotions",
    label: "优惠活动",
    group: "报名管理",
    section: "优惠与定金",
    enabled: true,
    title: "优惠活动与优惠券",
    visible: (permissions) => granted(permissions, "PROMOTION_READ"),
  },
  {
    path: "/campaigns",
    label: "市场活动",
    group: "招生管理",
    section: "活动与试听",
    enabled: true,
    title: "市场活动",
    visible: (permissions) => granted(permissions, "CAMPAIGN_READ"),
  },
  {
    path: "/admissions/trials",
    label: "试听预约",
    group: "招生管理",
    section: "活动与试听",
    enabled: true,
    title: "试听预约",
    visible: (permissions) => granted(permissions, "TRIAL_READ"),
  },
  {
    path: "/admissions/trial-requests",
    label: "试听申请",
    group: "招生管理",
    section: "活动与试听",
    enabled: true,
    title: "试听申请审批",
    visible: (permissions) => granted(permissions, "TRIAL_READ"),
  },
  {
    path: "/customers/team-summary",
    label: "团队工作看板",
    group: "招生管理",
    section: "团队看板",
    enabled: true,
    title: "团队工作看板",
    visible: (permissions) => granted(permissions, "TEAM_SUMMARY_READ"),
  },
  {
    path: "/customers/duplicate-exceptions",
    label: "重复录入例外",
    group: "招生管理",
    section: "客户管理",
    enabled: true,
    title: "重复客户例外",
    visible: (permissions) =>
      granted(permissions, "CUSTOMER_DUPLICATE_OVERRIDE"),
  },
  {
    path: "/students",
    label: "学员档案",
    group: "学员管理",
    section: "学员档案",
    enabled: true,
    title: "学员档案",
    visible: (permissions) => granted(permissions, "STUDENT_READ"),
  },
  {
    path: "/students/merge-records",
    label: "合并记录",
    group: "学员管理",
    section: "学员档案",
    enabled: true,
    title: "学员合并记录",
    visible: (permissions) => granted(permissions, "STUDENT_READ"),
  },
  {
    path: "/service-records/interviews",
    label: "访谈记录",
    group: "学员管理",
    section: "学员服务",
    enabled: true,
    title: "学员访谈记录",
    visible: (permissions) => granted(permissions, "SERVICE_INTERVIEW_READ"),
  },
  {
    path: "/service-records/exams",
    label: "考试与成绩",
    group: "学员管理",
    section: "学习情况",
    enabled: true,
    title: "考试与成绩",
    visible: (permissions) => granted(permissions, "EXAM_READ"),
  },
  {
    path: "/service-records/renewals",
    label: "续费意愿",
    group: "学员管理",
    section: "学员服务",
    enabled: true,
    title: "续费意愿",
    visible: (permissions) => granted(permissions, "RENEWAL_INTENT_READ"),
  },
  {
    path: "/products",
    label: "课程与产品",
    group: "组织与资源",
    section: "教学资源",
    enabled: true,
    title: "课程与产品",
    visible: (permissions) => granted(permissions, "PRODUCT_READ"),
  },
  {
    path: "/enrollment",
    label: "报名与收款",
    group: "报名管理",
    section: "报名办理",
    enabled: true,
    title: "报名与收款",
    visible: (permissions) => granted(permissions, "ENROLLMENT_READ"),
  },
  {
    path: "/enrollment/class-batches",
    label: "按班报名",
    group: "报名管理",
    section: "报名办理",
    enabled: true,
    title: "按班报名",
    visible: (permissions) => {
      const access = classBatchAccess(permissions?.grantedActions);
      return access.create || access.collect;
    },
  },
  {
    path: "/enrollment/changes",
    label: "报名变更",
    group: "报名管理",
    section: "报名变更",
    enabled: true,
    title: "报名变更",
    // 更正、退班、延期、自选课报价是四个独立动作，具备任一即可进入；缺权限的操作由服务端 403 兜底。
    visible: (permissions) =>
      granted(permissions, "ENROLLMENT_CORRECT") ||
      granted(permissions, "ENROLLMENT_WITHDRAW") ||
      granted(permissions, "ENROLLMENT_DEFER") ||
      granted(permissions, "ENROLLMENT_CUSTOM_QUOTE") ||
      granted(permissions, "ENROLLMENT_SUSPEND"),
  },
  {
    path: "/enrollment/insights",
    label: "报名明细与轨迹",
    group: "报名管理",
    section: "报名变更",
    enabled: true,
    title: "报名明细与轨迹",
    visible: (permissions) => granted(permissions, "ENROLLMENT_READ"),
  },
  {
    path: "/enrollment/contracts",
    label: "合同档案",
    group: "报名管理",
    section: "合同档案",
    enabled: true,
    title: "合同档案与预合同",
    visible: (permissions) => granted(permissions, "CONTRACT_ARCHIVE_READ"),
  },
  {
    path: "/teaching",
    label: "教务与考勤",
    group: "教务管理",
    section: "班级与考勤",
    enabled: true,
    title: "教务与考勤",
    visible: (permissions) =>
      granted(permissions, "TEACHING_READ") ||
      granted(permissions, "TEACHING_SELF_READ"),
  },
  {
    path: "/teaching/lesson-reminders",
    label: "上课提醒",
    group: "教务管理",
    section: "班级与考勤",
    enabled: true,
    title: "逐人上课提醒",
    visible: (permissions) => granted(permissions, "LESSON_REMINDER_MAINTAIN"),
  },
  {
    path: "/timetable",
    label: "排课",
    group: "教务管理",
    section: "排课与场地",
    enabled: true,
    title: "排课",
    visible: (permissions) => granted(permissions, "TEACHING_READ"),
  },
  {
    path: "/progress",
    label: "学员进度",
    group: "学员管理",
    section: "学习情况",
    enabled: true,
    title: "学员进度",
    visible: (permissions) => granted(permissions, "TEACHING_READ"),
  },
  {
    path: "/teaching/reports",
    label: "教师报表",
    group: "统计分析",
    section: "教学分析",
    enabled: true,
    title: "教师报表",
    visible: (permissions) => granted(permissions, "TEACHER_REPORT_READ"),
  },
  {
    path: "/teaching/payroll",
    label: "教师课酬",
    group: "财务管理",
    section: "教师课酬",
    enabled: true,
    title: "教师课酬",
    visible: (permissions) => granted(permissions, "PAYROLL_READ"),
  },
  {
    path: "/teaching/my-payroll",
    label: "我的课酬",
    group: "工作台",
    section: "我的课酬",
    enabled: true,
    title: "我的课酬",
    visible: (permissions) => granted(permissions, "TEACHING_SELF_READ"),
  },
  {
    path: "/teaching/unassigned",
    label: "未进班监控",
    group: "教务管理",
    section: "班级与考勤",
    enabled: true,
    title: "未进班监控",
    visible: (permissions) =>
      granted(permissions, "TEACHING_READ") &&
      granted(permissions, "ENROLLMENT_READ"),
  },
  {
    path: "/free-slots",
    label: "空闲查询",
    group: "教务管理",
    section: "排课与场地",
    enabled: true,
    title: "空闲查询",
    visible: (permissions) => granted(permissions, "TEACHING_READ"),
  },
  {
    path: "/conflicts",
    label: "冲突中心",
    group: "教务管理",
    section: "排课与场地",
    enabled: true,
    title: "冲突中心",
    visible: (permissions) => granted(permissions, "TEACHING_READ"),
  },
  {
    path: "/teaching/room-bookings",
    label: "教室预订",
    group: "教务管理",
    section: "排课与场地",
    enabled: true,
    title: "教室预订",
    visible: (permissions) => granted(permissions, "ROOM_BOOKING_READ"),
  },
  {
    path: "/revenue",
    label: "收入下钻",
    group: "统计分析",
    section: "收入分析",
    enabled: true,
    title: "收入下钻",
    visible: (permissions) => granted(permissions, "TEACHING_READ"),
  },
  {
    path: "/performance",
    label: "销售业绩",
    group: "统计分析",
    section: "招生与业绩",
    enabled: true,
    title: "销售业绩",
    visible: (permissions) => granted(permissions, "ENROLLMENT_READ"),
  },
  {
    path: "/approval",
    label: "审批",
    group: "工作台",
    section: "审批中心",
    enabled: true,
    title: "审批",
    visible: (permissions) => granted(permissions, "APPROVAL_READ"),
  },
  {
    path: "/organization",
    label: "组织目录",
    group: "组织与资源",
    section: "组织与人员",
    enabled: true,
    title: "组织目录",
    visible: (permissions) => !!permissions?.canReadOrganizations,
  },
  {
    path: "/employees",
    label: "员工管理",
    group: "组织与资源",
    section: "组织与人员",
    enabled: true,
    title: "员工",
    visible: (permissions) => granted(permissions, "EMPLOYEE_READ"),
  },
  {
    path: "/teachers",
    label: "教师管理",
    group: "组织与资源",
    section: "组织与人员",
    enabled: true,
    title: "教师",
    visible: (permissions) => granted(permissions, "TEACHER_READ"),
  },
  {
    path: "/rooms",
    label: "教室管理",
    group: "组织与资源",
    section: "教学资源",
    enabled: true,
    title: "教室",
    visible: (permissions) => granted(permissions, "ROOM_READ"),
  },
  {
    path: "/documents",
    label: "共享文档库",
    group: "组织与资源",
    section: "共享文档",
    enabled: true,
    title: "共享文档库",
    visible: (permissions) => granted(permissions, "DOCUMENT_READ"),
  },
  {
    path: "/dictionaries",
    label: "统一字典",
    group: "系统管理",
    section: "业务设置",
    enabled: true,
    title: "统一字典",
    visible: (permissions) => admin(permissions),
  },
  {
    path: "/business-numbers",
    label: "业务编号规则",
    group: "系统管理",
    section: "业务设置",
    enabled: true,
    title: "业务编号规则",
    visible: (permissions) => admin(permissions),
  },
  {
    path: "/finance",
    label: "财务期间",
    group: "财务管理",
    section: "结算管理",
    enabled: true,
    title: "财务期间",
    visible: (permissions) => granted(permissions, "PERIOD_READ"),
  },
  {
    path: "/finance/invoices",
    label: "发票登记",
    group: "财务管理",
    section: "收款管理",
    enabled: true,
    title: "发票登记",
    visible: (permissions) => granted(permissions, "INVOICE_READ"),
  },
  {
    path: "/finance/receipt-reviews",
    label: "收款审核台",
    group: "财务管理",
    section: "收款管理",
    enabled: true,
    title: "收款审核台",
    visible: (permissions) => granted(permissions, "RECEIPT_REVIEW"),
  },
  {
    path: "/finance/collection-summary",
    label: "收款汇总",
    group: "财务管理",
    section: "收款管理",
    enabled: true,
    title: "收款汇总",
    visible: (permissions) => granted(permissions, "FUNDS_READ"),
  },
  {
    path: "/finance/class-revenue",
    label: "班级收入",
    group: "统计分析",
    section: "收入分析",
    enabled: true,
    title: "班级收入",
    visible: (permissions) =>
      granted(permissions, "PERIOD_READ") &&
      granted(permissions, "TEACHING_READ") &&
      granted(permissions, "FINANCE_REPORT_READ"),
  },
  {
    path: "/finance/school-revenue",
    label: "学校收入",
    group: "统计分析",
    section: "收入分析",
    enabled: true,
    title: "学校收入",
    visible: (permissions) =>
      granted(permissions, "PERIOD_READ") &&
      granted(permissions, "FINANCE_REPORT_READ"),
  },
  {
    path: "/finance/consumption",
    label: "学员消费",
    group: "统计分析",
    section: "教学分析",
    enabled: true,
    title: "学员消费",
    visible: (permissions) =>
      granted(permissions, "FUNDS_READ") &&
      granted(permissions, "TEACHING_READ") &&
      granted(permissions, "FINANCE_REPORT_READ"),
  },
  {
    path: "/finance/balance-check",
    label: "资金课时对账",
    group: "财务管理",
    section: "资金对账",
    enabled: true,
    title: "资金课时对账",
    visible: (permissions) =>
      granted(permissions, "FUNDS_READ") &&
      granted(permissions, "FINANCE_REPORT_READ"),
  },
  {
    path: "/finance/settlement-preview",
    label: "结算试算与团培",
    group: "财务管理",
    section: "结算管理",
    enabled: true,
    title: "结算试算与团培",
    visible: (permissions) => granted(permissions, "ENROLLMENT_READ"),
  },
  {
    path: "/finance/settlement",
    label: "结算工作台",
    group: "财务管理",
    section: "结算管理",
    enabled: true,
    title: "结算工作台",
    visible: (permissions) =>
      granted(permissions, "SERVICE_FEE_REVIEW") ||
      granted(permissions, "EXTRA_CONSUMPTION_MAINTAIN") ||
      granted(permissions, "DIFFERENCE_REVIEW"),
  },
  {
    path: "/finance/month-settlements",
    label: "月结与预结算",
    group: "财务管理",
    section: "结算管理",
    enabled: true,
    title: "月结与预结算",
    visible: (permissions) => granted(permissions, "FINANCE_SETTLEMENT_READ"),
  },
  {
    path: "/finance/expenses",
    label: "成本与支出",
    group: "财务管理",
    section: "成本与支出",
    enabled: true,
    title: "成本与支出",
    visible: (permissions) => granted(permissions, "EXPENSE_READ"),
  },
  {
    path: "/reports",
    label: "统计报表",
    group: "统计分析",
    section: "经营分析",
    enabled: true,
    title: "统计报表",
    visible: (permissions) => granted(permissions, "REPORT_READ"),
  },
  {
    path: "/reports/monthly",
    label: "月度运营报告",
    group: "统计分析",
    section: "经营分析",
    enabled: true,
    title: "月度运营报告",
    visible: (permissions) => granted(permissions, "REPORT_READ"),
  },
  {
    path: "/reports/sales",
    label: "销售额与业务构成",
    group: "统计分析",
    section: "经营分析",
    enabled: true,
    title: "销售额与业务构成",
    visible: (permissions) => granted(permissions, "REPORT_READ"),
  },
  {
    path: "/reports/advisor-performance",
    label: "顾问业绩对账",
    group: "统计分析",
    section: "招生与业绩",
    enabled: true,
    title: "顾问业绩对账",
    visible: (permissions) =>
      granted(permissions, "REPORT_READ") ||
      granted(permissions, "ENROLLMENT_READ"),
  },
  {
    path: "/permissions",
    label: "权限管理",
    group: "系统管理",
    section: "账号与权限",
    enabled: true,
    title: "权限管理",
  },
  {
    path: "/settings/branding",
    label: "品牌与外观",
    group: "系统管理",
    section: "界面与导出",
    enabled: true,
    title: "品牌与外观",
    visible: (permissions, tenantAdmin) =>
      tenantAdmin || !!permissions?.canWriteBranding,
  },
  {
    path: "/settings/bank-accounts",
    label: "学校银行账号",
    group: "系统管理",
    section: "业务设置",
    enabled: true,
    title: "学校银行账号",
    visible: (permissions) => granted(permissions, "BANK_ACCOUNT_READ"),
  },
  {
    path: "/settings/notification-templates",
    label: "消息模板与接收人",
    group: "系统管理",
    section: "审批与消息",
    enabled: true,
    title: "消息模板与接收人",
    visible: (permissions) =>
      granted(permissions, "NOTIFICATION_TEMPLATE_READ") ||
      granted(permissions, "NOTIFICATION_TEMPLATE_MANAGE"),
  },
  {
    path: "/settings/approval-config",
    label: "审批类型与节点",
    group: "系统管理",
    section: "审批与消息",
    enabled: true,
    title: "审批类型与节点",
    visible: (permissions) =>
      granted(permissions, "APPROVAL_CONFIG_READ") ||
      granted(permissions, "APPROVAL_CONFIG_REVIEW") ||
      granted(permissions, "APPROVAL_CONFIG_PUBLISH") ||
      granted(permissions, "APPROVAL_CONFIG_MANAGE"),
  },
  {
    path: "/surveys",
    label: "问卷模板",
    group: "系统管理",
    section: "业务设置",
    enabled: true,
    title: "问卷模板",
    visible: (permissions) => granted(permissions, "SURVEY_READ"),
  },
  {
    path: "/settings/display-options",
    label: "界面与业务选项",
    group: "系统管理",
    section: "界面与导出",
    enabled: true,
    title: "界面与业务选项",
    visible: (permissions) => granted(permissions, "SETTING_READ"),
  },
  {
    path: "/settings/export-columns",
    label: "导出列配置",
    group: "系统管理",
    section: "界面与导出",
    enabled: true,
    title: "导出列配置",
    visible: (permissions) => granted(permissions, "EXPORT_COLUMN_MAINTAIN"),
  },
  {
    path: "/audit/login-events",
    label: "登录日志",
    group: "系统管理",
    section: "审计日志",
    enabled: true,
    title: "登录日志",
    visible: (permissions) => granted(permissions, "AUDIT_READ"),
  },
  {
    path: "/audit/external-writebacks",
    label: "外部回写日志",
    group: "系统管理",
    section: "审计日志",
    enabled: true,
    title: "外部回写日志",
    visible: (permissions) => granted(permissions, "AUDIT_READ"),
  },
  {
    path: "/audit",
    label: "审计中心",
    group: "系统管理",
    section: "审计日志",
    enabled: true,
    title: "审计中心",
    visible: (permissions) => granted(permissions, "AUDIT_READ"),
  },
  {
    path: "/migration",
    label: "数据迁移",
    group: "系统管理",
    section: "数据迁移",
    enabled: true,
    title: "数据迁移",
    visible: (permissions) => granted(permissions, "MIGRATION_MANAGE"),
  },
];

/**
 * 门户账号（学员、家长）的导航：只有两块只读入口。
 *
 * <p>这不是“藏起后台菜单”的临时做法——门户账号本就没有任何后台动作授权，
 * 单独一张表才能保证以后新增的后台页面不会意外出现在家长眼前。
 */
export const PORTAL_NAV: NavItem[] = [
  {
    path: "/portal/timetable",
    label: "我的课表",
    group: "学员门户",
    section: "我的课表",
    enabled: true,
    title: "我的课表",
  },
  {
    path: "/portal/notifications",
    label: "我的消息",
    group: "学员门户",
    section: "我的消息",
    enabled: true,
    title: "我的消息",
  },
];

/** 学员与家长共用同一套门户页面，仅数据范围不同。 */
export function isPortalAccount(accountKind?: string) {
  return accountKind === "STUDENT" || accountKind === "GUARDIAN";
}

export function isSurveyResponse(pathname: string) {
  return /^\/surveys\/[^/]+\/*$/i.test(pathname);
}

export function findNav(pathname: string): NavItem | undefined {
  const path = pathname.toLowerCase().replace(/\/+$/, "");
  const target = isSurveyResponse(path) ? "/surveys" : path;
  return [...TENANT_NAV, ...PORTAL_NAV].find((item) => item.path === target);
}

export function navigationTree(items: NavItem[]) {
  return [...TENANT_GROUPS, "学员门户"].flatMap((group) => {
    const sections = new Map<string, NavItem[]>();
    for (const item of items)
      if (item.group === group && item.enabled) {
        const pages = sections.get(item.section) ?? [];
        pages.push(item);
        sections.set(item.section, pages);
      }
    return sections.size
      ? [
          {
            group,
            sections: [...sections].map(([name, pages]) => ({ name, pages })),
          },
        ]
      : [];
  });
}

// 仅已授权的实际菜单项可以成为侧栏链接的目标。同组不可见的深链接不能覆盖入口。
export function activeSection(
  groups: ReturnType<typeof navigationTree>,
  current?: NavItem,
) {
  if (!current) return undefined;
  return groups
    .find((group) => group.group === current.group)
    ?.sections.find((section) => section.pages.includes(current));
}

export function visibleNavigation(
  permissions: CurrentPermissions | null,
  tenantAdmin: boolean,
  accountKind?: string,
) {
  // 门户账号只看门户：后台页面即使将来漏配 visible，也不会混进他们的侧栏。
  if (isPortalAccount(accountKind)) return PORTAL_NAV;
  return TENANT_NAV.filter(
    (item) => !item.visible || item.visible(permissions, tenantAdmin),
  );
}

function managesClasses(p: CurrentPermissions) {
  return granted(p, "TEACHING_MAINTAIN") && granted(p, "CLASS_PREASSIGN");
}

// 仅改变入口顺序，页面可用性始终取自当前学校的菜单。
export function workbenchLinks(p: CurrentPermissions | null) {
  if (!p) return [];
  const menu = visibleNavigation(p, p.tenantAdmin ?? false).filter(
    (item) => item.enabled,
  );
  const finance = [
    "/finance/receipt-reviews",
    "/finance/balance-check",
    "/finance/month-settlements",
    "/finance/expenses",
  ];
  const teaching = [
    "/timetable",
    "/teaching",
    "/teaching/unassigned",
    "/advisor-workbench",
  ];
  const overview = [
    "/reports",
    "/reports/monthly",
    "/approval",
    "/customers/team-summary",
  ];
  const desk = ["/enrollment", "/students", "/customers"];
  const admissions = [
    "/customers",
    "/customers/followup-plans",
    "/admissions/trials",
    "/enrollment",
  ];
  const marketing = [
    "/campaigns",
    "/channels",
    "/customers/statistics",
    "/customers",
  ];
  const priority = p.tenantAdmin
    ? ["/organization", "/permissions", "/approval", "/reports"]
    : granted(p, "RECEIPT_REVIEW")
      ? finance
      : managesClasses(p)
        ? teaching
        : granted(p, "STUDENT_MAINTAIN")
          ? desk
          : granted(p, "CAMPAIGN_MAINTAIN")
            ? marketing
            : granted(p, "CUSTOMER_MAINTAIN")
              ? admissions
              : granted(p, "REPORT_READ")
                ? overview
                : [];
  const paths = [
    ...new Set([
      ...priority,
      ...desk,
      ...admissions,
      ...teaching,
      ...finance,
      ...overview,
      ...marketing,
    ]),
  ];
  return paths.flatMap((path) => menu.filter((item) => item.path === path));
}

/**
 * 登录后的默认落点。
 *
 * <p>只按“这个账号真能打开哪个页面”判断，不拿学校范围当业务能力的替身：有学校范围
 * 只说明能看组织，并不代表能看学员档案。曾经按可读学校非空就落到学员档案，导致刚建完
 * 学校的机构管理员一登录就吃 403（2026-11-10 反馈）。
 *
 * <p>租户管理员还没有学校时仍先落到组织目录：全体动作虽然已开通，但业务页此时没有
 * 任何数据范围，直接进去只会看到空列表，先建校才是下一步。
 */
export function startPath(
  permissions: CurrentPermissions | null,
  accountKind?: string,
): string {
  // 学员/家长没有后台权限，落到后台只会吃 403；他们的首页就是课表。
  if (isPortalAccount(accountKind)) return "/portal/timetable";
  if (
    permissions?.tenantAdmin &&
    (permissions.readableSchoolIds?.length ?? 0) === 0
  )
    return "/organization";
  if (!permissions) return "/start";
  const available = visibleNavigation(
    permissions,
    !!permissions.tenantAdmin,
    accountKind,
  );
  if (
    (permissions.tenantAdmin || managesClasses(permissions)) &&
    available.some((item) => item.path === "/workbench")
  )
    return "/workbench";
  for (const path of ["/advisor-workbench", "/workbench", "/students"]) {
    if (available.some((item) => item.path === path)) return path;
  }
  if (granted(permissions, "TEACHING_SELF_READ")) return "/teaching";
  const business = available.find(
    (item) =>
      item.path !== "/permissions" &&
      item.group !== "系统管理" &&
      item.group !== "组织与资源",
  );
  if (business) return business.path;
  if (permissions.canReadOrganizations) return "/organization";
  if (permissions.grantedActions?.length)
    return (
      available.find((item) => item.path !== "/permissions")?.path ??
      "/permissions"
    );
  return "/start";
}
