package org.teraschool.identity.internal;

import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.*;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.*;
import org.teraschool.platform.api.TenantTransactions;

/** 认证基础设施只读独立账号表；会话不缓存权威租户状态、权限或范围。 */
@Service
public class DatabaseIdentity implements UserDetailsService, CurrentActor {
  private final JdbcTemplate jdbc;
  private final org.jooq.DSLContext sql;
  private final TenantTransactions tx;

  public DatabaseIdentity(
      @Qualifier("identityDataSource") DataSource source,
      org.jooq.DSLContext sql,
      TenantTransactions tx) {
    jdbc = new JdbcTemplate(source);
    this.sql = sql;
    this.tx = tx;
  }

  @Override
  public UserDetails loadUserByUsername(String login) {
    var scope = LoginScope.current();
    var code = scope == null ? "" : scope.code();
    var users =
        jdbc.query(
            """
      select a.id,a.password_hash,a.credential_version,a.active and t.active,
             coalesce(l.failures>=5 and l.until_at>now(),false)
      from identity.account a join identity.tenant t on t.id=a.tenant_id
      left join identity.login_attempt l on l.account_id=a.id and l.version=a.credential_version
      where lower(btrim(a.login))=lower(?) and
        (t.code=? or (?='' and not (select scoped from identity.login_policy)))
      limit 2
      """,
            (r, n) ->
                User.withUsername(r.getString(1) + "~" + r.getLong(3))
                    .password(r.getString(2))
                    .disabled(!r.getBoolean(4))
                    .accountLocked(r.getBoolean(5))
                    .authorities("AUTHENTICATED")
                    .build(),
            login.strip(),
            code,
            code);
    if (users.size() != 1) throw new UsernameNotFoundException("账号或凭据无效");
    var user = users.getFirst();
    if (scope != null) {
      var key = user.getUsername().split("~");
      scope.resolved(UUID.fromString(key[0]), Long.parseLong(key[1]));
    }
    return user;
  }

  private record Snapshot(
      UUID account,
      UUID tenant,
      java.util.List<PermissionRules.Entry> rules,
      boolean tenantAdmin,
      boolean passwordChangeRequired,
      java.util.Set<UUID> tenantSchoolIds) {}

  /** 租户管理员要覆盖“全部学校（含以后新建的）”，每次取权限时现查，不缓存学校快照。 */
  private java.util.Set<UUID> tenantSchoolIds(UUID tenant) {
    return tx.execute(
        tenant,
        () ->
            new java.util.LinkedHashSet<>(
                sql.fetch(
                        "select id from organization.unit where tenant_id=? and kind='SCHOOL' order by id",
                        tenant)
                    .map(r -> r.get("id", UUID.class))));
  }

  private java.util.Set<UUID> tenantSchoolIdsInTransaction(UUID tenant) {
    return new java.util.LinkedHashSet<>(
        sql.fetch(
                "select id from organization.unit where tenant_id=? and kind='SCHOOL' order by id",
                tenant)
            .map(r -> r.get("id", UUID.class)));
  }

  private Snapshot snapshot() {
    var principal = SessionPrincipal.current();
    UUID account = principal.account();
    // 一条语句在同一快照加载可用状态与全部规则，不拼接不同读取时点的allow/deny。
    var rows =
        jdbc.query(
            PermissionRules.CURRENT,
            (r, n) ->
                new Object[] {
                  r.getObject(2, UUID.class),
                  r.getLong(6),
                  new PermissionRules.Entry(
                      r.getString(3), r.getObject(4, UUID.class), r.getString(5)),
                  r.getBoolean(7),
                  r.getBoolean(8)
                },
            account);
    if (rows.isEmpty()) throw new AccessDeniedException("账号或机构不可用");
    if (!Long.valueOf(principal.version()).equals(rows.getFirst()[1]))
      throw new AccessDeniedException("会话已撤销");
    var tenant = (UUID) rows.getFirst()[0];
    var tenantAdmin = (Boolean) rows.getFirst()[3];
    return new Snapshot(
        account,
        tenant,
        rows.stream().map(r -> (PermissionRules.Entry) r[2]).toList(),
        tenantAdmin,
        (Boolean) rows.getFirst()[4],
        tenantAdmin ? tenantSchoolIds(tenant) : java.util.Set.of());
  }

  @Override
  public CurrentPermissions permissions() {
    var value = snapshot();
    return PermissionRules.calculate(
        value.account(),
        value.tenant(),
        true,
        value.rules(),
        value.tenantAdmin(),
        value.passwordChangeRequired(),
        value.tenantSchoolIds());
  }

  @Override
  public java.util.List<ActionGrant> actionGrants() {
    var value = snapshot();
    return PermissionRules.grants(value.rules(), value.tenantAdmin(), value.tenantSchoolIds());
  }

  @Override
  public SessionContext sessionContext() {
    var value = permissions();
    var rows =
        jdbc.query(
            "select t.name,a.login,a.account_kind from identity.account a"
                + " join identity.tenant t on t.id=a.tenant_id where a.id=?",
            (r, n) -> new String[] {r.getString(1), r.getString(2), r.getString(3)},
            value.accountId());
    if (rows.isEmpty()) throw new AccessDeniedException("账号或机构不可用");
    var login = rows.getFirst()[1];
    return new SessionContext(
        value.accountId(),
        value.tenantId(),
        rows.getFirst()[0],
        login,
        login,
        rows.getFirst()[2],
        value.tenantAdmin(),
        value.passwordChangeRequired());
  }

  @Override
  public Actor requireResource(String kind, boolean maintenance) {
    var value = snapshot();
    return PermissionRules.resource(
        value.account(),
        value.tenant(),
        value.rules(),
        kind,
        maintenance,
        value.tenantAdmin(),
        value.tenantSchoolIds());
  }

  @Override
  public Actor requireResourceInTransaction(String kind, boolean maintenance) {
    var value = transactionSnapshot();
    return PermissionRules.resource(
        value.account(),
        value.tenant(),
        value.rules(),
        kind,
        maintenance,
        value.tenantAdmin(),
        value.tenantSchoolIds());
  }

  @Override
  public ResourceScope requireResourceScope(String kind) {
    var value = snapshot();
    return PermissionRules.scope(
        value.account(),
        value.tenant(),
        value.rules(),
        kind,
        value.tenantAdmin(),
        value.tenantSchoolIds());
  }

  @Override
  public Actor requireAction(String action) {
    var value = snapshot();
    return PermissionRules.action(
        value.account(),
        value.tenant(),
        value.rules(),
        action,
        value.tenantAdmin(),
        value.tenantSchoolIds());
  }

  @Override
  public Actor requireActionInTransaction(String action) {
    var value = transactionSnapshot();
    return PermissionRules.action(
        value.account(),
        value.tenant(),
        value.rules(),
        action,
        value.tenantAdmin(),
        value.tenantSchoolIds());
  }

  @Override
  public ResourceScope requireResourceScopeInTransaction(String kind) {
    var value = transactionSnapshot();
    return PermissionRules.scope(
        value.account(),
        value.tenant(),
        value.rules(),
        kind,
        value.tenantAdmin(),
        value.tenantSchoolIds());
  }

  @Override
  public java.util.Set<UUID> teamMemberAccounts(String kind, UUID schoolId, boolean maintenance) {
    var value = snapshot();
    return tx.execute(
        value.tenant(), () -> teamMembers(transactionSnapshot(), kind, schoolId, maintenance));
  }

  @Override
  public java.util.Set<UUID> teamMemberAccountsInTransaction(
      String kind, UUID schoolId, boolean maintenance) {
    return teamMembers(transactionSnapshot(), kind, schoolId, maintenance);
  }

  @Override
  public CodedValueScope requireAmountTypeScope(UUID schoolId, String action, boolean maintenance) {
    var value = snapshot();
    return tx.execute(
        value.tenant(),
        () -> amountTypeScope(transactionSnapshot(), schoolId, action, maintenance));
  }

  @Override
  public CodedValueScope requireAmountTypeScopeInTransaction(
      UUID schoolId, String action, boolean maintenance) {
    return amountTypeScope(transactionSnapshot(), schoolId, action, maintenance);
  }

  @Override
  public EntityIdScope requireChannelEntityScope(UUID schoolId, boolean maintenance) {
    var value = snapshot();
    return tx.execute(
        value.tenant(), () -> channelEntityScope(transactionSnapshot(), schoolId, maintenance));
  }

  @Override
  public EntityIdScope requireChannelEntityScopeInTransaction(UUID schoolId, boolean maintenance) {
    return channelEntityScope(transactionSnapshot(), schoolId, maintenance);
  }

  @Override
  public EntityIdScope requireCurriculumScope(UUID schoolId, String action, boolean maintenance) {
    var value = snapshot();
    return tx.execute(
        value.tenant(),
        () -> curriculumScope(transactionSnapshot(), schoolId, action, maintenance));
  }

  @Override
  public EntityIdScope requireCurriculumScopeInTransaction(
      UUID schoolId, String action, boolean maintenance) {
    return curriculumScope(transactionSnapshot(), schoolId, action, maintenance);
  }

  private EntityIdScope curriculumScope(
      Snapshot value, UUID schoolId, String action, boolean maintenance) {
    if (schoolId == null || action == null || action.isBlank())
      throw new IllegalArgumentException("需要学校和权限动作");
    var grant =
        PermissionRules.action(
            value.account(),
            value.tenant(),
            value.rules(),
            action,
            value.tenantAdmin(),
            value.tenantSchoolIds());
    if (!grant.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的教学项目范围权限");
    if (sql.fetchOne(
            "select 1 from identity.active_account_permission where tenant_id=? and account_id=? "
                + "and action=? and effect='ALLOW' and (school_id is null or school_id=?) limit 1",
            value.tenant(),
            value.account(),
            action,
            schoolId)
        != null) return EntityIdScope.all();

    var roles =
        sql.fetch(
                "select assignment.role_id from identity.account_role assignment "
                    + "join identity.permission_role role on role.tenant_id=assignment.tenant_id "
                    + "and role.id=assignment.role_id and role.active "
                    + "join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id "
                    + "and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW' "
                    + "where assignment.tenant_id=? and assignment.account_id=? and assignment.school_id=?",
                action,
                value.tenant(),
                value.account(),
                schoolId)
            .map(row -> row.get("role_id", UUID.class));
    if (roles.isEmpty()) return EntityIdScope.all();

    var allowed = new LinkedHashSet<UUID>();
    for (var roleId : roles) {
      var ids = new HashMap<String, Set<UUID>>();
      var modes = new HashMap<String, String>();
      sql.fetch(
              "select configured.access_level,configured.scope_mode,member.curriculum_id "
                  + "from identity.role_curriculum_scope configured "
                  + "left join identity.role_curriculum_member member on member.tenant_id=configured.tenant_id "
                  + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                  + "and member.access_level=configured.access_level "
                  + "where configured.tenant_id=? and configured.role_id=? and configured.school_id=?",
              value.tenant(),
              roleId,
              schoolId)
          .forEach(
              row -> {
                var level = row.get("access_level", String.class);
                modes.put(level, row.get("scope_mode", String.class));
                var curriculumId = row.get("curriculum_id", UUID.class);
                if (curriculumId != null)
                  ids.computeIfAbsent(level, ignored -> new LinkedHashSet<>()).add(curriculumId);
              });
      var read = configuredCurriculumIds("READ", modes, ids);
      var maintain = maintenance ? configuredCurriculumIds("MAINTAIN", modes, ids) : null;
      if (read == null && maintain == null) return EntityIdScope.all();
      var roleAllowed =
          read == null
              ? new LinkedHashSet<>(maintain)
              : maintain == null ? new LinkedHashSet<>(read) : new LinkedHashSet<>(read);
      if (read != null && maintain != null) roleAllowed.retainAll(maintain);
      allowed.addAll(roleAllowed);
    }
    return new EntityIdScope(false, allowed);
  }

  /** null 表示没有限制或全部可用项目；空集合表示明确不给任何项目。 */
  private Set<UUID> configuredCurriculumIds(
      String level, Map<String, String> modes, Map<String, Set<UUID>> ids) {
    var mode = modes.get(level);
    return mode == null || "ALL_AVAILABLE".equals(mode) ? null : ids.getOrDefault(level, Set.of());
  }

  private EntityIdScope channelEntityScope(Snapshot value, UUID schoolId, boolean maintenance) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    String action = maintenance ? "CHANNEL_MAINTAIN" : "CHANNEL_READ";
    var grant =
        PermissionRules.action(
            value.account(),
            value.tenant(),
            value.rules(),
            action,
            value.tenantAdmin(),
            value.tenantSchoolIds());
    if (!grant.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的渠道范围权限");

    // 直接授权仍保持原学校级语义；实体细分通过角色显式配置。
    if (sql.fetchOne(
            "select 1 from identity.active_account_permission where tenant_id=? and account_id=? "
                + "and action=? and effect='ALLOW' and (school_id is null or school_id=?) limit 1",
            value.tenant(),
            value.account(),
            action,
            schoolId)
        != null) return EntityIdScope.all();

    var roles =
        sql.fetch(
                "select assignment.role_id from identity.account_role assignment "
                    + "join identity.permission_role role on role.tenant_id=assignment.tenant_id "
                    + "and role.id=assignment.role_id and role.active "
                    + "join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id "
                    + "and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW' "
                    + "where assignment.tenant_id=? and assignment.account_id=? and assignment.school_id=?",
                action,
                value.tenant(),
                value.account(),
                schoolId)
            .map(row -> row.get("role_id", UUID.class));
    if (roles.isEmpty()) return EntityIdScope.all();

    var allowed = new java.util.LinkedHashSet<UUID>();
    for (var roleId : roles) {
      var configured = new java.util.LinkedHashMap<String, java.util.Set<UUID>>();
      var modes = new java.util.HashMap<String, String>();
      sql.fetch(
              "select configured.access_level,configured.scope_mode,member.channel_id "
                  + "from identity.role_channel_scope configured "
                  + "left join identity.role_channel_member member on member.tenant_id=configured.tenant_id "
                  + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                  + "and member.access_level=configured.access_level "
                  + "where configured.tenant_id=? and configured.role_id=? and configured.school_id=?",
              value.tenant(),
              roleId,
              schoolId)
          .forEach(
              row -> {
                var level = row.get("access_level", String.class);
                modes.put(level, row.get("scope_mode", String.class));
                var channelId = row.get("channel_id", UUID.class);
                if (channelId != null)
                  configured
                      .computeIfAbsent(level, ignored -> new java.util.LinkedHashSet<>())
                      .add(channelId);
              });
      var read = configuredChannelIds("READ", modes, configured);
      var maintain = maintenance ? configuredChannelIds("MAINTAIN", modes, configured) : null;
      if (read == null && maintain == null) return EntityIdScope.all();
      var roleAllowed =
          read == null
              ? new java.util.LinkedHashSet<>(maintain)
              : maintain == null
                  ? new java.util.LinkedHashSet<>(read)
                  : new java.util.LinkedHashSet<>(read);
      if (read != null && maintain != null) roleAllowed.retainAll(maintain);
      allowed.addAll(roleAllowed);
    }
    return new EntityIdScope(false, allowed);
  }

  /** null 表示未配置或全部渠道；空集合表示选定范围明确不包含任何渠道。 */
  private java.util.Set<UUID> configuredChannelIds(
      String level,
      java.util.Map<String, String> modes,
      java.util.Map<String, java.util.Set<UUID>> configured) {
    var mode = modes.get(level);
    return mode == null || "ALL_AVAILABLE".equals(mode)
        ? null
        : configured.getOrDefault(level, java.util.Set.of());
  }

  private CodedValueScope amountTypeScope(
      Snapshot value, UUID schoolId, String action, boolean maintenance) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (action == null || action.isBlank()) throw new IllegalArgumentException("需要权限动作");
    var grant =
        PermissionRules.action(
            value.account(),
            value.tenant(),
            value.rules(),
            action,
            value.tenantAdmin(),
            value.tenantSchoolIds());
    if (!grant.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的收款范围权限");

    // 账号直接授权没有金额类型配置，保留其原有的学校级访问口径。
    if (sql.fetchOne(
            "select 1 from identity.active_account_permission where tenant_id=? and account_id=? "
                + "and action=? and effect='ALLOW' and (school_id is null or school_id=?) limit 1",
            value.tenant(),
            value.account(),
            action,
            schoolId)
        != null) return CodedValueScope.all();

    var roles =
        sql.fetch(
                "select assignment.role_id from identity.account_role assignment "
                    + "join identity.permission_role role on role.tenant_id=assignment.tenant_id "
                    + "and role.id=assignment.role_id and role.active "
                    + "join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id "
                    + "and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW' "
                    + "where assignment.tenant_id=? and assignment.account_id=? and assignment.school_id=?",
                action,
                value.tenant(),
                value.account(),
                schoolId)
            .map(row -> row.get("role_id", UUID.class));
    if (roles.isEmpty()) return CodedValueScope.all();

    var allowed = new java.util.LinkedHashSet<String>();
    for (var roleId : roles) {
      var configured = new java.util.LinkedHashMap<String, java.util.Set<String>>();
      var modes = new java.util.HashMap<String, String>();
      sql.fetch(
              "select configured.access_level,configured.scope_mode,member.item_code "
                  + "from identity.role_amount_type_scope configured "
                  + "left join identity.role_amount_type_member member on member.tenant_id=configured.tenant_id "
                  + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
                  + "and member.access_level=configured.access_level "
                  + "where configured.tenant_id=? and configured.role_id=? and configured.school_id=?",
              value.tenant(),
              roleId,
              schoolId)
          .forEach(
              row -> {
                var level = row.get("access_level", String.class);
                modes.put(level, row.get("scope_mode", String.class));
                var code = row.get("item_code", String.class);
                if (code != null)
                  configured
                      .computeIfAbsent(level, ignored -> new java.util.LinkedHashSet<>())
                      .add(code);
              });
      var read = configuredCodes("READ", modes, configured);
      var maintain = maintenance ? configuredCodes("MAINTAIN", modes, configured) : null;
      if (read == null && maintain == null) return CodedValueScope.all();
      var roleAllowed =
          read == null
              ? new java.util.LinkedHashSet<>(maintain)
              : maintain == null
                  ? new java.util.LinkedHashSet<>(read)
                  : new java.util.LinkedHashSet<>(read);
      if (read != null && maintain != null) roleAllowed.retainAll(maintain);
      allowed.addAll(roleAllowed);
    }
    return new CodedValueScope(false, allowed);
  }

  /** null means unconfigured or ALL_AVAILABLE; an empty set denies every code. */
  private java.util.Set<String> configuredCodes(
      String level,
      java.util.Map<String, String> modes,
      java.util.Map<String, java.util.Set<String>> configured) {
    var mode = modes.get(level);
    return mode == null || "ALL_AVAILABLE".equals(mode)
        ? null
        : configured.getOrDefault(level, java.util.Set.of());
  }

  private java.util.Set<UUID> teamMembers(
      Snapshot value, String kind, UUID schoolId, boolean maintenance) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope =
        PermissionRules.scope(
            value.account(),
            value.tenant(),
            value.rules(),
            kind,
            value.tenantAdmin(),
            value.tenantSchoolIds());
    if (!scope.readableSchoolIds().contains(schoolId)
        || (maintenance && !scope.maintainableSchoolIds().contains(schoolId)))
      throw new AccessDeniedException("无该学校的资源范围查看权限");

    String accessLevel = maintenance ? "MAINTAIN" : "READ";
    String action = kind + (maintenance ? "_MAINTAIN" : "_READ");
    return new java.util.LinkedHashSet<>(
        sql.fetch(
                "select distinct team.member_account_id from identity.account_role assignment "
                    + "join identity.permission_role role on role.tenant_id=assignment.tenant_id "
                    + "and role.id=assignment.role_id and role.active "
                    + "join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id "
                    + "and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW' "
                    + "join identity.role_team_member team on team.tenant_id=assignment.tenant_id "
                    + "and team.role_id=role.id and team.school_id=assignment.school_id "
                    + "and team.resource_kind=? and team.access_level=? "
                    + "where assignment.tenant_id=? and assignment.account_id=? and assignment.school_id=? "
                    + "order by team.member_account_id",
                action,
                kind,
                accessLevel,
                value.tenant(),
                value.account(),
                schoolId)
            .map(row -> row.get("member_account_id", UUID.class)));
  }

  private Snapshot transactionSnapshot() {
    if (!org.springframework.transaction.support.TransactionSynchronizationManager
        .isActualTransactionActive()) throw new IllegalStateException("资源权限复核要求业务事务");
    var principal = SessionPrincipal.current();
    var rows = sql.fetch(PermissionRules.CURRENT, principal.account());
    if (rows.isEmpty()) throw new AccessDeniedException("账号或机构不可用");
    if (!Long.valueOf(principal.version())
        .equals(rows.getFirst().get("credential_version", Long.class)))
      throw new AccessDeniedException("会话已撤销");
    var tenant = rows.getFirst().get("tenant_id", UUID.class);
    var tenantAdmin = rows.getFirst().get("tenant_admin", Boolean.class);
    return new Snapshot(
        principal.account(),
        tenant,
        rows.map(
            r ->
                new PermissionRules.Entry(
                    r.get("action", String.class),
                    r.get("school_id", UUID.class),
                    r.get("effect", String.class))),
        tenantAdmin,
        rows.getFirst().get("password_change_required", Boolean.class),
        tenantAdmin ? tenantSchoolIdsInTransaction(tenant) : java.util.Set.of());
  }

  @Override
  public Actor requireIdentityInTransaction() {
    var value = transactionSnapshot();
    return new Actor(value.account(), value.tenant(), java.util.Set.of());
  }

  @Override
  public Actor requireOrganizationMaintainerInTransaction() {
    var value = transactionSnapshot();
    var p =
        PermissionRules.calculate(
            value.account(),
            value.tenant(),
            true,
            value.rules(),
            value.tenantAdmin(),
            value.passwordChangeRequired(),
            value.tenantSchoolIds());
    if (!p.canReadOrganizations()) throw new AccessDeniedException("无组织查询权限");
    return new Actor(p.accountId(), p.tenantId(), p.maintainableSchoolIds());
  }

  @Override
  public Actor requireOrganizationReader() {
    var permission = permissions();
    if (!permission.canReadOrganizations()) throw new AccessDeniedException("无组织查询权限");
    return new Actor(permission.accountId(), permission.tenantId(), permission.readableSchoolIds());
  }

  @Override
  public Actor requireOrganizationMaintainer() {
    var permission = permissions();
    if (!permission.canReadOrganizations()) throw new AccessDeniedException("无组织查询权限");
    return new Actor(
        permission.accountId(), permission.tenantId(), permission.maintainableSchoolIds());
  }

  @Override
  public java.util.Optional<AuditSubject> auditSubject() {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null
        || !auth.isAuthenticated()
        || auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)
      return java.util.Optional.empty();
    UUID id;
    try {
      id = SessionPrincipal.current().account();
    } catch (AccessDeniedException invalid) {
      return java.util.Optional.empty();
    }
    // 停用/撤权后的尝试仍需归属审计，但不能借此绕过requireOrganizationMaintainer。
    return jdbc
        .query(
            "select id,tenant_id from identity.account where id=?",
            (r, n) -> new AuditSubject(r.getObject(1, UUID.class), r.getObject(2, UUID.class)),
            id)
        .stream()
        .findFirst();
  }
}
