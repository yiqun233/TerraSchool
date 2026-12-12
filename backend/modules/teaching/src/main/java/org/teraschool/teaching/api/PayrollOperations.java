package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 教师课酬（H10-01）：维护计酬规则、按月生成课酬单并确认，教师本人按账号查看本人课酬。
 *
 * <p>规则按作用域分层：教师 + 班型 &gt; 教师 &gt; 班型 &gt; 全校默认，同一作用域取生效日期最新的版本。
 * 课次按实际授课教师（{@code coalesce(actual_teacher_id, teacher_id)}）计酬，状态取 CONFIRMED/CLOSED；
 * 教学活动优先取登记的 {@code pay_amount}，为 0 时回落到规则的每课时活动费率。没有命中规则不阻断生成，金额记 0 并标 NO_RULE。
 *
 * <p>查阅需要 {@code PAYROLL_READ}，规则维护、生成与确认需要 {@code PAYROLL_MAINTAIN}；教师本人查询走
 * {@code TEACHING_SELF_READ}，按登录账号绑定的教师过滤，未绑定返回 403。
 */
public interface PayrollOperations {
  /** 一条计酬规则；teacherId 为空表示不限教师，classModelCode 为空表示不限班型。费率按两位小数字符串返回。 */
  record PayRuleView(
      UUID id,
      UUID schoolId,
      String schoolName,
      UUID teacherId,
      String teacherName,
      String classModelCode,
      String lessonRate,
      String activityRate,
      String effectiveFrom,
      UUID createdBy,
      String createdByLogin,
      String createdAt,
      long version) {}

  /** 新增或修改规则；新增要求 requestId，修改要求 expectedVersion 且不得改学校。 */
  record SavePayRule(
      UUID schoolId,
      UUID teacherId,
      String classModelCode,
      String lessonRate,
      String activityRate,
      String effectiveFrom,
      UUID requestId,
      Long expectedVersion) {}

  /** 一条课酬明细；amountStatus 取 OK 或 NO_RULE。 */
  record PayrollItemView(
      UUID id,
      UUID teacherId,
      String teacherName,
      String sourceType,
      UUID sourceId,
      String occurredOn,
      String hours,
      String rate,
      String amount,
      String amountStatus,
      String status) {}

  /** 一张月度课酬单；period 为 YYYY-MM，合计与未命中规则条数在生成时固化。 */
  record PayrollRunView(
      UUID id,
      UUID schoolId,
      String schoolName,
      String period,
      String status,
      String generatedBy,
      String generatedAt,
      String confirmedBy,
      String confirmedAt,
      String totalAmount,
      int itemCount,
      int noRuleCount,
      List<PayrollItemView> items,
      long version) {}

  /** 教师本人的月度课酬视图；没有课酬单时 status 为 MISSING。 */
  record MyPayrollView(
      String period,
      UUID teacherId,
      String teacherName,
      String status,
      String totalAmount,
      String confirmedAmount,
      List<PayrollItemView> items) {}

  List<PayRuleView> payRules(UUID schoolId, UUID teacherId);

  PayRuleView createPayRule(SavePayRule command);

  PayRuleView updatePayRule(UUID id, SavePayRule command);

  /** 按 period 生成课酬单：同一请求号重放返回首次结果，已确认的课酬单不能重新生成。 */
  PayrollRunView generate(UUID schoolId, String period, UUID requestId);

  List<PayrollRunView> payrolls(UUID schoolId, String period);

  PayrollRunView confirm(UUID id);

  MyPayrollView myPayroll(String period);
}
