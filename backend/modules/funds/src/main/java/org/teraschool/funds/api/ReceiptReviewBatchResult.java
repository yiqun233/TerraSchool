package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

/** 批量确认结果：本次新确认的收款与原本已审核被跳过的收款。 */
public record ReceiptReviewBatchResult(
    List<UUID> reviewedReceiptIds, List<UUID> alreadyReviewedReceiptIds) {}
