package org.teraschool.product.api;

import java.util.UUID;

/** 新增班型。{@code defaultCapacity} 为 0 表示由使用方另行指定容量。 */
public record CreateClassModel(
    UUID requestId,
    UUID schoolId,
    String code,
    String name,
    Integer defaultCapacity,
    Integer settlementMode,
    Boolean active,
    String memo) {}
