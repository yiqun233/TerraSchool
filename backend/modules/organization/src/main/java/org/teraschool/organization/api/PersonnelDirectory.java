package org.teraschool.organization.api;

import java.util.*;

/** 调用方在已授权学校的租户事务内解析人员显示名，不授予账号权限。 */
public interface PersonnelDirectory {
  record Employee(UUID accountId, String name, boolean active) {}

  /** 保留离职员工以展示历史操作，指派时另验在职及账号权限。 */
  List<Employee> linkedEmployees(UUID schoolId);

  /** 仅解析授权课次涉及的教师，含跨校授课教师。 */
  Map<UUID, String> activeTeacherNames(Collection<UUID> teacherIds);
}
