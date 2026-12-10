package org.teraschool.organization.internal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.CampusGroups;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.BusinessAudit;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 校区分组的真实 PostgreSQL 用例实现。
 *
 * <p>分组属于学校，不是地理大区；校区通过 organization.unit.group_id 形成单值可选归组。读取沿用组织读取范围，
 * 写入沿用组织维护范围和机构写锁。分组停用只改分组自身状态，绝不级联修改校区；成员归组按校区逐项提交， 每项独立复查权限、学校状态、目标分组和版本，已有成功项不回滚。
 */
@Service
public class CampusGroupsService implements CampusGroups {
  private static final int MAX_BATCH = 500;
  private static final tools.jackson.databind.json.JsonMapper JSON =
      tools.jackson.databind.json.JsonMapper.builder().build();

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final BusinessAudit audit;
  private final SchoolWriteGuard schoolGuard;

  public CampusGroupsService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      BusinessAudit audit,
      SchoolWriteGuard schoolGuard) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.audit = audit;
    this.schoolGuard = schoolGuard;
  }

  @Override
  public List<CampusGroupView> list(UUID schoolId, boolean includeInactive) {
    var actor = actors.requireOrganizationReader();
    if (schoolId == null) throw new IllegalArgumentException("需要学校身份");
    requireSchool(actor, schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          // 一次读取分组和同校成员再按组聚合，避免每个分组各查一次成员形成 N+1。
          // 校区与分组都受租户 RLS 和学校条件约束；成员按名称、id 稳定排序。
          String condition = includeInactive ? "" : " and g.active";
          var rows =
              sql.fetch(
                  "select g.id,g.school_id,g.name,g.active,g.version,u.id as campus_id"
                      + " from organization.campus_group g"
                      + " left join organization.unit u"
                      + " on u.kind='CAMPUS' and u.group_id=g.id"
                      + " where g.school_id=?"
                      + condition
                      + " order by g.active desc,g.name,g.id,u.name,u.id",
                  schoolId);
          var groups = new LinkedHashMap<UUID, Record>();
          var members = new LinkedHashMap<UUID, List<UUID>>();
          for (var row : rows) {
            UUID groupId = row.get("id", UUID.class);
            groups.putIfAbsent(groupId, row);
            UUID campusId = row.get("campus_id", UUID.class);
            if (campusId != null)
              members.computeIfAbsent(groupId, key -> new ArrayList<>()).add(campusId);
          }
          return groups.values().stream()
              .map(row -> view(row, members.getOrDefault(row.get("id", UUID.class), List.of())))
              .toList();
        });
  }

  @Override
  public CampusGroupView create(UUID schoolId, CampusGroupCreate input) {
    var actor = actors.requireOrganizationMaintainer();
    if (schoolId == null || input == null || input.requestId() == null || input.name() == null)
      throw new IllegalArgumentException("需要学校、请求身份和分组名称");
    var name = validName(input.name());
    requireSchool(actor, schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          requireSchool(current, schoolId);
          schoolGuard.requireActive(schoolId);
          var key =
              "campus-group-create:"
                  + current.tenantId()
                  + ":"
                  + current.accountId()
                  + ":"
                  + input.requestId();
          sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", key);
          var previous =
              sql.fetchOne(
                  "select school_id,group_id,name from organization.campus_group_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  current.tenantId(),
                  current.accountId(),
                  input.requestId());
          if (previous != null) {
            if (!schoolId.equals(previous.get("school_id", UUID.class))
                || !name.equals(previous.get("name", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            // 与组织节点创建一致：重放返回最初创建结果，不把后来改名/停用的状态冒充首次结果。
            return new CampusGroupView(
                previous.get("group_id", UUID.class), schoolId, name, true, 0L, List.of());
          }
          var created =
              sql.fetchOne(
                  "insert into organization.campus_group(tenant_id,school_id,name)"
                      + " values (?,?,?) returning id,school_id,name,active,version",
                  current.tenantId(),
                  schoolId,
                  name);
          sql.execute(
              "insert into organization.campus_group_request"
                  + "(tenant_id,actor_id,request_id,school_id,group_id,name) values (?,?,?,?,?,?)",
              current.tenantId(),
              current.accountId(),
              input.requestId(),
              schoolId,
              created.get("id", UUID.class),
              name);
          audit.append(
              current.tenantId(),
              current.accountId(),
              "ORGANIZATION_CAMPUS_GROUP_CREATE",
              created.get("id", UUID.class),
              schoolId,
              null,
              name);
          return view(created);
        });
  }

  @Override
  public CampusGroupView rename(UUID groupId, CampusGroupUpdate input) {
    var actor = actors.requireOrganizationMaintainer();
    if (groupId == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.name() == null) throw new IllegalArgumentException("需要分组身份、版本和名称");
    var name = validName(input.name());
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          var row = groupRowForUpdate(groupId, current);
          var schoolId = row.get("school_id", UUID.class);
          requireSchool(current, schoolId);
          schoolGuard.requireActive(schoolId);
          if (row.get("version", Long.class).longValue() != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          var changed =
              sql.fetchOne(
                  "update organization.campus_group set name=?,version=version+1"
                      + " where id=? and version=? returning id,school_id,name,active,version",
                  name,
                  groupId,
                  input.expectedVersion());
          if (changed == null) throw new OrganizationConflict("VERSION_CONFLICT");
          audit.append(
              current.tenantId(),
              current.accountId(),
              "ORGANIZATION_CAMPUS_GROUP_UPDATE",
              groupId,
              schoolId,
              row.get("name", String.class),
              name);
          return view(changed);
        });
  }

  @Override
  public CampusGroupView changeStatus(UUID groupId, CampusGroupStatus input) {
    var actor = actors.requireOrganizationMaintainer();
    if (groupId == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.active() == null) throw new IllegalArgumentException("需要分组身份、版本和目标状态");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          var row = groupRowForUpdate(groupId, current);
          var schoolId = row.get("school_id", UUID.class);
          requireSchool(current, schoolId);
          schoolGuard.requireActive(schoolId);
          if (row.get("version", Long.class).longValue() != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          if (Boolean.TRUE.equals(row.get("active", Boolean.class)) == input.active()) {
            // 目标状态已达成时不递增版本，也不写审计；重复点击恢复/停用保持稳定结果。
            return view(row);
          }
          var changed =
              sql.fetchOne(
                  "update organization.campus_group set active=?,version=version+1"
                      + " where id=? and version=? returning id,school_id,name,active,version",
                  input.active(),
                  groupId,
                  input.expectedVersion());
          if (changed == null) throw new OrganizationConflict("VERSION_CONFLICT");
          audit.append(
              current.tenantId(),
              current.accountId(),
              "ORGANIZATION_CAMPUS_GROUP_STATUS",
              groupId,
              schoolId,
              row.get("name", String.class),
              row.get("name", String.class),
              statusJson(row),
              statusJson(changed));
          return view(changed);
        });
  }

  @Override
  public CampusGroupAssignmentResult assign(UUID schoolId, CampusGroupAssignment input) {
    var actor = actors.requireOrganizationMaintainer();
    if (schoolId == null || input == null) throw new IllegalArgumentException("需要学校和归组输入");
    var action = normalizeAction(input.action());
    var members = input.members();
    if (members == null || members.isEmpty() || members.size() > MAX_BATCH)
      throw new IllegalArgumentException("请选择 1–500 个校区");
    var seen = new HashSet<UUID>();
    for (var member : members) {
      if (member == null
          || member.campusId() == null
          || member.expectedVersion() == null
          || member.expectedVersion() < 0) throw new IllegalArgumentException("每个校区都需要身份和非负版本");
      if (!seen.add(member.campusId())) throw new IllegalArgumentException("校区重复");
    }
    if ("REMOVE".equals(action) && input.groupId() != null)
      throw new IllegalArgumentException("移出分组不能同时指定目标分组");
    if (!"REMOVE".equals(action) && input.groupId() == null)
      throw new IllegalArgumentException("加入或调整分组需要目标分组");
    requireSchool(actor, schoolId);

    var items = new ArrayList<CampusGroupAssignmentItem>();
    for (var member : members) {
      try {
        items.add(
            tx.execute(
                actor.tenantId(),
                () -> assignOne(actor.tenantId(), schoolId, action, input.groupId(), member)));
      } catch (AccessDeniedException denied) {
        items.add(failed(member.campusId(), "ACCESS_DENIED"));
      } catch (OrganizationConflict conflict) {
        items.add(failed(member.campusId(), conflict.code()));
      } catch (IllegalArgumentException invalid) {
        items.add(failed(member.campusId(), "INVALID_INPUT"));
      }
    }
    int succeeded = (int) items.stream().filter(CampusGroupAssignmentItem::ok).count();
    return new CampusGroupAssignmentResult(
        members.size(), succeeded, items.size() - succeeded, input.groupId(), items);
  }

  /** 调用方已开启租户事务；本方法取得机构锁并复查权限、学校、目标分组和校区版本。 */
  private CampusGroupAssignmentItem assignOne(
      UUID tenantId, UUID schoolId, String action, UUID groupId, CampusGroupMember member) {
    schoolGuard.lock(tenantId);
    var current = actors.requireOrganizationMaintainerInTransaction();
    requireSchool(current, schoolId);
    schoolGuard.requireActive(schoolId);
    var campus =
        sql.fetchOne(
            "select id,school_id,kind,group_id,version from organization.unit"
                + " where id=? for update",
            member.campusId());
    if (campus == null
        || !"CAMPUS".equals(campus.get("kind", String.class))
        || !schoolId.equals(campus.get("school_id", UUID.class)))
      throw new AccessDeniedException("校区不可访问");
    UUID before = campus.get("group_id", UUID.class);
    Boolean groupActive = null;
    if (groupId != null) {
      var group =
          sql.fetchOne(
              "select id,school_id,active from organization.campus_group"
                  + " where id=? and school_id=?",
              groupId,
              schoolId);
      if (group == null) throw new OrganizationConflict("GROUP_NOT_FOUND");
      groupActive = group.get("active", Boolean.class);
    }
    long version = campus.get("version", Long.class);
    if (Objects.equals(before, groupId)) {
      // 已经处于目标分组：幂等成功，不递增版本，也不会覆盖其他字段的并发变化。
      // 分组后来停用也不把这次已完成的归组重判为失败，避免重放把稳定成员关系说成未生效。
      return new CampusGroupAssignmentItem(member.campusId(), true, null, version, groupId);
    }
    if (groupId != null && !Boolean.TRUE.equals(groupActive))
      throw new OrganizationConflict("GROUP_INACTIVE");
    if (member.expectedVersion().longValue() != version)
      throw new OrganizationConflict("VERSION_CONFLICT");
    int changed =
        sql.execute(
            "update organization.unit set group_id=?,version=version+1"
                + " where id=? and version=? and kind='CAMPUS'",
            groupId,
            member.campusId(),
            version);
    if (changed != 1) throw new OrganizationConflict("VERSION_CONFLICT");
    long nextVersion = version + 1;
    String beforeName = before == null ? "未分组" : groupName(before);
    String afterName = groupId == null ? "未分组" : groupName(groupId);
    String detailBefore = assignmentJson(action, before);
    String detailAfter = assignmentJson(action, groupId);
    audit.append(
        current.tenantId(),
        current.accountId(),
        "ORGANIZATION_CAMPUS_GROUP_MEMBERS",
        member.campusId(),
        schoolId,
        beforeName,
        afterName,
        detailBefore,
        detailAfter);
    sql.execute(
        "insert into audit.resource_event"
            + "(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id)"
            + " values (?,?,?,?,'CAMPUS','GROUP',?::jsonb,?::jsonb,?)",
        current.tenantId(),
        current.accountId(),
        schoolId,
        member.campusId(),
        detailBefore,
        detailAfter,
        RequestTrace.id());
    return new CampusGroupAssignmentItem(member.campusId(), true, null, nextVersion, groupId);
  }

  private static CampusGroupAssignmentItem failed(UUID campusId, String code) {
    return new CampusGroupAssignmentItem(campusId, false, code, null, null);
  }

  private Record groupRowForUpdate(UUID groupId, Actor actor) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,active,version from organization.campus_group"
                + " where id=? for update",
            groupId);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("分组不可访问");
    return row;
  }

  private CampusGroupView view(Record row) {
    UUID id = row.get("id", UUID.class);
    return view(row, members(id));
  }

  /** 已有成员列表时直接构造视图；创建/改名/状态只涉及一个分组，成员查询不构成 N+1。 */
  private static CampusGroupView view(Record row, List<UUID> campusIds) {
    return new CampusGroupView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("active", Boolean.class),
        row.get("version", Long.class),
        campusIds);
  }

  private List<UUID> members(UUID groupId) {
    return sql.fetch(
            "select id from organization.unit where kind='CAMPUS' and group_id=?"
                + " order by name,id",
            groupId)
        .map(row -> row.get("id", UUID.class));
  }

  private String groupName(UUID groupId) {
    var row = sql.fetchOne("select name from organization.campus_group where id=?", groupId);
    return row == null ? "分组 " + groupId : row.get("name", String.class);
  }

  private static String normalizeAction(String action) {
    String normalized = Objects.toString(action, "").strip().toUpperCase(java.util.Locale.ROOT);
    if (!Set.of("JOIN", "ADJUST", "REMOVE").contains(normalized))
      throw new IllegalArgumentException("归组动作只能为加入、调整或移出");
    return normalized;
  }

  private static String validName(String name) {
    if (name.isBlank()
        || name.strip().length() > 100
        || name.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("分组名称须为 1–100 字符且不含控制字符");
    return name.strip();
  }

  private void requireSchool(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("学校不可访问");
  }

  private static String assignmentJson(String action, UUID groupId) {
    var map = new LinkedHashMap<String, Object>();
    map.put("action", action);
    map.put("groupId", groupId == null ? null : groupId.toString());
    return JSON.writeValueAsString(map);
  }

  private static String statusJson(Record row) {
    var map = new LinkedHashMap<String, Object>();
    map.put("active", row.get("active", Boolean.class));
    map.put("version", row.get("version", Long.class));
    return JSON.writeValueAsString(map);
  }
}
