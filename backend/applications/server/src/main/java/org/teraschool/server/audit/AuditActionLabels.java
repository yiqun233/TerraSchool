package org.teraschool.server.audit;

import java.util.Map;

/** 审计动作码与业务域的中文标签；未登记的动作直接回退为动作码，避免查询结果出现空白。 */
final class AuditActionLabels {
  private AuditActionLabels() {}

  private static final Map<String, String> DOMAINS =
      Map.ofEntries(
          Map.entry("CUSTOMER", "客户"),
          Map.entry("STUDENT", "学员"),
          Map.entry("TEACHING", "教务"),
          Map.entry("ENROLLMENT", "报名"),
          Map.entry("FUNDS", "资金"),
          Map.entry("PERIOD", "财务期间"),
          Map.entry("APPROVAL", "审批"),
          Map.entry("ORGANIZATION", "组织"),
          Map.entry("AUTHORIZATION", "授权"),
          Map.entry("ACCOUNT", "账号"),
          Map.entry("DOCUMENT", "文档"),
          Map.entry("SURVEY", "问卷"),
          Map.entry("TRIAL", "试听"));

  private static final Map<String, String> LABELS =
      Map.ofEntries(
          // 客户域
          Map.entry("CREATED", "新建客户"),
          Map.entry("PROFILE_UPDATED", "更新客户资料"),
          Map.entry("CUSTOMER_UPDATED", "更新客户"),
          Map.entry("PHONE_VIEWED", "查看完整电话"),
          Map.entry("DUPLICATE_DETECTED", "录入判重"),
          Map.entry("DUPLICATE_OVERRIDE", "重复录入例外"),
          Map.entry("DUPLICATE_CONFIRMED", "确认重复客户"),
          Map.entry("CANCELLED", "取消录入"),
          Map.entry("FOLLOWUP_ADDED", "新增跟进"),
          Map.entry("FOLLOWUP_VIEWED", "查看跟进记录"),
          Map.entry("OWNER_ASSIGNED", "转派负责人"),
          Map.entry("BATCH_OWNER_ASSIGNED", "批量转派负责人"),
          Map.entry("POOL_RELEASED", "转入公海"),
          Map.entry("POOL_CLAIM_REQUESTED", "申请认领公海客户"),
          Map.entry("POOL_CLAIMED", "公海认领"),
          Map.entry("POOL_CLAIM_APPROVED", "公海认领通过"),
          Map.entry("POOL_CLAIM_REJECTED", "公海认领驳回"),
          Map.entry("CLAIM_POLICY_UPDATED", "更新认领规则"),
          Map.entry("RECYCLE_POLICY_UPDATED", "更新回收规则"),
          Map.entry("CONSULT_POLICY_UPDATED", "更新有效咨询规则"),
          Map.entry("CONVERSION_POLICY_UPDATED", "更新转化规则"),
          Map.entry("AUTO_RECYCLED", "自动回收"),
          Map.entry("MERGED", "合并客户"),
          Map.entry("SOURCE_REASSIGNED", "变更客户来源"),
          Map.entry("IMPORTED", "导入客户"),
          Map.entry("STATISTICS_EXPORTED", "导出客户统计"),
          Map.entry("TEAM_SUMMARY_EXPORTED", "导出团队汇总"),
          Map.entry("ACCESS_REQUESTED", "申请查看客户"),
          Map.entry("ACCESS_APPROVED", "查看申请通过"),
          Map.entry("ACCESS_REJECTED", "查看申请驳回"),
          Map.entry("SHARED", "共享客户"),
          Map.entry("CLAIMED", "认领客户"),
          // 学员域
          Map.entry("STUDENT_CREATED", "新建学员"),
          Map.entry("STUDENT_UPDATED", "更新学员档案"),
          Map.entry("STUDENT_SENSITIVE_READ", "查看敏感信息"),
          Map.entry("STUDENT_EXPORTED", "导出学员"),
          Map.entry("STUDENT_STATUS_CHANGED", "变更学员状态"),
          Map.entry("STUDENT_MERGED", "合并学员"),
          // 教务域
          Map.entry("LESSON_CREATED", "创建课次"),
          Map.entry("LESSON_PUBLISHED", "发布课次"),
          Map.entry("LESSON_RESCHEDULED", "调整课次时间"),
          Map.entry("LESSON_SWAPPED", "互换课次"),
          Map.entry("SWAP_SCHEME_EXECUTED", "链式调课"),
          Map.entry("LESSONS_REASSIGNED", "批量改派教师"),
          Map.entry("TEACHER_REASSIGNED", "改派教师"),
          Map.entry("LESSON_RESOURCES_ASSIGNED", "调整上课资源"),
          Map.entry("LESSON_NOTE_UPDATED", "更新课次备注"),
          Map.entry("LESSON_DELETED", "删除课次"),
          Map.entry("LESSON_CLOSED", "关闭课次"),
          Map.entry("LESSON_MAKEUP_CREATED", "创建补课"),
          Map.entry("LESSON_MAKEUP_PUBLISHED", "发布补课"),
          Map.entry("ATTENDANCE_CONFIRMED", "确认上课"),
          Map.entry("ATTENDANCE_SAVED", "登记考勤"),
          Map.entry("CORRECTION", "课时更正"),
          Map.entry("CLASS_CREATED", "创建班级"),
          Map.entry("CLASS_REVIEWED", "审核班级"),
          Map.entry("CLASS_MEMBER_ADDED", "学员进班"),
          Map.entry("CLASS_CLOSED", "班级结课"),
          Map.entry("CLASS_CANCELED", "取消班级"),
          Map.entry("CLASS_COPIED", "复制班级"),
          Map.entry("CLASS_REOPENED", "恢复班级"),
          Map.entry("CLASS_SETTINGS_UPDATED", "更新班级设置"),
          Map.entry("CLASS_CURRICULUM_UPDATED", "调整班级课程"),
          Map.entry("CLASS_TEACHER_CANDIDATES_UPDATED", "更新班级教师候选"),
          Map.entry("CLASS_PLAN_EXTENDED", "延长班级计划"),
          Map.entry("ENROLLMENT_CLASS_TRANSFERRED", "学员转班"),
          Map.entry("ENROLLMENT_CLASS_WITHDRAWN", "学员退班"),
          Map.entry("OPENING_CONSUMPTION_POSTED", "结转课时"),
          Map.entry("LESSONS_EXPORTED", "导出课表"),
          Map.entry("ATTENDANCE_EXPORTED", "导出考勤"),
          // 报名与资金域
          Map.entry("ENROLLMENT_CREATED", "新建报名"),
          Map.entry("ENROLLMENT_APPROVED", "报名审核通过"),
          Map.entry("ENROLLMENT_UNAPPROVED", "撤销报名审核"),
          Map.entry("ENROLLMENT_CANCELLED", "取消报名"),
          Map.entry("ENROLLMENTS_EXPORTED", "导出报名"),
          Map.entry("RECEIPT_CONFIRMED", "收款确认"),
          Map.entry("RECEIPT_VOIDED", "收款作废"),
          Map.entry("ALLOCATION_CREATED", "创建分配"),
          Map.entry("ALLOCATION_RELEASED", "释放分配"),
          Map.entry("RECEIPTS_EXPORTED", "导出收款"),
          Map.entry("PERIOD_LOCKED", "锁定月结"),
          Map.entry("PERIOD_UNLOCKED", "解锁月结"),
          // 审批域
          Map.entry("REQUESTED", "提交审批"),
          Map.entry("APPROVED", "审批通过"),
          Map.entry("REJECTED", "审批驳回"),
          Map.entry("CONSUMED", "占用审批额度"),
          Map.entry("POLICY_UPDATED", "更新审批策略"),
          // 组织、授权与账号域
          Map.entry("ORGANIZATION_CREATE", "新建组织"),
          Map.entry("ORGANIZATION_RENAME", "组织改名"),
          Map.entry("AUTHORIZATION_CHANGED", "授权变更"),
          Map.entry("ROLE_TEMPLATE_UPDATED", "更新角色模板"),
          Map.entry("ACCOUNT_CREATED", "新建账号"),
          Map.entry("ACCOUNT_ENABLED", "启用账号"),
          Map.entry("ACCOUNT_DISABLED", "停用账号"),
          Map.entry("ACCOUNT_PASSWORD_RESET", "重置密码"),
          Map.entry("ACCOUNT_UNLOCKED", "解锁账号"),
          // 文档、问卷与试听域
          Map.entry("DOCUMENT_CREATED", "新建文档"),
          Map.entry("DOCUMENT_UPDATED", "更新文档"),
          Map.entry("DOCUMENT_VERSION_UPLOADED", "上传文档版本"),
          Map.entry("DOCUMENT_PUBLISHED", "发布文档"),
          Map.entry("DOCUMENT_ARCHIVED", "归档文档"),
          Map.entry("DOCUMENT_DOWNLOADED", "下载文档"),
          Map.entry("SURVEY_CREATED", "新建问卷"),
          Map.entry("SURVEY_UPDATED", "更新问卷"),
          Map.entry("SURVEY_PUBLISHED", "发布问卷"),
          Map.entry("SURVEY_CLOSED", "关闭问卷"),
          Map.entry("SURVEY_ARCHIVED", "归档问卷"),
          Map.entry("SURVEY_RESPONSE_SUBMITTED", "提交答卷"),
          Map.entry("SURVEY_RESPONSE_EXPORTED", "导出答卷"),
          Map.entry("COURSE_CREATED", "新建试听课程"),
          Map.entry("COURSE_UPDATED", "更新试听课程"),
          Map.entry("BOOKED", "预约试听"),
          Map.entry("ATTENDED", "试听到场"),
          Map.entry("NO_SHOW", "试听未到"),
          Map.entry("CANCELED", "取消试听"),
          Map.entry("CONVERTED", "试听转化"),
          // 审计中心自身
          Map.entry("AUDIT_EXPORTED", "导出审计数据"));

  static String domainLabel(String domain) {
    if (domain == null) return "";
    return DOMAINS.getOrDefault(domain, domain);
  }

  static String label(String action) {
    if (action == null || action.isBlank()) return "";
    var label = LABELS.get(action);
    if (label != null) return label;
    if (action.endsWith("_EXPORTED")) return "导出数据";
    if (action.endsWith("_CREATED")) return "新建记录";
    if (action.endsWith("_UPDATED")) return "更新记录";
    if (action.endsWith("_DELETED")) return "删除记录";
    return action;
  }
}
