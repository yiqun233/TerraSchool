package org.teraschool.funds.api;

import java.util.UUID;

public record DelegateReview(
    UUID requestId,
    UUID receiptId,
    String reviewedAt,
    String operation,
    UUID delegationId,
    String cause,
    String reason) {}
