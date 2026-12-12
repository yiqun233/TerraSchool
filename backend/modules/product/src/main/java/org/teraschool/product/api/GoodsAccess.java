package org.teraschool.product.api;

import java.util.UUID;

/** 他域读取商品的最小契约；授权由调用方负责，租户隔离由 RLS 承担。 */
public interface GoodsAccess {
  record GoodsRef(
      UUID id,
      UUID schoolId,
      String code,
      String name,
      String kind,
      String unitPrice,
      boolean refundable,
      String refundNote,
      boolean active) {}

  GoodsRef require(UUID goodsId);
}
