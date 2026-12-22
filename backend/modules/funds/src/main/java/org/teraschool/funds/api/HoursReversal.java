package org.teraschool.funds.api;

import java.util.UUID;

public record HoursReversal(
    UUID id,
    String date,
    String hours,
    String amount,
    String released,
    int stage,
    String proof,
    String kind,
    int attempt,
    String lastOutcome,
    String lastReason) {
  public record ReversalStep(String action, String note, Integer attempt) {
    public ReversalStep(String action, String note) {
      this(action, note, 1);
    }
  }

  public record Recovery(UUID receiptId, String proof) {}
}
