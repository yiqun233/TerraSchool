package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

/** 发票视图：金额为票据金额，红字票为负数；收款关联金额合计等于票面金额。 */
public record Invoice(
    UUID id,
    UUID schoolId,
    String schoolName,
    String titleType,
    String title,
    String taxNumber,
    String bankName,
    String bankAccount,
    String addressPhone,
    String invoiceNumber,
    String issuedOn,
    String amount,
    String status,
    String voidReason,
    UUID redFlushOf,
    String createdBy,
    String createdAt,
    String updatedAt,
    int version,
    List<InvoiceReceiptLink> receipts) {}
