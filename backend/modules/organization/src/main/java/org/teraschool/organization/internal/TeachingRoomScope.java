package org.teraschool.organization.internal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.RoomTeachingAccess;

/** 教务使用教室实体时，按教务动作应用角色中配置的教室校区范围。 */
@Component
final class TeachingRoomScope implements RoomTeachingAccess {
  private final CurrentActor actors;
  private final DSLContext sql;
  private final CampusResourceAccess campusAccess;

  TeachingRoomScope(CurrentActor actors, DSLContext sql, CampusResourceAccess campusAccess) {
    this.actors = actors;
    this.sql = sql;
    this.campusAccess = campusAccess;
  }

  @Override
  public List<Candidate> candidates(
      UUID schoolId, UUID campusId, Integer minimumCapacity, int limit, boolean maintenance) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (minimumCapacity != null && (minimumCapacity < 0 || minimumCapacity > 100000))
      throw new IllegalArgumentException("最小容量超出范围");
    if (limit < 1 || limit > 1000) throw new IllegalArgumentException("教室候选数量超出范围");
    String action = maintenance ? "TEACHING_MAINTAIN" : "TEACHING_READ";
    Actor actor = requireSchoolAction(action, schoolId);
    var read = filter(actor, "READ", action);
    var maintain = maintenance ? filter(actor, "MAINTAIN", action) : null;
    var args = new ArrayList<Object>();
    args.add(schoolId);
    args.add(campusId);
    args.add(campusId);
    args.add(minimumCapacity);
    args.add(minimumCapacity);
    args.addAll(read.args());
    if (maintain != null) args.addAll(maintain.args());
    args.add(limit);
    String scopeSql = read.sql() + (maintain == null ? "" : maintain.sql());
    return sql.fetch(
            "select r.id,r.name,r.code,r.capacity,r.active,r.effective_from,r.effective_to,"
                + "r.priority,c.name as campus_name from organization.room r"
                + " left join organization.unit c on c.id=r.campus_id and c.kind='CAMPUS'"
                + " where r.school_id=? and r.active and (?::uuid is null or r.campus_id=?)"
                + " and (?::integer is null or r.capacity is null or r.capacity>=?)"
                + scopeSql
                // 优先序由教务维护：同优先级再按名称稳定排序，保证自动选室结果可复现。
                + " order by r.priority,r.name,r.id limit ?",
            args.toArray())
        .map(
            row ->
                new Candidate(
                    row.get("id", UUID.class),
                    row.get("name", String.class),
                    row.get("code", String.class),
                    row.get("campus_name", String.class),
                    row.get("capacity", Integer.class),
                    Boolean.TRUE.equals(row.get("active", Boolean.class)),
                    row.get("effective_from", java.time.LocalDate.class),
                    row.get("effective_to", java.time.LocalDate.class),
                    row.get("priority", Integer.class)));
  }

  @Override
  public Set<UUID> accessibleRoomIds(UUID schoolId, Collection<UUID> roomIds, boolean maintenance) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    String action = maintenance ? "TEACHING_MAINTAIN" : "TEACHING_READ";
    Actor actor = requireSchoolAction(action, schoolId);
    if (roomIds == null || roomIds.isEmpty()) return Set.of();
    var ids = roomIds.stream().filter(id -> id != null).distinct().toList();
    if (ids.isEmpty()) return Set.of();
    if (ids.size() > 5000) throw new IllegalArgumentException("教室范围复核数量超出上限");
    var read = filter(actor, "READ", action);
    var maintain = maintenance ? filter(actor, "MAINTAIN", action) : null;
    var args = new ArrayList<Object>();
    args.add(schoolId);
    args.addAll(ids);
    args.addAll(read.args());
    if (maintain != null) args.addAll(maintain.args());
    String scopeSql = read.sql() + (maintain == null ? "" : maintain.sql());
    return sql.fetch(
            "select r.id from organization.room r where r.school_id=? and r.id in ("
                + marks(ids.size())
                + ")"
                + scopeSql,
            args.toArray())
        .intoSet(row -> row.get("id", UUID.class));
  }

  @Override
  public Set<UUID> visibleRoomIds(UUID schoolId, Collection<UUID> roomIds) {
    if (schoolId == null) return Set.of();
    if (roomIds == null || roomIds.isEmpty()) return Set.of();
    var ids = roomIds.stream().filter(id -> id != null).distinct().toList();
    if (ids.isEmpty()) return Set.of();
    if (ids.size() > 5000) throw new IllegalArgumentException("教室范围复核数量超出上限");
    for (boolean maintenance : List.of(false, true)) {
      String action = maintenance ? "TEACHING_MAINTAIN" : "TEACHING_READ";
      try {
        Actor actor = actors.requireActionInTransaction(action);
        if (actor.schools().contains(schoolId))
          return accessibleRoomIds(schoolId, ids, maintenance);
      } catch (AccessDeniedException ignored) {
        // 没有该项权限时继续尝试只读/维护的另一种入口。
      }
    }
    return Set.of();
  }

  @Override
  public void requireRoom(UUID schoolId, UUID roomId) {
    if (roomId == null || !accessibleRoomIds(schoolId, List.of(roomId), true).contains(roomId))
      throw new AccessDeniedException("教室不在当前教务维护范围");
  }

  @Override
  public void requireUnlinkedNameAllowed(UUID schoolId, String roomName) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (roomName == null || roomName.isBlank()) return;
    Actor actor = requireSchoolAction("TEACHING_MAINTAIN", schoolId);
    if (restricted(actor, schoolId, "MAINTAIN", "TEACHING_MAINTAIN"))
      throw new AccessDeniedException("配置教室校区范围后须选择范围内的实体教室");
  }

  @Override
  public boolean visibleUnlinkedName(UUID schoolId) {
    if (schoolId == null) return false;
    for (boolean maintenance : List.of(false, true)) {
      String action = maintenance ? "TEACHING_MAINTAIN" : "TEACHING_READ";
      try {
        Actor actor = actors.requireActionInTransaction(action);
        if (actor.schools().contains(schoolId))
          return !restricted(actor, schoolId, maintenance ? "MAINTAIN" : "READ", action);
      } catch (AccessDeniedException ignored) {
        // 没有该项权限时继续尝试另一种入口。
      }
    }
    return false;
  }

  private boolean restricted(Actor actor, UUID schoolId, String access, String action) {
    Boolean restricted =
        sql.fetchOne(
                "select exists (select 1 from identity.account_role scoped_assignment"
                    + " join identity.permission_role scoped_role on scoped_role.tenant_id=scoped_assignment.tenant_id"
                    + " and scoped_role.id=scoped_assignment.role_id and scoped_role.active"
                    + " join identity.role_action scoped_action on scoped_action.tenant_id=scoped_role.tenant_id"
                    + " and scoped_action.role_id=scoped_role.id and scoped_action.action=?"
                    + " and scoped_action.effect='ALLOW'"
                    + " join identity.role_campus_scope configured on configured.tenant_id=scoped_assignment.tenant_id"
                    + " and configured.role_id=scoped_assignment.role_id and configured.school_id=scoped_assignment.school_id"
                    + " and configured.resource_kind='ROOM' and configured.access_level=?"
                    + " where scoped_assignment.tenant_id=? and scoped_assignment.account_id=?"
                    + " and scoped_assignment.school_id=?)"
                    + " and not exists (select 1 from identity.account_permission direct_grant"
                    + " where direct_grant.tenant_id=? and direct_grant.account_id=?"
                    + " and direct_grant.school_id=? and direct_grant.action=?"
                    + " and direct_grant.effect='ALLOW')"
                    + " and not exists (select 1 from identity.account admin"
                    + " where admin.tenant_id=? and admin.id=? and admin.tenant_admin)"
                    + " and not exists (select 1 from identity.account_role broad_assignment"
                    + " join identity.permission_role broad_role on broad_role.tenant_id=broad_assignment.tenant_id"
                    + " and broad_role.id=broad_assignment.role_id and broad_role.active"
                    + " join identity.role_action broad_action on broad_action.tenant_id=broad_role.tenant_id"
                    + " and broad_action.role_id=broad_role.id and broad_action.action=?"
                    + " and broad_action.effect='ALLOW'"
                    + " where broad_assignment.tenant_id=? and broad_assignment.account_id=?"
                    + " and broad_assignment.school_id=? and not exists (select 1"
                    + " from identity.role_campus_scope broad_scope where broad_scope.tenant_id=broad_assignment.tenant_id"
                    + " and broad_scope.role_id=broad_assignment.role_id and broad_scope.school_id=broad_assignment.school_id"
                    + " and broad_scope.resource_kind='ROOM' and broad_scope.access_level=?))"
                    + " as restricted",
                action,
                access,
                actor.tenantId(),
                actor.accountId(),
                schoolId,
                actor.tenantId(),
                actor.accountId(),
                schoolId,
                action,
                actor.tenantId(),
                actor.accountId(),
                action,
                actor.tenantId(),
                actor.accountId(),
                schoolId,
                access)
            .get("restricted", Boolean.class);
    return Boolean.TRUE.equals(restricted);
  }

  private Actor requireSchoolAction(String action, UUID schoolId) {
    Actor actor = actors.requireActionInTransaction(action);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的教务权限");
    return actor;
  }

  private CampusResourceAccess.Filter filter(Actor actor, String access, String action) {
    return campusAccess.filterForAction(
        actor, "ROOM", access, action, "r.campus_id", "r.school_id");
  }

  private static String marks(int size) {
    return String.join(",", java.util.Collections.nCopies(size, "?"));
  }
}
