package org.teraschool.servicerecords.api;

import java.time.LocalDate;

/** 供定时任务调用的续费到期提醒入口。 */
public interface RenewalReminderOperations {
  /** 对租户内未来七天到期的开放意愿发送一次校内提醒，返回实际提醒条数。 */
  int dispatchDue(java.util.UUID tenantId, LocalDate today);
}
