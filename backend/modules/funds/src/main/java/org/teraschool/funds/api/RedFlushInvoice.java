package org.teraschool.funds.api;

import java.util.UUID;

/** 红冲：原因必填；新红字票使用新的发票号码，金额为原票金额的负数。 */
public record RedFlushInvoice(
    UUID requestId,
    UUID invoiceId,
    int expectedVersion,
    String reason,
    String invoiceNumber,
    String issuedOn) {}
