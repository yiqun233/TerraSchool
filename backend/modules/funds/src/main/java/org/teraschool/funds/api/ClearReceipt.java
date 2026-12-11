package org.teraschool.funds.api;

import java.util.UUID;

/** 登记银行收款清账：银行流水号、到账日期与清账日期；同一收款只允许清账一次。 */
public record ClearReceipt(
    UUID requestId, String bankReference, String valueDate, String clearedOn) {}
