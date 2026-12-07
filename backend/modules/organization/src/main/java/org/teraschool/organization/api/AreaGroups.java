package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/** 校区大区分组：每所学校各自维护一组，旧系统对应 H_Area_Group，不是全局字典。 */
public interface AreaGroups {
  record AreaGroup(UUID id, UUID schoolId, String name, boolean active, long version) {}

  record CreateAreaGroup(UUID requestId, UUID schoolId, String name) {}

  record RenameAreaGroup(long expectedVersion, String name, boolean active) {}

  interface Queries {
    /** 一所学校的分组；默认只返回启用中的分组。 */
    List<AreaGroup> areaGroups(UUID schoolId, boolean includeInactive);
  }

  interface Commands {
    AreaGroup createAreaGroup(CreateAreaGroup command);

    AreaGroup renameAreaGroup(UUID id, RenameAreaGroup command);
  }
}