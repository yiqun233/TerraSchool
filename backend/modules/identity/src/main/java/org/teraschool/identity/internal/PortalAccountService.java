package org.teraschool.identity.internal;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuthorizationConflict;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.PortalAccountCommands;
import org.teraschool.platform.api.RequestTrace;

/**
 * 门户账号（学员、家长）的身份侧用例。
 *
 * <p>为什么单独一份服务而不是给 {@code AccountLifecycleService} 加参数：那个入口按 AUTHORIZATION_MANAGE 管理员工账号与
 * 授权边界；学员账号由档案维护动作（STUDENT_ACCOUNT_MAINTAIN）驱动，两者授权口径不同，混在一起会让“谁能建账号”
 * 变得不可判定。这里只碰账号行本身，绑定关系由档案域在同一事务内写入。
 */
@Service
public class PortalAccountService implements PortalAccountCommands {
  private static final String LOGIN_HISTORY_LOCK = "identity:account-login-history";
  private static final Set<String> PORTAL_KINDS = Set.of("STUDENT", "GUARDIAN");

  private final CurrentActor actors;
  private final DSLContext sql;
  private final PasswordEncoder passwords;

  public PortalAccountService(CurrentActor actors, DSLContext sql, PasswordEncoder passwords) {
    this.actors = actors;
    this.sql = sql;
    this.passwords = passwords;
  }

  @Override
  public PortalAccount create(CreatePortalAccount command) {
    if (command == null || command.login() == null || command.password() == null)
      throw new IllegalArgumentException("需要登录名和密码");
    var kind = kind(command.accountKind());
    var login = login(command.login());
    var hash = password(command.password());
    // 事务内复核会话与租户；账号行必须与档案绑定同事务提交。
    var actor = actors.requireIdentityInTransaction();
    UUID id;
    try {
      lockLoginHistory();
      id =
          sql.fetchOne(
                  "insert into identity.account(tenant_id,login,password_hash,active,password_change_required,account_kind) values (?,?,?,true,true,?) returning id",
                  actor.tenantId(),
                  login,
                  hash,
                  kind)
              .get(0, UUID.class);
    } catch (DuplicateKeyException duplicate) {
      throw new AuthorizationConflict("ACCOUNT_LOGIN_UNAVAILABLE");
    }
    audit(actor, "ACCOUNT_CREATE", id, null, 0L, true, null, login);
    return new PortalAccount(id, login, true, 0L, kind);
  }

  @Override
  public PortalAccount resetPassword(
      UUID accountId, String accountKind, ResetPortalPassword command) {
    if (accountId == null || command == null) throw new IllegalArgumentException("需要账号和新密码");
    var kind = kind(accountKind);
    var hash = password(command.password());
    var actor = actors.requireIdentityInTransaction();
    var before = require(accountId, kind, actor);
    if (command.expectedVersion() != before.version())
      throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
    // 重置后强制下次登录改密，避免管理员设置的初始密码长期有效。
    if (sql.execute(
            "update identity.account set password_hash=?,password_change_required=true,"
                + "credential_version=credential_version+1 where id=? and credential_version=?",
            hash,
            accountId,
            command.expectedVersion())
        != 1) throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
    var after = require(accountId, kind, actor);
    audit(
        actor,
        "ACCOUNT_PASSWORD_RESET",
        accountId,
        before.version(),
        after.version(),
        after.active(),
        before.login(),
        before.login());
    return after;
  }

  @Override
  public PortalAccount disable(UUID accountId, String accountKind) {
    if (accountId == null) throw new IllegalArgumentException("需要账号");
    var kind = kind(accountKind);
    var actor = actors.requireIdentityInTransaction();
    var before = require(accountId, kind, actor);
    if (!before.active()) return before;
    // 停用同时提升凭据版本，已登录的会话在下一次请求即被撤销。
    if (sql.execute(
            "update identity.account set active=false,credential_version=credential_version+1"
                + " where id=? and credential_version=?",
            accountId,
            before.version())
        != 1) throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
    var after = require(accountId, kind, actor);
    audit(
        actor,
        "ACCOUNT_STATUS",
        accountId,
        before.version(),
        after.version(),
        after.active(),
        before.login(),
        before.login());
    return after;
  }

  @Override
  public PortalAccount find(UUID accountId) {
    if (accountId == null) return null;
    var row =
        sql.fetchOne(
            "select id,login,active,credential_version,account_kind from identity.account where id=?",
            accountId);
    if (row == null) return null;
    return new PortalAccount(
        row.get("id", UUID.class),
        row.get("login", String.class),
        row.get("active", Boolean.class),
        row.get("credential_version", Long.class),
        row.get("account_kind", String.class));
  }

  /** 目标账号必须存在、属于本租户且类型匹配，避免从档案入口重置员工账号密码。 */
  private PortalAccount require(UUID accountId, String kind, Actor actor) {
    var row =
        sql.fetchOne(
            "select login,active,credential_version,account_kind from identity.account"
                + " where id=? and tenant_id=?",
            accountId,
            actor.tenantId());
    if (row == null || !kind.equals(row.get("account_kind", String.class)))
      throw new AuthorizationConflict("PORTAL_ACCOUNT_NOT_FOUND");
    return new PortalAccount(
        accountId,
        row.get("login", String.class),
        row.get("active", Boolean.class),
        row.get("credential_version", Long.class),
        row.get("account_kind", String.class));
  }

  private String kind(String value) {
    var kind = value == null ? "" : value.strip().toUpperCase(java.util.Locale.ROOT);
    if (!PORTAL_KINDS.contains(kind))
      throw new IllegalArgumentException("账号类型须为 STUDENT 或 GUARDIAN");
    return kind;
  }

  private String login(String value) {
    var login = value.strip();
    if (login.isEmpty()
        || login.length() > 150
        || org.teraschool.identity.api.LoginScope.invalidName(login))
      throw new IllegalArgumentException("登录名须为1到150字符且不含空格或不可见字符");
    return login;
  }

  private String password(String value) {
    if (value == null
        || value.isBlank()
        || value.length() < 12
        || value.getBytes(StandardCharsets.UTF_8).length > 72)
      throw new IllegalArgumentException("密码至少12字符，UTF-8不超过72字节");
    return passwords.encode(value);
  }

  private void lockLoginHistory() {
    sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", LOGIN_HISTORY_LOCK);
  }

  private void audit(
      Actor actor,
      String action,
      UUID accountId,
      Long previousVersion,
      Long nextVersion,
      boolean active,
      String previousLogin,
      String nextLogin) {
    sql.execute(
        "insert into audit.account_lifecycle_event(tenant_id,actor_id,account_id,action,previous_version,next_version,active,trace_id,previous_login,next_login) values (?,?,?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        accountId,
        action,
        previousVersion,
        nextVersion,
        active,
        traceId(),
        previousLogin,
        nextLogin);
  }

  private static UUID traceId() {
    var trace = RequestTrace.id();
    return trace == null ? UUID.randomUUID() : trace;
  }
}
