package org.teraschool.organization.api;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * 员工直属主管与下属团队查询端口。
 *
 * <p>主管关系挂在 organization.employee.manager_id 上：自引用、同租户同归属学校、写入时拒绝自指与成环。跨校共享员工以归属学校记录为准， 共享校不单独维护主管。
 *
 * <p>{@link #teamScopes(Collection, UUID)} 与 {@link #teamMemberIds(UUID, UUID, boolean)}
 * 只返回当前账号自己的下属， 供各模块数据范围谓词使用； 调用方必须先完成本身的资源与学校授权，且已在租户事务内。{@link #teamOf(UUID, UUID, boolean)} /
 * {@link #setSupervisor(UUID, SetSupervisor)} 自带权限校验。
 */
public interface Supervision {
  /** 主管链最多展开的层数；更深的既有数据按截断处理，避免异常数据导致查询失控。 */
  int MAX_DEPTH = 10;

  record SupervisorView(
      UUID employeeId, UUID schoolId, UUID managerEmployeeId, String managerName, long version) {}

  record TeamMemberView(UUID employeeId, UUID accountId, String name, int depth) {}

  /** 当前账号在某学校的下属账号：直接下属与间接下属分开，供按角色配置决定是否包含间接层级。 */
  record TeamScope(UUID schoolId, List<UUID> directAccountIds, List<UUID> indirectAccountIds) {}

  /**
   * 设置或清空直属主管。
   *
   * <p>requestId 与请求正文、目标主管、期望版本共同构成幂等指纹；同号重放返回同一结果，指纹不一致返回 IDEMPOTENCY_MISMATCH。
   */
  record SetSupervisor(
      UUID requestId, Long expectedVersion, UUID managerEmployeeId, String reason) {}

  SupervisorView supervisorOf(UUID employeeId);

  /** 某员工在某学校的全部下属账号（含间接下属）；includeIndirect=false 时只返回直接下属。 */
  default List<UUID> teamMemberIds(UUID schoolId, UUID accountId) {
    return teamMemberIds(schoolId, accountId, true);
  }

  List<UUID> teamMemberIds(UUID schoolId, UUID accountId, boolean includeIndirect);

  List<TeamMemberView> teamOf(UUID schoolId, UUID managerEmployeeId, boolean includeIndirect);

  /** 当前账号在给定学校集合中的下属账号；调用方必须在租户事务内，并已完成自身资源授权。 */
  List<TeamScope> teamScopes(Collection<UUID> schoolIds, UUID accountId);

  SupervisorView setSupervisor(UUID employeeId, SetSupervisor input);
}
