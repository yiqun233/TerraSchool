package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.EmployeeAccountLinks;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/** A10-02 服务端原子开户、请求重放与跨管理员并发验证。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EmployeeAccountOnboardingTest {
  private static final String PASSWORD = "employee-onboarding-" + UUID.randomUUID();

  @Autowired EmployeeAccountLinks employeeAccountLinks;
  @Autowired DSLContext sql;
  @Autowired TenantTransactions tx;
  @LocalServerPort int port;

  private final JsonMapper json = JsonMapper.builder().build();
  private UUID tenant;
  private UUID school;
  private UUID actor;
  private UUID employee;
  private String adminLogin;
  private String login;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    actor = UUID.randomUUID();
    employee = UUID.randomUUID();
    adminLogin = "employee-onboard-admin-" + actor;
    login = "employee-onboard-" + UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?, '员工开户集成测试')", tenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','开户测试学校')",
        school,
        tenant,
        school);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,?,true)",
        actor,
        tenant,
        adminLogin,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    for (var action : java.util.List.of("EMPLOYEE_READ", "EMPLOYEE_MAINTAIN"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          tenant,
          actor,
          school,
          action);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name) values (?,?,?,'开户测试员工')",
        employee,
        tenant,
        school);
    authenticateAs(actor);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void httpOnboardingIsAtomicReplayableAndExposesItsOpenApiContract() throws Exception {
    UUID requestId = UUID.randomUUID();
    String password = "initial-password-" + UUID.randomUUID();
    var client = client();
    assertThat(login(client).statusCode()).isEqualTo(204);

    var created =
        postJson(
            client,
            "/api/organization/employees/" + employee + "/account-onboarding",
            new EmployeeAccountLinks.CreateEmployeeAccount(requestId, login, password));
    assertThat(created.statusCode()).isEqualTo(200);
    var response = json.readTree(created.body());
    UUID account = UUID.fromString(response.get("accountId").asText());
    assertThat(response.get("employeeId").asText()).isEqualTo(employee.toString());
    assertThat(response.get("accountLogin").asText()).isEqualTo(login);
    assertThat(
            scalar(
                "select count(*) from identity.account where id=? and password_change_required",
                account))
        .isEqualTo(1L);

    var temporarySession = client();
    assertThat(login(temporarySession, login, password).statusCode()).isEqualTo(204);
    assertThat(
            json.readTree(get(temporarySession, "/api/session/permissions").body())
                .get("passwordChangeRequired")
                .asBoolean())
        .isTrue();
    var blockedBeforeChangingPassword =
        get(temporarySession, "/api/organization/employees/" + employee + "/account-link");
    assertThat(blockedBeforeChangingPassword.statusCode()).isEqualTo(403);
    assertThat(blockedBeforeChangingPassword.body()).contains("PASSWORD_CHANGE_REQUIRED");

    var replay =
        employeeAccountLinks.createAndLink(
            employee, new EmployeeAccountLinks.CreateEmployeeAccount(requestId, login, password));
    assertThat(replay.accountId()).isEqualTo(account);
    assertThat(
            scalar(
                "select count(*) from identity.account where tenant_id=? and login=?",
                tenant,
                login))
        .isEqualTo(1L);
    assertThat(
            scalar(
                "select count(*) from organization.employee_account_onboarding_request where tenant_id=? and actor_id=? and request_id=?",
                tenant,
                actor,
                requestId))
        .isEqualTo(1L);
    assertThatThrownBy(
            () ->
                employeeAccountLinks.createAndLink(
                    employee,
                    new EmployeeAccountLinks.CreateEmployeeAccount(
                        requestId, login + "-changed", password)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(
            tx.execute(
                UUID.randomUUID(),
                () ->
                    sql.fetchCount(DSL.table("organization.employee_account_onboarding_request"))))
        .isZero();

    var spec = get(client, "/v3/api-docs");
    assertThat(spec.statusCode()).isEqualTo(200);
    assertThat(spec.body()).contains("/api/organization/employees/{id}/account-onboarding");
  }

  @Test
  void bindingFailureRollsBackTheNewAccountAndIdempotencyRecord() throws Exception {
    String trigger = "employee_onboarding_atomicity_test";
    update(
        "create function public.fail_employee_onboarding_test() returns trigger language plpgsql as $$ begin if new.account_id is distinct from old.account_id and new.account_id is not null then raise exception 'injected employee bind failure'; end if; return new; end; $$");
    update(
        "create trigger "
            + trigger
            + " before update on organization.employee for each row execute function public.fail_employee_onboarding_test()");
    try {
      assertThatThrownBy(
              () ->
                  employeeAccountLinks.createAndLink(
                      employee,
                      new EmployeeAccountLinks.CreateEmployeeAccount(
                          UUID.randomUUID(), login, "initial-password-123")))
          .isInstanceOf(RuntimeException.class);
    } finally {
      update("drop trigger " + trigger + " on organization.employee");
      update("drop function public.fail_employee_onboarding_test()");
    }

    assertThat(scalar("select count(*) from identity.account where login=?", login)).isZero();
    assertThat(
            scalar(
                "select count(*) from organization.employee where id=? and account_id is not null",
                employee))
        .isZero();
    assertThat(
            scalar(
                "select count(*) from organization.employee_account_onboarding_request where employee_id=?",
                employee))
        .isZero();
  }

  @Test
  void competingAdministratorsCanCreateOnlyOneAccountForTheEmployee() throws Exception {
    UUID secondAdmin = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,?,true)",
        secondAdmin,
        tenant,
        "employee-onboard-admin-" + secondAdmin,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    for (var action : java.util.List.of("EMPLOYEE_READ", "EMPLOYEE_MAINTAIN"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          tenant,
          secondAdmin,
          school,
          action);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var outcomes = new ConcurrentLinkedQueue<String>();
    var pool = Executors.newFixedThreadPool(2);
    try {
      var first = pool.submit(() -> attempt(actor, "race-a-" + employee, ready, start, outcomes));
      var second =
          pool.submit(() -> attempt(secondAdmin, "race-b-" + employee, ready, start, outcomes));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      first.get(30, TimeUnit.SECONDS);
      second.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }

    assertThat(outcomes).containsExactlyInAnyOrder("created", "EMPLOYEE_ACCOUNT_ALREADY_LINKED");
    assertThat(
            scalar(
                "select count(*) from identity.account where tenant_id=? and login like ?",
                tenant,
                "race-%" + employee))
        .isEqualTo(1L);
    assertThat(
            scalar(
                "select count(*) from organization.employee_account_onboarding_request where employee_id=?",
                employee))
        .isEqualTo(1L);
  }

  private void attempt(
      UUID administrator,
      String attemptedLogin,
      CountDownLatch ready,
      CountDownLatch start,
      ConcurrentLinkedQueue<String> outcomes) {
    ready.countDown();
    try {
      start.await();
      withActor(
          administrator,
          () ->
              employeeAccountLinks.createAndLink(
                  employee,
                  new EmployeeAccountLinks.CreateEmployeeAccount(
                      UUID.randomUUID(), attemptedLogin, "initial-password-123")));
      outcomes.add("created");
    } catch (OrganizationConflict conflict) {
      outcomes.add(conflict.code());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      outcomes.add("interrupted");
    }
  }

  private void authenticateAs(UUID account) {
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
  }

  private <T> T withActor(UUID account, java.util.function.Supplier<T> work) {
    var previous = SecurityContextHolder.getContext();
    try {
      authenticateAs(account);
      return work.get();
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }

  private HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  private HttpResponse<String> login(HttpClient client) throws Exception {
    return login(client, adminLogin, PASSWORD);
  }

  private HttpResponse<String> login(HttpClient client, String username, String password)
      throws Exception {
    var csrf = json.readTree(get(client, "/api/session/csrf").body());
    String form =
        "username="
            + URLEncoder.encode(username, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(password, StandardCharsets.UTF_8)
            + "&"
            + csrf.get("parameterName").asText()
            + "="
            + URLEncoder.encode(csrf.get("token").asText(), StandardCharsets.UTF_8);
    return client.send(
        HttpRequest.newBuilder(uri("/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> postJson(HttpClient client, String path, Object body)
      throws Exception {
    var csrf = json.readTree(get(client, "/api/session/csrf").body());
    return client.send(
        HttpRequest.newBuilder(uri(path))
            .header("Content-Type", "application/json")
            .header(csrf.get("headerName").asText(), csrf.get("token").asText())
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private URI uri(String path) {
    return URI.create("http://127.0.0.1:" + port + path);
  }

  private long scalar(String query, Object... arguments) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(query)) {
      for (int i = 0; i < arguments.length; i++) statement.setObject(i + 1, arguments[i]);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }
}
