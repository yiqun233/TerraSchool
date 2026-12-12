package org.teraschool.enrollment.api;

import java.util.UUID;

/** 一次退课时引起的结算调整留痕：调整前后的实际费用、单价与尾差，以及所属财务月。 */
public record SettlementAdjustmentView(
    UUID id,
    UUID enrollmentId,
    int mode,
    String modeLabel,
    UUID sourceCancellationId,
    String cancelledHours,
    String refundAmount,
    String unitPriceBefore,
    String unitPriceAfter,
    String amountBefore,
    String amountAfter,
    String difference,
    String financePeriod,
    UUID createdBy,
    String createdAt) {}
