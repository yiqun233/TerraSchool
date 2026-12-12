package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/** 商品目录查询。 */
public interface GoodsQueries {
  List<Goods> goods(UUID schoolId);
}
