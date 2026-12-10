package org.teraschool.archive.api;

import java.util.List;
import java.util.UUID;

/** 学员建档表单的可配置显示与必填规则。 */
public interface StudentProfileFormPolicy {
  record Field(String key, String label, boolean visible, boolean required) {}

  record View(
      UUID schoolId,
      long version,
      long tenantVersion,
      boolean schoolOverride,
      boolean canManageTenantDefaults,
      List<Field> fields) {
    public View {
      fields = List.copyOf(fields);
    }
  }

  record Update(Long expectedVersion, List<Field> fields) {
    public Update {
      fields = fields == null ? List.of() : List.copyOf(fields);
    }
  }

  View effective(UUID schoolId);

  View tenantDefaults();

  View saveSchool(UUID schoolId, Update update);

  View saveTenantDefaults(Update update);

  View inheritTenantDefaults(UUID schoolId, Long expectedVersion);
}
