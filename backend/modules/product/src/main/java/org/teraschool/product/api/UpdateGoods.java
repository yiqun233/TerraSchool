package org.teraschool.product.api;

/** 修改商品；编码不可修改。 */
public record UpdateGoods(
    Long expectedVersion,
    String name,
    String unitPrice,
    Boolean refundable,
    String refundNote,
    Boolean active,
    String memo) {}
