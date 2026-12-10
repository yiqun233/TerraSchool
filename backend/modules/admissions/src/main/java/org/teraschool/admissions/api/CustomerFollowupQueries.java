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

  FollowupPage list(UUID customerId, int page, int size);

  ReminderPage reminders(UUID schoolId, String throughOn, int page, int size);
}
