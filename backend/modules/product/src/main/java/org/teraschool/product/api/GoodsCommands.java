package org.teraschool.product.api;

import java.util.UUID;

/** 商品目录命令。 */
public interface GoodsCommands {
  Goods createGoods(CreateGoods command);

  Goods updateGoods(UUID id, UpdateGoods command);
}
