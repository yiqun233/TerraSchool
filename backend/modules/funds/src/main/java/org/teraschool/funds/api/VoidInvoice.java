package org.teraschool.funds.api;

import java.util.UUID;

public record VoidInvoice(UUID requestId, UUID invoiceId, int expectedVersion, String reason) {}
