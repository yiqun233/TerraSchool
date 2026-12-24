package org.teraschool.identity.internal;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.*;
import org.teraschool.identity.api.AccountLifecycle.*;
import org.teraschool.platform.api.RequestTrace;

@Service
public class AccountLifecycleService {
  private static final String LOGIN_HISTORY_LOCK = "identity:account-login-history";
  private static final String REVOKED_MARKER = "#revoked-";
  private static final int LOGIN_LIMIT = 150;
  private static final DateTimeFormatter REVOKED_STAMP =
      DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);
  private final AccountAuthorizations authorization;
  private final DSLContext sql;
  private final PasswordEncoder passwords;

  public AccountLifecycleService(
      AccountAuthorizations authorization, DSLContext sql, PasswordEncoder passwords) {
    this.authorization = authorization;
    this.sql = sql;
    this.passwords = passwords;
  }

  private AccountView load(UUID id, CurrentPermissions actor) {
    var account = authorization.load(id);
    authorization.boundary(actor, account);
    long version =
        sql.fetchOne("select credential_version from identity.account where id=?", id)
            .get(0, Long.class);
    return new AccountView(id, account.login(), account.active(), version);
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
      CurrentPermissions actor, String action, AccountView before, AccountView after) {
    audit(actor, action, before, after, null, null);
  }

  private void audit(
      CurrentPermissions actor,
      String action,
      AccountView before,
      AccountView after,
      String loginBefore,
      String loginAfter) {
    sql.execute(
        "insert into audit.account_lifecycle_event(tenant_id,actor_id,account_id,action,previous_version,next_version,active,trace_id,previous_login,next_login) values (?,?,?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        after.id(),
        action,
        before == null ? null : before.version(),
        after.version(),
        after.active(),
        RequestTrace.id(),
        loginBefore,
        loginAfter);
  }

  private void check(Long expected, AccountView before) {
    if (expected == null || expected < 0) throw new IllegalArgumentException("需要有效版本");
    if (before.version() != expected) throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
  }

  public AccountView getAccount(UUID id) {
    return authorization.managed(actor -> load(id, actor));
  }

  public AccountView createAccount(CreateAccount input) {
    return createAccount(input, false);
  }

  public AccountView createTemporaryAccount(CreateAccount input) {
    return createAccount(input, true);
  }

  private AccountView createAccount(CreateAccount input, boolean passwordChangeRequired) {
    return authorization.managed(
        actor -> {
          if (input == null || input.login() == null)
            throw new IllegalArgumentException("需要登录名和密码");
          String login = input.login().strip();
          if (login.isEmpty()
              || login.length() > 150
              || org.teraschool.identity.api.LoginScope.invalidName(login))
            throw new IllegalArgumentException("登录名须为1到150字符且不含空格或不可见字符");
          String hash = password(input.password());
          UUID id;
          try {
            lockLoginHistory();
            id =
                sql.fetchOne(
                        "insert into identity.account(tenant_id,login,password_hash,active,password_change_required) values (?,?,?,true,?) returning id",
                        actor.tenantId(),
                        login,
                        hash,
                        passwordChangeRequired)
                    .get(0, UUID.class);
          } catch (DuplicateKeyException duplicate) {
            throw new AuthorizationConflict("ACCOUNT_LOGIN_UNAVAILABLE");
          }
          var result = load(id, actor);
          audit(actor, "ACCOUNT_CREATE", null, result);
          return result;
        });
  }

  public AccountView changeStatus(UUID id, ChangeAccountStatus input) {
    return authorization.managed(
        actor -> {
          if (input == null || input.active() == null) throw new IllegalArgumentException("需要账号状态");
          var result =
              changeStatuses(
                  actor,
                  input.active(),
                  List.of(
                      new AccountStatusTarget(
                          id, input.expectedVersion(), input.expectedAuthorizationVersion())));
          return result.accounts().getFirst();
        });
  }

  public AccountStatusBatchResult changeStatuses(ChangeAccountStatuses input) {
    if (input == null) throw new IllegalArgumentException("需要账号状态和账号列表");
    return authorization.managed(actor -> changeStatuses(actor, input.active(), input.accounts()));
  }

  public AccountStatusPreview previewStatuses(PreviewAccountStatuses input) {
    if (input == null || input.active() == null) throw new IllegalArgumentException("需要账号状态和账号列表");
    var ids = input.accountIds();
    if (ids == null || ids.isEmpty() || ids.size() > 20 || ids.stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("账号预览须选择1到20个账号");
    if (new HashSet<>(ids).size() != ids.size()) throw new IllegalArgumentException("账号列表包含重复账号");
    return authorization.managed(
        actor -> {
          var previews = new ArrayList<AccountStatusPreviewItem>(ids.size());
          for (UUID id : ids) {
            var grant = authorization.load(id);
            authorization.boundary(actor, grant);
            var row =
                sql.fetchOne(
                    "select credential_version from identity.account where id=? and tenant_id=?",
                    id,
                    actor.tenantId());
            if (row == null) throw new AuthorizationConflict("ACCOUNT_NOT_FOUND");
            var account =
                new AccountView(
                    id, grant.login(), grant.active(), row.get("credential_version", Long.class));
            previews.add(new AccountStatusPreviewItem(account, grant));
          }
          return new AccountStatusPreview(input.active(), previews);
        });
  }

  private AccountStatusBatchResult changeStatuses(
      CurrentPermissions actor, Boolean active, List<AccountStatusTarget> targets) {
    if (active == null || targets == null || targets.isEmpty() || targets.size() > 20)
      throw new IllegalArgumentException("账号状态操作须选择1到20个账号");
    var ids = new HashSet<UUID>();
    var before = new ArrayList<AccountView>(targets.size());
    for (var target : targets) {
      if (target == null || target.accountId() == null || !ids.add(target.accountId()))
        throw new IllegalArgumentException("账号列表为空或包含重复账号");
      var account = load(target.accountId(), actor);
      check(target.expectedVersion(), account);
      var grant = authorization.load(target.accountId());
      authorization.boundary(actor, grant);
      if (active
          && (target.expectedAuthorizationVersion() == null
              || target.expectedAuthorizationVersion() < 0))
        throw new IllegalArgumentException("启用账号需要授权预览版本");
      if (active && grant.version() != target.expectedAuthorizationVersion())
        throw new AuthorizationConflict("ACCOUNT_AUTHORIZATION_VERSION_CONFLICT");
      before.add(account);
    }

    var after = new ArrayList<AccountView>(targets.size());
    for (int index = 0; index < targets.size(); index++) {
      var target = targets.get(index);
      var previous = before.get(index);
      if (previous.active() == active) {
        after.add(previous);
        continue;
      }
      if (sql.execute(
              "update identity.account set active=?,credential_version=credential_version+1 where id=? and credential_version=?",
              active,
              target.accountId(),
              target.expectedVersion())
          != 1) throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
      if (!active) revokeSupport(target.accountId());
      after.add(load(target.accountId(), actor));
    }
    if (!authorization.hasFullAdministrator())
      throw new AuthorizationConflict("LAST_AUTHORIZATION_ADMINISTRATOR");
    for (int index = 0; index < targets.size(); index++) {
      if (before.get(index).active() != active)
        audit(actor, "ACCOUNT_STATUS", before.get(index), after.get(index));
    }
    return new AccountStatusBatchResult(after);
  }

  private void revokeSupport(UUID accountId) {
    if (sql.execute(
            "delete from identity.account_permission where account_id=? and expires_at is not null",
            accountId)
        > 0)
      sql.execute(
          "update identity.account set authorization_version=authorization_version+1 where id=?",
          accountId);
  }

  public AccountView renameLogin(UUID id, RenameAccountLogin input) {
    return authorization.managed(
        actor -> {
          if (input == null || input.login() == null)
            throw new IllegalArgumentException("需要登录名和版本");
          var before = load(id, actor);
          lockLoginHistory();
          // 等待全局名称锁期间重读目标，避免依赖锁前的账号快照。
          before = load(id, actor);
          check(input.expectedVersion(), before);
          String login = input.login().strip();
          if (login.isEmpty()
              || login.length() > 150
              || org.teraschool.identity.api.LoginScope.invalidName(login))
            throw new IllegalArgumentException("登录名须为1到150字符且不含空格或不可见字符");
          if (login.equals(before.login())) return before;
          try {
            if (sql.execute(
                    "update identity.account set login=?,credential_version=credential_version+1 where id=? and credential_version=?",
                    login,
                    id,
                    input.expectedVersion())
                != 1) throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
          } catch (DuplicateKeyException duplicate) {
            throw new AuthorizationConflict("ACCOUNT_LOGIN_UNAVAILABLE");
          }
          var after = load(id, actor);
          audit(actor, "ACCOUNT_LOGIN_RENAME", before, after, before.login(), after.login());
          return after;
        });
  }

  public AccountView resetPassword(UUID id, ResetAccountPassword input) {
    return authorization.managed(
        actor -> {
          if (input == null) throw new IllegalArgumentException("需要密码和版本");
          var before = load(id, actor);
          check(input.expectedVersion(), before);
          String hash = password(input.password());
          // 管理员设置的是临时密码：同一版本条件和事务内标记下次登录必须改密。
          // 只改密码与标记，不触碰 active、人员绑定、角色或学校授权；凭据版本递增撤销旧会话。
          if (sql.execute(
                  "update identity.account set password_hash=?,password_change_required=true,"
                      + "credential_version=credential_version+1 where id=? and credential_version=?",
                  hash,
                  id,
                  input.expectedVersion())
              != 1) throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
          var after = load(id, actor);
          audit(actor, "ACCOUNT_PASSWORD_RESET", before, after);
          return after;
        });
  }

  public AccountView revoke(UUID id, RevokeAccount input) {
    return authorization.managed(
        actor -> {
          if (input == null) throw new IllegalArgumentException("需要版本和撤销原因");
          var current = load(id, actor);
          // 已撤销的账号保留停用与归档登录名，重复调用直接返回当前状态。
          if (revoked(current)) return current;
          lockLoginHistory();
          // 等锁期间可能有并发改名或撤销，重读后再比较版本。
          var before = load(id, actor);
          if (revoked(before)) return before;
          check(input.expectedVersion(), before);
          String reason = reason(input.reason());
          String archived = archivedLogin(before.login());
          try {
            if (sql.execute(
                    "update identity.account set active=false,login=?,"
                        + "credential_version=credential_version+1 where id=? and credential_version=?",
                    archived,
                    id,
                    input.expectedVersion())
                != 1) throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
          } catch (DuplicateKeyException duplicate) {
            throw new AuthorizationConflict("ACCOUNT_LOGIN_UNAVAILABLE");
          }
          // 原登录名转入可复用状态：归档行不再占用历史名，新账号可以重新申请。
          sql.execute(
              "update identity.account_login_history set released_at=CURRENT_TIMESTAMP,released_by=? where tenant_id=? and account_id=? and lower(btrim(login))=lower(btrim(?)) and released_at is null",
              actor.accountId(),
              actor.tenantId(),
              id,
              before.login());
          if (!authorization.hasFullAdministrator())
            throw new AuthorizationConflict("LAST_AUTHORIZATION_ADMINISTRATOR");
          revokeSupport(id);
          var after = load(id, actor);
          auditRevoked(actor, before, after, reason);
          return after;
        });
  }

  private static boolean revoked(AccountView account) {
    return !account.active() && account.login().contains(REVOKED_MARKER);
  }

  private static String archivedLogin(String login) {
    String suffix = REVOKED_MARKER + REVOKED_STAMP.format(Instant.now());
    String kept =
        login.length() + suffix.length() <= LOGIN_LIMIT
            ? login
            : login.substring(0, LOGIN_LIMIT - suffix.length());
    return kept + suffix;
  }

  private static String reason(String value) {
    if (value == null || value.isBlank()) return null;
    String text = value.strip();
    if (text.length() > 200 || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("撤销原因不得超过200字符且不含空格或不可见字符");
    return text;
  }

  private void auditRevoked(
      CurrentPermissions actor, AccountView before, AccountView after, String reason) {
    sql.execute(
        "insert into audit.account_lifecycle_event(tenant_id,actor_id,account_id,action,previous_version,next_version,active,trace_id,previous_login,next_login,reason) values (?,?,?,?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        after.id(),
        "ACCOUNT_REVOKE",
        before.version(),
        after.version(),
        after.active(),
        RequestTrace.id(),
        before.login(),
        after.login(),
        reason);
  }

  public AccountView revokeSessions(UUID id, RevokeAccountSessions input) {
    return authorization.managed(
        actor -> {
          if (input == null) throw new IllegalArgumentException("需要版本");
          var before = load(id, actor);
          check(input.expectedVersion(), before);
          if (sql.execute(
                  "update identity.account set credential_version=credential_version+1 where id=? and credential_version=?",
                  id,
                  input.expectedVersion())
              != 1) throw new AuthorizationConflict("ACCOUNT_VERSION_CONFLICT");
          var after = load(id, actor);
          audit(actor, "ACCOUNT_SESSIONS_REVOKE", before, after);
          return after;
        });
  }
}
