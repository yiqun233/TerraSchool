package org.teraschool.product.api;

/** 修改班型；编码是引用键，不可修改。 */
public record UpdateClassModel(
    Long expectedVersion,
    String name,
    Integer defaultCapacity,
    Integer settlementMode,
    Boolean active,
    String memo) {}
