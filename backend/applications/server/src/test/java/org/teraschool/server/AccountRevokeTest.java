package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;

import java.net.*;
import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.*;
import org.teraschool.identity.api.*;
import org.teraschool.identity.api.AccountLifecycle.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * 第六批流 4（A10-05）：账号撤销。
 *
 * <p>撤销 = 停用 + 登录名归档（原名#revoked-时间戳）+ 审计，不物理删除；原登录名释放后可由新账号复用。 撤销沿用凭据版本做并发保护，重复撤销直接返回当前状态。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccountRevokeTest {
  @Autowired AccountLifecycle accounts;
  @LocalServerPort int port;
  AuthorizationManagementTest f;
  final JsonMapper json = JsonMapper.builder().build();

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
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

  @Test
  void revokeDisablesArchivesLoginAndWritesAudit() throws Exception {
    String login = "revoke-" + UUID.randomUUID();
    String password = "secret-" + UUID.randomUUID();
    var created = accounts.createAccount(new CreateAccount(login, password));
    var revoked = accounts.revoke(created.id(), new RevokeAccount(created.version(), "入职信息重复"));
    assertThat(revoked.active()).isFalse();
    assertThat(revoked.login()).startsWith(login + "#revoked-");
    assertThat(revoked.version()).isEqualTo(created.version() + 1);
    assertThat(
            f.count(
                "select count(*) from identity.account where id=? and not active and login like ?",
                created.id(),
                login + "#revoked-%"))
        .isEqualTo(1L);
    assertThat(
            f.count(
                "select count(*) from identity.account_login_history where login=? and released_at is not null and released_by=?",
                login,
                f.root))
        .isEqualTo(1L);
    assertThat(
            f.count(
                "select count(*) from audit.account_lifecycle_event where account_id=? and action='ACCOUNT_REVOKE' and reason='入职信息重复' and previous_login=? and next_login like ?",
                created.id(),
                login,
                login + "#revoked-%"))
        .isEqualTo(1L);
  }

  @Test
  void revokedAccountCannotLogInAndOriginalLoginCanBeReused() throws Exception {
    String login = "reuse-" + UUID.randomUUID();
    String password = "secret-" + UUID.randomUUID();
    var created = accounts.createAccount(new CreateAccount(login, password));
    var client = client();
    assertThat(login(client, login, password).statusCode()).isEqualTo(204);
    var revoked = accounts.revoke(created.id(), new RevokeAccount(created.version(), null));
    assertThat(login(client(), revoked.login(), password).statusCode()).isEqualTo(401);
    assertThatThrownBy(() -> accounts.createAccount(new CreateAccount(revoked.login(), password)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_LOGIN_UNAVAILABLE");
    var successor = accounts.createAccount(new CreateAccount(login, password));
    assertThat(successor.id()).isNotEqualTo(created.id());
    assertThat(login(client(), login, password).statusCode()).isEqualTo(204);
  }

  @Test
  void repeatedRevokeIsIdempotentAndStaleVersionIsRejected() throws Exception {
    String login = "twice-" + UUID.randomUUID();
    var created = accounts.createAccount(new CreateAccount(login, "secret-" + UUID.randomUUID()));
    var first = accounts.revoke(created.id(), new RevokeAccount(created.version(), "首次"));
    var replay = accounts.revoke(created.id(), new RevokeAccount(created.version(), "首次"));
    assertThat(replay.login()).isEqualTo(first.login());
    assertThat(replay.version()).isEqualTo(first.version());
    assertThat(
            f.count(
                "select count(*) from audit.account_lifecycle_event where account_id=? and action='ACCOUNT_REVOKE'",
                created.id()))
        .isEqualTo(1L);

    var another =
        accounts.createAccount(
            new CreateAccount("stale-" + UUID.randomUUID(), "secret-" + UUID.randomUUID()));
    assertThatThrownBy(
            () -> accounts.revoke(another.id(), new RevokeAccount(another.version() + 1, null)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ACCOUNT_VERSION_CONFLICT");
    assertThatThrownBy(() -> accounts.revoke(another.id(), new RevokeAccount(null, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("需要有效版本");
  }

  @Test
  void revokeRequiresAuthorizationScopeAndKeepsLastAdministrator() throws Exception {
    var outsider =
        accounts.createAccount(
            new CreateAccount("outsider-" + UUID.randomUUID(), "secret-" + UUID.randomUUID()));
    f.as(f.target);
    assertThatThrownBy(
            () -> accounts.revoke(outsider.id(), new RevokeAccount(outsider.version(), null)))
        .isInstanceOf(AccessDeniedException.class);
    f.as(f.root);
    // root 是唯一覆盖全部学校的授权管理员：撤销会被拒绝并回滚，不能把租户锁死在无人可授权状态。
    var rootVersion = accounts.getAccount(f.root).version();
    assertThatThrownBy(() -> accounts.revoke(f.root, new RevokeAccount(rootVersion, null)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("LAST_AUTHORIZATION_ADMINISTRATOR");
    assertThat(accounts.getAccount(f.root).active()).isTrue();
  }

  HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> login(HttpClient client, String login, String password) throws Exception {
    var token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-CSRF-TOKEN", token)
            .POST(
                HttpRequest.BodyPublishers.ofString("username=" + login + "&password=" + password))
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }
}
