package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

/** 登记发票；发票号码与开票日期同时为空表示先登记后开票（NOT_ISSUED）。 */
public record CreateInvoice(
    UUID requestId,
    UUID schoolId,
    String titleType,
    String title,
    String taxNumber,
    String bankName,
    String bankAccount,
    String addressPhone,
    String invoiceNumber,
    String issuedOn,
    String amount,
    List<InvoiceReceiptInput> receipts) {}
