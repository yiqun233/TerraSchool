package org.teraschool.archive.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.EmployeeShareReferenceCheck;

/** 共享撤销时检查目标校当前仍由该账号负责的有效学员，只返回数量。 */
@Component
public class StudentEmployeeShareReferenceCheck implements EmployeeShareReferenceCheck {
  private final DSLContext sql;

  public StudentEmployeeShareReferenceCheck(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public String module() {
    return "ARCHIVE";
  }

  @Override
  public long count(UUID employeeId, UUID accountId, UUID targetSchoolId) {
    if (accountId == null) return 0;
    return sql.fetchOne(
            "select count(*) from archive.student where school_id=? and owner_id=?"
                + " and status='ACTIVE'",
            targetSchoolId,
            accountId)
        .get(0, Long.class);
  }
}
