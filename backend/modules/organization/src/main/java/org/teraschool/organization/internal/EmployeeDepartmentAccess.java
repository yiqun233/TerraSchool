package org.teraschool.organization.internal;

import java.util.*;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;

/** 员工记录各入口共用校区与部门范围谓词，避免人事、附件和账号关联绕过员工目录授权。 */
@Component
final class EmployeeDepartmentAccess {
  record Filter(String sql, List<Object> args) {}

  private final CurrentActor actors;
  private final DSLContext sql;

  EmployeeDepartmentAccess(CurrentActor actors, DSLContext sql) {
    this.actors = actors;
    this.sql = sql;
  }

  Filter filter(Actor actor, String accessLevel, String department, String campus, String school) {
    return filter(actor, accessLevel, department, campus, school, true);
  }

  /** 部门选项是组织节点而非员工记录，单独按部门范围筛选，不让校区范围隐藏可用部门。 */
  Filter departmentFilter(Actor actor, String accessLevel, String department, String school) {
    return filter(actor, accessLevel, department, "null::uuid", school, false);
  }

  void requireDepartmentInTransaction(
      Actor actor, UUID schoolId, UUID departmentId, String accessLevel) {
    var filter = departmentFilter(actor, accessLevel, "scope.department_id", "scope.school_id");
    var args = new ArrayList<Object>(List.of(schoolId));
    args.add(departmentId);
    args.addAll(filter.args());
    Boolean allowed =
        sql.fetchOne(
                "select exists(select 1 from (select ?::uuid school_id,?::uuid department_id) scope where true"
                    + filter.sql()
                    + ") as allowed",
                args.toArray())
            .get("allowed", Boolean.class);
    if (!Boolean.TRUE.equals(allowed)) throw new AccessDeniedException("员工部门范围不可访问");
  }

  private Filter filter(
      Actor actor,
      String accessLevel,
      String department,
      String campus,
      String school,
      boolean includeCampus) {
    String action = "EMPLOYEE_" + accessLevel;
    String departmentScope =
        """
        (not exists (select 1 from identity.role_department_scope configured
          where configured.tenant_id=assignment.tenant_id and configured.role_id=assignment.role_id
            and configured.school_id=assignment.school_id and configured.resource_kind='EMPLOYEE'
            and configured.access_level=?)
         or exists (select 1 from identity.role_department_scope configured
          where configured.tenant_id=assignment.tenant_id and configured.role_id=assignment.role_id
            and configured.school_id=assignment.school_id and configured.resource_kind='EMPLOYEE'
            and configured.access_level=? and (
              (configured.scope_mode='ALL_CURRENT_AND_FUTURE' and %s is not null)
              or exists (select 1 from identity.role_department_member member
                where member.tenant_id=configured.tenant_id and member.role_id=configured.role_id
                  and member.school_id=configured.school_id
                  and member.resource_kind=configured.resource_kind
                  and member.access_level=configured.access_level
                  and (member.department_id=%s or (member.include_subdepartments and exists (
                    with recursive ancestors(id,parent_id) as (
                      select unit.id,unit.parent_id from organization.unit unit
                        where unit.tenant_id=configured.tenant_id and unit.id=%s
                          and unit.school_id=assignment.school_id and unit.kind='DEPARTMENT'
                      union
                      select parent.id,parent.parent_id from organization.unit parent
                        join ancestors child on child.parent_id=parent.id
                        where parent.tenant_id=configured.tenant_id
                          and parent.school_id=assignment.school_id and parent.kind='DEPARTMENT')
                    select 1 from ancestors where ancestors.id=member.department_id)))))))
        """
            .formatted(department, department, department);
    String campusScope =
        """
        (not exists (select 1 from identity.role_campus_scope configured
          where configured.tenant_id=assignment.tenant_id and configured.role_id=assignment.role_id
            and configured.school_id=assignment.school_id and configured.resource_kind='EMPLOYEE'
            and configured.access_level=?)
         or exists (select 1 from identity.role_campus_scope configured
          where configured.tenant_id=assignment.tenant_id and configured.role_id=assignment.role_id
            and configured.school_id=assignment.school_id and configured.resource_kind='EMPLOYEE'
            and configured.access_level=? and (
              (configured.scope_mode='ALL_CURRENT_AND_FUTURE' and %s is not null
                and exists (select 1 from organization.unit unit
                  where unit.tenant_id=assignment.tenant_id and unit.id=%s
                    and unit.school_id=assignment.school_id and unit.kind='CAMPUS'))
              or exists (select 1 from identity.role_campus_member member
                where member.tenant_id=configured.tenant_id and member.role_id=configured.role_id
                  and member.school_id=configured.school_id
                  and member.resource_kind=configured.resource_kind
                  and member.access_level=configured.access_level and member.campus_id=%s))))
        """
            .formatted(campus, campus, campus);
    String roleGrant =
        """
        exists (select 1 from identity.account_role assignment
          join identity.permission_role role on role.tenant_id=assignment.tenant_id
            and role.id=assignment.role_id and role.active
          join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id
            and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW'
          where assignment.tenant_id=? and assignment.account_id=?
            and assignment.school_id=%s and %s%s)
        """
            .formatted(school, departmentScope, includeCampus ? " and " + campusScope : "");
    String predicate =
        " and (exists (select 1 from identity.account_permission direct_grant"
            + " where direct_grant.tenant_id=? and direct_grant.account_id=?"
            + " and direct_grant.action=? and direct_grant.school_id="
            + school
            + " and direct_grant.effect='ALLOW')"
            + " or exists (select 1 from identity.account admin"
            + " where admin.tenant_id=? and admin.id=? and admin.tenant_admin)"
            + " or "
            + roleGrant
            + ")";
    var args =
        new ArrayList<>(
            List.of(
                actor.tenantId(),
                actor.accountId(),
                action,
                actor.tenantId(),
                actor.accountId(),
                action,
                actor.tenantId(),
                actor.accountId(),
                accessLevel,
                accessLevel));
    if (includeCampus) {
      args.add(accessLevel);
      args.add(accessLevel);
    }
    return new Filter(predicate, List.copyOf(args));
  }

  /** 调用方已位于租户事务中；维护需同时命中查看与维护范围。 */
  void requireInTransaction(UUID employeeId, boolean maintenance) {
    if (employeeId == null) throw new AccessDeniedException("员工不可访问");
    requireInTransaction(List.of(employeeId), maintenance);
  }

  /** 批量记录只执行一条范围查询，适用于员工批量维护和历史结果续办。 */
  void requireInTransaction(Collection<UUID> employeeIds, boolean maintenance) {
    if (employeeIds == null
        || employeeIds.isEmpty()
        || employeeIds.stream().anyMatch(Objects::isNull))
      throw new AccessDeniedException("员工不可访问");
    var ids = employeeIds.stream().distinct().toList();
    var actor = actors.requireResourceInTransaction("EMPLOYEE", maintenance);
    if (actor.schools().isEmpty()) throw new AccessDeniedException("员工不可访问");
    var args = new ArrayList<Object>();
    args.addAll(ids);
    args.add(actor.tenantId());
    args.addAll(actor.schools());
    StringBuilder predicate =
        new StringBuilder(
            "select count(*)::integer from organization.employee e where e.id in ("
                + String.join(",", Collections.nCopies(ids.size(), "?"))
                + ") and e.tenant_id=? and e.school_id in ("
                + String.join(",", Collections.nCopies(actor.schools().size(), "?"))
                + ")");
    var read = filter(actor, "READ", "e.department_id", "e.campus_id", "e.school_id");
    predicate.append(read.sql());
    args.addAll(read.args());
    if (maintenance) {
      var write = filter(actor, "MAINTAIN", "e.department_id", "e.campus_id", "e.school_id");
      predicate.append(write.sql());
      args.addAll(write.args());
    }
    Integer accessible = sql.fetchOne(predicate.toString(), args.toArray()).get(0, Integer.class);
    if (accessible == null || accessible != ids.size()) throw new AccessDeniedException("员工不可访问");
  }

  /** 当前和目标归属均需在读取及维护范围内，防止批量调岗绕过员工范围。 */
  void requireTargetInTransaction(Actor actor, UUID schoolId, UUID campusId, UUID departmentId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("员工不可访问");
    var args = new ArrayList<Object>(List.of(schoolId));
    args.add(campusId);
    args.add(departmentId);
    var read = filter(actor, "READ", "scope.department_id", "scope.campus_id", "scope.school_id");
    var maintain =
        filter(actor, "MAINTAIN", "scope.department_id", "scope.campus_id", "scope.school_id");
    args.addAll(read.args());
    args.addAll(maintain.args());
    Boolean allowed =
        sql.fetchOne(
                "select exists(select 1 from (select ?::uuid school_id,?::uuid campus_id,?::uuid department_id) scope where true"
                    + read.sql()
                    + maintain.sql()
                    + ") as allowed",
                args.toArray())
            .get("allowed", Boolean.class);
    if (!Boolean.TRUE.equals(allowed)) throw new AccessDeniedException("员工归属范围不可访问");
  }
}
