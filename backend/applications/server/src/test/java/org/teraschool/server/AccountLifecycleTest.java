package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.*;
import org.teraschool.identity.api.*;
import org.teraschool.identity.api.AccountLifecycle.*;
import org.teraschool.identity.api.AuthorizationManagement.*;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccountLifecycleTest {
  @Autowired AccountLifecycle accounts;
  @Autowired AuthorizationManagement grants;
  @Autowired CurrentActor actors;
  @Autowired TenantTransactions tx;
  @LocalServerPort int port;
  AuthorizationManagementTest f;
  final JsonMapper json = JsonMapper.builder().build();

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    f = new AuthorizationManagementTest();
    f.seed();
  }

  @AfterEach
  void clear() {
    f.clear();
  }

  HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  HttpResponse<String> get(HttpClient c, String path) throws Exception {
    return c.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> login(HttpClient c, UUID account, String password) throws Exception {
    return login(c, account.toString(), password);
  }

  HttpResponse<String> login(HttpClient c, String login, String password) throws Exception {
    var token = json.readTree(get(c, "/api/session/csrf").body()).get("token").asText();
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-CSRF-TOKEN", token)
            .POST(
                HttpRequest.BodyPublishers.ofString("username=" + login + "&password=" + password))
            .build();
    return c.send(request, HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> postJson(HttpClient c, String path, Object body) throws Exception {
    var token = json.readTree(get(c, "/api/session/csrf").body()).get("token").asText();
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
            .build();
    return c.send(request, HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void createHasNoPermissionsAndPasswordNeverAppearsInAudit() throws Exception {
    String password = "different-secret-" + UUID.randomUUID();
    String login = "new-" + UUID.randomUUID();
    var created = accounts.createAccount(new CreateAccount(login, password));
    assertThat(created.active()).isTrue();
    assertThat(created.version()).isZero();
    assertThat(
            f.count(
                "select count(*) from identity.account where id=? and not password_change_required",
                created.id()))
        .isEqualTo(1L);
    assertThat(grants.get(created.id()).effective().canReadOrganizations()).isFalse();
    assertThatThrownBy(() -> accounts.createAccount(new CreateAccount(login, password)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_LOGIN_UNAVAILABLE");
    assertThatThrownBy(() -> accounts.createAccount(new CreateAccount("short-" + login, "123")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(
            f.count(
                "select count(*) from audit.account_lifecycle_event where account_id=? and row_to_json(account_lifecycle_event)::text like '%different-secret%'",
                created.id()))
        .isZero();
    assertThat(json.writeValueAsString(created)).doesNotContain(password, "password_hash");
  }

  @Test
  void renameKeepsIdentityAndAuthorizationButInvalidatesOldLoginAndSessions() throws Exception {
    UUID employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        employee,
        f.tenant,
        f.a,
        "改名员工",
        f.target);
    var oldSession = client();
    assertThat(
            login(oldSession, f.target.toString(), AuthorizationManagementTest.PASSWORD)
                .statusCode())
        .isEqualTo(204);
    String newLogin = "renamed-" + UUID.randomUUID();
    var before = accounts.getAccount(f.target);
    var renamed =
        accounts.renameLogin(f.target, new RenameAccountLogin(before.version(), newLogin));

    assertThat(renamed.id()).isEqualTo(f.target);
    assertThat(renamed.login()).isEqualTo(newLogin);
    assertThat(renamed.version()).isEqualTo(before.version() + 1);
    assertThat(get(oldSession, "/api/session/permissions").statusCode()).isEqualTo(401);
    assertThat(
            login(client(), f.target.toString(), AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(401);
    var newSession = client();
    assertThat(login(newSession, newLogin, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    assertThat(get(newSession, "/api/organization/units").statusCode()).isEqualTo(200);
    assertThat(
            f.count(
                "select count(*) from organization.employee where id=? and account_id=?",
                employee,
                f.target))
        .isEqualTo(1L);
    assertThat(
            f.count(
                "select count(*) from identity.account_permission where account_id=? and action='ORGANIZATION_READ' and school_id=? and effect='ALLOW'",
                f.target,
                f.a))
        .isEqualTo(1L);
    assertThat(
            f.count(
                "select count(*) from identity.account_login_history where login=? and tenant_id=? and account_id=?",
                f.target.toString(),
                f.tenant,
                f.target))
        .isEqualTo(1L);
    assertThat(
            f.count(
                "select count(*) from audit.account_lifecycle_event where account_id=? and action='ACCOUNT_LOGIN_RENAME' and previous_login=? and next_login=? and previous_version=? and next_version=?",
                f.target,
                f.target.toString(),
                newLogin,
                before.version(),
                renamed.version()))
        .isEqualTo(1L);
  }

  @Test
  void renameRejectsCurrentAndReservedNamesAndKeepsSameLoginAsNoOp() throws Exception {
    var before = accounts.getAccount(f.target);
    var same =
        accounts.renameLogin(f.target, new RenameAccountLogin(before.version(), before.login()));
    assertThat(same).isEqualTo(before);
    String nextLogin = "renamed-" + UUID.randomUUID();
    var renamed =
        accounts.renameLogin(f.target, new RenameAccountLogin(before.version(), nextLogin));

    assertThatThrownBy(
            () ->
                accounts.renameLogin(
                    f.target, new RenameAccountLogin(renamed.version(), f.root.toString())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_LOGIN_UNAVAILABLE");
    assertThatThrownBy(
            () ->
                accounts.renameLogin(
                    f.target, new RenameAccountLogin(renamed.version(), before.login())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_LOGIN_UNAVAILABLE");
    assertThatThrownBy(
            () ->
                accounts.createAccount(
                    new CreateAccount(before.login(), "new-secret-" + UUID.randomUUID())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_LOGIN_UNAVAILABLE");
    assertThatThrownBy(
            () ->
                accounts.renameLogin(
                    f.target, new RenameAccountLogin(before.version(), "stale-name")))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_VERSION_CONFLICT");
    assertThat(accounts.getAccount(f.target).login()).isEqualTo(nextLogin);
    assertThat(accounts.getAccount(f.target).version()).isEqualTo(renamed.version());
  }

  @Test
  void concurrentRenamesWithSameVersionAllowOnlyOneCommit() throws Exception {
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var first = pool.submit(() -> concurrentRename(ready, start, "first-" + UUID.randomUUID()));
      var second = pool.submit(() -> concurrentRename(ready, start, "second-" + UUID.randomUUID()));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder("OK", "ACCOUNT_VERSION_CONFLICT");
      assertThat(accounts.getAccount(f.target).version()).isEqualTo(1);
    } finally {
      start.countDown();
      pool.shutdownNow();
    }
  }

  private String concurrentRename(CountDownLatch ready, CountDownLatch start, String login) {
    f.as(f.root);
    try {
      ready.countDown();
      if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("并发测试未启动");
      accounts.renameLogin(f.target, new RenameAccountLogin(0L, login));
      return "OK";
    } catch (AuthorizationConflict conflict) {
      return conflict.code();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(interrupted);
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
  }

  @Test
  void lastEffectiveAdminAndDelegationAreProtected() throws Exception {
    var root = accounts.getAccount(f.root);
    assertThatThrownBy(
            () -> accounts.changeStatus(f.root, new ChangeAccountStatus(root.version(), false)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("LAST_AUTHORIZATION_ADMINISTRATOR");
    assertThat(accounts.getAccount(f.root).active()).isTrue();
    f.grant(f.target, "ORGANIZATION_READ", f.b, "ALLOW");
    f.as(f.delegate);
    assertThatThrownBy(() -> accounts.getAccount(f.target))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                accounts.renameLogin(
                    f.target, new RenameAccountLogin(0L, "out-of-scope-" + UUID.randomUUID())))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                accounts.resetPassword(
                    f.target, new ResetAccountPassword(0L, "very-long-password")))
        .isInstanceOf(AccessDeniedException.class);
    f.as(f.root);
    assertThatThrownBy(() -> accounts.getAccount(f.foreignUser))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void disableEnableCannotResurrectSessionsEvenWithoutInterveningRequest() throws Exception {
    UUID employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        employee,
        f.tenant,
        f.a,
        "启停独立员工",
        f.target);
    var old = client();
    assertThat(login(old, f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    var before = accounts.getAccount(f.target);
    var disabled =
        accounts.changeStatus(f.target, new ChangeAccountStatus(before.version(), false));
    assertThat(login(client(), f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(401);
    assertThat(
            f.count(
                "select count(*) from organization.employee where id=? and account_id=? and active",
                employee,
                f.target))
        .isEqualTo(1L);
    var enabled =
        accounts.changeStatus(
            f.target,
            new ChangeAccountStatus(disabled.version(), true, grants.get(f.target).version()));
    assertThat(enabled.version()).isEqualTo(before.version() + 2);
    assertThat(get(old, "/api/session/permissions").statusCode()).isEqualTo(401);
    var fresh = client();
    assertThat(login(fresh, f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    assertThat(get(fresh, "/api/organization/units").statusCode()).isEqualTo(200);
    assertThat(
            f.count(
                "select count(*) from organization.employee where id=? and account_id=? and active",
                employee,
                f.target))
        .isEqualTo(1L);
  }

  @Test
  void revokeSessionsLeavesAccountEnabledAndCredentialsUsable() throws Exception {
    var old = client();
    assertThat(login(old, f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    var before = accounts.getAccount(f.target);
    var revoked = accounts.revokeSessions(f.target, new RevokeAccountSessions(before.version()));
    assertThat(revoked.active()).isTrue();
    assertThat(revoked.version()).isEqualTo(before.version() + 1);
    assertThat(get(old, "/api/session/permissions").statusCode()).isEqualTo(401);
    var fresh = client();
    assertThat(login(fresh, f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    assertThat(get(fresh, "/api/organization/units").statusCode()).isEqualTo(200);
  }

  @Test
  void enablingRequiresFreshAuthorizationPreviewAndBatchIsAtomic() throws Exception {
    var before = accounts.getAccount(f.target);
    var disabled =
        accounts.changeStatus(f.target, new ChangeAccountStatus(before.version(), false));
    var authorization = grants.get(f.target);
    assertThatThrownBy(
            () ->
                accounts.changeStatus(
                    f.target,
                    new ChangeAccountStatus(disabled.version(), true, authorization.version() + 1)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_AUTHORIZATION_VERSION_CONFLICT");

    UUID second =
        accounts
            .createAccount(
                new CreateAccount("batch-second-" + UUID.randomUUID(), "very-long-password"))
            .id();
    var secondBefore =
        accounts.changeStatus(
            second, new ChangeAccountStatus(accounts.getAccount(second).version(), false));
    var result =
        accounts.changeStatuses(
            new ChangeAccountStatuses(
                true,
                List.of(
                    new AccountStatusTarget(f.target, disabled.version(), authorization.version()),
                    new AccountStatusTarget(
                        second, secondBefore.version(), grants.get(second).version()))));
    assertThat(result.accounts()).hasSize(2).allMatch(AccountView::active);
    assertThat(result.accounts().getFirst().version()).isEqualTo(disabled.version() + 1);
    assertThat(
            f.count(
                "select count(*) from audit.account_lifecycle_event where action='ACCOUNT_STATUS' and account_id in (?,?)",
                f.target,
                second))
        .isEqualTo(4L);
  }

  @Test
  void batchDisablingLastAdministratorRollsBackEveryAccount() throws Exception {
    var root = accounts.getAccount(f.root);
    var target = accounts.getAccount(f.target);
    assertThatThrownBy(
            () ->
                accounts.changeStatuses(
                    new ChangeAccountStatuses(
                        false,
                        List.of(
                            new AccountStatusTarget(f.target, target.version(), null),
                            new AccountStatusTarget(f.root, root.version(), null)))))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("LAST_AUTHORIZATION_ADMINISTRATOR");
    assertThat(accounts.getAccount(f.target).active()).isTrue();
    assertThat(accounts.getAccount(f.root).active()).isTrue();
    assertThat(
            f.count(
                "select count(*) from audit.account_lifecycle_event where action='ACCOUNT_STATUS' and account_id=?",
                f.target))
        .isZero();
  }

  @Test
  void concurrentDisableCannotRemoveEveryFullAdministrator() throws Exception {
    f.grant(f.delegate, "AUTHORIZATION_MANAGE", f.b, "ALLOW");
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var root = pool.submit(() -> concurrentDisable(f.root, ready, start));
      var delegate = pool.submit(() -> concurrentDisable(f.delegate, ready, start));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      var outcomes = List.of(root.get(20, TimeUnit.SECONDS), delegate.get(20, TimeUnit.SECONDS));
      assertThat(outcomes).contains("OK", "LAST_AUTHORIZATION_ADMINISTRATOR");
      assertThat(
              f.count(
                  "select count(*) from identity.account where id in (?,?) and active",
                  f.root,
                  f.delegate))
          .isEqualTo(1L);
    } finally {
      start.countDown();
      pool.shutdownNow();
    }
  }

  private String concurrentDisable(UUID account, CountDownLatch ready, CountDownLatch start) {
    f.as(account);
    try {
      ready.countDown();
      if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("并发测试未启动");
      var before = accounts.getAccount(account);
      accounts.changeStatus(account, new ChangeAccountStatus(before.version(), false));
      return "OK";
    } catch (AuthorizationConflict conflict) {
      return conflict.code();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(interrupted);
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
  }

  @Test
  void resetInvalidatesSessionsAndForcesPasswordChangeBeforeBusinessEndpoints() throws Exception {
    var first = client();
    var second = client();
    assertThat(login(first, f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    assertThat(login(second, f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    // 人员绑定与授权版本是重置不能碰的旁路事实：先写入一条员工关系再核对。
    UUID employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        employee,
        f.tenant,
        f.a,
        "被重置员工",
        f.target);
    String temporaryPassword = "temporary-secret-" + UUID.randomUUID();
    var changed = accounts.resetPassword(f.target, new ResetAccountPassword(0L, temporaryPassword));
    assertThat(changed.active()).isTrue();
    assertThat(changed.version()).isEqualTo(1);
    assertThat(
            f.count(
                "select count(*) from identity.account where id=? and password_change_required and active",
                f.target))
        .isEqualTo(1);
    // 旧密码和两个旧会话都失效。
    assertThat(get(first, "/api/session/permissions").statusCode()).isEqualTo(401);
    assertThat(get(second, "/api/session/permissions").statusCode()).isEqualTo(401);
    assertThat(login(client(), f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(401);
    // 临时密码可以登录，但只允许会话自身接口；真实组织端点必须被强制改密门禁拒绝。
    var temporary = client();
    assertThat(login(temporary, f.target, temporaryPassword).statusCode()).isEqualTo(204);
    var permissions = get(temporary, "/api/session/permissions");
    assertThat(permissions.statusCode()).isEqualTo(200);
    assertThat(json.readTree(permissions.body()).get("passwordChangeRequired").asBoolean())
        .isTrue();
    var blocked = get(temporary, "/api/organization/units");
    assertThat(blocked.statusCode()).isEqualTo(403);
    assertThat(blocked.body()).contains("PASSWORD_CHANGE_REQUIRED");
    // 按已有本人改密契约换成自己的密码后，临时密码失效，新密码可正常进入业务。
    String chosenPassword = "chosen-secret-" + UUID.randomUUID();
    assertThat(
            postJson(
                    temporary,
                    "/api/session/password",
                    Map.of("currentPassword", temporaryPassword, "newPassword", chosenPassword))
                .statusCode())
        .isEqualTo(204);
    assertThat(login(client(), f.target, temporaryPassword).statusCode()).isEqualTo(401);
    var current = client();
    assertThat(login(current, f.target, chosenPassword).statusCode()).isEqualTo(204);
    assertThat(get(current, "/api/organization/units").statusCode()).isEqualTo(200);
    // 密码和凭据版本变化，但授权版本、原共享规则与员工绑定保持原样。
    assertThat(
            f.count(
                "select count(*) from identity.account where id=? and authorization_version=0",
                f.target))
        .isEqualTo(1);
    assertThat(
            f.count(
                "select count(*) from identity.account_permission where account_id=? and action='ORGANIZATION_READ' and school_id=? and effect='ALLOW'",
                f.target,
                f.a))
        .isEqualTo(1);
    assertThat(
            f.count(
                "select count(*) from organization.employee where id=? and account_id=? and version=0",
                employee,
                f.target))
        .isEqualTo(1);
    // 响应和审计都不出现临时密码明文。
    assertThat(json.writeValueAsString(changed)).doesNotContain(temporaryPassword, "password_hash");
    assertThat(
            f.count(
                "select count(*) from audit.account_lifecycle_event where account_id=? and row_to_json(account_lifecycle_event)::text like ?",
                f.target,
                "%" + temporaryPassword + "%"))
        .isZero();
    accounts.revokeSessions(
        f.target, new RevokeAccountSessions(accounts.getAccount(f.target).version()));
    assertThat(get(current, "/api/session/permissions").statusCode()).isEqualTo(401);
    assertThatThrownBy(() -> accounts.revokeSessions(f.target, new RevokeAccountSessions(0L)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_VERSION_CONFLICT");
  }

  @Test
  void resetKeepsDisabledAccountDisabledAndStillEnforcesChange() throws Exception {
    var before = accounts.getAccount(f.target);
    var disabled =
        accounts.changeStatus(f.target, new ChangeAccountStatus(before.version(), false));
    String temporaryPassword = "temporary-secret-" + UUID.randomUUID();
    var reset =
        accounts.resetPassword(
            f.target, new ResetAccountPassword(disabled.version(), temporaryPassword));
    assertThat(reset.active()).isFalse();
    assertThat(reset.version()).isEqualTo(disabled.version() + 1);
    assertThat(
            f.count(
                "select count(*) from identity.account where id=? and password_change_required and not active",
                f.target))
        .isEqualTo(1);
    assertThat(login(client(), f.target, temporaryPassword).statusCode()).isEqualTo(401);
  }

  @Test
  void resetDoesNotBypassLastEffectiveAdministratorProtection() throws Exception {
    var root = accounts.getAccount(f.root);
    String temporaryPassword = "temporary-secret-" + UUID.randomUUID();
    accounts.resetPassword(f.root, new ResetAccountPassword(root.version(), temporaryPassword));
    // 强制改密标记只影响登录后的操作门槛，不改变“最后一位有效管理员”口径。
    f.as(f.root);
    assertThatThrownBy(
            () -> accounts.changeStatus(f.root, new ChangeAccountStatus(root.version() + 1, false)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("LAST_AUTHORIZATION_ADMINISTRATOR");
    assertThat(accounts.getAccount(f.root).active()).isTrue();
  }

  @Test
  void databaseTriggerAdvancesVersionWhenAnotherWriteChangesStatus() throws Exception {
    var old = client();
    assertThat(login(old, f.target, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    update("update identity.account set active=false where id=?", f.target);
    update("update identity.account set active=true where id=?", f.target);
    assertThat(get(old, "/api/session/permissions").statusCode()).isEqualTo(401);
    assertThat(accounts.getAccount(f.target).version()).isEqualTo(2);
    assertThatThrownBy(
            () -> update("update identity.account set credential_version=0 where id=?", f.target))
        .isInstanceOf(java.sql.SQLException.class);
  }

  @Test
  void lifecycleAndAuditRollbackTogether() throws Exception {
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () -> {
                      accounts.changeStatus(f.target, new ChangeAccountStatus(0L, false));
                      throw new IllegalStateException("outer");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(accounts.getAccount(f.target).active()).isTrue();
    assertThat(accounts.getAccount(f.target).version()).isZero();
    assertThat(
            f.count(
                "select count(*) from audit.account_lifecycle_event where account_id=?", f.target))
        .isZero();
    assertThat(
            f.count(
                "select count(*) from audit.operation_failure where resource_id=? and action='ACCOUNT_STATUS' and code='TRANSACTION_ROLLED_BACK'",
                f.target))
        .isEqualTo(1);
  }

  @Test
  void queuedRequestRechecksRevokedManagerSessionUnderLock() throws Exception {
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var holder =
          pool.submit(
              () -> {
                f.as(f.root);
                try {
                  return tx.execute(
                      f.tenant,
                      () -> {
                        accounts.revokeSessions(f.delegate, new RevokeAccountSessions(0L));
                        held.countDown();
                        try {
                          release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          throw new RuntimeException(e);
                        }
                        return true;
                      });
                } finally {
                  f.clear();
                }
              });
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      var waiting =
          pool.submit(
              () -> {
                f.as(f.delegate);
                try {
                  accounts.changeStatus(f.target, new ChangeAccountStatus(0L, false));
                  return false;
                } catch (AccessDeniedException denied) {
                  return true;
                } finally {
                  f.clear();
                }
              });
      boolean locked = false;
      for (int n = 0; n < 100; n++) {
        if (f.count(
                "select count(*) from pg_stat_activity where usename='ts_app' and wait_event='advisory' and query like '%pg_advisory_xact_lock%'")
            > 0) {
          locked = true;
          break;
        }
        Thread.sleep(25);
      }
      assertThat(locked).isTrue();
      release.countDown();
      assertThat(holder.get(20, TimeUnit.SECONDS)).isTrue();
      assertThat(waiting.get(20, TimeUnit.SECONDS)).isTrue();
      assertThat(accounts.getAccount(f.target).active()).isTrue();
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void httpAccountCreationRequiresCsrfAndDoesNotReturnPassword() throws Exception {
    var client = client();
    assertThat(login(client, f.root, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    String password = "http-secret-" + UUID.randomUUID(), login = "http-" + UUID.randomUUID();
    String body = json.writeValueAsString(new CreateAccount(login, password));
    var uri = URI.create("http://127.0.0.1:" + port + "/api/authorization/account-lifecycle");
    var unsafe =
        HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    assertThat(client.send(unsafe, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(403);
    var token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var safe =
        HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    var response = client.send(safe, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(response.body()).doesNotContain(password, "password_hash");
    assertThat(client.send(safe, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(409);
  }

  @Test
  void httpLoginRenameRequiresCsrfAndReturnsUpdatedLogin() throws Exception {
    var client = client();
    assertThat(login(client, f.root, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    String newLogin = "http-renamed-" + UUID.randomUUID();
    var before = accounts.getAccount(f.target);
    String path = "/api/authorization/account-lifecycle/" + f.target + "/rename-login";
    String body = json.writeValueAsString(new RenameAccountLogin(before.version(), newLogin));
    var uri = URI.create("http://127.0.0.1:" + port + path);
    var unsafe =
        HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    assertThat(client.send(unsafe, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(403);
    var response = postJson(client, path, new RenameAccountLogin(before.version(), newLogin));
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(json.readTree(response.body()).get("login").asText()).isEqualTo(newLogin);
    var openApi = get(client, "/v3/api-docs");
    assertThat(openApi.statusCode()).isEqualTo(200);
    assertThat(
            json.readTree(openApi.body())
                .at("/paths/~1api~1authorization~1account-lifecycle~1{id}~1rename-login/post")
                .isObject())
        .isTrue();
    Files.createDirectories(Path.of("target"));
    Files.writeString(Path.of("target/openapi.json"), openApi.body(), StandardCharsets.UTF_8);
  }

  @Test
  void httpBatchStatusPreviewRequiresCsrfAndDocumentsBothRoutes() throws Exception {
    var client = client();
    assertThat(login(client, f.root, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    String previewPath = "/api/authorization/account-lifecycle/status/preview";
    var uri = URI.create("http://127.0.0.1:" + port + previewPath);
    var body = json.writeValueAsString(new PreviewAccountStatuses(true, List.of(f.target)));
    var unsafe =
        HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    assertThat(client.send(unsafe, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(403);
    var preview =
        postJson(client, previewPath, new PreviewAccountStatuses(true, List.of(f.target)));
    assertThat(preview.statusCode()).isEqualTo(200);
    assertThat(json.readTree(preview.body()).at("/accounts/0/authorization/version").asLong())
        .isEqualTo(grants.get(f.target).version());
    var current = accounts.getAccount(f.target);
    var changed =
        postJson(
            client,
            "/api/authorization/account-lifecycle/status/batch",
            new ChangeAccountStatuses(
                false, List.of(new AccountStatusTarget(f.target, current.version(), null))));
    assertThat(changed.statusCode()).isEqualTo(200);
    assertThat(json.readTree(changed.body()).at("/accounts/0/active").asBoolean()).isFalse();
    var openApi = get(client, "/v3/api-docs");
    assertThat(openApi.statusCode()).isEqualTo(200);
    var document = json.readTree(openApi.body());
    assertThat(
            document
                .at("/paths/~1api~1authorization~1account-lifecycle~1status~1preview/post")
                .isObject())
        .isTrue();
    assertThat(
            document
                .at("/paths/~1api~1authorization~1account-lifecycle~1status~1batch/post")
                .isObject())
        .isTrue();
    Files.writeString(Path.of("target/openapi.json"), openApi.body(), StandardCharsets.UTF_8);
  }
}
