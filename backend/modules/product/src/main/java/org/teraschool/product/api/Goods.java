package org.teraschool.product.api;

import java.util.UUID;

/** 独立商品目录项：教材等实物或服务类商品，按项目收款与退款。 */
public record Goods(
    UUID id,
    UUID schoolId,
    String schoolName,
    String code,
    String name,
    String kind,
    String unitPrice,
    boolean refundable,
    String refundNote,
    boolean active,
    String memo,
    long version) {}
