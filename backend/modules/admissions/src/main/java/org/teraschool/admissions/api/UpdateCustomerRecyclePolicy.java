package org.teraschool.admissions.api;

import java.util.UUID;

/** 版本化修改学校级客户自动回收规则。 */
public record UpdateCustomerRecyclePolicy(
    UUID requestId,
    long expectedVersion,
    boolean enabled,
    int inactivityDays,
    boolean assignmentAgeEnabled,
    int assignmentAgeDays,
    boolean firstDayNoContactEnabled,
    String firstDayCutoff,
    int reminderDays,
    String reason) {
  /** 旧调用方沿用两天默认提醒；新接口显式提交提醒提前天数。 */
  public UpdateCustomerRecyclePolicy(
      UUID requestId,
      long expectedVersion,
      boolean enabled,
      int inactivityDays,
      boolean assignmentAgeEnabled,
      int assignmentAgeDays,
      boolean firstDayNoContactEnabled,
      String firstDayCutoff,
      String reason) {
    this(
        requestId,
        expectedVersion,
        enabled,
        inactivityDays,
        assignmentAgeEnabled,
        assignmentAgeDays,
        firstDayNoContactEnabled,
        firstDayCutoff,
        2,
        reason);
  }
}
