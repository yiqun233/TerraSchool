package org.teraschool.enrollment.api;

import java.util.UUID;

/** 成员变动后手工重算分摊：按人数或课时整体替换旧明细，付款金额不变。 */
public record ReallocateGroupPayment(UUID requestId, String allocationMethod) {}
