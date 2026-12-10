package org.teraschool.admissions.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.EmployeeShareReferenceCheck;

/** 共享撤销时检查目标校仍由该账号负责的在册招生客户，只返回数量。 */
@Component
public class CustomerEmployeeShareReferenceCheck implements EmployeeShareReferenceCheck {
  private final DSLContext sql;

  public CustomerEmployeeShareReferenceCheck(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public String module() {
    return "ADMISSIONS";
  }

  @Override
  public long count(UUID employeeId, UUID accountId, UUID targetSchoolId) {
    if (accountId == null) return 0;
    return sql.fetchOne(
            "select count(*) from admissions.customer where school_id=? and owner_id=?"
                + " and in_pool=false and merged_into_id is null",
            targetSchoolId,
            accountId)
        .get(0, Long.class);
  }
}
