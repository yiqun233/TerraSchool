package org.teraschool.admissions.api;

import java.util.UUID;

public interface CustomerFollowupCommands {
  record FollowupCreate(
      UUID requestId, String content, String occurredOn, String nextContactOn, String contactOutcome) {
    public FollowupCreate(UUID requestId, String content, String occurredOn, String nextContactOn) {
      this(requestId, content, occurredOn, nextContactOn, "NOTE_ONLY");
    }
  }

  CustomerFollowupQueries.Followup create(UUID customerId, FollowupCreate command);
}
