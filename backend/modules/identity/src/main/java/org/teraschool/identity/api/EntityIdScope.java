package org.teraschool.identity.api;

import java.util.Set;
import java.util.UUID;

/** 按稳定实体 ID 限定的资源子范围；未配置时用 unrestricted 保持旧授权语义。 */
public record EntityIdScope(boolean unrestricted, Set<UUID> ids) {
  public EntityIdScope {
    ids = Set.copyOf(ids);
    if (unrestricted && !ids.isEmpty()) throw new IllegalArgumentException("不受限范围不能同时携带实体列表");
  }

  public boolean allows(UUID id) {
    return unrestricted || ids.contains(id);
  }

  public static EntityIdScope all() {
    return new EntityIdScope(true, Set.of());
  }
}
