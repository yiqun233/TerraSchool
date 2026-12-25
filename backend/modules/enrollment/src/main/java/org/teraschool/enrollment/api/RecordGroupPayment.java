package org.teraschool.enrollment.api;

import java.util.UUID;

/** 登记团体培训付款：付款方名称、金额、方式与发生日期，并指定本次分摊口径； 可关联一张既有收款单，关联后该收款不再按个人收款重复计入收入。 */
public record RecordGroupPayment(
    UUID requestId,
    String payerName,
    String amount,
    String method,
    String occurredOn,
    UUID receiptId,
    String allocationMethod,
    String contractingParty,
    String costBearer) {
  public RecordGroupPayment(
      UUID requestId,
      String payerName,
      String amount,
      String method,
      String occurredOn,
      UUID receiptId,
      String allocationMethod) {
    this(requestId, payerName, amount, method, occurredOn, receiptId, allocationMethod, null, null);
  }
}
