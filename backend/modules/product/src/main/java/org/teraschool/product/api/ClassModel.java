package org.teraschool.product.api;

import java.util.UUID;

/** 班型目录项：名称、默认容量与结算模式映射，可停用但不可删除被引用项。 */
public record ClassModel(
    UUID id,
    UUID schoolId,
    String schoolName,
    String code,
    String name,
    int defaultCapacity,
    int settlementMode,
    boolean active,
    String memo,
    long version) {}
