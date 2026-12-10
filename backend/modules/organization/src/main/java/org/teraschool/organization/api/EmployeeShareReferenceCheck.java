package org.teraschool.organization.api;

import java.util.UUID;

/** 业务模块只返回共享撤销所需的阻断数量，不向组织模块暴露所属业务记录。 */
public interface EmployeeShareReferenceCheck {
  String module();

  long count(UUID employeeId, UUID accountId, UUID targetSchoolId);
}
