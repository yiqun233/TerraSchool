package org.teraschool.identity.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 按租户与登录账号保存核心列表显示偏好，并允许授权管理员维护角色默认值。 */
public interface ListViewPreferences {
  record Column(String key, boolean visible, int order, int width) {}

  record Sort(String field, String direction) {}

  record Preference(List<Column> columns, Sort sort, Map<String, String> filters) {
    public Preference {
      columns = columns == null ? List.of() : List.copyOf(columns);
      filters = filters == null ? Map.of() : Map.copyOf(filters);
    }
  }

  record ColumnDefinition(String key, String label, boolean defaultVisible, int defaultWidth) {}

  record RoleOption(
      UUID id, String name, long version, long preferenceVersion, Preference preference) {}

  record View(
      String viewKey,
      Preference defaults,
      Preference effective,
      Preference personal,
      boolean personalOverride,
      long personalVersion,
      UUID selectedRoleId,
      Preference roleDefault,
      long roleVersion,
      List<ColumnDefinition> columns,
      List<RoleOption> assignedRoles,
      List<RoleOption> manageableRoles,
      boolean canManageRoleDefaults) {
    public View {
      columns = List.copyOf(columns);
      assignedRoles = List.copyOf(assignedRoles);
      manageableRoles = List.copyOf(manageableRoles);
    }
  }

  record SavePersonal(long expectedVersion, UUID selectedRoleId, Preference preference) {}

  record ResetPersonal(long expectedVersion, UUID selectedRoleId) {}

  record SaveRoleDefault(long expectedVersion, Preference preference) {}

  View get(String viewKey);

  View savePersonal(String viewKey, SavePersonal input);

  View resetPersonal(String viewKey, ResetPersonal input);

  View saveRoleDefault(String viewKey, UUID roleId, SaveRoleDefault input);
}
