package org.teraschool.product.api;

import java.util.UUID;

/** 新增商品；{@code kind} 取 MATERIAL 或 SERVICE。 */
public record CreateGoods(
    UUID requestId,
    UUID schoolId,
    String code,
    String name,
    String kind,
    String unitPrice,
    Boolean refundable,
    String refundNote,
    String memo) {}
