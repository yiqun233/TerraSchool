package org.teraschool.teaching.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * 教师休假审批与活动酬劳（F16-01/F16-02）。
 *
 * <p>休假申请先落 PENDING，教务审批通过时按天写入 {@code teaching.resource_block} 形成排课占用，
 * 撤销休假时逐条软撤销占用；额度按教师+年度+类型维护，供审批时校验余额。活动与非教务课时登记时 同样形成占用，并按小时或固定额计算酬劳与有效课时。所有写入按“请求号 +
 * 完整指纹”保证原样重试幂等。
 */
public interface TeacherLeaveOperations {
  /** 一条休假申请；时间为空表示整日，occupancyBlockIds 是审批时生成的排课占用编号。 */
  record TeacherLeaveView(
      UUID id,
      UUID schoolId,
      UUID teacherId,
      String teacherName,
      String leaveType,
      String startsOn,
      String endsOn,
      String startsAt,
      String endsAt,
      String reason,
      String status,
      String decidedBy,
      String decidedAt,
      String decisionNote,
      List<UUID> occupancyBlockIds,
      String createdAt,
      long version) {}

  /** 登记休假申请；同一天可带起止时间表示半天假，跨天休假必须整日。 */
  record CreateTeacherLeave(
      UUID schoolId,
      UUID teacherId,
      String leaveType,
      String startsOn,
      String endsOn,
      String startsAt,
      String endsAt,
      String reason,
      UUID requestId) {}

  /** 审批命令：decision 取 APPROVED、REJECTED 或 CANCELLED。 */
  record DecideTeacherLeave(String decision, String note, UUID requestId) {}

  /** 一类假的年度用量：额度、已批准天数、待审批天数与结余。 */
  record LeaveBalanceRow(
      String leaveType,
      boolean quotaMaintained,
      BigDecimal allottedDays,
      BigDecimal approvedDays,
      BigDecimal pendingDays,
      BigDecimal remainingDays) {}

  /** 某教师在指定年度的休假余额；未维护额度的类型 quotaMaintained=false，结余为空。 */
  record LeaveBalanceView(
      UUID teacherId, String teacherName, int leaveYear, List<LeaveBalanceRow> rows) {}

  /** 设置年度额度：同一教师+年度+类型唯一，重复设置按请求号幂等。 */
  record SetLeaveEntitlement(
      UUID schoolId,
      UUID teacherId,
      String leaveType,
      int leaveYear,
      BigDecimal allottedDays,
      String note,
      UUID requestId) {}

  /** 已维护的年度额度。 */
  record LeaveEntitlementView(
      UUID id,
      UUID schoolId,
      UUID teacherId,
      String teacherName,
      int leaveYear,
      String leaveType,
      BigDecimal allottedDays,
      String note,
      long version) {}

  /** 一条教师活动/非教务课时；payMode=HOURLY 时按 hourlyRate 与时长计算，FLAT 时取 flatAmount。 */
  record TeacherActivityView(
      UUID id,
      UUID schoolId,
      UUID teacherId,
      String teacherName,
      String activityType,
      String title,
      String activityDate,
      String startsAt,
      String endsAt,
      boolean countsAsTeaching,
      String payMode,
      BigDecimal hourlyRate,
      BigDecimal flatAmount,
      BigDecimal payAmount,
      BigDecimal hours,
      String note,
      String status,
      UUID occupancyBlockId,
      String createdAt,
      long version) {}

  /** 登记活动；payMode=HOURLY 必须给 hourlyRate，FLAT 必须给 flatAmount。 */
  record CreateTeacherActivity(
      UUID schoolId,
      UUID teacherId,
      String activityType,
      String title,
      String activityDate,
      String startsAt,
      String endsAt,
      Boolean countsAsTeaching,
      String payMode,
      BigDecimal hourlyRate,
      BigDecimal flatAmount,
      String note,
      UUID requestId) {}

  /** 按教师汇总的酬劳与有效课时；leaveDays 是同期已批准休假天数。 */
  record PayrollRow(
      UUID teacherId,
      String teacherName,
      long activityCount,
      BigDecimal payTotal,
      BigDecimal teachingHours,
      BigDecimal leaveDays) {}

  /** 期间酬劳报表：只统计未撤销的活动。 */
  record PayrollReport(
      UUID schoolId,
      String from,
      String to,
      List<PayrollRow> rows,
      BigDecimal totalPay,
      BigDecimal totalTeachingHours) {}

  List<TeacherLeaveView> leaves(
      UUID schoolId, String from, String to, String status, UUID teacherId);

  TeacherLeaveView submitLeave(CreateTeacherLeave command);

  TeacherLeaveView decideLeave(UUID id, DecideTeacherLeave command);

  LeaveBalanceView leaveBalance(UUID schoolId, UUID teacherId, Integer leaveYear);

  List<LeaveEntitlementView> entitlements(UUID schoolId, Integer leaveYear, UUID teacherId);

  LeaveEntitlementView setEntitlement(SetLeaveEntitlement command);

  List<TeacherActivityView> activities(UUID schoolId, String from, String to, UUID teacherId);

  TeacherActivityView recordActivity(CreateTeacherActivity command);

  void cancelActivity(UUID id);

  PayrollReport payroll(UUID schoolId, String from, String to);
}
