package org.teraschool.funds.api;

import java.util.UUID;

/** 可关联到发票的已确认收款候选。 */
public record InvoiceReceiptOption(
    UUID receiptId,
    String studentName,
    String amount,
    String method,
    String occurredOn) {}
