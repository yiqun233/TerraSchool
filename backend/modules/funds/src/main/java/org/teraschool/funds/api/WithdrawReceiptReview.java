package org.teraschool.funds.api;

import java.util.UUID;

public record WithdrawReceiptReview(
    UUID requestId, UUID receiptId, String reviewedAt, String reason) {}
