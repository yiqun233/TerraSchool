package org.teraschool.organization.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;

/** 为有实体校区归属的目录资源复用角色校区范围；未配置时保留原学校范围。 */
@Component
final class CampusResourceAccess {
  record Filter(String sql, List<Object> args) {}

  private final CurrentActor actors;
  private final DSLContext sql;

  CampusResourceAccess(CurrentActor actors, DSLContext sql) {
    this.actors = actors;
    this.sql = sql;
  }

  Filter filter(
      Actor actor, String resourceKind, String accessLevel, String campus, String school) {
    return filterForAction(
        actor, resourceKind, accessLevel, resourceKind + "_" + accessLevel, campus, school);
  }

  Filter filterForAction(
      Actor actor,
      String resourceKind,
      String accessLevel,
      String permissionAction,
      String campus,
      String school) {
    if (!"ROOM".equals(resourceKind) || !List.of("READ", "MAINTAIN").contains(accessLevel))
      throw new IllegalArgumentException("无效校区资源范围");
    if (!List.of("ROOM_READ", "ROOM_MAINTAIN", "TEACHING_READ", "TEACHING_MAINTAIN")
        .contains(permissionAction)) throw new IllegalArgumentException("无效教室权限动作");
    String scope =
        """
        (not exists (select 1 from identity.role_campus_scope configured
          where configured.tenant_id=assignment.tenant_id and configured.role_id=assignment.role_id
            and configured.school_id=assignment.school_id and configured.resource_kind='ROOM'
            and configured.access_level=?)
         or exists (select 1 from identity.role_campus_scope configured
          where configured.tenant_id=assignment.tenant_id and configured.role_id=assignment.role_id
            and configured.school_id=assignment.school_id and configured.resource_kind='ROOM'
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
            and assignment.school_id=%s and %s)
        """
            .formatted(school, scope);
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
        new ArrayList<Object>(
            List.of(
                actor.tenantId(),
                actor.accountId(),
                permissionAction,
                actor.tenantId(),
                actor.accountId(),
                permissionAction,
                actor.tenantId(),
                actor.accountId(),
                accessLevel,
                accessLevel));
    return new Filter(predicate, List.copyOf(args));
  }

  /** 新增或调整校区归属时，必须同时落在查看与维护范围内。 */
  void requireTargetInTransaction(String resourceKind, UUID schoolId, UUID campusId) {
    if (schoolId == null || campusId == null) throw new AccessDeniedException("校区资源不可访问");
    Actor reader = actors.requireResourceInTransaction(resourceKind, false);
    Actor maintainer = actors.requireResourceInTransaction(resourceKind, true);
    if (!reader.schools().contains(schoolId) || !maintainer.schools().contains(schoolId))
      throw new AccessDeniedException("校区资源不可访问");
    var read = filter(reader, resourceKind, "READ", "target.campus_id", "target.school_id");
    var maintain =
        filter(maintainer, resourceKind, "MAINTAIN", "target.campus_id", "target.school_id");
    var args = new ArrayList<Object>(List.of(schoolId, campusId));
    args.addAll(read.args());
    args.addAll(maintain.args());
    Boolean allowed =
        sql.fetchOne(
                "select exists(select 1 from (select ?::uuid school_id,?::uuid campus_id) target where true"
                    + read.sql()
                    + maintain.sql()
                    + ") as allowed",
                args.toArray())
            .get("allowed", Boolean.class);
    if (!Boolean.TRUE.equals(allowed)) throw new AccessDeniedException("校区资源范围不可访问");
  }
}
