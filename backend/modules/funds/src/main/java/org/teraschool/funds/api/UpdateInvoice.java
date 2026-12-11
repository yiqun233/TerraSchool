package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

/** 修改发票；只能改未作废且未红冲的发票，expectedVersion 用于乐观并发控制。 */
public record UpdateInvoice(
    UUID requestId,
    UUID invoiceId,
    int expectedVersion,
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
