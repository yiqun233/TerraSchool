package org.teraschool.enrollment.api;

import java.util.UUID;

/**
 * 报名商品明细：加购、按项目收款、按项目退款与消费登记审核。
 *
 * <p>商品金额不并入报名净应收与服务费总额，只按项目单独追踪已收、已退与已消费。
 */
public interface GoodsOrders {
  GoodsItemView addItem(UUID enrollmentId, AddGoodsItem command);

  GoodsItemView recordPayment(UUID enrollmentId, RecordGoodsPayment command);

  GoodsItemView refundItem(UUID enrollmentId, RefundGoodsItem command);

  GoodsConsumptionView registerConsumption(UUID enrollmentId, GoodsConsumptionRegister command);

  GoodsConsumptionView reviewConsumption(UUID id, GoodsConsumptionReview command);

  record AddGoodsItem(UUID requestId, UUID goodsId, Integer quantity, String memo) {}

  record RecordGoodsPayment(
      UUID requestId, UUID goodsItemId, String amount, String paidOn, String memo) {}

  record RefundGoodsItem(
      UUID requestId, UUID goodsItemId, String amount, String reason, String refundedOn) {}

  record GoodsConsumptionRegister(
      UUID requestId, UUID goodsItemId, String amount, String consumedOn, String memo) {}

  record GoodsConsumptionReview(String decision, String reason, Long version) {}

  record GoodsItemView(
      UUID id,
      UUID enrollmentId,
      UUID goodsId,
      String goodsCode,
      String name,
      String kind,
      String unitPrice,
      int quantity,
      String amount,
      boolean refundable,
      String refundNote,
      String paidAmount,
      String refundedAmount,
      String consumedAmount,
      String status,
      String memo,
      long version) {}

  record GoodsConsumptionView(
      UUID id,
      UUID enrollmentId,
      UUID goodsItemId,
      String amount,
      String consumedOn,
      String status,
      String memo,
      String reviewReason,
      String reviewedBy,
      String reviewedAt,
      long version) {}
}
