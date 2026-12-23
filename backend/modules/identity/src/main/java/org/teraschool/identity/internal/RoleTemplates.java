package org.teraschool.identity.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.*;
import org.teraschool.identity.api.RoleTemplateManagement.*;
import org.teraschool.platform.api.RequestTrace;
import tools.jackson.databind.json.JsonMapper;

/** 共享角色影响的账号以SQL集合检查，不逐账号加载，停用/启用也走相同保护。 */
@Service
public class RoleTemplates
    implements RoleCurriculumScopeManagement, RoleSupervisionScopeManagement {
  private final AccountAuthorizations authorization;
  private final DSLContext sql;
  private final JsonMapper json = JsonMapper.builder().build();

  private record ScopeKey(String resourceKind, UUID schoolId) {}

  private static final class TeamScopeMembers {
    final List<UUID> readers = new ArrayList<>();
    final List<UUID> maintainers = new ArrayList<>();
  }

  private static final class CampusScopeMembers {
    String readMode;
    String maintainMode;
    final List<UUID> readers = new ArrayList<>();
    final List<UUID> maintainers = new ArrayList<>();
  }

  private static final class DepartmentScopeMembers {
    String readMode;
    String maintainMode;
    boolean readIncludeSubdepartments;
    boolean maintainIncludeSubdepartments;
    final List<UUID> readers = new ArrayList<>();
    final List<UUID> maintainers = new ArrayList<>();
  }

  private static final class CustomerSourceScopeMembers {
    String readMode;
    String maintainMode;
    boolean readIncludeUncategorized;
    boolean maintainIncludeUncategorized;
    final List<UUID> readers = new ArrayList<>();
    final List<UUID> maintainers = new ArrayList<>();
  }

  private static final class AmountTypeScopeMembers {
    String readMode;
    String maintainMode;
    final List<String> readers = new ArrayList<>();
    final List<String> maintainers = new ArrayList<>();
  }

  private static final class ChannelEntityScopeMembers {
    String readMode;
    String maintainMode;
    final List<UUID> readers = new ArrayList<>();
    final List<UUID> maintainers = new ArrayList<>();
  }

  private static final class CurriculumScopeMembers {
    String readMode;
    String maintainMode;
    final List<UUID> readers = new ArrayList<>();
    final List<UUID> maintainers = new ArrayList<>();
  }

  private static final class SupervisionScopeMembers {
    boolean readIncludeIndirect;
    boolean maintainIncludeIndirect;
  }

  public RoleTemplates(AccountAuthorizations authorization, DSLContext sql) {
    this.authorization = authorization;
    this.sql = sql;
  }

  private String slots(Set<UUID> ids) {
    // 与授权管理同一处理：空范围不能拼成 in ()（语法错误），用零行子查询表达空集。
    if (ids.isEmpty()) return "select null::uuid where false";
    return String.join(",", Collections.nCopies(ids.size(), "?"));
  }

  private String search(String value) {
    if (value == null || value.length() > 100) throw new IllegalArgumentException("检索最长100字符");
    return "%" + value.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  // 检查所有使用该模板的账号完整原始学校配置。该集合包含所有有效学校的上界，
  // 因而同样约束修改前后有效范围，即使旧DENY暂时遮住外校ALLOW也不能越权维护。
  private String outside(String role, Set<UUID> scope) {
    String in = slots(scope);
    return "(exists(select 1 from identity.account_role affected where affected.role_id="
        + role
        + " and ("
        + "exists(select 1 from identity.account_permission p where p.account_id=affected.account_id and p.school_id is not null and p.school_id not in ("
        + in
        + ")) or "
        + "exists(select 1 from identity.account_role m where m.account_id=affected.account_id and m.school_id not in ("
        + in
        + ")))) or exists(select 1 from identity.role_team_member team where team.role_id="
        + role
        + " and team.school_id not in ("
        + in
        + ")) or exists(select 1 from identity.role_campus_scope campus where campus.role_id="
        + role
        + " and campus.school_id not in ("
        + in
        + ")) or exists(select 1 from identity.role_department_scope department where department.role_id="
        + role
        + " and department.school_id not in ("
        + in
        + ")) or exists(select 1 from identity.role_channel_scope channel_scope where channel_scope.role_id="
        + role
        + " and channel_scope.school_id not in ("
        + in
        + ")) or exists(select 1 from identity.role_curriculum_scope curriculum_scope where curriculum_scope.role_id="
        + role
        + " and curriculum_scope.school_id not in ("
        + in
        + ")) or exists(select 1 from identity.role_supervision_scope supervision_scope where supervision_scope.role_id="
        + role
        + " and supervision_scope.school_id not in ("
        + in
        + ")))";
  }

  private void boundary(UUID role, CurrentPermissions actor) {
    var args = new ArrayList<Object>();
    args.add(role);
    args.addAll(actor.manageableSchoolIds());
    args.addAll(actor.manageableSchoolIds());
    args.add(role);
    args.addAll(actor.manageableSchoolIds());
    args.add(role);
    args.addAll(actor.manageableSchoolIds());
    args.add(role);
    args.addAll(actor.manageableSchoolIds());
    args.add(role);
    args.addAll(actor.manageableSchoolIds());
    args.add(role);
    args.addAll(actor.manageableSchoolIds());
    args.add(role);
    args.addAll(actor.manageableSchoolIds());
    if (sql.fetchOne(
            "select " + outside("?", actor.manageableSchoolIds()) + " as forbidden", args.toArray())
        .get("forbidden", Boolean.class)) throw new AccessDeniedException("角色影响账号超出委派范围");
  }

  public List<RoleSummary> listRoles(String search, boolean includeInactive) {
    return authorization.managed(
        actor -> {
          var args = new ArrayList<Object>();
          args.add(includeInactive);
          args.add(search(search));
          args.add(search(search));
          args.addAll(actor.manageableSchoolIds());
          args.addAll(actor.manageableSchoolIds());
          args.addAll(actor.manageableSchoolIds());
          args.addAll(actor.manageableSchoolIds());
          args.addAll(actor.manageableSchoolIds());
          args.addAll(actor.manageableSchoolIds());
          args.addAll(actor.manageableSchoolIds());
          args.addAll(actor.manageableSchoolIds());
          return sql.fetch(
                  "select r.id,r.code,r.name,r.active,r.version from identity.permission_role r where (? or r.active) and (r.name ilike ? escape '!' or r.code ilike ? escape '!') and not "
                      + outside("r.id", actor.manageableSchoolIds())
                      + " order by r.name,r.id limit 20",
                  args.toArray())
              .map(
                  r ->
                      new RoleSummary(
                          r.get("id", UUID.class),
                          r.get("code", String.class),
                          r.get("name", String.class),
                          r.get("active", Boolean.class),
                          r.get("version", Long.class)));
        });
  }

  private RoleTemplate load(UUID id) {
    if (id == null) throw new IllegalArgumentException("缺少角色");
    var role =
        sql.fetchOne(
            "select id,code,name,active,version from identity.permission_role where id=?", id);
    if (role == null) throw new AccessDeniedException("角色不可管理");
    var actions =
        sql.fetch(
                "select action,effect from identity.role_action where role_id=? order by action,effect",
                id)
            .map(r -> new RoleAction(r.get("action", String.class), r.get("effect", String.class)));
    var scopes = new LinkedHashMap<ScopeKey, TeamScopeMembers>();
    sql.fetch(
            "select configured.resource_kind,configured.school_id,configured.access_level,"
                + "member.member_account_id from identity.role_team_scope configured "
                + "left join identity.role_team_member member on member.tenant_id=configured.tenant_id "
                + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                + "and member.resource_kind=configured.resource_kind "
                + "and member.access_level=configured.access_level "
                + "where configured.role_id=? order by configured.resource_kind,configured.school_id,"
                + "configured.access_level,member.member_account_id",
            id)
        .forEach(
            row -> {
              var key =
                  new ScopeKey(
                      row.get("resource_kind", String.class), row.get("school_id", UUID.class));
              var members = scopes.computeIfAbsent(key, ignored -> new TeamScopeMembers());
              var accountId = row.get("member_account_id", UUID.class);
              if (accountId != null) {
                if ("READ".equals(row.get("access_level", String.class)))
                  members.readers.add(accountId);
                else members.maintainers.add(accountId);
              }
            });
    var teamScopes =
        scopes.entrySet().stream()
            .map(
                entry ->
                    new TeamScope(
                        entry.getKey().resourceKind(),
                        entry.getKey().schoolId(),
                        entry.getValue().readers,
                        entry.getValue().maintainers))
            .toList();
    var campusScopeRows = new LinkedHashMap<ScopeKey, CampusScopeMembers>();
    sql.fetch(
            "select configured.resource_kind,configured.school_id,configured.access_level,"
                + "configured.scope_mode,member.campus_id from identity.role_campus_scope configured "
                + "left join identity.role_campus_member member on member.tenant_id=configured.tenant_id "
                + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                + "and member.resource_kind=configured.resource_kind and member.access_level=configured.access_level "
                + "where configured.role_id=? order by configured.resource_kind,configured.school_id,"
                + "configured.access_level,member.campus_id",
            id)
        .forEach(
            row -> {
              var key =
                  new ScopeKey(
                      row.get("resource_kind", String.class), row.get("school_id", UUID.class));
              var members =
                  campusScopeRows.computeIfAbsent(key, ignored -> new CampusScopeMembers());
              var accessLevel = row.get("access_level", String.class);
              var mode = row.get("scope_mode", String.class);
              var campusId = row.get("campus_id", UUID.class);
              if ("READ".equals(accessLevel)) {
                members.readMode = mode;
                if (campusId != null) members.readers.add(campusId);
              } else {
                members.maintainMode = mode;
                if (campusId != null) members.maintainers.add(campusId);
              }
            });
    var campusScopes =
        campusScopeRows.entrySet().stream()
            .map(
                entry ->
                    new CampusScope(
                        entry.getKey().resourceKind(),
                        entry.getKey().schoolId(),
                        entry.getValue().readMode,
                        entry.getValue().readers,
                        entry.getValue().maintainMode,
                        entry.getValue().maintainers))
            .toList();
    var departmentScopeRows = new LinkedHashMap<ScopeKey, DepartmentScopeMembers>();
    sql.fetch(
            "select configured.resource_kind,configured.school_id,configured.access_level,"
                + "configured.scope_mode,member.department_id,member.include_subdepartments "
                + "from identity.role_department_scope configured "
                + "left join identity.role_department_member member on member.tenant_id=configured.tenant_id "
                + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                + "and member.resource_kind=configured.resource_kind and member.access_level=configured.access_level "
                + "where configured.role_id=? order by configured.resource_kind,configured.school_id,"
                + "configured.access_level,member.department_id",
            id)
        .forEach(
            row -> {
              var key =
                  new ScopeKey(
                      row.get("resource_kind", String.class), row.get("school_id", UUID.class));
              var members =
                  departmentScopeRows.computeIfAbsent(key, ignored -> new DepartmentScopeMembers());
              var accessLevel = row.get("access_level", String.class);
              var mode = row.get("scope_mode", String.class);
              var departmentId = row.get("department_id", UUID.class);
              if ("READ".equals(accessLevel)) {
                members.readMode = mode;
                if (departmentId != null) {
                  members.readers.add(departmentId);
                  members.readIncludeSubdepartments |=
                      Boolean.TRUE.equals(row.get("include_subdepartments", Boolean.class));
                }
              } else {
                members.maintainMode = mode;
                if (departmentId != null) {
                  members.maintainers.add(departmentId);
                  members.maintainIncludeSubdepartments |=
                      Boolean.TRUE.equals(row.get("include_subdepartments", Boolean.class));
                }
              }
            });
    var departmentScopes =
        departmentScopeRows.entrySet().stream()
            .map(
                entry ->
                    new DepartmentScope(
                        entry.getKey().resourceKind(),
                        entry.getKey().schoolId(),
                        entry.getValue().readMode,
                        entry.getValue().readers,
                        entry.getValue().readIncludeSubdepartments,
                        entry.getValue().maintainMode,
                        entry.getValue().maintainers,
                        entry.getValue().maintainIncludeSubdepartments))
            .toList();
    var customerSourceScopeRows = new LinkedHashMap<UUID, CustomerSourceScopeMembers>();
    sql.fetch(
            "select configured.school_id,configured.access_level,configured.scope_mode,"
                + "configured.include_uncategorized,member.category_id "
                + "from identity.role_customer_source_scope configured "
                + "left join identity.role_customer_source_member member on member.tenant_id=configured.tenant_id "
                + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                + "and member.access_level=configured.access_level "
                + "where configured.role_id=? order by configured.school_id,configured.access_level,member.category_id",
            id)
        .forEach(
            row -> {
              var members =
                  customerSourceScopeRows.computeIfAbsent(
                      row.get("school_id", UUID.class),
                      ignored -> new CustomerSourceScopeMembers());
              var accessLevel = row.get("access_level", String.class);
              var mode = row.get("scope_mode", String.class);
              var includeUncategorized =
                  Boolean.TRUE.equals(row.get("include_uncategorized", Boolean.class));
              var categoryId = row.get("category_id", UUID.class);
              if ("READ".equals(accessLevel)) {
                members.readMode = mode;
                members.readIncludeUncategorized = includeUncategorized;
                if (categoryId != null) members.readers.add(categoryId);
              } else {
                members.maintainMode = mode;
                members.maintainIncludeUncategorized = includeUncategorized;
                if (categoryId != null) members.maintainers.add(categoryId);
              }
            });
    var customerSourceScopes =
        customerSourceScopeRows.entrySet().stream()
            .map(
                entry ->
                    new CustomerSourceScope(
                        entry.getKey(),
                        entry.getValue().readMode,
                        entry.getValue().readers,
                        entry.getValue().readIncludeUncategorized,
                        entry.getValue().maintainMode,
                        entry.getValue().maintainers,
                        entry.getValue().maintainIncludeUncategorized))
            .toList();
    var amountTypeScopeRows = new LinkedHashMap<UUID, AmountTypeScopeMembers>();
    sql.fetch(
            "select configured.school_id,configured.access_level,configured.scope_mode,member.item_code "
                + "from identity.role_amount_type_scope configured "
                + "left join identity.role_amount_type_member member on member.tenant_id=configured.tenant_id "
                + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                + "and member.access_level=configured.access_level "
                + "where configured.role_id=? order by configured.school_id,configured.access_level,member.item_code",
            id)
        .forEach(
            row -> {
              var members =
                  amountTypeScopeRows.computeIfAbsent(
                      row.get("school_id", UUID.class), ignored -> new AmountTypeScopeMembers());
              var accessLevel = row.get("access_level", String.class);
              var mode = row.get("scope_mode", String.class);
              var itemCode = row.get("item_code", String.class);
              if ("READ".equals(accessLevel)) {
                members.readMode = mode;
                if (itemCode != null) members.readers.add(itemCode);
              } else {
                members.maintainMode = mode;
                if (itemCode != null) members.maintainers.add(itemCode);
              }
            });
    var amountTypeScopes =
        amountTypeScopeRows.entrySet().stream()
            .map(
                entry ->
                    new AmountTypeScope(
                        entry.getKey(),
                        entry.getValue().readMode,
                        entry.getValue().readers,
                        entry.getValue().maintainMode,
                        entry.getValue().maintainers))
            .toList();
    var channelEntityScopeRows = new LinkedHashMap<UUID, ChannelEntityScopeMembers>();
    sql.fetch(
            "select configured.school_id,configured.access_level,configured.scope_mode,member.channel_id "
                + "from identity.role_channel_scope configured "
                + "left join identity.role_channel_member member on member.tenant_id=configured.tenant_id "
                + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                + "and member.access_level=configured.access_level "
                + "where configured.role_id=? order by configured.school_id,configured.access_level,member.channel_id",
            id)
        .forEach(
            row -> {
              var members =
                  channelEntityScopeRows.computeIfAbsent(
                      row.get("school_id", UUID.class), ignored -> new ChannelEntityScopeMembers());
              var accessLevel = row.get("access_level", String.class);
              var mode = row.get("scope_mode", String.class);
              var channelId = row.get("channel_id", UUID.class);
              if ("READ".equals(accessLevel)) {
                members.readMode = mode;
                if (channelId != null) members.readers.add(channelId);
              } else {
                members.maintainMode = mode;
                if (channelId != null) members.maintainers.add(channelId);
              }
            });
    var channelEntityScopes =
        channelEntityScopeRows.entrySet().stream()
            .map(
                entry ->
                    new ChannelEntityScope(
                        entry.getKey(),
                        entry.getValue().readMode,
                        entry.getValue().readers,
                        entry.getValue().maintainMode,
                        entry.getValue().maintainers))
            .toList();
    int accounts =
        sql.fetchOne(
                "select count(distinct account_id)::integer as total from identity.account_role where role_id=?",
                id)
            .get("total", Integer.class);
    return new RoleTemplate(
        id,
        role.get("code", String.class),
        role.get("name", String.class),
        role.get("active", Boolean.class),
        role.get("version", Long.class),
        actions,
        accounts,
        teamScopes,
        campusScopes,
        departmentScopes,
        customerSourceScopes,
        amountTypeScopes,
        channelEntityScopes);
  }

  public RoleTemplate getRole(UUID id) {
    return authorization.managed(
        actor -> {
          boundary(id, actor);
          return load(id);
        });
  }

  private String name(String value) {
    if (value == null) throw new IllegalArgumentException("需要角色名称");
    String result = value.strip();
    if (result.isEmpty()
        || result.length() > 100
        || result.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("名称需为1到100字符且不含控制字符");
    return result;
  }

  private List<RoleAction> actions(List<RoleAction> values) {
    if (values == null || values.size() > PermissionRules.ACTIONS.size() * 2)
      throw new IllegalArgumentException("需要完整动作集合，动作数量超出目录范围");
    for (var r : values)
      if (r == null
          || !PermissionRules.ACTIONS.contains(Objects.toString(r.action(), ""))
          || !Set.of("ALLOW", "DENY").contains(Objects.toString(r.effect(), "")))
        throw new IllegalArgumentException("无效角色动作");
    if (new HashSet<>(values).size() != values.size()) throw new IllegalArgumentException("重复角色动作");
    return values.stream()
        .sorted(Comparator.comparing(RoleAction::action).thenComparing(RoleAction::effect))
        .toList();
  }

  private void writeActions(UUID tenant, UUID role, List<RoleAction> actions) {
    sql.execute("delete from identity.role_action where role_id=?", role);
    var batch =
        sql.batch(
            "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,?)");
    for (var r : actions) batch.bind(tenant, role, r.action(), r.effect());
    if (!actions.isEmpty()) batch.execute();
  }

  private List<TeamScope> teamScopes(List<TeamScope> values, CurrentPermissions actor) {
    if (values == null || values.size() > 200) throw new IllegalArgumentException("团队范围最多200项");
    var result = new ArrayList<TeamScope>();
    var keys = new HashSet<ScopeKey>();
    var accountIds = new LinkedHashSet<UUID>();
    for (var value : values) {
      if (value == null
          || value.schoolId() == null
          || !actor.manageableSchoolIds().contains(value.schoolId())
          || !Set.of("CUSTOMER", "STUDENT").contains(Objects.toString(value.resourceKind(), "")))
        throw new AccessDeniedException("当前仅支持为可管理学校配置客户或学员团队范围");
      var key = new ScopeKey(value.resourceKind(), value.schoolId());
      if (!keys.add(key)) throw new IllegalArgumentException("同一资源和学校只能配置一组团队范围");
      var readers = memberIds(value.readAccountIds());
      var maintainers = memberIds(value.maintainAccountIds());
      accountIds.addAll(readers);
      accountIds.addAll(maintainers);
      if (accountIds.size() > 5000) throw new IllegalArgumentException("角色团队成员总数不能超过5000");
      result.add(new TeamScope(value.resourceKind(), value.schoolId(), readers, maintainers));
    }
    if (!accountIds.isEmpty()) {
      var args = new ArrayList<Object>();
      args.add(actor.tenantId());
      args.addAll(accountIds);
      var activeCount =
          sql.fetchOne(
                  "select count(*)::integer as total from identity.account where tenant_id=? and active and id in ("
                      + String.join(",", Collections.nCopies(accountIds.size(), "?"))
                      + ")",
                  args.toArray())
              .get("total", Integer.class);
      if (activeCount != accountIds.size()) throw new IllegalArgumentException("团队成员必须是本租户内的启用账号");
    }
    return result.stream()
        .sorted(Comparator.comparing(TeamScope::resourceKind).thenComparing(TeamScope::schoolId))
        .toList();
  }

  private List<UUID> memberIds(List<UUID> values) {
    if (values == null || values.size() > 250) throw new IllegalArgumentException("每个团队范围最多250名成员");
    if (values.stream().anyMatch(Objects::isNull) || new HashSet<>(values).size() != values.size())
      throw new IllegalArgumentException("团队成员账号缺失或重复");
    return values.stream().sorted().toList();
  }

  private List<UUID> campusIds(List<UUID> values, UUID tenant, UUID school) {
    if (values == null || values.size() > 5000) throw new IllegalArgumentException("每个校区范围最多5000项");
    if (values.stream().anyMatch(Objects::isNull) || new HashSet<>(values).size() != values.size())
      throw new IllegalArgumentException("校区范围缺失或重复");
    if (values.isEmpty()) return List.of();
    var args = new ArrayList<Object>();
    args.add(tenant);
    args.add(school);
    args.addAll(values);
    int count =
        sql.fetchOne(
                "select count(*)::integer as total from organization.unit where tenant_id=? and school_id=? and kind='CAMPUS' and id in ("
                    + String.join(",", Collections.nCopies(values.size(), "?"))
                    + ")",
                args.toArray())
            .get("total", Integer.class);
    if (count != values.size()) throw new IllegalArgumentException("校区必须属于所选学校");
    return values.stream().sorted().toList();
  }

  private List<UUID> currentCampusIds(UUID tenant, UUID school) {
    return sql.fetch(
            "select id from organization.unit where tenant_id=? and school_id=? and kind='CAMPUS' order by id",
            tenant,
            school)
        .map(row -> row.get("id", UUID.class));
  }

  private List<UUID> resolvedCampusIds(
      String mode,
      List<UUID> submittedIds,
      UUID tenant,
      UUID school,
      String previousMode,
      List<UUID> previousIds) {
    if (!Set.of("SELECTED", "ALL_CURRENT", "ALL_CURRENT_AND_FUTURE")
        .contains(Objects.toString(mode, ""))) throw new IllegalArgumentException("校区范围模式无效");
    var selectedIds = campusIds(submittedIds, tenant, school);
    return switch (mode) {
      case "SELECTED" -> selectedIds;
      case "ALL_CURRENT" ->
          "ALL_CURRENT".equals(previousMode) ? previousIds : currentCampusIds(tenant, school);
      case "ALL_CURRENT_AND_FUTURE" -> {
        if (!selectedIds.isEmpty()) throw new IllegalArgumentException("动态全部校区范围不能附带校区列表");
        yield List.of();
      }
      default -> throw new IllegalArgumentException("校区范围模式无效");
    };
  }

  private List<CampusScope> campusScopes(
      List<CampusScope> values, CurrentPermissions actor, List<CampusScope> previousScopes) {
    if (values == null || values.size() > 200) throw new IllegalArgumentException("校区范围最多200项");
    var previous = new HashMap<ScopeKey, CampusScope>();
    for (var scope : previousScopes)
      previous.put(new ScopeKey(scope.resourceKind(), scope.schoolId()), scope);
    var result = new ArrayList<CampusScope>();
    var keys = new HashSet<ScopeKey>();
    for (var value : values) {
      if (value == null
          || value.schoolId() == null
          || !actor.manageableSchoolIds().contains(value.schoolId())
          || !Set.of("STUDENT", "EMPLOYEE", "ROOM").contains(value.resourceKind()))
        throw new AccessDeniedException("当前仅支持为可管理学校配置学员、员工或教室校区范围");
      var key = new ScopeKey(value.resourceKind(), value.schoolId());
      if (!keys.add(key)) throw new IllegalArgumentException("同一资源和学校只能配置一组校区范围");
      var old = previous.get(key);
      var readIds =
          resolvedCampusIds(
              value.readMode(),
              value.readCampusIds(),
              actor.tenantId(),
              value.schoolId(),
              old == null ? null : old.readMode(),
              old == null ? List.of() : old.readCampusIds());
      var maintainIds =
          resolvedCampusIds(
              value.maintainMode(),
              value.maintainCampusIds(),
              actor.tenantId(),
              value.schoolId(),
              old == null ? null : old.maintainMode(),
              old == null ? List.of() : old.maintainCampusIds());
      result.add(
          new CampusScope(
              value.resourceKind(),
              value.schoolId(),
              value.readMode(),
              readIds,
              value.maintainMode(),
              maintainIds));
    }
    return result.stream()
        .sorted(
            Comparator.comparing(CampusScope::resourceKind).thenComparing(CampusScope::schoolId))
        .toList();
  }

  private List<CampusScope> canonicalCampusScopeInput(List<CampusScope> values) {
    if (values == null) return List.of();
    return values.stream()
        .map(
            scope ->
                new CampusScope(
                    scope.resourceKind(),
                    scope.schoolId(),
                    scope.readMode(),
                    "SELECTED".equals(scope.readMode())
                        ? scope.readCampusIds().stream().sorted().toList()
                        : List.of(),
                    scope.maintainMode(),
                    "SELECTED".equals(scope.maintainMode())
                        ? scope.maintainCampusIds().stream().sorted().toList()
                        : List.of()))
        .sorted(
            Comparator.comparing(CampusScope::resourceKind).thenComparing(CampusScope::schoolId))
        .toList();
  }

  private List<UUID> departmentIds(List<UUID> values, UUID tenant, UUID school) {
    if (values == null || values.size() > 5000) throw new IllegalArgumentException("每个部门范围最多5000项");
    if (values.stream().anyMatch(Objects::isNull) || new HashSet<>(values).size() != values.size())
      throw new IllegalArgumentException("部门范围缺失或重复");
    if (values.isEmpty()) return List.of();
    var args = new ArrayList<Object>();
    args.add(tenant);
    args.add(school);
    args.addAll(values);
    int count =
        sql.fetchOne(
                "select count(*)::integer as total from organization.unit where tenant_id=? and school_id=? and kind='DEPARTMENT' and deleted_at is null and id in ("
                    + String.join(",", Collections.nCopies(values.size(), "?"))
                    + ")",
                args.toArray())
            .get("total", Integer.class);
    if (count != values.size()) throw new IllegalArgumentException("部门必须属于所选学校");
    return values.stream().sorted().toList();
  }

  private List<UUID> currentDepartmentIds(UUID tenant, UUID school) {
    return sql.fetch(
            "select id from organization.unit where tenant_id=? and school_id=? and kind='DEPARTMENT' and deleted_at is null order by id",
            tenant,
            school)
        .map(row -> row.get("id", UUID.class));
  }

  private List<UUID> resolvedDepartmentIds(
      String mode,
      List<UUID> submittedIds,
      UUID tenant,
      UUID school,
      String previousMode,
      List<UUID> previousIds) {
    if (!Set.of("SELECTED", "ALL_CURRENT", "ALL_CURRENT_AND_FUTURE")
        .contains(Objects.toString(mode, ""))) throw new IllegalArgumentException("部门范围模式无效");
    var selectedIds = departmentIds(submittedIds, tenant, school);
    return switch (mode) {
      case "SELECTED" -> selectedIds;
      case "ALL_CURRENT" ->
          "ALL_CURRENT".equals(previousMode) ? previousIds : currentDepartmentIds(tenant, school);
      case "ALL_CURRENT_AND_FUTURE" -> {
        if (!selectedIds.isEmpty()) throw new IllegalArgumentException("动态全部部门范围不能附带部门列表");
        yield List.of();
      }
      default -> throw new IllegalArgumentException("部门范围模式无效");
    };
  }

  private List<DepartmentScope> departmentScopes(
      List<DepartmentScope> values,
      CurrentPermissions actor,
      List<DepartmentScope> previousScopes) {
    if (values == null || values.size() > 200) throw new IllegalArgumentException("部门范围最多200项");
    var previous = new HashMap<ScopeKey, DepartmentScope>();
    for (var scope : previousScopes)
      previous.put(new ScopeKey(scope.resourceKind(), scope.schoolId()), scope);
    var result = new ArrayList<DepartmentScope>();
    var keys = new HashSet<ScopeKey>();
    for (var value : values) {
      if (value == null
          || value.schoolId() == null
          || !actor.manageableSchoolIds().contains(value.schoolId())
          || !Set.of("EMPLOYEE", "STUDENT", "CUSTOMER")
              .contains(Objects.toString(value.resourceKind(), "")))
        throw new AccessDeniedException("当前仅支持为可管理学校配置员工、学员负责人或客户负责人部门范围");
      var key = new ScopeKey(value.resourceKind(), value.schoolId());
      if (!keys.add(key)) throw new IllegalArgumentException("同一资源和学校只能配置一组部门范围");
      var old = previous.get(key);
      var readIds =
          resolvedDepartmentIds(
              value.readMode(),
              value.readDepartmentIds(),
              actor.tenantId(),
              value.schoolId(),
              old == null ? null : old.readMode(),
              old == null ? List.of() : old.readDepartmentIds());
      var maintainIds =
          resolvedDepartmentIds(
              value.maintainMode(),
              value.maintainDepartmentIds(),
              actor.tenantId(),
              value.schoolId(),
              old == null ? null : old.maintainMode(),
              old == null ? List.of() : old.maintainDepartmentIds());
      result.add(
          new DepartmentScope(
              value.resourceKind(),
              value.schoolId(),
              value.readMode(),
              readIds,
              "SELECTED".equals(value.readMode())
                  && value.readIncludeSubdepartments()
                  && !readIds.isEmpty(),
              value.maintainMode(),
              maintainIds,
              "SELECTED".equals(value.maintainMode())
                  && value.maintainIncludeSubdepartments()
                  && !maintainIds.isEmpty()));
    }
    return result.stream()
        .sorted(
            Comparator.comparing(DepartmentScope::resourceKind)
                .thenComparing(DepartmentScope::schoolId))
        .toList();
  }

  private List<DepartmentScope> canonicalDepartmentScopeInput(List<DepartmentScope> values) {
    if (values == null) return List.of();
    return values.stream()
        .map(
            scope ->
                new DepartmentScope(
                    scope.resourceKind(),
                    scope.schoolId(),
                    scope.readMode(),
                    "SELECTED".equals(scope.readMode())
                        ? scope.readDepartmentIds().stream().sorted().toList()
                        : List.of(),
                    "SELECTED".equals(scope.readMode()) && scope.readIncludeSubdepartments(),
                    scope.maintainMode(),
                    "SELECTED".equals(scope.maintainMode())
                        ? scope.maintainDepartmentIds().stream().sorted().toList()
                        : List.of(),
                    "SELECTED".equals(scope.maintainMode())
                        && scope.maintainIncludeSubdepartments()))
        .sorted(
            Comparator.comparing(DepartmentScope::resourceKind)
                .thenComparing(DepartmentScope::schoolId))
        .toList();
  }

  private List<CustomerSourceScope> customerSourceScopes(
      List<CustomerSourceScope> values,
      CurrentPermissions actor,
      List<CustomerSourceScope> previousScopes) {
    if (values == null || values.size() > 200) throw new IllegalArgumentException("客户来源范围最多200项");
    var previous = new HashMap<UUID, CustomerSourceScope>();
    for (var scope : previousScopes) previous.put(scope.schoolId(), scope);
    var result = new ArrayList<CustomerSourceScope>();
    var schools = new HashSet<UUID>();
    for (var value : values) {
      if (value == null
          || value.schoolId() == null
          || !actor.manageableSchoolIds().contains(value.schoolId()))
        throw new AccessDeniedException("只能为可管理学校配置客户来源范围");
      if (!schools.add(value.schoolId())) throw new IllegalArgumentException("同一学校只能配置一组客户来源范围");
      var old = previous.get(value.schoolId());
      var readIds =
          sourceCategoryIds(
              value.readMode(),
              value.readCategoryIds(),
              old == null ? null : old.readMode(),
              old == null ? List.of() : old.readCategoryIds());
      var maintainIds =
          sourceCategoryIds(
              value.maintainMode(),
              value.maintainCategoryIds(),
              old == null ? null : old.maintainMode(),
              old == null ? List.of() : old.maintainCategoryIds());
      var configuredIds = new LinkedHashSet<UUID>();
      configuredIds.addAll(readIds);
      configuredIds.addAll(maintainIds);
      if (!configuredIds.isEmpty()) {
        var args = new ArrayList<Object>();
        args.add(actor.tenantId());
        args.add(value.schoolId());
        args.addAll(configuredIds);
        int valid =
            sql.fetchOne(
                    "select count(distinct category.id)::integer as total "
                        + "from admissions.source_category category "
                        + "join admissions.school_source_option option on option.tenant_id=category.tenant_id "
                        + "and option.category_id=category.id where category.tenant_id=? "
                        + "and option.school_id=? and category.active and category.id in ("
                        + String.join(",", Collections.nCopies(configuredIds.size(), "?"))
                        + ")",
                    args.toArray())
                .get("total", Integer.class);
        if (valid != configuredIds.size()) throw new IllegalArgumentException("来源分类必须是本校当前启用的可用项");
      }
      result.add(
          new CustomerSourceScope(
              value.schoolId(),
              value.readMode(),
              readIds,
              "SELECTED".equals(value.readMode()) && value.readIncludeUncategorized(),
              value.maintainMode(),
              maintainIds,
              "SELECTED".equals(value.maintainMode()) && value.maintainIncludeUncategorized()));
    }
    return result.stream().sorted(Comparator.comparing(CustomerSourceScope::schoolId)).toList();
  }

  private List<UUID> sourceCategoryIds(
      String mode, List<UUID> values, String previousMode, List<UUID> previousIds) {
    if (!Set.of("SELECTED", "ALL_AVAILABLE").contains(Objects.toString(mode, "")))
      throw new IllegalArgumentException("客户来源范围模式无效");
    if (values == null || values.size() > 5000)
      throw new IllegalArgumentException("客户来源范围最多5000个分类");
    if (values.stream().anyMatch(Objects::isNull) || new HashSet<>(values).size() != values.size())
      throw new IllegalArgumentException("客户来源范围分类缺失或重复");
    if ("ALL_AVAILABLE".equals(mode)) {
      if (!values.isEmpty()) throw new IllegalArgumentException("全部来源范围不能附带分类列表");
      return List.of();
    }
    if ("SELECTED".equals(previousMode) && previousIds.equals(values))
      return previousIds.stream().sorted().toList();
    return values.stream().sorted().toList();
  }

  private List<CustomerSourceScope> canonicalCustomerSourceScopeInput(
      List<CustomerSourceScope> values) {
    if (values == null) return List.of();
    return values.stream()
        .map(
            scope ->
                new CustomerSourceScope(
                    scope.schoolId(),
                    scope.readMode(),
                    "SELECTED".equals(scope.readMode())
                        ? scope.readCategoryIds().stream().sorted().toList()
                        : List.of(),
                    "SELECTED".equals(scope.readMode()) && scope.readIncludeUncategorized(),
                    scope.maintainMode(),
                    "SELECTED".equals(scope.maintainMode())
                        ? scope.maintainCategoryIds().stream().sorted().toList()
                        : List.of(),
                    "SELECTED".equals(scope.maintainMode())
                        && scope.maintainIncludeUncategorized()))
        .sorted(Comparator.comparing(CustomerSourceScope::schoolId))
        .toList();
  }

  private List<AmountTypeScope> amountTypeScopes(
      List<AmountTypeScope> values,
      CurrentPermissions actor,
      List<AmountTypeScope> previousScopes) {
    if (values == null || values.size() > 200) throw new IllegalArgumentException("收款金额类型范围最多200项");
    var previous = new HashMap<UUID, AmountTypeScope>();
    for (var scope : previousScopes) previous.put(scope.schoolId(), scope);
    var result = new ArrayList<AmountTypeScope>();
    var schools = new HashSet<UUID>();
    for (var value : values) {
      if (value == null
          || value.schoolId() == null
          || !actor.manageableSchoolIds().contains(value.schoolId()))
        throw new AccessDeniedException("只能为可管理学校配置收款金额类型范围");
      if (!schools.add(value.schoolId())) throw new IllegalArgumentException("同一学校只能配置一组收款金额类型范围");
      var old = previous.get(value.schoolId());
      var readCodes =
          amountTypeCodes(
              value.readMode(),
              value.readItemCodes(),
              old == null ? null : old.readMode(),
              old == null ? List.of() : old.readItemCodes());
      var maintainCodes =
          amountTypeCodes(
              value.maintainMode(),
              value.maintainItemCodes(),
              old == null ? null : old.maintainMode(),
              old == null ? List.of() : old.maintainItemCodes());
      result.add(
          new AmountTypeScope(
              value.schoolId(), value.readMode(), readCodes, value.maintainMode(), maintainCodes));
    }
    return result.stream().sorted(Comparator.comparing(AmountTypeScope::schoolId)).toList();
  }

  private List<String> amountTypeCodes(
      String mode, List<String> values, String previousMode, List<String> previousCodes) {
    if (!Set.of("SELECTED", "ALL_AVAILABLE").contains(Objects.toString(mode, "")))
      throw new IllegalArgumentException("收款金额类型范围模式无效");
    if (values == null || values.size() > 100) throw new IllegalArgumentException("收款金额类型范围最多100项");
    if (values.stream().anyMatch(Objects::isNull) || new HashSet<>(values).size() != values.size())
      throw new IllegalArgumentException("收款金额类型代码缺失或重复");
    var allowed = Set.of("UNSPECIFIED", "DEPOSIT", "TUITION");
    if (values.stream().anyMatch(value -> !allowed.contains(value)))
      throw new IllegalArgumentException("收款金额类型代码无效");
    if ("ALL_AVAILABLE".equals(mode)) {
      if (!values.isEmpty()) throw new IllegalArgumentException("全部金额类型范围不能附带代码列表");
      return List.of();
    }
    if ("SELECTED".equals(previousMode) && previousCodes.equals(values))
      return previousCodes.stream().sorted().toList();
    return values.stream().sorted().toList();
  }

  private List<AmountTypeScope> canonicalAmountTypeScopeInput(List<AmountTypeScope> values) {
    if (values == null) return List.of();
    return values.stream()
        .map(
            scope ->
                new AmountTypeScope(
                    scope.schoolId(),
                    scope.readMode(),
                    "SELECTED".equals(scope.readMode())
                        ? scope.readItemCodes().stream().sorted().toList()
                        : List.of(),
                    scope.maintainMode(),
                    "SELECTED".equals(scope.maintainMode())
                        ? scope.maintainItemCodes().stream().sorted().toList()
                        : List.of()))
        .sorted(Comparator.comparing(AmountTypeScope::schoolId))
        .toList();
  }

  private List<ChannelEntityScope> channelEntityScopes(
      List<ChannelEntityScope> values,
      CurrentPermissions actor,
      List<ChannelEntityScope> previousScopes) {
    if (values == null || values.size() > 200) throw new IllegalArgumentException("招生渠道范围最多200项");
    var previous = new HashMap<UUID, ChannelEntityScope>();
    for (var scope : previousScopes) previous.put(scope.schoolId(), scope);
    var result = new ArrayList<ChannelEntityScope>();
    var schools = new HashSet<UUID>();
    for (var value : values) {
      if (value == null
          || value.schoolId() == null
          || !actor.manageableSchoolIds().contains(value.schoolId()))
        throw new AccessDeniedException("只能为可管理学校配置招生渠道范围");
      if (!schools.add(value.schoolId())) throw new IllegalArgumentException("同一学校只能配置一组招生渠道范围");
      var old = previous.get(value.schoolId());
      var readIds =
          channelIds(
              value.readMode(),
              value.readChannelIds(),
              old == null ? null : old.readMode(),
              old == null ? List.of() : old.readChannelIds());
      var maintainIds =
          channelIds(
              value.maintainMode(),
              value.maintainChannelIds(),
              old == null ? null : old.maintainMode(),
              old == null ? List.of() : old.maintainChannelIds());
      var configuredIds = new LinkedHashSet<UUID>();
      configuredIds.addAll(readIds);
      configuredIds.addAll(maintainIds);
      if (!configuredIds.isEmpty()) {
        var retainedInactive = new HashSet<UUID>();
        if (old != null) {
          retainedInactive.addAll(old.readChannelIds());
          retainedInactive.addAll(old.maintainChannelIds());
          retainedInactive.retainAll(configuredIds);
        }
        var idsToValidate = new LinkedHashSet<>(configuredIds);
        idsToValidate.removeAll(retainedInactive);
        if (!idsToValidate.isEmpty()) {
          var args = new ArrayList<Object>();
          args.add(actor.tenantId());
          args.add(value.schoolId());
          args.addAll(idsToValidate);
          int valid =
              sql.fetchOne(
                      "select count(distinct id)::integer as total from admissions.channel "
                          + "where tenant_id=? and school_id=? and active and id in ("
                          + String.join(",", Collections.nCopies(idsToValidate.size(), "?"))
                          + ")",
                      args.toArray())
                  .get("total", Integer.class);
          if (valid != idsToValidate.size())
            throw new IllegalArgumentException("招生渠道必须属于本校且处于启用状态");
        }
      }
      result.add(
          new ChannelEntityScope(
              value.schoolId(), value.readMode(), readIds, value.maintainMode(), maintainIds));
    }
    return result.stream().sorted(Comparator.comparing(ChannelEntityScope::schoolId)).toList();
  }

  private List<UUID> channelIds(
      String mode, List<UUID> values, String previousMode, List<UUID> previousIds) {
    if (!Set.of("SELECTED", "ALL_AVAILABLE").contains(Objects.toString(mode, "")))
      throw new IllegalArgumentException("招生渠道范围模式无效");
    if (values == null || values.size() > 5000) throw new IllegalArgumentException("招生渠道范围最多5000项");
    if (values.stream().anyMatch(Objects::isNull) || new HashSet<>(values).size() != values.size())
      throw new IllegalArgumentException("招生渠道范围缺失或重复");
    if ("ALL_AVAILABLE".equals(mode)) {
      if (!values.isEmpty()) throw new IllegalArgumentException("全部招生渠道范围不能附带渠道列表");
      return List.of();
    }
    if ("SELECTED".equals(previousMode) && previousIds.equals(values))
      return previousIds.stream().sorted().toList();
    return values.stream().sorted().toList();
  }

  private List<ChannelEntityScope> canonicalChannelEntityScopeInput(
      List<ChannelEntityScope> values) {
    if (values == null) return List.of();
    return values.stream()
        .map(
            scope ->
                new ChannelEntityScope(
                    scope.schoolId(),
                    scope.readMode(),
                    "SELECTED".equals(scope.readMode())
                        ? scope.readChannelIds().stream().sorted().toList()
                        : List.of(),
                    scope.maintainMode(),
                    "SELECTED".equals(scope.maintainMode())
                        ? scope.maintainChannelIds().stream().sorted().toList()
                        : List.of()))
        .sorted(Comparator.comparing(ChannelEntityScope::schoolId))
        .toList();
  }

  private List<CurriculumScope> loadCurriculumScopes(UUID roleId) {
    var scopes = new LinkedHashMap<UUID, CurriculumScopeMembers>();
    sql.fetch(
            "select configured.school_id,configured.access_level,configured.scope_mode,member.curriculum_id "
                + "from identity.role_curriculum_scope configured "
                + "left join identity.role_curriculum_member member on member.tenant_id=configured.tenant_id "
                + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                + "and member.access_level=configured.access_level "
                + "where configured.role_id=? order by configured.school_id,configured.access_level,member.curriculum_id",
            roleId)
        .forEach(
            row -> {
              var members =
                  scopes.computeIfAbsent(
                      row.get("school_id", UUID.class), ignored -> new CurriculumScopeMembers());
              var level = row.get("access_level", String.class);
              var id = row.get("curriculum_id", UUID.class);
              if ("READ".equals(level)) {
                members.readMode = row.get("scope_mode", String.class);
                if (id != null) members.readers.add(id);
              } else {
                members.maintainMode = row.get("scope_mode", String.class);
                if (id != null) members.maintainers.add(id);
              }
            });
    return scopes.entrySet().stream()
        .map(
            entry ->
                new CurriculumScope(
                    entry.getKey(),
                    entry.getValue().readMode,
                    entry.getValue().readers,
                    entry.getValue().maintainMode,
                    entry.getValue().maintainers))
        .toList();
  }

  @Override
  public List<CurriculumScope> curriculumScopes(UUID roleId) {
    return authorization.managed(
        actor -> {
          boundary(roleId, actor);
          return loadCurriculumScopes(roleId);
        });
  }

  private List<UUID> curriculumIds(
      List<UUID> values,
      String mode,
      String previousMode,
      List<UUID> previousIds,
      UUID schoolId,
      CurrentPermissions actor) {
    if (!Set.of("SELECTED", "ALL_AVAILABLE").contains(Objects.toString(mode, "")))
      throw new IllegalArgumentException("教学项目范围模式无效");
    if (values == null || values.size() > 5000) throw new IllegalArgumentException("教学项目范围最多5000项");
    if (values.stream().anyMatch(Objects::isNull) || new HashSet<>(values).size() != values.size())
      throw new IllegalArgumentException("教学项目范围缺失或重复");
    if ("ALL_AVAILABLE".equals(mode)) {
      if (!values.isEmpty()) throw new IllegalArgumentException("全部教学项目范围不能附带项目列表");
      return List.of();
    }
    if (!values.isEmpty()) {
      var args = new ArrayList<Object>();
      args.add(actor.tenantId());
      args.add(schoolId);
      args.addAll(values);
      int count =
          sql.fetchOne(
                  "select count(*)::integer as total from product.curriculum where tenant_id=? and school_id=? and id in ("
                      + String.join(",", Collections.nCopies(values.size(), "?"))
                      + ")",
                  args.toArray())
              .get("total", Integer.class);
      if (count != values.size()) throw new IllegalArgumentException("教学项目必须属于所选学校");
    }
    if ("SELECTED".equals(previousMode) && previousIds.equals(values))
      return previousIds.stream().sorted().toList();
    return values.stream().sorted().toList();
  }

  private List<CurriculumScope> canonicalCurriculumScopes(
      List<CurriculumScope> values,
      CurrentPermissions actor,
      List<CurriculumScope> previousScopes) {
    if (values == null || values.size() > 200) throw new IllegalArgumentException("教学项目范围最多200项");
    var previous = new HashMap<UUID, CurriculumScope>();
    for (var scope : previousScopes) previous.put(scope.schoolId(), scope);
    var result = new ArrayList<CurriculumScope>();
    var schools = new HashSet<UUID>();
    for (var value : values) {
      if (value == null
          || value.schoolId() == null
          || !actor.manageableSchoolIds().contains(value.schoolId()))
        throw new AccessDeniedException("只能为可管理学校配置教学项目范围");
      if (!schools.add(value.schoolId())) throw new IllegalArgumentException("同一学校只能配置一组教学项目范围");
      var old = previous.get(value.schoolId());
      var readIds =
          curriculumIds(
              value.readCurriculumIds(),
              value.readMode(),
              old == null ? null : old.readMode(),
              old == null ? List.of() : old.readCurriculumIds(),
              value.schoolId(),
              actor);
      var maintainIds =
          curriculumIds(
              value.maintainCurriculumIds(),
              value.maintainMode(),
              old == null ? null : old.maintainMode(),
              old == null ? List.of() : old.maintainCurriculumIds(),
              value.schoolId(),
              actor);
      result.add(
          new CurriculumScope(
              value.schoolId(), value.readMode(), readIds, value.maintainMode(), maintainIds));
    }
    return result.stream().sorted(Comparator.comparing(CurriculumScope::schoolId)).toList();
  }

  private String curriculumScopeToken(
      UUID roleId, long version, int affectedAccounts, List<CurriculumScope> scopes) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var value =
          "role-curriculum-scope-v1\n"
              + roleId
              + "\n"
              + version
              + "\n"
              + affectedAccounts
              + "\n"
              + json.writeValueAsString(scopes);
      return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 不可用", impossible);
    }
  }

  private CurriculumScopePreview previewCurriculumScopes(
      UUID roleId, CurriculumScopeChange change, CurrentPermissions actor) {
    if (roleId == null
        || change == null
        || change.expectedRoleVersion() == null
        || change.expectedRoleVersion() < 0) throw new IllegalArgumentException("需要角色、版本和教学项目范围");
    boundary(roleId, actor);
    var role = sql.fetchOne("select version from identity.permission_role where id=?", roleId);
    if (role == null) throw new IllegalArgumentException("角色不存在");
    var version = role.get("version", Long.class);
    if (!version.equals(change.expectedRoleVersion()))
      throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");
    var before = loadCurriculumScopes(roleId);
    var after = canonicalCurriculumScopes(change.scopes(), actor, before);
    var affected =
        sql.fetchOne(
                "select count(distinct account_id)::integer as total from identity.account_role where role_id=?",
                roleId)
            .get("total", Integer.class);
    return new CurriculumScopePreview(
        curriculumScopeToken(roleId, version, affected, after), version, affected, before, after);
  }

  @Override
  public CurriculumScopePreview previewCurriculumScopes(UUID roleId, CurriculumScopeChange change) {
    return authorization.managed(actor -> previewCurriculumScopes(roleId, change, actor));
  }

  private void writeCurriculumScopes(UUID tenant, UUID roleId, List<CurriculumScope> scopes) {
    sql.execute("delete from identity.role_curriculum_member where role_id=?", roleId);
    sql.execute("delete from identity.role_curriculum_scope where role_id=?", roleId);
    var configured =
        sql.batch(
            "insert into identity.role_curriculum_scope(tenant_id,role_id,school_id,access_level,scope_mode) values (?,?,?,?,?)");
    var members =
        sql.batch(
            "insert into identity.role_curriculum_member(tenant_id,role_id,school_id,access_level,curriculum_id) values (?,?,?,?,?)");
    for (var scope : scopes) {
      configured.bind(tenant, roleId, scope.schoolId(), "READ", scope.readMode());
      configured.bind(tenant, roleId, scope.schoolId(), "MAINTAIN", scope.maintainMode());
      for (var id : scope.readCurriculumIds())
        members.bind(tenant, roleId, scope.schoolId(), "READ", id);
      for (var id : scope.maintainCurriculumIds())
        members.bind(tenant, roleId, scope.schoolId(), "MAINTAIN", id);
    }
    if (!scopes.isEmpty()) configured.execute();
    if (scopes.stream()
        .anyMatch(
            scope ->
                !scope.readCurriculumIds().isEmpty() || !scope.maintainCurriculumIds().isEmpty()))
      members.execute();
  }

  @Override
  public List<CurriculumScope> replaceCurriculumScopes(UUID roleId, CurriculumScopeChange change) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return authorization.managed(
          actor -> {
            if (sql.fetchOne(
                    "select 1 from identity.account_role where account_id=? and role_id=? limit 1",
                    actor.accountId(),
                    roleId)
                != null) throw new AccessDeniedException("本人使用的角色须由其他授权管理员复核并修改");

            var preview = previewCurriculumScopes(roleId, change, actor);
            if (change.impactToken() == null || !preview.impactToken().equals(change.impactToken()))
              throw new AuthorizationConflict("ROLE_IMPACT_CHANGED");
            if (sql.execute(
                    "update identity.permission_role set version=version+1 where id=? and version=?",
                    roleId,
                    change.expectedRoleVersion())
                != 1) throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");
            writeCurriculumScopes(actor.tenantId(), roleId, preview.after());
            boundary(roleId, actor);
            if (!authorization.hasFullAdministrator())
              throw new AuthorizationConflict("LAST_AUTHORIZATION_ADMINISTRATOR");
            int affected =
                sql.execute(
                    "update identity.account a set authorization_version=authorization_version+1 where exists(select 1 from identity.account_role m where m.account_id=a.id and m.role_id=?)",
                    roleId);
            sql.execute(
                "insert into audit.role_template_event(tenant_id,actor_id,role_id,action,before_template,after_template,affected_accounts,trace_id) values (?,?,?,'ROLE_CURRICULUM_SCOPE_REPLACE',?::jsonb,?::jsonb,?,?)",
                actor.tenantId(),
                actor.accountId(),
                roleId,
                json.writeValueAsString(Map.of("curriculumScopes", preview.before())),
                json.writeValueAsString(Map.of("curriculumScopes", preview.after())),
                affected,
                RequestTrace.id());
            return preview.after();
          });
    }
  }

  private List<SupervisionScope> loadSupervisionScopes(UUID roleId) {
    var scopes = new LinkedHashMap<ScopeKey, SupervisionScopeMembers>();
    sql.fetch(
            "select school_id,resource_kind,access_level,include_indirect from identity.role_supervision_scope where role_id=? order by resource_kind,school_id,access_level",
            roleId)
        .forEach(
            row -> {
              var key =
                  new ScopeKey(
                      row.get("resource_kind", String.class), row.get("school_id", UUID.class));
              var members = scopes.computeIfAbsent(key, ignored -> new SupervisionScopeMembers());
              if ("READ".equals(row.get("access_level", String.class))) {
                members.readIncludeIndirect = row.get("include_indirect", Boolean.class);
              } else {
                members.maintainIncludeIndirect = row.get("include_indirect", Boolean.class);
              }
            });
    return scopes.entrySet().stream()
        .map(
            entry ->
                new SupervisionScope(
                    entry.getKey().resourceKind(),
                    entry.getKey().schoolId(),
                    entry.getValue().readIncludeIndirect,
                    entry.getValue().maintainIncludeIndirect))
        .toList();
  }

  @Override
  public List<SupervisionScope> supervisionScopes(UUID roleId) {
    return authorization.managed(
        actor -> {
          boundary(roleId, actor);
          return loadSupervisionScopes(roleId);
        });
  }

  private List<SupervisionScope> canonicalSupervisionScopes(
      List<SupervisionScope> values, CurrentPermissions actor) {
    if (values == null || values.size() > 200) throw new IllegalArgumentException("下属团队范围最多200项");
    var result = new ArrayList<SupervisionScope>();
    var keys = new HashSet<ScopeKey>();
    for (var value : values) {
      if (value == null || value.schoolId() == null)
        throw new IllegalArgumentException("下属团队范围缺少学校");
      if (!Set.of("STUDENT", "CLASS").contains(Objects.toString(value.resourceKind(), "")))
        throw new IllegalArgumentException("下属团队范围只支持学员与班级");
      if (!actor.manageableSchoolIds().contains(value.schoolId()))
        throw new AccessDeniedException("只能为可管理学校配置下属团队范围");
      if (!keys.add(new ScopeKey(value.resourceKind(), value.schoolId())))
        throw new IllegalArgumentException("同一学校同一资源只能配置一组下属团队范围");
      result.add(value);
    }
    return result.stream()
        .sorted(
            Comparator.comparing(SupervisionScope::resourceKind)
                .thenComparing(SupervisionScope::schoolId))
        .toList();
  }

  private String supervisionScopeToken(
      UUID roleId, long version, int affectedAccounts, List<SupervisionScope> scopes) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var value =
          "role-supervision-scope-v1\n"
              + roleId
              + "\n"
              + version
              + "\n"
              + affectedAccounts
              + "\n"
              + json.writeValueAsString(scopes);
      return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 不可用", impossible);
    }
  }

  private SupervisionScopePreview previewSupervisionScopes(
      UUID roleId, SupervisionScopeChange change, CurrentPermissions actor) {
    if (roleId == null
        || change == null
        || change.expectedRoleVersion() == null
        || change.expectedRoleVersion() < 0) throw new IllegalArgumentException("需要角色、版本和下属团队范围");
    boundary(roleId, actor);
    var role = sql.fetchOne("select version from identity.permission_role where id=?", roleId);
    if (role == null) throw new IllegalArgumentException("角色不存在");
    var version = role.get("version", Long.class);
    if (!version.equals(change.expectedRoleVersion()))
      throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");
    var before = loadSupervisionScopes(roleId);
    var after = canonicalSupervisionScopes(change.scopes(), actor);
    var affected =
        sql.fetchOne(
                "select count(distinct account_id)::integer as total from identity.account_role where role_id=?",
                roleId)
            .get("total", Integer.class);
    return new SupervisionScopePreview(
        supervisionScopeToken(roleId, version, affected, after), version, affected, before, after);
  }

  @Override
  public SupervisionScopePreview previewSupervisionScopes(
      UUID roleId, SupervisionScopeChange change) {
    return authorization.managed(actor -> previewSupervisionScopes(roleId, change, actor));
  }

  private void writeSupervisionScopes(UUID tenant, UUID roleId, List<SupervisionScope> scopes) {
    sql.execute("delete from identity.role_supervision_scope where role_id=?", roleId);
    if (scopes.isEmpty()) return;
    var batch =
        sql.batch(
            "insert into identity.role_supervision_scope(tenant_id,role_id,school_id,resource_kind,access_level,include_indirect) values (?,?,?,?,?,?)");
    for (var scope : scopes) {
      batch.bind(
          tenant,
          roleId,
          scope.schoolId(),
          scope.resourceKind(),
          "READ",
          scope.readIncludeIndirect());
      batch.bind(
          tenant,
          roleId,
          scope.schoolId(),
          scope.resourceKind(),
          "MAINTAIN",
          scope.maintainIncludeIndirect());
    }
    batch.execute();
  }

  @Override
  public List<SupervisionScope> replaceSupervisionScopes(
      UUID roleId, SupervisionScopeChange change) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return authorization.managed(
          actor -> {
            if (sql.fetchOne(
                    "select 1 from identity.account_role where account_id=? and role_id=? limit 1",
                    actor.accountId(),
                    roleId)
                != null) throw new AccessDeniedException("本人使用的角色须由其他授权管理员复核并修改");

            var preview = previewSupervisionScopes(roleId, change, actor);
            if (change.impactToken() == null || !preview.impactToken().equals(change.impactToken()))
              throw new AuthorizationConflict("ROLE_IMPACT_CHANGED");
            if (sql.execute(
                    "update identity.permission_role set version=version+1 where id=? and version=?",
                    roleId,
                    change.expectedRoleVersion())
                != 1) throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");
            writeSupervisionScopes(actor.tenantId(), roleId, preview.after());
            boundary(roleId, actor);
            if (!authorization.hasFullAdministrator())
              throw new AuthorizationConflict("LAST_AUTHORIZATION_ADMINISTRATOR");
            int affected =
                sql.execute(
                    "update identity.account a set authorization_version=authorization_version+1 where exists(select 1 from identity.account_role m where m.account_id=a.id and m.role_id=?)",
                    roleId);
            sql.execute(
                "insert into audit.role_template_event(tenant_id,actor_id,role_id,action,before_template,after_template,affected_accounts,trace_id) values (?,?,?,'ROLE_SUPERVISION_SCOPE_REPLACE',?::jsonb,?::jsonb,?,?)",
                actor.tenantId(),
                actor.accountId(),
                roleId,
                json.writeValueAsString(Map.of("supervisionScopes", preview.before())),
                json.writeValueAsString(Map.of("supervisionScopes", preview.after())),
                affected,
                RequestTrace.id());
            return preview.after();
          });
    }
  }

  private void writeTeamScopes(UUID tenant, UUID role, List<TeamScope> scopes) {
    sql.execute("delete from identity.role_team_member where role_id=?", role);
    sql.execute("delete from identity.role_team_scope where role_id=?", role);
    var configured =
        sql.batch(
            "insert into identity.role_team_scope(tenant_id,role_id,school_id,resource_kind,access_level)"
                + " values (?,?,?,?,?)");
    var batch =
        sql.batch(
            "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id) values (?,?,?,?,?,?)");
    for (var scope : scopes) {
      configured.bind(tenant, role, scope.schoolId(), scope.resourceKind(), "READ");
      configured.bind(tenant, role, scope.schoolId(), scope.resourceKind(), "MAINTAIN");
      for (var account : scope.readAccountIds())
        batch.bind(tenant, role, scope.schoolId(), scope.resourceKind(), "READ", account);
      for (var account : scope.maintainAccountIds())
        batch.bind(tenant, role, scope.schoolId(), scope.resourceKind(), "MAINTAIN", account);
    }
    if (!scopes.isEmpty()) configured.execute();
    if (scopes.stream()
        .anyMatch(
            scope -> !scope.readAccountIds().isEmpty() || !scope.maintainAccountIds().isEmpty()))
      batch.execute();
  }

  private void writeCampusScopes(UUID tenant, UUID role, List<CampusScope> scopes) {
    sql.execute("delete from identity.role_campus_member where role_id=?", role);
    sql.execute("delete from identity.role_campus_scope where role_id=?", role);
    var configured =
        sql.batch(
            "insert into identity.role_campus_scope(tenant_id,role_id,school_id,resource_kind,access_level,scope_mode) values (?,?,?,?,?,?)");
    var members =
        sql.batch(
            "insert into identity.role_campus_member(tenant_id,role_id,school_id,resource_kind,access_level,campus_id) values (?,?,?,?,?,?)");
    for (var scope : scopes) {
      configured.bind(
          tenant, role, scope.schoolId(), scope.resourceKind(), "READ", scope.readMode());
      configured.bind(
          tenant, role, scope.schoolId(), scope.resourceKind(), "MAINTAIN", scope.maintainMode());
      for (var campusId : scope.readCampusIds())
        members.bind(tenant, role, scope.schoolId(), scope.resourceKind(), "READ", campusId);
      for (var campusId : scope.maintainCampusIds())
        members.bind(tenant, role, scope.schoolId(), scope.resourceKind(), "MAINTAIN", campusId);
    }
    if (!scopes.isEmpty()) configured.execute();
    if (scopes.stream()
        .anyMatch(
            scope -> !scope.readCampusIds().isEmpty() || !scope.maintainCampusIds().isEmpty()))
      members.execute();
  }

  private void writeDepartmentScopes(UUID tenant, UUID role, List<DepartmentScope> scopes) {
    sql.execute("delete from identity.role_department_member where role_id=?", role);
    sql.execute("delete from identity.role_department_scope where role_id=?", role);
    var configured =
        sql.batch(
            "insert into identity.role_department_scope(tenant_id,role_id,school_id,resource_kind,access_level,scope_mode) values (?,?,?,?,?,?)");
    var members =
        sql.batch(
            "insert into identity.role_department_member(tenant_id,role_id,school_id,resource_kind,access_level,department_id,include_subdepartments) values (?,?,?,?,?,?,?)");
    for (var scope : scopes) {
      configured.bind(
          tenant, role, scope.schoolId(), scope.resourceKind(), "READ", scope.readMode());
      configured.bind(
          tenant, role, scope.schoolId(), scope.resourceKind(), "MAINTAIN", scope.maintainMode());
      for (var departmentId : scope.readDepartmentIds())
        members.bind(
            tenant,
            role,
            scope.schoolId(),
            scope.resourceKind(),
            "READ",
            departmentId,
            scope.readIncludeSubdepartments());
      for (var departmentId : scope.maintainDepartmentIds())
        members.bind(
            tenant,
            role,
            scope.schoolId(),
            scope.resourceKind(),
            "MAINTAIN",
            departmentId,
            scope.maintainIncludeSubdepartments());
    }
    if (!scopes.isEmpty()) configured.execute();
    if (scopes.stream()
        .anyMatch(
            scope ->
                !scope.readDepartmentIds().isEmpty() || !scope.maintainDepartmentIds().isEmpty()))
      members.execute();
  }

  private void writeCustomerSourceScopes(UUID tenant, UUID role, List<CustomerSourceScope> scopes) {
    sql.execute("delete from identity.role_customer_source_member where role_id=?", role);
    sql.execute("delete from identity.role_customer_source_scope where role_id=?", role);
    var configured =
        sql.batch(
            "insert into identity.role_customer_source_scope(tenant_id,role_id,school_id,access_level,scope_mode,include_uncategorized) values (?,?,?,?,?,?)");
    var members =
        sql.batch(
            "insert into identity.role_customer_source_member(tenant_id,role_id,school_id,access_level,category_id) values (?,?,?,?,?)");
    for (var scope : scopes) {
      configured.bind(
          tenant,
          role,
          scope.schoolId(),
          "READ",
          scope.readMode(),
          scope.readIncludeUncategorized());
      configured.bind(
          tenant,
          role,
          scope.schoolId(),
          "MAINTAIN",
          scope.maintainMode(),
          scope.maintainIncludeUncategorized());
      for (var categoryId : scope.readCategoryIds())
        members.bind(tenant, role, scope.schoolId(), "READ", categoryId);
      for (var categoryId : scope.maintainCategoryIds())
        members.bind(tenant, role, scope.schoolId(), "MAINTAIN", categoryId);
    }
    if (!scopes.isEmpty()) configured.execute();
    if (scopes.stream()
        .anyMatch(
            scope -> !scope.readCategoryIds().isEmpty() || !scope.maintainCategoryIds().isEmpty()))
      members.execute();
  }

  private void writeAmountTypeScopes(UUID tenant, UUID role, List<AmountTypeScope> scopes) {
    sql.execute("delete from identity.role_amount_type_member where role_id=?", role);
    sql.execute("delete from identity.role_amount_type_scope where role_id=?", role);
    var configured =
        sql.batch(
            "insert into identity.role_amount_type_scope(tenant_id,role_id,school_id,access_level,scope_mode) values (?,?,?,?,?)");
    var members =
        sql.batch(
            "insert into identity.role_amount_type_member(tenant_id,role_id,school_id,access_level,item_code) values (?,?,?,?,?)");
    for (var scope : scopes) {
      configured.bind(tenant, role, scope.schoolId(), "READ", scope.readMode());
      configured.bind(tenant, role, scope.schoolId(), "MAINTAIN", scope.maintainMode());
      for (var itemCode : scope.readItemCodes())
        members.bind(tenant, role, scope.schoolId(), "READ", itemCode);
      for (var itemCode : scope.maintainItemCodes())
        members.bind(tenant, role, scope.schoolId(), "MAINTAIN", itemCode);
    }
    if (!scopes.isEmpty()) configured.execute();
    if (scopes.stream()
        .anyMatch(
            scope -> !scope.readItemCodes().isEmpty() || !scope.maintainItemCodes().isEmpty()))
      members.execute();
  }

  private void writeChannelEntityScopes(UUID tenant, UUID role, List<ChannelEntityScope> scopes) {
    sql.execute("delete from identity.role_channel_member where role_id=?", role);
    sql.execute("delete from identity.role_channel_scope where role_id=?", role);
    var configured =
        sql.batch(
            "insert into identity.role_channel_scope(tenant_id,role_id,school_id,access_level,scope_mode) values (?,?,?,?,?)");
    var members =
        sql.batch(
            "insert into identity.role_channel_member(tenant_id,role_id,school_id,access_level,channel_id) values (?,?,?,?,?)");
    for (var scope : scopes) {
      configured.bind(tenant, role, scope.schoolId(), "READ", scope.readMode());
      configured.bind(tenant, role, scope.schoolId(), "MAINTAIN", scope.maintainMode());
      for (var channelId : scope.readChannelIds())
        members.bind(tenant, role, scope.schoolId(), "READ", channelId);
      for (var channelId : scope.maintainChannelIds())
        members.bind(tenant, role, scope.schoolId(), "MAINTAIN", channelId);
    }
    if (!scopes.isEmpty()) configured.execute();
    if (scopes.stream()
        .anyMatch(
            scope -> !scope.readChannelIds().isEmpty() || !scope.maintainChannelIds().isEmpty()))
      members.execute();
  }

  private void audit(
      CurrentPermissions actor,
      String action,
      RoleTemplate before,
      RoleTemplate after,
      int affected) {
    sql.execute(
        "insert into audit.role_template_event(tenant_id,actor_id,role_id,action,before_template,after_template,affected_accounts,trace_id) values (?,?,?,?,?::jsonb,?::jsonb,?,?)",
        actor.tenantId(),
        actor.accountId(),
        after.id(),
        action,
        before == null ? null : json.writeValueAsString(before),
        json.writeValueAsString(after),
        affected,
        RequestTrace.id());
  }

  public RoleTemplate createRole(CreateRole input) {
    return authorization.managed(actor -> create(actor, input));
  }

  public List<StartingTemplate> startingTemplates() {
    return authorization.managed(
        actor ->
            StartingRoleTemplates.TEMPLATES.stream()
                .map(
                    template ->
                        new StartingTemplate(
                            template.code(),
                            template.name(),
                            template.purpose(),
                            template.actions().size(),
                            template.actions()))
                .toList());
  }

  /**
   * 从预设模板生成角色。
   *
   * <p>模板只提供初始动作；生成后就是普通角色，不再与模板绑定，也不随后续模板调整同步。 不记录来源模板代码：创建账本与审计只保留实际生成的角色快照。
   */
  public RoleTemplate generateFromTemplate(GenerateFromTemplate input) {
    return authorization.managed(
        actor -> {
          if (input == null || input.requestId() == null || input.templateCode() == null)
            throw new IllegalArgumentException("需要创建身份和模板");
          var template =
              StartingRoleTemplates.find(input.templateCode())
                  .orElseThrow(() -> new IllegalArgumentException("模板不存在"));
          var code =
              input.code() == null || input.code().isBlank() ? template.code() : input.code();
          var name =
              input.name() == null || input.name().isBlank() ? template.name() : input.name();
          var actions =
              template.actions().stream().map(action -> new RoleAction(action, "ALLOW")).toList();
          return create(actor, new CreateRole(input.requestId(), code, name, actions));
        });
  }

  /** 创建角色的公共实现；调用方负责在同一事务内重新检查操作者。 */
  private RoleTemplate create(CurrentPermissions actor, CreateRole input) {
    if (input == null || input.requestId() == null || input.code() == null)
      throw new IllegalArgumentException("需要创建身份与代码");
    String code = input.code().strip().toUpperCase(Locale.ROOT), name = name(input.name());
    if (!code.matches("[A-Z][A-Z0-9_]{2,79}"))
      throw new IllegalArgumentException("代码需为3到80位大写字母/数字/下划线，字母开头");
    var actions = actions(input.actions());
    var teamScopes = teamScopes(input.teamScopes(), actor);
    var campusScopes = campusScopes(input.campusScopes(), actor, List.of());
    var departmentScopes = departmentScopes(input.departmentScopes(), actor, List.of());
    var customerSourceScopes = customerSourceScopes(input.customerSourceScopes(), actor, List.of());
    var amountTypeScopes = amountTypeScopes(input.amountTypeScopes(), actor, List.of());
    var channelEntityScopes = channelEntityScopes(input.channelEntityScopes(), actor, List.of());
    var requestBody = new LinkedHashMap<String, Object>();
    requestBody.put("code", code);
    requestBody.put("name", name);
    requestBody.put("actions", actions);
    if (!teamScopes.isEmpty()) requestBody.put("teamScopes", teamScopes);
    if (!input.campusScopes().isEmpty())
      requestBody.put("campusScopes", canonicalCampusScopeInput(input.campusScopes()));
    if (!input.departmentScopes().isEmpty())
      requestBody.put("departmentScopes", canonicalDepartmentScopeInput(input.departmentScopes()));
    if (!input.customerSourceScopes().isEmpty())
      requestBody.put(
          "customerSourceScopes", canonicalCustomerSourceScopeInput(input.customerSourceScopes()));
    if (!amountTypeScopes.isEmpty())
      requestBody.put("amountTypeScopes", canonicalAmountTypeScopeInput(amountTypeScopes));
    if (!channelEntityScopes.isEmpty())
      requestBody.put("channelEntityScopes", canonicalChannelEntityScopeInput(channelEntityScopes));
    String canonical = json.writeValueAsString(requestBody);
    var previous =
        sql.fetchOne(
            "select role_id,input_json,created_role from identity.role_creation_request where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            input.requestId());
    if (previous != null) {
      boundary(previous.get("role_id", UUID.class), actor);
      if (!json.readTree(canonical).equals(json.readTree(previous.get("input_json").toString())))
        throw new AuthorizationConflict("ROLE_REQUEST_MISMATCH");
      return json.readValue(previous.get("created_role").toString(), RoleTemplate.class);
    }
    if (sql.fetchOne("select id from identity.permission_role where code=?", code) != null)
      throw new AuthorizationConflict("ROLE_CODE_EXISTS");
    UUID id =
        sql.fetchOne(
                "insert into identity.permission_role(tenant_id,code,name) values (?,?,?) returning id",
                actor.tenantId(),
                code,
                name)
            .get("id", UUID.class);
    writeActions(actor.tenantId(), id, actions);
    writeTeamScopes(actor.tenantId(), id, teamScopes);
    writeCampusScopes(actor.tenantId(), id, campusScopes);
    writeDepartmentScopes(actor.tenantId(), id, departmentScopes);
    writeCustomerSourceScopes(actor.tenantId(), id, customerSourceScopes);
    writeAmountTypeScopes(actor.tenantId(), id, amountTypeScopes);
    writeChannelEntityScopes(actor.tenantId(), id, channelEntityScopes);
    var result = load(id);
    sql.execute(
        "insert into identity.role_creation_request(tenant_id,actor_id,request_id,role_id,input_json,created_role) values (?,?,?,?,?::jsonb,?::jsonb)",
        actor.tenantId(),
        actor.accountId(),
        input.requestId(),
        id,
        canonical,
        json.writeValueAsString(result));
    audit(actor, "ROLE_TEMPLATE_CREATE", null, result, 0);
    return result;
  }

  public RoleTemplate replaceRole(UUID id, RoleChange input) {
    return authorization.managed(
        actor -> {
          var preview = preview(actor, id, input);
          if (input.impactToken() == null || input.impactToken().isBlank())
            throw new AuthorizationConflict("ROLE_IMPACT_PREVIEW_REQUIRED");
          if (!preview.impactToken().equals(input.impactToken()))
            throw new AuthorizationConflict("ROLE_IMPACT_CHANGED");
          String name = name(input.name());
          var actions = actions(input.actions());
          var before = load(id);
          var teamScopes =
              input.teamScopes() == null
                  ? before.teamScopes()
                  : teamScopes(input.teamScopes(), actor);
          var nextCampusScopes = preview.campusScopesAfter();
          var nextDepartmentScopes = preview.departmentScopesAfter();
          var nextCustomerSourceScopes = preview.customerSourceScopesAfter();
          var nextAmountTypeScopes = preview.amountTypeScopesAfter();
          var nextChannelEntityScopes = preview.channelEntityScopesAfter();
          if (sql.execute(
                  "update identity.permission_role set name=?,active=?,version=version+1 where id=? and version=?",
                  name,
                  input.active(),
                  id,
                  input.expectedVersion())
              != 1) throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");
          writeActions(actor.tenantId(), id, actions);
          writeTeamScopes(actor.tenantId(), id, teamScopes);
          writeCampusScopes(actor.tenantId(), id, nextCampusScopes);
          writeDepartmentScopes(actor.tenantId(), id, nextDepartmentScopes);
          writeCustomerSourceScopes(actor.tenantId(), id, nextCustomerSourceScopes);
          writeAmountTypeScopes(actor.tenantId(), id, nextAmountTypeScopes);
          writeChannelEntityScopes(actor.tenantId(), id, nextChannelEntityScopes);
          boundary(id, actor);
          if (!authorization.hasFullAdministrator())
            throw new AuthorizationConflict("LAST_AUTHORIZATION_ADMINISTRATOR");
          if (sql.fetchOne(
                  "select 1 from identity.account_role where account_id=? and role_id=? limit 1",
                  actor.accountId(),
                  id)
              != null) throw new AccessDeniedException("本人使用的角色须由其他授权管理员复核并修改");

          // 模板变化影响所有分配账号，包括停用账号；使其旧编辑快照全部过期。
          int affected =
              sql.execute(
                  "update identity.account a set authorization_version=authorization_version+1 where exists(select 1 from identity.account_role m where m.account_id=a.id and m.role_id=?)",
                  id);
          var result = load(id);
          audit(actor, "ROLE_TEMPLATE_REPLACE", before, result, affected);
          return result;
        });
  }

  public RoleImpactPreview previewRoleChange(UUID id, RoleChange input) {
    return authorization.managed(actor -> preview(actor, id, input));
  }

  private RoleImpactPreview preview(CurrentPermissions actor, UUID id, RoleChange input) {
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.active() == null) throw new IllegalArgumentException("需要角色、版本和目标可用状态");
    String nextName = name(input.name());
    var nextActions = actions(input.actions());
    boundary(id, actor);
    var before = load(id);
    if (before.version() != input.expectedVersion())
      throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");
    var nextTeamScopes =
        input.teamScopes() == null ? before.teamScopes() : teamScopes(input.teamScopes(), actor);
    var nextCampusScopes =
        input.campusScopes() == null
            ? before.campusScopes()
            : campusScopes(input.campusScopes(), actor, before.campusScopes());
    var nextDepartmentScopes =
        input.departmentScopes() == null
            ? before.departmentScopes()
            : departmentScopes(input.departmentScopes(), actor, before.departmentScopes());
    var nextCustomerSourceScopes =
        input.customerSourceScopes() == null
            ? before.customerSourceScopes()
            : customerSourceScopes(
                input.customerSourceScopes(), actor, before.customerSourceScopes());
    var nextAmountTypeScopes =
        input.amountTypeScopes() == null
            ? before.amountTypeScopes()
            : amountTypeScopes(input.amountTypeScopes(), actor, before.amountTypeScopes());
    var nextChannelEntityScopes =
        input.channelEntityScopes() == null
            ? before.channelEntityScopes()
            : channelEntityScopes(input.channelEntityScopes(), actor, before.channelEntityScopes());
    var added = nextActions.stream().filter(action -> !before.actions().contains(action)).toList();
    var removed =
        before.actions().stream().filter(action -> !nextActions.contains(action)).toList();
    return new RoleImpactPreview(
        impactToken(
            id,
            before,
            nextName,
            input.active(),
            nextActions,
            nextTeamScopes,
            nextCampusScopes,
            nextDepartmentScopes,
            nextCustomerSourceScopes,
            nextAmountTypeScopes,
            nextChannelEntityScopes),
        before.version(),
        before.active(),
        input.active(),
        before.assignedAccounts(),
        added,
        removed,
        before.teamScopes(),
        nextTeamScopes,
        before.campusScopes(),
        nextCampusScopes,
        before.departmentScopes(),
        nextDepartmentScopes,
        before.customerSourceScopes(),
        nextCustomerSourceScopes,
        before.amountTypeScopes(),
        nextAmountTypeScopes,
        before.channelEntityScopes(),
        nextChannelEntityScopes);
  }

  private String impactToken(
      UUID id,
      RoleTemplate before,
      String name,
      boolean active,
      List<RoleAction> actions,
      List<TeamScope> teamScopes,
      List<CampusScope> campusScopes,
      List<DepartmentScope> departmentScopes,
      List<CustomerSourceScope> customerSourceScopes,
      List<AmountTypeScope> amountTypeScopes,
      List<ChannelEntityScope> channelEntityScopes) {
    var canonical = new StringBuilder("role-impact-v5\n");
    canonical
        .append(id)
        .append('\n')
        .append(before.version())
        .append('\n')
        .append(before.active())
        .append('\n')
        .append(before.assignedAccounts())
        .append('\n')
        .append(active)
        .append('\n')
        .append(name)
        .append('\n');
    for (var action : actions)
      canonical.append(action.action()).append('\t').append(action.effect()).append('\n');
    canonical
        .append(json.writeValueAsString(teamScopes))
        .append('\n')
        .append(json.writeValueAsString(campusScopes))
        .append('\n')
        .append(json.writeValueAsString(departmentScopes))
        .append('\n')
        .append(json.writeValueAsString(customerSourceScopes))
        .append('\n')
        .append(json.writeValueAsString(amountTypeScopes))
        .append('\n')
        .append(json.writeValueAsString(channelEntityScopes));
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of()
          .formatHex(digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 不可用", impossible);
    }
  }
}
