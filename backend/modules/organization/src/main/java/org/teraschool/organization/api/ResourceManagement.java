package org.teraschool.organization.api;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 员工、教师和教室分别授权；教师可独立存在，也可显式关联员工。 */
public interface ResourceManagement {
  enum Kind {
    EMPLOYEE,
    TEACHER,
    ROOM
  }

  /** type 按 kind 解释：员工为 OFFICIAL/TRIAL/TEMP，教师为 FULL_TIME/SPECIAL_TIME/PART_TIME/INTERNSHIP/NO_FULL_TIME，教室为空。 */
  record ResourceView(
      UUID id,
      UUID schoolId,
      String schoolName,
      Kind kind,
      String name,
      UUID campusId,
      UUID departmentId,
      UUID employeeId,
      Integer capacity,
      boolean active,
      long version,
      String code,
      String jobNumber,
      String type,
      String accountLogin,
      UUID teacherId,
      String employeeName) {}

  record ResourcePage(List<ResourceView> items, int page, int size, long total) {}

  record ResourceCapabilities(Set<UUID> readableSchoolIds, Set<UUID> editableSchoolIds) {}

  record ResourceOption(UUID id, String name) {}

  record CreateResource(
      UUID requestId,
      UUID schoolId,
      String name,
      UUID campusId,
      UUID departmentId,
      UUID employeeId,
      Integer capacity,
      String code,
      String jobNumber,
      String type) {}

  record UpdateResource(
      Long expectedVersion,
      String name,
      UUID campusId,
      UUID departmentId,
      UUID employeeId,
      Integer capacity,
      Boolean active,
      String code,
      String jobNumber,
      String type) {}

  ResourceCapabilities capabilities(Kind kind);

  ResourcePage list(Kind kind, UUID schoolId, int page, int size);

  List<ResourceOption> options(Kind kind, String type, UUID schoolId, String search);

  ResourceView create(Kind kind, CreateResource input);

  ResourceView update(Kind kind, UUID id, UpdateResource input);
}
