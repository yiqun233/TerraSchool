package org.teraschool.identity.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.*;
import org.teraschool.identity.api.AuthorizationManagement.*;
import org.teraschool.platform.api.*;
import tools.jackson.databind.json.JsonMapper;

/** 授权集合整体替换；租户事务锁后重新检查操作者，防止排队时已撤权仍提交。 */
@Service
public class AccountAuthorizations implements AuthorizationEligibility {
  private static final int MAX_ROLE_BATCH_ACCOUNTS = 20;
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final JsonMapper json = JsonMapper.builder().build();

  private record RoleDefinition(
      UUID id, String name, long version, List<RoleTemplateManagement.RoleAction> actions) {}

  private record SourceKey(
      String action,
      String type,
      String name,
      UUID roleId,
      String effect,
      boolean functionalOnly) {}

  public AccountAuthorizations(CurrentActor actors, TenantTransactions tx, DSLContext sql) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
  }

  @Override
  public boolean hasActionAtSchool(UUID accountId, String action, UUID schoolId) {
    if (accountId == null || action == null || schoolId == null) return false;
    var rows = sql.fetch(PermissionRules.CURRENT, accountId);
    if (rows.isEmpty()
        || Boolean.TRUE.equals(rows.getFirst().get("password_change_required", Boolean.class)))
      return false;
    var tenantId = rows.getFirst().get("tenant_id", UUID.class);
    var tenantAdmin = rows.getFirst().get("tenant_admin", Boolean.class);
    var entries =
        rows.map(
            row ->
                new PermissionRules.Entry(
                    row.get("action", String.class),
                    row.get("school_id", UUID.class),
                    row.get("effect", String.class)));
    if (tenantAdmin && PermissionRules.tenantAdminActions().contains(action)) {
      return sql.fetchOne(
              "select 1 from organization.unit where tenant_id=? and id=? and kind='SCHOOL' "
                  + "and deleted_at is null",
              tenantId,
              schoolId)
          != null;
    }
    return PermissionRules.grants(entries, false, Set.of()).stream()
        .anyMatch(grant -> grant.action().equals(action) && grant.schoolIds().contains(schoolId));
  }

  private CurrentPermissions current(UUID account) {
    var rows = sql.fetch(PermissionRules.CURRENT, account);
    if (rows.isEmpty()) throw new AccessDeniedException("账号或机构不可用");
    if (!Objects.equals(
        rows.getFirst().get("credential_version", Long.class),
        SessionPrincipal.current().version())) throw new AccessDeniedException("会话已撤销");
    var tenant = rows.getFirst().get("tenant_id", UUID.class);
    var tenantAdmin = rows.getFirst().get("tenant_admin", Boolean.class);
    return PermissionRules.calculate(
        account,
        tenant,
        true,
        rows.map(
            r ->
                new PermissionRules.Entry(
                    r.get("action", String.class),
                    r.get("school_id", UUID.class),
                    r.get("effect", String.class))),
        tenantAdmin,
        rows.getFirst().get("password_change_required", Boolean.class),
        tenantAdmin ? tenantSchoolIds(tenant) : Set.of());
  }

  /** 租户管理员覆盖全部学校；在租户事务内现查，不依赖建校时写入的规则行。 */
  private Set<UUID> tenantSchoolIds(UUID tenant) {
    return new LinkedHashSet<>(
        sql.fetch(
                "select id from organization.unit where tenant_id=? and kind='SCHOOL' order by id",
                tenant)
            .map(r -> r.get("id", UUID.class)));
  }

  <T> T managed(Function<CurrentPermissions, T> work) {
    var identity = actors.permissions();
    return tx.execute(
        identity.tenantId(),
        () -> {
          if (!"read committed"
              .equals(sql.fetchOne("show transaction_isolation").get(0, String.class)))
            throw new IllegalStateException("授权管理要求READ COMMITTED事务");
          // 所有账号授权变化共用机构锁；后续角色编辑/账号停用/学校开通必须加入同一协议。
          sql.fetch(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              "authorization:" + identity.tenantId());
          var actor = current(identity.accountId());
          // 租户管理员在还没有学校时也要能建第一所学校：学校范围为空不构成拒绝理由。
          if (!actor.canManageAuthorizations()
              || (actor.manageableSchoolIds().isEmpty() && !actor.tenantAdmin()))
            throw new AccessDeniedException("无授权管理范围");
          return work.apply(actor);
        });
  }

  private String search(String input) {
    if (input == null || input.length() > 100) throw new IllegalArgumentException("检索最长100字符");
    return "%" + input.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  private String slots(Set<UUID> ids) {
    // 空集合不能拼成 in ()：那是语法错误，会让“刚开通、还没有任何学校”的机构管理员
    // 打开账号管理直接 500。用零行子查询表达空集，in 与 not in 都能得到正确语义。
    if (ids.isEmpty()) return "select null::uuid where false";
    return String.join(",", Collections.nCopies(ids.size(), "?"));
  }

  public List<Option> schools(String search) {
    return managed(
        a -> {
          var args = new ArrayList<Object>(a.manageableSchoolIds());
          args.add(search(search));
          return sql.fetch(
                  "select id,name from organization.unit where kind='SCHOOL' and id in ("
                      + slots(a.manageableSchoolIds())
                      + ") and name ilike ? escape '!' order by name,id limit 20",
                  args.toArray())
              .map(r -> new Option(r.get("id", UUID.class), r.get("name", String.class)));
        });
  }

  public List<RoleOption> roles(String search) {
    return managed(
        a ->
            sql.fetch(
                    "select id,name,version from identity.permission_role where active and name ilike ? escape '!' order by name,id limit 20",
                    search(search))
                .map(
                    r ->
                        new RoleOption(
                            r.get("id", UUID.class),
                            r.get("name", String.class),
                            r.get("version", Long.class))));
  }

  public List<Option> accounts(String search) {
    return managed(
        a -> {
          var args = new ArrayList<Object>();
          args.add(search(search));
          args.addAll(a.manageableSchoolIds());
          args.addAll(a.manageableSchoolIds());
          String scope = slots(a.manageableSchoolIds());
          return sql.fetch(
                  """
        select a.id,a.login from identity.account a where a.login ilike ? escape '!'
          and not exists(select 1 from identity.account_permission p where p.account_id=a.id and p.school_id is not null and p.school_id not in (
        """
                      + scope
                      + """
        )) and not exists(select 1 from identity.account_role m where m.account_id=a.id and m.school_id not in (
        """
                      + scope
                      + ")) order by a.login,a.id limit 20",
                  args.toArray())
              .map(r -> new Option(r.get("id", UUID.class), r.get("login", String.class)));
        });
  }

  public List<Option> accountsByIds(List<UUID> accountIds) {
    if (accountIds == null || accountIds.size() > 250)
      throw new IllegalArgumentException("团队账号最多查询250个");
    if (accountIds.stream().anyMatch(Objects::isNull)
        || new HashSet<>(accountIds).size() != accountIds.size())
      throw new IllegalArgumentException("团队账号缺失或重复");
    if (accountIds.isEmpty()) return List.of();
    return managed(
        actor -> {
          String scope = slots(actor.manageableSchoolIds());
          var args = new ArrayList<Object>();
          args.add(actor.tenantId());
          args.addAll(accountIds);
          args.addAll(actor.manageableSchoolIds());
          args.addAll(actor.manageableSchoolIds());
          return sql.fetch(
                  "select a.id,a.login from identity.account a where a.tenant_id=? and a.active and a.id in ("
                      + String.join(",", Collections.nCopies(accountIds.size(), "?"))
                      + ") and not exists(select 1 from identity.account_permission p where p.account_id=a.id and p.school_id is not null and p.school_id not in ("
                      + scope
                      + ")) and not exists(select 1 from identity.account_role m where m.account_id=a.id and m.school_id not in ("
                      + scope
                      + ")) order by a.login,a.id",
                  args.toArray())
              .map(r -> new Option(r.get("id", UUID.class), r.get("login", String.class)));
        });
  }

  public List<Option> schoolsByIds(List<UUID> schoolIds) {
    if (schoolIds == null || schoolIds.size() > 200)
      throw new IllegalArgumentException("团队学校最多查询200个");
    if (schoolIds.stream().anyMatch(Objects::isNull)
        || new HashSet<>(schoolIds).size() != schoolIds.size())
      throw new IllegalArgumentException("团队学校缺失或重复");
    if (schoolIds.isEmpty()) return List.of();
    return managed(
        actor -> {
          var args = new ArrayList<Object>(actor.manageableSchoolIds());
          args.addAll(schoolIds);
          return sql.fetch(
                  "select id,name from organization.unit where kind='SCHOOL' and id in ("
                      + slots(actor.manageableSchoolIds())
                      + ") and id in ("
                      + String.join(",", Collections.nCopies(schoolIds.size(), "?"))
                      + ") order by name,id",
                  args.toArray())
              .map(r -> new Option(r.get("id", UUID.class), r.get("name", String.class)));
        });
  }

  public List<AuthorizationCampusOption> campuses(List<UUID> schoolIds) {
    if (schoolIds == null || schoolIds.size() > 200)
      throw new IllegalArgumentException("校区选项最多查询200所学校");
    if (schoolIds.stream().anyMatch(Objects::isNull)
        || new HashSet<>(schoolIds).size() != schoolIds.size())
      throw new IllegalArgumentException("校区选项学校缺失或重复");
    if (schoolIds.isEmpty()) return List.of();
    return managed(
        actor -> {
          var args = new ArrayList<Object>();
          args.add(actor.tenantId());
          args.addAll(actor.manageableSchoolIds());
          args.addAll(schoolIds);
          return sql.fetch(
                  "select id,school_id,name from organization.unit where tenant_id=? and kind='CAMPUS'"
                      + " and school_id in ("
                      + slots(actor.manageableSchoolIds())
                      + ") and school_id in ("
                      + String.join(",", Collections.nCopies(schoolIds.size(), "?"))
                      + ") order by school_id,name,id",
                  args.toArray())
              .map(
                  row ->
                      new AuthorizationCampusOption(
                          row.get("id", UUID.class),
                          row.get("school_id", UUID.class),
                          row.get("name", String.class)));
        });
  }

  public List<AuthorizationDepartmentOption> departments(List<UUID> schoolIds) {
    if (schoolIds == null || schoolIds.size() > 200)
      throw new IllegalArgumentException("部门选项最多查询200所学校");
    if (schoolIds.stream().anyMatch(Objects::isNull)
        || new HashSet<>(schoolIds).size() != schoolIds.size())
      throw new IllegalArgumentException("部门选项学校缺失或重复");
    if (schoolIds.isEmpty()) return List.of();
    return managed(
        actor -> {
          var args = new ArrayList<Object>();
          args.add(actor.tenantId());
          args.addAll(actor.manageableSchoolIds());
          args.addAll(schoolIds);
          return sql.fetch(
                  "select id,school_id,parent_id,name from organization.unit where tenant_id=? and kind='DEPARTMENT'"
                      + " and deleted_at is null"
                      + " and school_id in ("
                      + slots(actor.manageableSchoolIds())
                      + ") and school_id in ("
                      + String.join(",", Collections.nCopies(schoolIds.size(), "?"))
                      + ") order by school_id,parent_id nulls first,name,id",
                  args.toArray())
              .map(
                  row ->
                      new AuthorizationDepartmentOption(
                          row.get("id", UUID.class),
                          row.get("school_id", UUID.class),
                          row.get("parent_id", UUID.class),
                          row.get("name", String.class)));
        });
  }

  AccountAuthorization load(UUID id) {
    if (id == null) throw new IllegalArgumentException("缺少账号");
    var row =
        sql.fetchOne(
            "select id,tenant_id,login,active,authorization_version,tenant_admin,password_change_required"
                + " from identity.account where id=?",
            id);
    if (row == null) throw new AccessDeniedException("账号不可管理");
    var rules =
        sql.fetch(
                "select action,school_id,effect,expires_at,grant_reason from identity.account_permission where account_id=? order by action,school_id nulls first,effect",
                id)
            .map(
                r ->
                    new Rule(
                        r.get("action", String.class),
                        r.get("school_id", UUID.class),
                        r.get("effect", String.class),
                        r.get("expires_at", java.time.OffsetDateTime.class),
                        r.get("grant_reason", String.class)));
    var assignments =
        sql.fetch(
                "select m.role_id,m.school_id,r.version from identity.account_role m join identity.permission_role r on r.id=m.role_id and r.tenant_id=m.tenant_id where m.account_id=? order by m.role_id,m.school_id",
                id)
            .map(
                r ->
                    new Assignment(
                        r.get("role_id", UUID.class),
                        r.get("school_id", UUID.class),
                        r.get("version", Long.class)));
    var expanded =
        sql.fetch(
                "select p.action,p.school_id,p.effect from ("
                    + PermissionRules.EXPANDED
                    + ") p where p.account_id=?",
                id)
            .map(
                r ->
                    new PermissionRules.Entry(
                        r.get("action", String.class),
                        r.get("school_id", UUID.class),
                        r.get("effect", String.class)));
    var fields =
        sql.fetch(
                "select school_id,field_key,effect from identity.field_grant where account_id=? order by school_id,field_key",
                id)
            .map(
                r ->
                    new StudentFieldRule(
                        r.get("school_id", UUID.class),
                        r.get("field_key", String.class),
                        r.get("effect", String.class)));
    var schoolIds = new HashSet<UUID>();
    fields.stream().map(StudentFieldRule::schoolId).forEach(schoolIds::add);
    rules.stream().map(Rule::schoolId).filter(Objects::nonNull).forEach(schoolIds::add);
    assignments.stream().map(Assignment::schoolId).forEach(schoolIds::add);
    var roleIds =
        assignments.stream().map(Assignment::roleId).collect(java.util.stream.Collectors.toSet());
    List<Option> schoolLabels =
        schoolIds.isEmpty()
            ? List.of()
            : sql.fetch(
                    "select id,name from organization.unit where id in (" + slots(schoolIds) + ")",
                    schoolIds.toArray())
                .map(r -> new Option(r.get("id", UUID.class), r.get("name", String.class)));
    List<RoleOption> roleLabels =
        roleIds.isEmpty()
            ? List.of()
            : sql.fetch(
                    "select id,version,case when active then name else name||'（停用）' end as name from identity.permission_role where id in ("
                        + slots(roleIds)
                        + ")",
                    roleIds.toArray())
                .map(
                    r ->
                        new RoleOption(
                            r.get("id", UUID.class),
                            r.get("name", String.class),
                            r.get("version", Long.class)));
    var tenantAdmin = row.get("tenant_admin", Boolean.class);
    var active = row.get("active", Boolean.class);
    var tenant = row.get("tenant_id", UUID.class);
    return new AccountAuthorization(
        id,
        row.get("login", String.class),
        active,
        row.get("authorization_version", Long.class),
        rules,
        assignments,
        PermissionRules.calculate(
            id,
            tenant,
            active,
            expanded,
            tenantAdmin,
            row.get("password_change_required", Boolean.class),
            active && tenantAdmin ? tenantSchoolIds(tenant) : Set.of()),
        schoolLabels,
        roleLabels,
        fields);
  }

  void boundary(CurrentPermissions actor, AccountAuthorization target) {
    var scope = actor.manageableSchoolIds();
    var p = target.effective();
    // 同时检查原始配置和最终权限：即使DENY暂时遮住外校ALLOW，也不交给局部管理员改动。
    if (target.studentFields().stream().anyMatch(f -> !scope.contains(f.schoolId()))
        || target.rules().stream()
            .anyMatch(r -> r.schoolId() != null && !scope.contains(r.schoolId()))
        || target.assignments().stream().anyMatch(r -> !scope.contains(r.schoolId()))
        || !scope.containsAll(p.readableSchoolIds())
        || !scope.containsAll(p.maintainableSchoolIds())
        || !scope.containsAll(p.manageableSchoolIds())) throw new AccessDeniedException("超出委派管理范围");
  }

  public AccountAuthorization get(UUID id) {
    return managed(
        a -> {
          var result = load(id);
          boundary(a, result);
          return result;
        });
  }

  private void validate(Replacement input) {
    if (input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.rules() == null
        || input.assignments() == null
        || input.rules().size() > 200
        || input.assignments().size() > 200) throw new IllegalArgumentException("需要版本及有界的完整授权集合");
    for (var r : input.rules())
      if (r == null
          || !PermissionRules.ACTIONS.contains(Objects.toString(r.action(), ""))
          || !Set.of("ALLOW", "DENY").contains(Objects.toString(r.effect(), "")))
        throw new IllegalArgumentException("无效权限规则");
    for (var m : input.assignments())
      if (m == null
          || m.roleId() == null
          || m.schoolId() == null
          || m.expectedRoleVersion() == null
          || m.expectedRoleVersion() < 0) throw new IllegalArgumentException("角色必须指定学校及模板版本");
    for (var r : input.rules()) {
      if (r.reason() != null && r.reason().length() > 200)
        throw new IllegalArgumentException("授权原因不能超过200字");
      if (r.expiresAt() != null
          && (!"ALLOW".equals(r.effect())
              || r.schoolId() == null
              || r.reason() == null
              || r.reason().isBlank()
              || PermissionRules.tenantAdminActions().contains(r.action())))
        throw new IllegalArgumentException("临时支援仅限学校业务允许规则，须填写原因");
    }
    if (input.rules().stream()
                .map(r -> new Rule(r.action(), r.schoolId(), r.effect()))
                .distinct()
                .count()
            != input.rules().size()
        || input.assignments().stream()
                .map(m -> Map.entry(m.roleId(), m.schoolId()))
                .distinct()
                .count()
            != input.assignments().size()) throw new IllegalArgumentException("不接受重复规则");
  }

  /** 预览与保存共用同一版本、委派范围和角色可分配校验。 */
  private Map<UUID, RoleDefinition> validateReplacement(
      CurrentPermissions actor, AccountAuthorization before, Replacement input) {
    validate(input);
    if (input.studentFields() != null) {
      if (input.studentFields().size() > 200) throw new IllegalArgumentException("字段规则过多");
      var keys = new HashSet<String>();
      for (var field : input.studentFields()) {
        if (field == null
            || field.schoolId() == null
            || !Set.of(
                    "STUDENT_PHONE",
                    "STUDENT_EMAIL",
                    "STUDENT_BIRTHDAY",
                    "STUDENT_CERT",
                    "CONTACT_PHONE")
                .contains(Objects.toString(field.fieldKey(), ""))
            || !Set.of("ALLOW", "DENY").contains(Objects.toString(field.effect(), ""))
            || !keys.add(field.schoolId() + ":" + field.fieldKey()))
          throw new IllegalArgumentException("字段授权无效或重复");
        if (!actor.manageableSchoolIds().contains(field.schoolId()))
          throw new AccessDeniedException("字段超出学校范围");
      }
      if (!new HashSet<>(input.studentFields()).equals(new HashSet<>(before.studentFields()))
          && (actor.accountId().equals(before.accountId()) || !actor.tenantAdmin()))
        throw new AccessDeniedException("仅机构管理员可变更其他账号的字段例外");
    }
    if (before.version() != input.expectedVersion())
      throw new AuthorizationConflict("AUTHORIZATION_VERSION_CONFLICT");
    // 防止老客户端在全量保存时把临时增权静默变为永久授权。
    for (var old : before.rules())
      if (old.expiresAt() != null
          && input.rules().stream()
              .anyMatch(
                  r ->
                      r.action().equals(old.action())
                          && Objects.equals(old.schoolId(), r.schoolId())
                          && "ALLOW".equals(r.effect())
                          && r.expiresAt() == null))
        throw new IllegalArgumentException("请先撤销临时支援，再单独办理长期授权");
    for (var rule : input.rules())
      if (rule.schoolId() != null && !actor.manageableSchoolIds().contains(rule.schoolId()))
        throw new AccessDeniedException("规则超出委派范围");
    for (var assignment : input.assignments())
      if (!actor.manageableSchoolIds().contains(assignment.schoolId()))
        throw new AccessDeniedException("角色分配超出委派范围");

    var roleIds =
        input.assignments().stream()
            .map(Assignment::roleId)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    if (roleIds.isEmpty()) return Map.of();
    var rows =
        sql.fetch(
            "select r.id,r.name,r.version,g.action,g.effect from identity.permission_role r"
                + " left join identity.role_action g on g.tenant_id=r.tenant_id and g.role_id=r.id"
                + " where r.tenant_id=? and r.active and r.id in ("
                + slots(roleIds)
                + ") order by r.id,g.action,g.effect",
            prepend(actor.tenantId(), roleIds));
    var names = new LinkedHashMap<UUID, String>();
    var versions = new HashMap<UUID, Long>();
    var actions = new HashMap<UUID, List<RoleTemplateManagement.RoleAction>>();
    for (var row : rows) {
      UUID id = row.get("id", UUID.class);
      names.put(id, row.get("name", String.class));
      versions.put(id, row.get("version", Long.class));
      String action = row.get("action", String.class);
      if (action != null)
        actions
            .computeIfAbsent(id, ignored -> new ArrayList<>())
            .add(new RoleTemplateManagement.RoleAction(action, row.get("effect", String.class)));
    }
    if (names.size() != roleIds.size()) throw new AccessDeniedException("角色不可分配");
    var definitions = new LinkedHashMap<UUID, RoleDefinition>();
    for (UUID id : roleIds)
      definitions.put(
          id,
          new RoleDefinition(
              id,
              names.get(id),
              versions.get(id),
              List.copyOf(actions.getOrDefault(id, List.of()))));
    for (var assignment : input.assignments())
      if (!assignment.expectedRoleVersion().equals(definitions.get(assignment.roleId()).version()))
        throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");
    return Map.copyOf(definitions);
  }

  private Object[] prepend(UUID tenantId, Collection<UUID> ids) {
    var args = new ArrayList<Object>(ids.size() + 1);
    args.add(tenantId);
    args.addAll(ids);
    return args.toArray();
  }

  /** 按提交草稿重算全部动作；不写库，且不复用前端的授权合并逻辑。 */
  public AuthorizationImpactPreview preview(UUID id, Replacement input) {
    return managed(
        actor -> {
          var before = load(id);
          boundary(actor, before);
          var roleDefinitions = validateReplacement(actor, before, input);
          var effectiveRules = new ArrayList<PermissionRules.Entry>();
          var sourceSchools = new LinkedHashSet<UUID>();
          var groupedSources = new LinkedHashMap<SourceKey, Set<UUID>>();
          var now = java.time.OffsetDateTime.now();
          for (var rule : input.rules()) {
            if (rule.expiresAt() != null && !rule.expiresAt().isAfter(now)) continue;
            effectiveRules.add(
                new PermissionRules.Entry(rule.action(), rule.schoolId(), rule.effect()));
            if (rule.schoolId() != null) sourceSchools.add(rule.schoolId());
            groupedSources
                .computeIfAbsent(
                    new SourceKey(
                        rule.action(),
                        "DIRECT",
                        "账号直接权限",
                        null,
                        rule.effect(),
                        rule.schoolId() == null),
                    ignored -> new LinkedHashSet<>())
                .add(rule.schoolId());
          }
          for (var assignment : input.assignments()) {
            var role = roleDefinitions.get(assignment.roleId());
            sourceSchools.add(assignment.schoolId());
            for (var roleAction : role.actions()) {
              effectiveRules.add(
                  new PermissionRules.Entry(
                      roleAction.action(), assignment.schoolId(), roleAction.effect()));
              groupedSources
                  .computeIfAbsent(
                      new SourceKey(
                          roleAction.action(),
                          "ROLE",
                          role.name(),
                          role.id(),
                          roleAction.effect(),
                          false),
                      ignored -> new LinkedHashSet<>())
                  .add(assignment.schoolId());
            }
          }

          var tenantAdmin = before.effective().tenantAdmin();
          var allTenantSchools =
              tenantAdmin ? tenantSchoolIds(before.effective().tenantId()) : Set.<UUID>of();
          var effective =
              PermissionRules.calculate(
                  before.accountId(),
                  before.effective().tenantId(),
                  before.active(),
                  effectiveRules,
                  tenantAdmin,
                  before.effective().passwordChangeRequired(),
                  allTenantSchools);
          var grants =
              PermissionRules.grants(
                  before.active() ? effectiveRules : List.of(),
                  effective.tenantAdmin(),
                  allTenantSchools);
          var grantsByAction =
              grants.stream()
                  .collect(java.util.stream.Collectors.toMap(ActionGrant::action, g -> g));
          grants.forEach(grant -> sourceSchools.addAll(grant.schoolIds()));

          var schoolLabels = new HashMap<UUID, Option>();
          if (!sourceSchools.isEmpty())
            sql.fetch(
                    "select id,name from organization.unit where kind='SCHOOL' and id in ("
                        + slots(sourceSchools)
                        + ") order by name,id",
                    sourceSchools.toArray())
                .forEach(
                    row ->
                        schoolLabels.put(
                            row.get("id", UUID.class),
                            new Option(row.get("id", UUID.class), row.get("name", String.class))));

          var actions = new ArrayList<ActionPreview>();
          for (var action : PermissionCatalog.ACTIONS) {
            var grant = grantsByAction.get(action.code());
            boolean granted = effective.grantedActions().contains(action.code());
            List<Option> schools =
                action.scope() == PermissionCatalog.Scope.SCHOOL && grant != null
                    ? grant.schoolIds().stream()
                        .map(schoolLabels::get)
                        .filter(Objects::nonNull)
                        .sorted(Comparator.comparing(Option::name).thenComparing(Option::id))
                        .toList()
                    : List.of();
            var sources =
                groupedSources.entrySet().stream()
                    .filter(entry -> entry.getKey().action().equals(action.code()))
                    .map(
                        entry -> {
                          var key = entry.getKey();
                          var labels =
                              entry.getValue().stream()
                                  .filter(Objects::nonNull)
                                  .map(schoolLabels::get)
                                  .filter(Objects::nonNull)
                                  .sorted(
                                      Comparator.comparing(Option::name).thenComparing(Option::id))
                                  .toList();
                          return new AuthorizationSource(
                              key.type(),
                              key.name(),
                              key.roleId(),
                              key.effect(),
                              key.functionalOnly(),
                              labels);
                        })
                    .toList();
            actions.add(
                new ActionPreview(
                    action.code(),
                    action.group(),
                    action.label(),
                    action.description(),
                    action.scope(),
                    granted,
                    effective.tenantAdmin()
                        && PermissionRules.tenantAdminActions().contains(action.code()),
                    action.scope() == PermissionCatalog.Scope.TENANT
                        ? granted
                        : grant != null && grant.functionalOnly(),
                    schools,
                    sources));
          }
          return new AuthorizationImpactPreview(
              input.expectedVersion(), before.active(), effective.tenantAdmin(), actions);
        });
  }

  JSONB auditRules(AccountAuthorization value) {
    return JSONB.valueOf(
        json.writeValueAsString(
            Map.of(
                "rules",
                value.rules(),
                "assignments",
                value.assignments(),
                "studentFields",
                value.studentFields())));
  }

  boolean hasFullAdministrator() {
    // 用数据库集合运算检查所有学校仍被至少一位可用管理员覆盖，不逐账号循环查询。
    // 租户管理员按标记就覆盖全部学校（含零学校），不受规则行影响；其余账号仍按规则聚合。
    return sql.fetchOne(
            """
      with rules as (
      """
                + PermissionRules.EXPANDED
                + """
      ), effective as (
        select distinct p.account_id,p.school_id from rules p
        join identity.account a on a.id=p.account_id and a.active
        join identity.tenant t on t.id=a.tenant_id and t.active
        where p.action='AUTHORIZATION_MANAGE' and p.effect='ALLOW' and p.school_id is not null
        and not exists(select 1 from rules d where d.account_id=p.account_id and d.action=p.action and d.effect='DENY' and (d.school_id is null or d.school_id=p.school_id))
      ) select exists(
        select 1 from identity.account a join identity.tenant t on t.id=a.tenant_id and t.active
         where a.active and a.tenant_admin
      ) or exists(select 1 from effective group by account_id
        having count(distinct school_id)=(select count(*) from organization.unit where kind='SCHOOL')) as present
      """)
        .get("present", Boolean.class);
  }

  public AccountAuthorization replace(UUID id, Replacement input) {
    return managed(
        actor -> {
          var before = load(id);
          boundary(actor, before);
          validateReplacement(actor, before, input);
          // 自身可以撤销直接增权，但移除拒绝、改角色都可能扩大实际范围。
          if (actor.accountId().equals(id)
              && (input.rules().stream()
                      .anyMatch(r -> "ALLOW".equals(r.effect()) && !before.rules().contains(r))
                  || before.rules().stream()
                      .anyMatch(r -> "DENY".equals(r.effect()) && !input.rules().contains(r))
                  || !new HashSet<>(before.assignments())
                      .equals(new HashSet<>(input.assignments()))))
            throw new AccessDeniedException("请由其他授权管理员复核并办理本人增权");
          var roleIds =
              input.assignments().stream()
                  .map(Assignment::roleId)
                  .collect(java.util.stream.Collectors.toSet());
          sql.execute("delete from identity.account_permission where account_id=?", id);
          sql.execute("delete from identity.account_role where account_id=?", id);
          // 每条集合最多200；批量写入同一事务，不让多个请求形成意外并集。
          var ruleInsert =
              sql.batch(
                  "insert into identity.account_permission(tenant_id,account_id,action,school_id,effect,expires_at,grant_reason) values (?,?,?,?,?,cast(? as timestamptz),?)");
          for (var r : input.rules())
            ruleInsert.bind(
                actor.tenantId(),
                id,
                r.action(),
                r.schoolId(),
                r.effect(),
                r.expiresAt(),
                r.reason());
          if (!input.rules().isEmpty()) ruleInsert.execute();
          var assignmentInsert =
              sql.batch(
                  "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)");
          for (var m : input.assignments())
            assignmentInsert.bind(actor.tenantId(), id, m.roleId(), m.schoolId());
          if (!input.assignments().isEmpty()) assignmentInsert.execute();
          if (input.studentFields() != null
              && !new HashSet<>(input.studentFields())
                  .equals(new HashSet<>(before.studentFields()))) {
            sql.execute(
                "delete from identity.field_grant where tenant_id=? and account_id=?",
                actor.tenantId(),
                id);
            for (var field : input.studentFields())
              sql.execute(
                  "insert into identity.field_grant(tenant_id,account_id,school_id,field_key,effect) values(?,?,?,?,?)",
                  actor.tenantId(),
                  id,
                  field.schoolId(),
                  field.fieldKey(),
                  field.effect());
          }
          if (sql.execute(
                  "update identity.account set authorization_version=authorization_version+1 where id=? and authorization_version=?",
                  id,
                  input.expectedVersion())
              != 1) throw new AuthorizationConflict("AUTHORIZATION_VERSION_CONFLICT");
          var after = load(id);
          boundary(actor, after);
          if (!hasFullAdministrator())
            throw new AuthorizationConflict("LAST_AUTHORIZATION_ADMINISTRATOR");
          var changedAssignments = new HashSet<>(before.assignments());
          for (var assignment : input.assignments())
            if (!changedAssignments.add(assignment)) changedAssignments.remove(assignment);
          var changedRoles =
              changedAssignments.stream()
                  .map(Assignment::roleId)
                  .collect(java.util.stream.Collectors.toSet());
          // 角色分配变化也使模板编辑页的影响人数快照过期。
          if (!changedRoles.isEmpty())
            sql.execute(
                "update identity.permission_role set version=version+1 where id in ("
                    + slots(changedRoles)
                    + ")",
                changedRoles.toArray());
          after = load(id);
          sql.execute(
              "insert into audit.authorization_event(tenant_id,actor_id,target_account_id,previous_version,next_version,before_rules,after_rules,trace_id) values (?,?,?,?,?,?::jsonb,?::jsonb,?)",
              actor.tenantId(),
              actor.accountId(),
              id,
              before.version(),
              after.version(),
              auditRules(before),
              auditRules(after),
              RequestTrace.id());
          return after;
        });
  }

  public RoleAssignmentImpact previewRoleAssignments(RoleAssignmentPreviewRequest input) {
    return managed(actor -> roleAssignmentImpact(actor, input));
  }

  public RoleAssignmentBatchResult batchRoleAssignments(RoleAssignmentBatchRequest input) {
    return managed(
        actor -> {
          validateRoleAssignmentBatch(input);
          String fingerprint = roleAssignmentFingerprint(actor, input);
          var previous =
              sql.fetchOne(
                  "select fingerprint,result_json from identity.role_assignment_batch_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  input.requestId());
          if (previous != null) {
            // 幂等重放仍重新确认当前委派范围，避免权限收窄后泄露旧结果。
            requireRoleAssignmentBoundary(actor, input.schoolId(), input.accountIds());
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new AuthorizationConflict("ROLE_ASSIGNMENT_REQUEST_MISMATCH");
            var result =
                json.readValue(
                    previous.get("result_json").toString(), RoleAssignmentBatchResult.class);
            return result;
          }

          var impactInput =
              new RoleAssignmentPreviewRequest(
                  input.roleId(),
                  input.schoolId(),
                  input.operation(),
                  input.expectedRoleVersion(),
                  input.accountIds());
          var impact = roleAssignmentImpact(actor, impactInput);
          if (!impact.impactToken().equals(input.impactToken()))
            throw new AuthorizationConflict("ROLE_ASSIGNMENT_IMPACT_CHANGED");
          if (impact.changedCount() > 0
              && sql.execute(
                      "update identity.permission_role set version=version+1 where id=? and version=?",
                      input.roleId(),
                      input.expectedRoleVersion())
                  != 1) throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");

          boolean changesSelf = false;
          var changes = new ArrayList<RoleAssignmentChange>();
          var changed = 0;
          for (var target : impact.targets()) {
            if (!target.willChange()) {
              changes.add(
                  new RoleAssignmentChange(
                      target.accountId(), target.login(), false, target.authorizationVersion()));
              continue;
            }
            if (actor.accountId().equals(target.accountId())) changesSelf = true;
            var before = load(target.accountId());
            if (before.version() != target.authorizationVersion())
              throw new AuthorizationConflict("ROLE_ASSIGNMENT_IMPACT_CHANGED");
            boundary(actor, before);
            int assignmentChanged =
                input.operation() == RoleAssignmentOperation.ADD
                    ? sql.execute(
                        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
                        actor.tenantId(),
                        target.accountId(),
                        input.roleId(),
                        input.schoolId())
                    : sql.execute(
                        "delete from identity.account_role where tenant_id=? and account_id=? and role_id=? and school_id=?",
                        actor.tenantId(),
                        target.accountId(),
                        input.roleId(),
                        input.schoolId());
            if (assignmentChanged != 1)
              throw new AuthorizationConflict("ROLE_ASSIGNMENT_IMPACT_CHANGED");
            if (sql.execute(
                    "update identity.account set authorization_version=authorization_version+1 where id=? and authorization_version=?",
                    target.accountId(),
                    target.authorizationVersion())
                != 1) throw new AuthorizationConflict("AUTHORIZATION_VERSION_CONFLICT");
            var after = load(target.accountId());
            boundary(actor, after);
            sql.execute(
                "insert into audit.authorization_event(tenant_id,actor_id,target_account_id,previous_version,next_version,before_rules,after_rules,trace_id) values (?,?,?,?,?,?::jsonb,?::jsonb,?)",
                actor.tenantId(),
                actor.accountId(),
                target.accountId(),
                before.version(),
                after.version(),
                auditRules(before),
                auditRules(after),
                RequestTrace.id());
            changes.add(
                new RoleAssignmentChange(target.accountId(), after.login(), true, after.version()));
            changed++;
          }
          if (changed > 0) {
            if (!hasFullAdministrator())
              throw new AuthorizationConflict("LAST_AUTHORIZATION_ADMINISTRATOR");
            if (changesSelf) throw new AccessDeniedException("不可批量修改本人角色");
          }
          var result =
              new RoleAssignmentBatchResult(
                  input.roleId(),
                  input.schoolId(),
                  input.operation(),
                  changed,
                  changes.size() - changed,
                  changes);
          sql.execute(
              "insert into identity.role_assignment_batch_request(tenant_id,actor_id,request_id,fingerprint,result_json) values (?,?,?,? ,?::jsonb)",
              actor.tenantId(),
              actor.accountId(),
              input.requestId(),
              fingerprint,
              json.writeValueAsString(result));
          return result;
        });
  }

  private void validateRoleAssignmentBatch(RoleAssignmentBatchRequest input) {
    if (input == null
        || input.requestId() == null
        || input.roleId() == null
        || input.schoolId() == null
        || input.operation() == null
        || input.expectedRoleVersion() == null
        || input.expectedRoleVersion() < 0
        || input.impactToken() == null
        || input.impactToken().isBlank()) throw new IllegalArgumentException("需要批量角色分配身份、范围和预览令牌");
    validateRoleAssignmentAccounts(input.accountIds());
  }

  private void validateRoleAssignmentAccounts(List<UUID> accountIds) {
    if (accountIds == null || accountIds.isEmpty() || accountIds.size() > MAX_ROLE_BATCH_ACCOUNTS)
      throw new IllegalArgumentException("每次须选择1到20个账号");
    if (accountIds.stream().anyMatch(Objects::isNull)
        || new HashSet<>(accountIds).size() != accountIds.size())
      throw new IllegalArgumentException("账号列表无效或重复");
  }

  private RoleAssignmentImpact roleAssignmentImpact(
      CurrentPermissions actor, RoleAssignmentPreviewRequest input) {
    if (input == null
        || input.roleId() == null
        || input.schoolId() == null
        || input.operation() == null
        || input.expectedRoleVersion() == null
        || input.expectedRoleVersion() < 0) throw new IllegalArgumentException("需要角色、学校、操作及有效版本");
    validateRoleAssignmentAccounts(input.accountIds());
    if (!actor.manageableSchoolIds().contains(input.schoolId()))
      throw new AccessDeniedException("角色分配超出委派范围");
    var role =
        sql.fetchOne(
            "select id,name,active,version from identity.permission_role where id=?",
            input.roleId());
    if (role == null) throw new AccessDeniedException("角色不可管理");
    if (!role.get("version", Long.class).equals(input.expectedRoleVersion()))
      throw new AuthorizationConflict("ROLE_VERSION_CONFLICT");
    if (input.operation() == RoleAssignmentOperation.ADD
        && !Boolean.TRUE.equals(role.get("active", Boolean.class)))
      throw new AuthorizationConflict("ROLE_NOT_ASSIGNABLE");
    var targets = new ArrayList<RoleAssignmentTarget>();
    for (UUID accountId : input.accountIds()) {
      var account = load(accountId);
      boundary(actor, account);
      boolean assigned =
          account.assignments().stream()
              .anyMatch(
                  assignment ->
                      assignment.roleId().equals(input.roleId())
                          && assignment.schoolId().equals(input.schoolId()));
      boolean willChange = input.operation() == RoleAssignmentOperation.ADD ? !assigned : assigned;
      targets.add(
          new RoleAssignmentTarget(
              accountId, account.login(), assigned, willChange, account.version()));
    }
    long changes = targets.stream().filter(RoleAssignmentTarget::willChange).count();
    return new RoleAssignmentImpact(
        input.roleId(),
        role.get("name", String.class),
        role.get("version", Long.class),
        input.schoolId(),
        input.operation(),
        roleAssignmentImpactToken(actor, input, targets),
        Math.toIntExact(changes),
        targets.size() - Math.toIntExact(changes),
        targets);
  }

  private void requireRoleAssignmentBoundary(
      CurrentPermissions actor, UUID schoolId, List<UUID> accountIds) {
    if (!actor.manageableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("角色分配超出委派范围");
    for (UUID accountId : accountIds) boundary(actor, load(accountId));
  }

  private String roleAssignmentImpactToken(
      CurrentPermissions actor,
      RoleAssignmentPreviewRequest input,
      List<RoleAssignmentTarget> targets) {
    var canonical = new StringBuilder("role-assignment-impact-v1\n");
    canonical
        .append(actor.tenantId())
        .append('\n')
        .append(actor.accountId())
        .append('\n')
        .append(input.roleId())
        .append('\n')
        .append(input.expectedRoleVersion())
        .append('\n')
        .append(input.schoolId())
        .append('\n')
        .append(input.operation())
        .append('\n');
    targets.stream()
        .sorted(Comparator.comparing(RoleAssignmentTarget::accountId))
        .forEach(
            target ->
                canonical
                    .append(target.accountId())
                    .append('\t')
                    .append(target.authorizationVersion())
                    .append('\t')
                    .append(target.assigned())
                    .append('\n'));
    return sha256(canonical.toString());
  }

  private String roleAssignmentFingerprint(
      CurrentPermissions actor, RoleAssignmentBatchRequest input) {
    var canonical = new StringBuilder("role-assignment-request-v1\n");
    canonical
        .append(actor.tenantId())
        .append('\n')
        .append(actor.accountId())
        .append('\n')
        .append(input.roleId())
        .append('\n')
        .append(input.schoolId())
        .append('\n')
        .append(input.operation())
        .append('\n')
        .append(input.expectedRoleVersion())
        .append('\n')
        .append(input.impactToken())
        .append('\n');
    input.accountIds().stream().sorted().forEach(id -> canonical.append(id).append('\n'));
    return sha256(canonical.toString());
  }

  private String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 不可用", impossible);
    }
  }
}
