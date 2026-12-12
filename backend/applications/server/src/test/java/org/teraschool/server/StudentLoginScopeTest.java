package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.admin;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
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
 * 学员登录日志（M07-02）：当前没有学员端登录入口（N02-01 未开发），只承接查询与空态，不伪造任何记录。
 *
 * <p>同一张 identity.login_event 表按 subject_type 区分员工与学员；本类同时验证学员端点不会被员工事件污染， 以及审计权限与学校范围对学员日志同样生效。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StudentLoginScopeTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      NO_AUDIT = UUID.randomUUID();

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
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "学员登录日志机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "学员登录学校");
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry : Map.of(VIEWER, VIEWER_PASSWORD, NO_AUDIT, NO_AUDIT_PASSWORD).entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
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
  }

  static String loginName(UUID account) {
    return "student-scope-" + account.toString().substring(0, 8);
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
    var mapper = JsonMapper.builder().build();
    var csrf = mapper.readTree(get(client, "/api/session/csrf").body());
    var body =
        "username="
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
  void studentEndpointIsEmptyBeforeAnyStudentLoginExists() throws Exception {
    var page =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, "STUDENT", null, null, null, null, 0, 20)));
    assertThat(page.total()).isZero();
    assertThat(page.items()).isEmpty();

    var viewer = loggedIn(loginName(VIEWER), VIEWER_PASSWORD);
    var response = get(viewer, "/api/audit/student-login-events");
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("\"items\":[]").contains("\"total\":0");

    var export = get(viewer, "/api/audit/student-login-events/export");
    assertThat(export.statusCode()).isEqualTo(200);
    assertThat(export.headers().firstValue("Content-Disposition").orElse(""))
        .contains("student-login-events.csv");
    assertThat(export.body()).startsWith("\ufeff");
    // 空态导出只有表头，没有伪造数据行。
    assertThat(export.body().lines().count()).isEqualTo(1);
    assertThat(export.body()).contains("登录名").contains("主体类型");
  }

  @Test
  @Order(2)
  void employeeEventIsNotReportedAsStudentEvent() throws Exception {
    var login = "student-scope-emp-" + UUID.randomUUID();
    update(
        "insert into identity.login_event(tenant_id,subject_type,account_id,login,succeeded)"
            + " values (?,?,?,?,true)",
        TENANT,
        "EMPLOYEE",
        VIEWER,
        login);

    var studentPage =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, "STUDENT", login, null, null, null, 0, 20)));
    assertThat(studentPage.total()).isZero();
    assertThat(studentPage.items()).isEmpty();

    var employeePage =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, "EMPLOYEE", login, null, null, null, 0, 20)));
    assertThat(employeePage.total()).isEqualTo(1);
    assertThat(employeePage.items().getFirst().subjectType()).isEqualTo("EMPLOYEE");

    var studentCsv =
        asActor(
            VIEWER,
            () ->
                logins.exportCsv(
                    new LoginEventQueries.LoginEventFilter(
                        null, "STUDENT", login, null, null, null, 0, 0)));
    assertThat(studentCsv).doesNotContain(login);
  }

  @Test
  @Order(3)
  void studentEventIsOnlyVisibleThroughStudentSubjectType() throws Exception {
    var login = "student-scope-stu-" + UUID.randomUUID();
    update(
        "insert into identity.login_event(tenant_id,subject_type,account_id,login,succeeded)"
            + " values (?,?,null,?,true)",
        TENANT,
        "STUDENT",
        login);

    var studentPage =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, "STUDENT", login, null, null, null, 0, 20)));
    assertThat(studentPage.total()).isEqualTo(1);
    var row = studentPage.items().getFirst();
    assertThat(row.subjectType()).isEqualTo("STUDENT");
    assertThat(row.accountId()).isNull();
    assertThat(row.login()).isEqualTo(login);

    var employeePage =
        asActor(
            VIEWER,
            () ->
                logins.list(
                    new LoginEventQueries.LoginEventFilter(
                        null, "EMPLOYEE", login, null, null, null, 0, 20)));
    assertThat(employeePage.total()).isZero();

    var viewer = loggedIn(loginName(VIEWER), VIEWER_PASSWORD);
    var http = get(viewer, "/api/audit/student-login-events?login=" + login);
    assertThat(http.statusCode()).isEqualTo(200);
    assertThat(http.body()).contains(login).contains("STUDENT");
    var csv = get(viewer, "/api/audit/student-login-events/export?login=" + login);
    assertThat(csv.statusCode()).isEqualTo(200);
    assertThat(csv.body()).contains(login).contains("学员");
  }

  @Test
  @Order(4)
  void capabilitiesRequireAuditReadAndListSchoolScope() throws Exception {
    var capabilities = asActor(VIEWER, () -> logins.capabilities());
    assertThat(capabilities.schools())
        .extracting(LoginEventQueries.LoginEventSchool::id)
        .contains(SCHOOL);
    assertThat(capabilities.schools())
        .extracting(LoginEventQueries.LoginEventSchool::name)
        .contains("学员登录学校");

    assertThatThrownBy(() -> asActor(NO_AUDIT, () -> logins.capabilities()))
        .isInstanceOf(AccessDeniedException.class);
    var noAudit = loggedIn(loginName(NO_AUDIT), NO_AUDIT_PASSWORD);
    assertThat(get(noAudit, "/api/audit/capabilities").statusCode()).isEqualTo(403);

    // 学校范围之外的筛选条件直接 403，不会因为“登录事件没有学校列”而绕过授权。
    var viewer = loggedIn(loginName(VIEWER), VIEWER_PASSWORD);
    assertThat(
            get(viewer, "/api/audit/student-login-events?schoolId=" + UUID.randomUUID())
                .statusCode())
        .isEqualTo(403);
  }
}
