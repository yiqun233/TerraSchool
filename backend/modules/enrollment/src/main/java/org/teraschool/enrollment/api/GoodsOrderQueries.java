package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/** 报名商品明细与商品消费查询。 */
public interface GoodsOrderQueries {
  List<GoodsOrders.GoodsItemView> items(UUID enrollmentId);

  List<GoodsOrders.GoodsConsumptionView> consumptions(UUID enrollmentId);
}
