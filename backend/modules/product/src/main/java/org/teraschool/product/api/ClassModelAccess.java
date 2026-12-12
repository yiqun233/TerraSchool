package org.teraschool.product.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 他域读取班型目录的最小契约；授权由调用方负责，租户隔离由 RLS 承担。 */
public interface ClassModelAccess {
  record ClassModelSpec(
      String code, String name, int defaultCapacity, int settlementMode, boolean active) {}

  Optional<ClassModelSpec> find(UUID schoolId, String code);

  /** 学校已配置且启用的班型编码，按编码排序；用于班型必须取自目录的校验与提示。 */
  List<String> listCodes(UUID schoolId);
}
