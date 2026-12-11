package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

public record ConfirmReceiptReviews(UUID requestId, List<UUID> receiptIds) {}
