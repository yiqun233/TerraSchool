package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.admin;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.identity.api.LoginEventQueries;
import tools.jackson.databind.json.JsonMapper;

/**
 * 员工登录日志（M07-01）：真实 form-login 写入、密码不入库、租户隔离、筛选、分页与 CSV 导出。
 *
 * <p>写入链路走真实的 /api/session/login，而不是直接调用服务：只有这样才能证明 successHandler/failureHandler
 * 的接入没有打断登录，也没有把密码带进日志表。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LoginEventTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_TENANT = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      NO_AUDIT = UUID.randomUUID(),
      EMP1 = UUID.randomUUID(),
      EMP2 = UUID.randomUUID(),
      OTHER_ACCOUNT = UUID.randomUUID();

  static final String EMP1_PASSWORD = UUID.randomUUID().toString();
  static final String EMP2_PASSWORD = UUID.randomUUID().toString();
  static final String OTHER_PASSWORD = UUID.randomUUID().toString();
  static final String VIEWER_PASSWORD = UUID.randomUUID().toString();
  static final String NO_AUDIT_PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;

  @Autowired LoginEventQueries logins;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update(
        "insert into identity.tenant(id,name) values (?,?),(?,?)",
        TENANT,
        "登录日志机构",
        OTHER_TENANT,
        "另一机构");
    for (var pair : List.of(new UUID[] {TENANT, SCHOOL}, new UUID[] {OTHER_TENANT, OTHER_SCHOOL}))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','学校')",
          pair[1],
          pair[0],
          pair[1]);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                EMP1, EMP1_PASSWORD,
                EMP2, EMP2_PASSWORD,
                VIEWER, VIEWER_PASSWORD,
                NO_AUDIT, NO_AUDIT_PASSWORD,
                OTHER_ACCOUNT, OTHER_PASSWORD)
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          OTHER_ACCOUNT.equals(entry.getKey()) ? OTHER_TENANT : TENANT,
          loginName(entry.getKey()),
          encoder.encode(entry.getValue()));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'AUDIT_READ','ALLOW'), (?,?,?,'ORGANIZATION_READ','ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL,
        TENANT,
        NO_AUDIT,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'AUDIT_READ','ALLOW')",
        OTHER_TENANT,
        OTHER_ACCOUNT,
        OTHER_SCHOOL);
  }

  /** 登录名全局唯一，测试机构之间必须错开，避免同库重复。 */
  static String loginName(UUID account) {
    return "login-" + account.toString().substring(0, 8);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  <T> T asActor(UUID account, java.util.function.Supplier<T> work) {
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }

  static List<Map<String, Object>> rows(String text, Object... args) {
    try (var c = admin();
        var s = c.prepareStatement(text)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var rs = s.executeQuery()) {
        var out = new ArrayList<Map<String, Object>>();
        var meta = rs.getMetaData();
        while (rs.next()) {
          var row = new LinkedHashMap<String, Object>();
          for (int i = 1; i <= meta.getColumnCount(); i++)
            row.put(meta.getColumnLabel(i), rs.getObject(i));
          out.add(row);
        }
        return out;
      }
    } catch (Exception error) {
      throw new IllegalStateException("测试查询失败", error);
    }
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

  HttpResponse<String> postForm(HttpClient client, String path, String data) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(data))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> login(HttpClient client, String login, String password) throws Exception {
    return login(client, login, password, null);
  }

  HttpResponse<String> login(HttpClient client, String login, String password, String code)
      throws Exception {
    var mapper = JsonMapper.builder().build();
    var csrf = mapper.readTree(get(client, "/api/session/csrf").body());
    var body =
        (code == null ? "" : "tenantCode=" + code + "&")
            + "username="
            + URLEncoder.encode(login, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(password, StandardCharsets.UTF_8)
            + "&"
            + csrf.get("parameterName").asText()
            + "="
            + URLEncoder.encode(csrf.get("token").asText(), StandardCharsets.UTF_8);
    return postForm(client, "/api/session/login", body);
  }

  HttpClient loggedIn(String login, String password) throws Exception {
    var client = client();
    assertThat(login(client, login, password).statusCode()).isEqualTo(204);
    return client;
  }

  @Test
  @Order(1)
  void successfulLoginIsRecordedAsEmployeeEvent() throws Exception {
    var client = client();
    assertThat(login(client, loginName(EMP1), EMP1_PASSWORD).statusCode()).isEqualTo(204);

    var recorded = rows("select * from identity.login_event where login=?", loginName(EMP1));
    assertThat(recorded).hasSize(1);
    var row = recorded.getFirst();
    assertThat(row.get("subject_type")).isEqualTo("EMPLOYEE");
    assertThat(row.get("succeeded")).isEqualTo(true);
    assertThat(row.get("failure_code")).isNull();
    assertThat(row.get("account_id")).isEqualTo(EMP1);
    assertThat(row.get("tenant_id")).isEqualTo(TENANT);
    assertThat(row.get("ip")).isNotNull();
    // 密码绝不入库：任何列都不允许出现密码原文。
    assertThat(row.values().toString()).doesNotContain(EMP1_PASSWORD);
  }

  @Test
  @Order(2)
  void failedLoginIsRecordedWithoutPassword() throws Exception {
    var client = client();
    assertThat(login(client, loginName(EMP2), "wrong-" + EMP2_PASSWORD).statusCode())
        .isEqualTo(401);

    var recorded = rows("select * from identity.login_event where login=?", loginName(EMP2));
    assertThat(recorded).hasSize(1);
    var row = recorded.getFirst();
    assertThat(row.get("succeeded")).isEqualTo(false);
    assertThat(row.get("failure_code")).isEqualTo("AUTHENTICATION_FAILED");
    assertThat(row.get("account_id")).isEqualTo(EMP2);
    assertThat(row.values().toString()).doesNotContain(EMP2_PASSWORD);
    assertThat(row.values().toString()).doesNotContain("wrong-");
  }

  /** 未知登录名查不到租户，无法满足 tenant_id 非空与行级安全，只能跳过持久化但仍返回 401。 */
  @Test
  @Order(3)
  void unknownLoginIsRejectedButNotPersisted() throws Exception {
    var unknown = "ghost-" + UUID.randomUUID();
    var client = client();
    assertThat(login(client, unknown, "whatever").statusCode()).isEqualTo(401);
    assertThat(rows("select * from identity.login_event where login=?", unknown)).isEmpty();
  }

  @Test
  @Order(4)
  void queryRequiresAuditRead() throws Exception {
    // 未登录：401。
    assertThat(get(client(), "/api/audit/login-events").statusCode()).isEqualTo(401);
    // 有账号但只有 ORGANIZATION_READ：403。
    var noAudit = loggedIn(loginName(NO_AUDIT), NO_AUDIT_PASSWORD);
    assertThat(get(noAudit, "/api/audit/login-events").statusCode()).isEqualTo(403);
    assertThatThrownBy(() -> asActor(NO_AUDIT, () -> logins.list(null)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @Order(5)
  void otherTenantEventsAreInvisible() throws Exception {
    var otherLogin = "other-" + UUID.randomUUID();
    update(
        "insert into identity.login_event(tenant_id,subject_type,account_id,login,succeeded)"
            + " values (?,?,?,?,true)",
        OTHER_TENANT,
        "EMPLOYEE",
        OTHER_ACCOUNT,
        otherLogin);
    assertThat(rows("select * from identity.login_event where login=?", otherLogin)).hasSize(1);

    var page =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, null, otherLogin, null, null, null, 0, 20)));
    assertThat(page.total()).isZero();
    assertThat(page.items()).isEmpty();
    var csv =
        asActor(
            VIEWER,
            () ->
                logins.exportCsv(
                    new LoginEventQueries.LoginEventFilter(
                        null, null, otherLogin, null, null, null, 0, 0)));
    assertThat(csv).doesNotContain(otherLogin);
  }

  @Test
  @Order(6)
  void filtersBySubjectResultLoginAndDateRange() throws Exception {
    update(
        "insert into identity.login_event"
            + " (tenant_id,subject_type,account_id,login,succeeded,failure_code,occurred_at)"
            + " values (?,?,?,?,true,null,'2026-01-05 10:00:00+08'),"
            + " (?,?,?,?,false,'AUTHENTICATION_FAILED','2026-02-05 10:00:00+08'),"
            + " (?,?,null,?,true,null,'2026-01-06 10:00:00+08')",
        TENANT,
        "EMPLOYEE",
        EMP1,
        "filter-alpha",
        TENANT,
        "EMPLOYEE",
        EMP2,
        "filter-beta",
        TENANT,
        "STUDENT",
        "filter-stu");

    var january =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null,
                        "EMPLOYEE",
                        "filter-",
                        true,
                        LocalDate.of(2026, 1, 1),
                        LocalDate.of(2026, 1, 31),
                        0,
                        20)));
    assertThat(january.items())
        .extracting(LoginEventQueries.LoginEventRow::login)
        .containsExactly("filter-alpha");

    var students =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, "STUDENT", "filter-", null, null, null, 0, 20)));
    assertThat(students.items())
        .extracting(LoginEventQueries.LoginEventRow::login)
        .containsExactly("filter-stu");
    assertThat(students.items().getFirst().subjectType()).isEqualTo("STUDENT");

    var caseInsensitive =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, null, "FILTER-A", null, null, null, 0, 20)));
    assertThat(caseInsensitive.total()).isEqualTo(1);

    var failed =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, "EMPLOYEE", "filter-", false, null, null, 0, 20)));
    assertThat(failed.items())
        .extracting(LoginEventQueries.LoginEventRow::login)
        .containsExactly("filter-beta");

    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        logins.list(
                            new LoginEventQueries.LoginEventFilter(
                                null, "PARENT", null, null, null, null, 0, 20))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        logins.list(
                            new LoginEventQueries.LoginEventFilter(
                                null,
                                null,
                                null,
                                null,
                                LocalDate.of(2026, 2, 2),
                                LocalDate.of(2026, 1, 1),
                                0,
                                20))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结束日期");
    var capped =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, null, null, null, null, null, 0, 500)));
    assertThat(capped.size()).isEqualTo(LoginEventQueries.MAX_PAGE_SIZE);
  }

  @Test
  @Order(7)
  void csvExportHasBomHeaderAndNoPassword() {
    var csv =
        asActor(
            VIEWER,
            () ->
                logins.exportCsv(
                    new LoginEventQueries.LoginEventFilter(
                        null, "EMPLOYEE", "filter-", null, null, null, 0, 0)));
    assertThat(csv).startsWith("\ufeff");
    assertThat(csv.lines().findFirst().orElseThrow()).contains("登录名", "主体类型", "结果", "失败原因");
    assertThat(csv).contains("filter-alpha").contains("filter-beta");
    assertThat(csv).doesNotContain(EMP1_PASSWORD).doesNotContain(EMP2_PASSWORD);
    assertThat(csv).contains("账号或密码错误");
  }

  @Test
  @Order(8)
  void httpExportAndOutOfScopeSchoolRejected() throws Exception {
    var viewer = loggedIn(loginName(VIEWER), VIEWER_PASSWORD);
    var response = get(viewer, "/api/audit/login-events?subjectType=EMPLOYEE&size=5");
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("items").contains(loginName(EMP1));

    var export = get(viewer, "/api/audit/login-events/export?subjectType=EMPLOYEE");
    assertThat(export.statusCode()).isEqualTo(200);
    assertThat(export.headers().firstValue("Content-Type").orElse("")).contains("text/csv");
    assertThat(export.headers().firstValue("Content-Disposition").orElse(""))
        .contains("login-events.csv");
    assertThat(export.body()).startsWith("\ufeff");

    // 跨校查看学校范围之外的审计日志：403。
    assertThat(get(viewer, "/api/audit/login-events?schoolId=" + OTHER_SCHOOL).statusCode())
        .isEqualTo(403);
  }

  @Test
  @Order(100)
  void portalLoginsKeepActualSubjectOnFailureAndSuccess() throws Exception {
    for (var kind : List.of("STUDENT", "GUARDIAN")) {
      var id = UUID.randomUUID();
      var name = loginName(id);
      update(
          "insert into identity.account(id,tenant_id,login,password_hash,account_kind) select ?,tenant_id,?,password_hash,? from identity.account where id=?",
          id,
          name,
          kind,
          EMP1);
      assertThat(login(client(), name, "incorrect").statusCode()).isEqualTo(401);
      assertThat(login(client(), name, EMP1_PASSWORD).statusCode()).isEqualTo(204);
      assertThat(rows("select subject_type from identity.login_event where account_id=?", id))
          .hasSize(2)
          .allSatisfy(r -> assertThat(r.get("subject_type")).isEqualTo(kind));
    }
  }

  @Test
  void tenantCodeScopesLoginAndLock() throws Exception {
    var code =
        rows("select code from identity.tenant where id=?", TENANT)
            .getFirst()
            .get("code")
            .toString();
    var id = UUID.randomUUID();
    var name = loginName(id);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) select ?,tenant_id,?,password_hash from identity.account where id=?",
        id,
        name,
        EMP1);
    assertThat(login(client(), name, EMP1_PASSWORD, "invalid-code").statusCode()).isEqualTo(401);
    assertThat(rows("select * from identity.login_event where account_id=?", id)).isEmpty();
    assertThat(
            login(client(), name.toUpperCase(java.util.Locale.ROOT), EMP1_PASSWORD, code)
                .statusCode())
        .isEqualTo(204);
    for (int n = 0; n < 5; n++)
      assertThat(login(client(), name, "wrong", code).statusCode()).isEqualTo(401);
    assertThat(login(client(), name, EMP1_PASSWORD, code).statusCode()).isEqualTo(401);
    update("update identity.account set credential_version=credential_version+1 where id=?", id);
    assertThat(login(client(), name, EMP1_PASSWORD, code).statusCode()).isEqualTo(204);
  }
}
