package org.teraschool.teaching.api;

import java.util.UUID;

/**
 * 逐人上课提醒的定时执行入口（EX10-01）。
 *
 * <p>扫描已到提醒时点的课次，按配置给学员或家长账号写一条校内消息；同一个课次同一份配置只生成一次，取消的课次不提醒。
 */
public interface LessonReminderOperations {
  /** 一次扫描结果：lessons 为命中的课次行数，reminders 为新增提醒记录数，notifications 为实际落库的站内消息数。 */
  record ReminderRunResult(UUID schoolId, int lessons, int reminders, int notifications) {}

  /** 手工触发某校提醒扫描（教务维护权限），用于补发与验证。 */
  ReminderRunResult run(UUID schoolId, UUID requestId);

  /** 定时任务入口：按租户遍历各校已到提醒时点的课次。返回新增提醒记录总数。 */
  int dispatchDue(UUID tenantId);
}
