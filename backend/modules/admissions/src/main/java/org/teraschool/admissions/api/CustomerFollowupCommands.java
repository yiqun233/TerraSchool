package org.teraschool.admissions.api;

import java.util.UUID;

public interface CustomerFollowupCommands {
  record FollowupCreate(
      UUID requestId,
      String content,
      String occurredOn,
      String nextContactOn,
      String contactOutcome,
      Integer durationSeconds,
      String nextFollowupAt) {
    /** 不携带计划信息的便捷构造：按“清除下次跟进时间”处理。 */
    public FollowupCreate(
        UUID requestId,
        String content,
        String occurredOn,
        String nextContactOn,
        String contactOutcome,
        Integer durationSeconds) {
      this(requestId, content, occurredOn, nextContactOn, contactOutcome, durationSeconds, null);
    }

    public FollowupCreate(UUID requestId, String content, String occurredOn, String nextContactOn) {
      this(requestId, content, occurredOn, nextContactOn, "NOTE_ONLY", null, null);
    }
  }

  CustomerFollowupQueries.Followup create(UUID customerId, FollowupCreate command);
}
