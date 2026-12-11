package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface CustomerFollowupQueries {
  /** durationSeconds 只有已接通时才有值。 */
  record Followup(
      UUID id,
      UUID customerId,
      String content,
      String contactOutcome,
      Integer durationSeconds,
      String occurredOn,
      String nextContactOn,
      String recordedAt) {}

  record FollowupPage(List<Followup> items, int page, int size, boolean hasMore) {}

  record Reminder(
      UUID id,
      UUID customerId,
      String customerName,
      String content,
      String occurredOn,
      String nextContactOn) {}

  record ReminderPage(List<Reminder> items, int page, int size, boolean hasMore) {}

  /** 待跟进计划：客户级计划时间、归属人与最近一次跟进时间；overdue 按业务时区当日零点判定。 */
  record FollowupPlanItem(
      UUID customerId,
      String customerName,
      String phone,
      UUID ownerId,
      String ownerName,
      String nextFollowupAt,
      boolean overdue,
      String lastFollowupAt) {}

  /** total 为本次筛选命中的计划数，overdue/dueToday 为当前范围内全部计划的逾期与今日待跟进数， 供顶部角标与分组计数使用，不受筛选条件影响。 */
  record FollowupPlanPage(
      List<FollowupPlanItem> items,
      long total,
      long overdue,
      long dueToday,
      int page,
      int size,
      boolean hasMore) {}

  /** 单个客户的跟进计划，供跟进表单预填与清除。 */
  record FollowupPlan(UUID customerId, String nextFollowupAt, boolean overdue) {}

  FollowupPage list(UUID customerId, int page, int size);

  ReminderPage reminders(UUID schoolId, String throughOn, int page, int size);

  FollowupPlanPage plans(
      UUID schoolId, String dueBefore, boolean includeOverdue, int page, int size);

  FollowupPlan plan(UUID customerId);
}
