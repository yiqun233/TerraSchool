package org.teraschool.enrollment.api;

import java.util.UUID;

/** 成员变动后手工重算分摊：按已核对的预览追加新版本，付款金额不变。 */
public record ReallocateGroupPayment(
    UUID requestId, String allocationMethod, String previewToken) {}
