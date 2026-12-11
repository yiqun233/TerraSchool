package org.teraschool.funds.api;

import java.util.UUID;

/** 现金收款冲正：只允许现金且已确认的收款；reason 必填，requestId 为幂等键。 */
public record ReverseReceipt(UUID requestId, String reason) {}
