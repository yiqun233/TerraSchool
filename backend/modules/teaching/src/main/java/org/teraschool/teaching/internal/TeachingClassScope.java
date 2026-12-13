package org.teraschool.teaching.internal;

import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.teraschool.organization.api.Supervision;

/**
 * 班级列表的下属团队范围：角色在 CLASS/READ 上配置了团队范围时，只返回本人负责或团队负责的班级。
 *
 * <p>直接授权与租户管理员保持原学校口径；间接下属只在角色范围显式允许时纳入。谓词以 {@code c} 为班级别名， 参数按占位符先后追加，与 {@link
 * TeachingCurriculumScope#classPredicate} 的用法一致。
 */
final class TeachingClassScope {
  private TeachingClassScope() {}

  static String predicate(
      List<Supervision.TeamScope> teams,
      UUID tenantId,
      UUID schoolId,
      UUID accountId,
      List<Object> args) {
    var team =
        teams.stream()
            .filter(candidate -> schoolId.equals(candidate.schoolId()))
            .findFirst()
            .orElse(null);
    var predicate =
        new StringBuilder(
            " and (exists (select 1 from identity.account_permission direct_grant"
                + " where direct_grant.tenant_id=? and direct_grant.account_id=?"
                + " and direct_grant.action='TEACHING_READ' and direct_grant.school_id=?"
                + " and direct_grant.effect='ALLOW')");
    args.add(tenantId);
    args.add(accountId);
    args.add(schoolId);
    predicate.append(
        " or exists (select 1 from identity.account admin"
            + " where admin.tenant_id=? and admin.id=? and admin.tenant_admin)");
    args.add(tenantId);
    args.add(accountId);
    predicate.append(
        " or (not exists (select 1 from identity.account_role assignment"
            + " join identity.permission_role role on role.tenant_id=assignment.tenant_id"
            + " and role.id=assignment.role_id and role.active"
            + " join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id"
            + " and grant_rule.role_id=role.id and grant_rule.action='TEACHING_READ'"
            + " and grant_rule.effect='ALLOW'"
            + " join identity.role_supervision_scope configured"
            + " on configured.tenant_id=assignment.tenant_id"
            + " and configured.role_id=assignment.role_id"
            + " and configured.school_id=assignment.school_id"
            + " where assignment.tenant_id=? and assignment.account_id=?"
            + " and assignment.school_id=?"
            + " and configured.resource_kind='CLASS' and configured.access_level='READ'))"
            + " or c.owner_account_id=?");
    args.add(tenantId);
    args.add(accountId);
    args.add(schoolId);
    args.add(accountId);
    if (team != null && !team.directAccountIds().isEmpty()) {
      predicate
          .append(" or c.owner_account_id in (")
          .append(marks(team.directAccountIds().size()))
          .append(")");
      args.addAll(team.directAccountIds());
    }
    if (team != null && !team.indirectAccountIds().isEmpty()) {
      var indirectMarks = marks(team.indirectAccountIds().size());
      predicate.append(" or (c.owner_account_id in (").append(indirectMarks).append(")");
      args.addAll(team.indirectAccountIds());
      predicate.append(
          " and exists (select 1 from identity.account_role indirect_assignment"
              + " join identity.permission_role indirect_role"
              + " on indirect_role.tenant_id=indirect_assignment.tenant_id"
              + " and indirect_role.id=indirect_assignment.role_id and indirect_role.active"
              + " join identity.role_action indirect_grant"
              + " on indirect_grant.tenant_id=indirect_role.tenant_id"
              + " and indirect_grant.role_id=indirect_role.id"
              + " and indirect_grant.action='TEACHING_READ' and indirect_grant.effect='ALLOW'"
              + " join identity.role_supervision_scope indirect_scope"
              + " on indirect_scope.tenant_id=indirect_assignment.tenant_id"
              + " and indirect_scope.role_id=indirect_assignment.role_id"
              + " and indirect_scope.school_id=indirect_assignment.school_id"
              + " where indirect_assignment.tenant_id=? and indirect_assignment.account_id=?"
              + " and indirect_assignment.school_id=?"
              + " and indirect_scope.resource_kind='CLASS'"
              + " and indirect_scope.access_level='READ' and indirect_scope.include_indirect))");
      args.add(tenantId);
      args.add(accountId);
      args.add(schoolId);
    }
    return predicate.append(")").toString();
  }

  private static String marks(int count) {
    return String.join(",", Collections.nCopies(count, "?"));
  }
}
