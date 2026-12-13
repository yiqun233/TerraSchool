package org.teraschool.servicerecords.api;

import java.util.UUID;

/** 续费意愿登记与转招生回访的写入契约。 */
public interface RenewalCommands {
  record Create(
      UUID requestId,
      UUID schoolId,
      UUID studentId,
      String level,
      String intendedCourse,
      String expectedRenewalOn,
      String note) {}

  record Update(
      long expectedVersion,
      String level,
      String intendedCourse,
      String expectedRenewalOn,
      String note) {}

  /** 一键转招生回访；requestId 同时作为招生跟进记录的幂等键。 */
  record Handoff(
      UUID requestId,
      long expectedVersion,
      String content,
      String occurredOn,
      String nextContactOn,
      String contactOutcome,
      Integer durationSeconds,
      String nextFollowupAt) {}

  RenewalQueries.RenewalView create(Create command);

  RenewalQueries.RenewalView update(UUID intentId, Update command);

  RenewalQueries.RenewalView handoff(UUID intentId, Handoff command);
}
