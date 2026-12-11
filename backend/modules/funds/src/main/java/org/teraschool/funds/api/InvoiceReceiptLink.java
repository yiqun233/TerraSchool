package org.teraschool.funds.api;

import java.util.UUID;

/** 发票关联的一笔收款；金额为关联时的收款金额快照。 */
public record InvoiceReceiptLink(
    UUID receiptId, String amount, String studentName, String occurredOn) {}
