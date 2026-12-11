package org.teraschool.funds.api;

import java.util.UUID;

/** 请求里的收款关联；amount 为空表示按该收款当前金额全额关联。 */
public record InvoiceReceiptInput(UUID receiptId, String amount) {}
