package org.teraschool.organization.internal;

import java.util.*;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.organization.api.PersonnelDirectory;

@Service
class SchoolPersonnelDirectory implements PersonnelDirectory {
  private final DSLContext sql;

  SchoolPersonnelDirectory(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public List<Employee> linkedEmployees(UUID schoolId) {
    return sql.fetch(
            "select account_id,name,active from organization.employee where school_id=? and account_id is not null order by name",
            schoolId)
        .map(
            r ->
                new Employee(
                    r.get("account_id", UUID.class),
                    r.get("name", String.class),
                    r.get("active", Boolean.class)));
  }

  @Override
  public Map<UUID, String> activeTeacherNames(Collection<UUID> teacherIds) {
    var ids = teacherIds.stream().filter(Objects::nonNull).distinct().toArray(UUID[]::new);
    if (ids.length == 0) return Collections.emptyMap();
    return sql
        .fetch(
            "select id,name from organization.teacher where active and id=any(?::uuid[])",
            (Object) ids)
        .stream()
        .collect(
            java.util.stream.Collectors.toMap(
                r -> r.get("id", UUID.class), r -> r.get("name", String.class)));
  }
}
