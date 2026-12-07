package org.teraschool.organization.api;

public interface OrganizationQueries extends AreaGroups.Queries {
  record EmployeeAssignmentOption(java.util.UUID accountId, String name) {}

  OrganizationPage list(int page, int size);

  /**
   * 组织总览：学校节点连同其直属校区、部门与资源计数，供组织目录左树与学校页使用。
   *
   * <p>校区与部门是学校下的平行节点，各自成组；资源计数为 -1 表示当前账号没有该类资源的查看范围，调用方不应展示。
   */
  OrganizationOverview overview();

  record SchoolOverview(
      java.util.UUID id,
      String name,
      boolean active,
      long version,
      java.util.List<OrganizationUnit> campuses,
      java.util.List<OrganizationUnit> departments,
      long employees,
      long teachers,
      long rooms) {}

  record OrganizationOverview(java.util.List<SchoolOverview> schools) {}

  java.util.List<OrganizationUnit> schoolOptions(String search);

  java.util.List<EmployeeAssignmentOption> customerAssignmentOptions(java.util.UUID schoolId);

  boolean isActiveCustomerAssignee(java.util.UUID schoolId, java.util.UUID accountId);

  java.util.List<EmployeeAssignmentOption> studentAssignmentOptions(java.util.UUID schoolId);

  /** 某校区到同校其他校区的通勤分钟数；未配置的校区返回 0。 */
  java.util.List<CampusDistance> campusDistances(java.util.UUID campusId);

  /** 一所学校的通勤距离矩阵；只返回已配置的格子，未配置视为不校验。 */
  CampusDistanceMatrix campusDistanceMatrix(java.util.UUID schoolId);

  boolean isActiveStudentAssignee(java.util.UUID schoolId, java.util.UUID accountId);

  /** 转学员继承只能用本校在职的当前客户负责人，调用方不能指定其他账号。 */
  boolean isActiveCustomerConversionOwner(java.util.UUID schoolId);

  /**
   * 当前账号在本租户的员工姓名；没有绑定员工时返回 null。
   *
   * <p>只用于会话顶栏呈现，不作为权限或人员身份判断；同账号多条在职记录时取姓名排序第一条。
   */
  String employeeDisplayName(java.util.UUID accountId);
}
