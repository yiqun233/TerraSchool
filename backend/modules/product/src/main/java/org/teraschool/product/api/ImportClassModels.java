package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/** 导入旧系统班型：已存在的编码跳过，只补缺失项，返回学校全部班型。 */
public record ImportClassModels(UUID requestId, UUID schoolId, List<ClassModelRow> rows) {
  public ImportClassModels {
    rows = rows == null ? List.of() : List.copyOf(rows);
  }

  public record ClassModelRow(
      String code,
      String name,
      Integer defaultCapacity,
      Integer settlementMode,
      Boolean active,
      String memo) {}
}
