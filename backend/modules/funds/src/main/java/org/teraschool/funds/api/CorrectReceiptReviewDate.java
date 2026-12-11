package org.teraschool.funds.api;

import java.util.UUID;

/** 审核日期更正：只改审核日期，必须记录原因；前值/后值写审计。 */
public record CorrectReceiptReviewDate(
    UUID requestId, UUID receiptId, String reviewedOn, String reason) {}
