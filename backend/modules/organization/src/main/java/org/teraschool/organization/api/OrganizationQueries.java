package org.teraschool.organization.api;

public interface OrganizationQueries {
  record EmployeeAssignmentOption(java.util.UUID accountId, String name) {}

  OrganizationPage list(int page, int size);

  /**
   * 组织总览：学校节点连同其直属校区、部门与资源计数，供组织目录左树与学校页使用。
   *
   * <p>校区与部门是学校下的平行节点，各自成组；资源计数为 -1 表示当前账号没有该类资源的查看范围，调用方不应展示。
   */
  OrganizationOverview overview();

  /**
   * 组织目录检索：只在当前账号可读学校内按名称、学校、组织类型和启停状态筛选。
   *
   * <p>{@code total} 与 {@code items} 使用同一授权条件和筛选条件，在服务器一次事务内计算； 调用方不能拿未授权学校的 id
   * 作为筛选条件探测其存在。命中校区或部门时同时返回所属学校名称， 供结果列表定位父级。校区/部门的细粒度数据范围按 A11-03 在后续批次接入。
   */
  OrganizationDirectory directory(
      String search, java.util.UUID schoolId, String kind, Boolean active, int page, int size);

  /** 目录检索命中的单个组织；schoolName 是命中节点所属学校，学校节点自身也返回自己。 */
  record DirectoryHit(
      java.util.UUID id,
      java.util.UUID schoolId,
      String schoolName,
      String kind,
      String name,
      boolean active,
      long version,
      String code) {}

  /** 目录检索结果；total 为当前授权与筛选条件下的命中总数，由服务端计算。 */
  record OrganizationDirectory(
      java.util.List<DirectoryHit> items, int page, int size, long total) {}

  record SchoolOverview(
      java.util.UUID id,
      String name,
      boolean active,
      long version,
      java.util.List<OrganizationUnit> campuses,
      java.util.List<OrganizationUnit> departments,
      long employees,
      long teachers,
      long rooms,
      String code,
      String shortName,
      java.util.List<CampusGroups.CampusGroupView> campusGroups) {
    public SchoolOverview {
      campusGroups =
          java.util.List.copyOf(campusGroups == null ? java.util.List.of() : campusGroups);
    }
  }

  record OrganizationOverview(java.util.List<SchoolOverview> schools) {}

  /**
   * 部门查询：按学校授权范围、名称或编码、上级和启停状态筛选。
   *
   * <p>总数与条目在同一事务、同一条件下计算；{@code parentId} 与 {@code rootOnly} 不能同时指定。结果按上级、名称和 id
   * 稳定排序，页面可据此建树。更完整的部门档案（备注、负责人、旧库映射）由 {@link DepartmentView} 返回。
   */
  DepartmentPage departments(
      java.util.UUID schoolId,
      String search,
      java.util.UUID parentId,
      boolean rootOnly,
      Boolean active,
      int page,
      int size);

  record DepartmentPage(java.util.List<DepartmentView> items, int page, int size, long total) {
    public DepartmentPage {
      items = java.util.List.copyOf(items == null ? java.util.List.of() : items);
    }
  }

  java.util.List<OrganizationUnit> schoolOptions(String search);

  java.util.List<EmployeeAssignmentOption> customerAssignmentOptions(java.util.UUID schoolId);

  boolean isActiveCustomerAssignee(java.util.UUID schoolId, java.util.UUID accountId);

  /** 校验账号是否为该校在职员工并可承担客户；不要求调用方持有客户分派动作，供申请类流程校验目标人。 */
  boolean isActiveCustomerOwner(java.util.UUID schoolId, java.util.UUID accountId);

  java.util.List<EmployeeAssignmentOption> studentAssignmentOptions(java.util.UUID schoolId);

  /** 某校区到同校其他校区的通勤分钟数；未配置的校区返回 0。 */
  java.util.List<CampusDistance> campusDistances(java.util.UUID campusId);

  /** 一所学校的通勤距离矩阵；只返回已配置的格子，未配置视为不校验。 */
  CampusDistanceMatrix campusDistanceMatrix(java.util.UUID schoolId);

  boolean isActiveStudentAssignee(java.util.UUID schoolId, java.util.UUID accountId);

  /** 校验账号是否为该校在职员工（含共享校）；不要求调用方持有分派动作，供分派类流程校验目标学习顾问。 */
  boolean isActiveSchoolEmployee(java.util.UUID schoolId, java.util.UUID accountId);

  /** 转学员继承只能用本校在职的当前客户负责人，调用方不能指定其他账号。 */
  boolean isActiveCustomerConversionOwner(java.util.UUID schoolId);

  /**
   * 当前账号在本租户的员工姓名；没有绑定员工时返回 null。
   *
   * <p>只用于会话顶栏呈现，不作为权限或人员身份判断；同账号多条在职记录时取姓名排序第一条。
   */
  String employeeDisplayName(java.util.UUID accountId);

  /**
   * 账号在本校的在职员工标识；没有绑定员工或已停用时返回 null。
   *
   * <p>用于把账号落到需要员工标识的业务字段上，例如试听预约转报名时把预约顾问写入报名课程顾问。
   */
  java.util.UUID employeeId(java.util.UUID schoolId, java.util.UUID accountId);

  /**
   * 学校下未删除的部门（含停用），按名称与 id 排序。
   *
   * <p>供审批配置的节点部门范围选择与校验收口：调用方已自行校验学校级动作，本方法只按租户和学校返回组织事实， 不额外要求组织读权限。
   */
  java.util.List<OrganizationUnit> departmentUnits(java.util.UUID schoolId);

  /** 账号在本校在职员工档案的部门；没有在职员工或未设部门时返回 null。 */
  java.util.UUID employeeDepartmentId(java.util.UUID schoolId, java.util.UUID accountId);
}
