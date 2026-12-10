package org.teraschool.funds.api;

import java.util.UUID;

/** 报名服务费退费记录；只公开附件入口所需身份与非敏感摘要。 */
public record ServiceFeeRefundView(
    UUID id,
    UUID enrollmentId,
    String amount,
    String reason,
    boolean reversed,
    String occurredAt) {}
