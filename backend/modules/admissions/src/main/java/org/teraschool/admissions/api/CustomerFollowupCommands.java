package org.teraschool.admissions.api;

import java.util.UUID;

public interface CustomerFollowupCommands {
  record FollowupCreate(
      UUID requestId,
      String content,
      String occurredOn,
      String nextContactOn,
      String contactOutcome,
      Integer durationSeconds) {
    public FollowupCreate(UUID requestId, String content, String occurredOn, String nextContactOn) {
      this(requestId, content, occurredOn, nextContactOn, "NOTE_ONLY", null);
    }
  }

  CustomerFollowupQueries.Followup create(UUID customerId, FollowupCreate command);
}
