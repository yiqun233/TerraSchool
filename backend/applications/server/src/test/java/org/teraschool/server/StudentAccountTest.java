package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.teraschool.server.EngineeringTest.update;
import static org.teraschool.server.PortalTestSupport.delete;
import static org.teraschool.server.PortalTestSupport.get;
import static org.teraschool.server.PortalTestSupport.json;
import static org.teraschool.server.PortalTestSupport.login;
import static org.teraschool.server.PortalTestSupport.loginAttempt;
import static org.teraschool.server.PortalTestSupport.loginName;
import static org.teraschool.server.PortalTestSupport.post;
import static org.teraschool.server.PortalTestSupport.rows;
import static org.teraschool.server.PortalTestSupport.text;
import static org.teraschool.server.PortalTestSupport.uuid;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 学员门户账号（I01-02）：开通、重置、解绑与登录联动。
 *
 * <p>断言走真实 HTTP 会话：学员用新账号登录后必须先改密，未改密前除会话端点外一律 403；解绑后账号停用， 已登录会话在下一次请求被撤销。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StudentAccountTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      ADVISOR = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID();

  static final String STUDENT_LOGIN = loginName("portal-stu", TENANT);
  static final String STUDENT_PASSWORD = "Student#2026pass";
  static final String CHANGED_PASSWORD = "Changed#2026pass";
  static final String RESET_PASSWORD = "Reset#2026pass1";
  static final String FINAL_PASSWORD = "Final#2026pass1";
  static final String ADVISOR_PASSWORD = "Advisor#2026pass1";
  static final String VIEWER_PASSWORD = "Viewer#2026pass1";

  static UUID studentAccountId;
  static UUID studentBindingId;

  @LocalServerPort int port;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "门户账号机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "门户账号学校");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?),(?,?,?,?)",
        ADVISOR,
        TENANT,
        loginName("portal-advisor", TENANT),
        encoder.encode(ADVISOR_PASSWORD),
        VIEWER,
        TENANT,
        loginName("portal-viewer", TENANT),
        encoder.encode(VIEWER_PASSWORD));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'STUDENT_READ','ALLOW'),(?,?,?,'STUDENT_MAINTAIN','ALLOW'),"
            + " (?,?,?,'STUDENT_ACCOUNT_MAINTAIN','ALLOW'),(?,?,?,'STUDENT_READ','ALLOW'),"
            + " (?,?,?,'STUDENT_MAINTAIN','ALLOW')",
        TENANT,
        ADVISOR,
        SCHOOL,
        TENANT,
        ADVISOR,
        SCHOOL,
        TENANT,
        ADVISOR,
        SCHOOL,
        TENANT,
        VIEWER,
        SCHOOL,
        TENANT,
        VIEWER,
        SCHOOL);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,school_id,sex)"
            + " values (?,?,?,?,?,'UNKNOWN'),(?,?,?,?,?,'UNKNOWN')",
        STUDENT_A,
        TENANT,
        "PA-0001",
        "学员甲",
        SCHOOL,
        STUDENT_B,
        TENANT,
        "PB-0001",
        "学员乙",
        SCHOOL);
  }

  @Test
  void guardianFieldsRequireSeparateGrants() throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.guardian(id,tenant_id,school_id,name,relation,phone,email,request_id,fingerprint) values(?,?,?,'联系家长','MOTHER','13800000001','demo@example.test',uuidv7(),'seed')",
        id,
        TENANT,
        SCHOOL);
    update(
        "insert into archive.guardian_student(tenant_id,guardian_id,student_id,is_primary,bound_by,request_id,fingerprint) values(?,?,?,true,?,uuidv7(),'seed')",
        TENANT,
        id,
        STUDENT_B,
        ADVISOR);
    var advisor = login(port, loginName("portal-advisor", TENANT), ADVISOR_PASSWORD);
    var path = "/api/archive/students/" + STUDENT_B + "/portal";
    var hidden = get(port, advisor, path);
    assertThat(hidden.statusCode()).isEqualTo(200);
    assertThat(hidden.body()).contains("联系家长").doesNotContain("13800000001", "demo@example.test");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values(?,?,?,'STUDENT_SENSITIVE_READ','ALLOW')",
        TENANT,
        ADVISOR,
        SCHOOL);
    try {
      assertThat(get(port, advisor, path).body()).contains("13800000001", "demo@example.test");
    } finally {
      update(
          "delete from identity.account_permission where account_id=? and action='STUDENT_SENSITIVE_READ'",
          ADVISOR);
    }
  }

  String portalPath() {
    return "/api/archive/students/" + STUDENT_A + "/portal";
  }

  String accountPath() {
    return "/api/archive/students/" + STUDENT_A + "/account";
  }

  @Test
  @Order(1)
  void opensStudentPortalAccount() throws Exception {
    var advisor = login(port, loginName("portal-advisor", TENANT), ADVISOR_PASSWORD);
    var empty = get(port, advisor, portalPath());
    assertThat(empty.statusCode()).isEqualTo(200);
    assertThat(empty.body()).contains("\"account\":null").contains("\"guardians\":[]");

    var response =
        post(
            port,
            advisor,
            accountPath(),
            json(
                Map.of(
                    "login",
                    STUDENT_LOGIN,
                    "password",
                    STUDENT_PASSWORD,
                    "requestId",
                    UUID.randomUUID())));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    assertThat(text(response.body(), "login")).isEqualTo(STUDENT_LOGIN);
    assertThat(text(response.body(), "status")).isEqualTo("ACTIVE");
    assertThat(text(response.body(), "accountKind")).isEqualTo("STUDENT");
    studentAccountId = uuid(response.body(), "accountId");
    studentBindingId = uuid(response.body(), "bindingId");

    var portal = get(port, advisor, portalPath());
    assertThat(portal.statusCode()).isEqualTo(200);
    assertThat(portal.body()).contains("\"status\":\"ACTIVE\"").contains("\"accountActive\":true");

    var account =
        rows(
            "select account_kind,password_change_required,active from identity.account where id=?",
            studentAccountId);
    assertThat(account).hasSize(1);
    assertThat(account.getFirst()).containsEntry("account_kind", "STUDENT");
    assertThat(account.getFirst()).containsEntry("password_change_required", Boolean.TRUE);
    assertThat(account.getFirst()).containsEntry("active", Boolean.TRUE);
    assertThat(
            rows(
                "select count(*) as total from audit.student_event where action='STUDENT_ACCOUNT_CREATED' and resource_id=?",
                STUDENT_A))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
  }

  @Test
  @Order(2)
  void rejectsSecondActiveAccount() throws Exception {
    var advisor = login(port, loginName("portal-advisor", TENANT), ADVISOR_PASSWORD);
    var response =
        post(
            port,
            advisor,
            accountPath(),
            json(
                Map.of(
                    "login",
                    STUDENT_LOGIN + "x",
                    "password",
                    STUDENT_PASSWORD,
                    "requestId",
                    UUID.randomUUID())));
    assertThat(response.statusCode()).isEqualTo(409);
    assertThat(response.body()).contains("STUDENT_ACCOUNT_EXISTS");
  }

  @Test
  @Order(3)
  void loginNameStaysUniqueInsideTenant() throws Exception {
    var advisor = login(port, loginName("portal-advisor", TENANT), ADVISOR_PASSWORD);
    var response =
        post(
            port,
            advisor,
            "/api/archive/students/" + STUDENT_B + "/account",
            json(
                Map.of(
                    "login",
                    STUDENT_LOGIN,
                    "password",
                    STUDENT_PASSWORD,
                    "requestId",
                    UUID.randomUUID())));
    assertThat(response.statusCode()).isEqualTo(409);
    assertThat(response.body()).contains("ACCOUNT_LOGIN_UNAVAILABLE");
  }

  @Test
  @Order(4)
  void studentMustChangePasswordBeforeReadingPortal() throws Exception {
    var student = login(port, STUDENT_LOGIN, STUDENT_PASSWORD);
    var context = get(port, student, "/api/session/context");
    assertThat(context.statusCode()).isEqualTo(200);
    assertThat(context.body()).contains("\"accountKind\":\"STUDENT\"");
    assertThat(context.body()).contains("\"passwordChangeRequired\":true");

    var blocked = get(port, student, "/api/portal/students");
    assertThat(blocked.statusCode()).isEqualTo(403);
    assertThat(blocked.body()).contains("PASSWORD_CHANGE_REQUIRED");

    var changed =
        post(
            port,
            student,
            "/api/session/password",
            json(Map.of("currentPassword", STUDENT_PASSWORD, "newPassword", CHANGED_PASSWORD)));
    assertThat(changed.statusCode()).as(changed.body()).isEqualTo(204);

    var again = login(port, STUDENT_LOGIN, CHANGED_PASSWORD);
    var students = get(port, again, "/api/portal/students");
    assertThat(students.statusCode()).isEqualTo(200);
    assertThat(students.body()).contains(STUDENT_A.toString());
    assertThat(students.body()).doesNotContain(STUDENT_B.toString());
    assertThat(get(port, again, "/api/portal/timetable").body()).isEqualTo("[]");
  }

  @Test
  @Order(5)
  void resetPasswordUsesCredentialVersionAndIsIdempotent() throws Exception {
    var advisor = login(port, loginName("portal-advisor", TENANT), ADVISOR_PASSWORD);
    var version =
        PortalTestSupport.number(
            get(port, advisor, portalPath()).body(), "account", "accountVersion");
    var storedVersion =
        rows("select credential_version from identity.account where id=?", studentAccountId)
            .stream()
            .mapToLong(row -> ((Number) row.get("credential_version")).longValue())
            .findFirst()
            .orElseThrow();
    assertThat(version).isEqualTo(storedVersion);

    var requestId = UUID.randomUUID();
    var body =
        json(
            Map.of("expectedVersion", version, "password", RESET_PASSWORD, "requestId", requestId));
    var reset = post(port, advisor, accountPath() + "/reset", body);
    assertThat(reset.statusCode()).as(reset.body()).isEqualTo(200);

    assertThat(loginAttempt(port, STUDENT_LOGIN, CHANGED_PASSWORD).response().statusCode())
        .isEqualTo(401);
    var student = login(port, STUDENT_LOGIN, RESET_PASSWORD);
    assertThat(get(port, student, "/api/session/context").body())
        .contains("\"passwordChangeRequired\":true");

    // 同一请求编号重放：同一份结果；换了密码则视为请求冲突。
    var replay = post(port, advisor, accountPath() + "/reset", body);
    assertThat(replay.statusCode()).isEqualTo(200);
    assertThat(uuid(replay.body(), "bindingId")).isEqualTo(studentBindingId);
    var conflicting =
        post(
            port,
            advisor,
            accountPath() + "/reset",
            json(
                Map.of(
                    "expectedVersion",
                    version,
                    "password",
                    "Other#2026pass1",
                    "requestId",
                    requestId)));
    assertThat(conflicting.statusCode()).isEqualTo(409);
    assertThat(conflicting.body()).contains("IDEMPOTENCY_MISMATCH");

    // 旧版本号已经过期，新的请求不能把并发重置再落一次。
    var stale =
        post(
            port,
            advisor,
            accountPath() + "/reset",
            json(
                Map.of(
                    "expectedVersion",
                    version,
                    "password",
                    "Stale#2026pass1",
                    "requestId",
                    UUID.randomUUID())));
    assertThat(stale.statusCode()).isEqualTo(409);
    assertThat(stale.body()).contains("ACCOUNT_VERSION_CONFLICT");
  }

  @Test
  @Order(6)
  void unbindDisablesLoginAndKeepsHistory() throws Exception {
    var student = login(port, STUDENT_LOGIN, RESET_PASSWORD);
    var changed =
        post(
            port,
            student,
            "/api/session/password",
            json(Map.of("currentPassword", RESET_PASSWORD, "newPassword", FINAL_PASSWORD)));
    assertThat(changed.statusCode()).isEqualTo(204);
    var session = login(port, STUDENT_LOGIN, FINAL_PASSWORD);
    assertThat(get(port, session, "/api/portal/students").statusCode()).isEqualTo(200);

    var advisor = login(port, loginName("portal-advisor", TENANT), ADVISOR_PASSWORD);
    var unbound = delete(port, advisor, accountPath());
    assertThat(unbound.statusCode()).as(unbound.body()).isEqualTo(200);
    assertThat(text(unbound.body(), "status")).isEqualTo("UNBOUND");
    assertThat(text(unbound.body(), "accountActive")).isEqualTo("false");

    assertThat(get(port, session, "/api/portal/students").statusCode()).isEqualTo(401);
    assertThat(loginAttempt(port, STUDENT_LOGIN, FINAL_PASSWORD).response().statusCode())
        .isEqualTo(401);

    // 重复解绑返回同一条已解除的绑定，而不是报不存在。
    var repeated = delete(port, advisor, accountPath());
    assertThat(repeated.statusCode()).isEqualTo(200);
    assertThat(uuid(repeated.body(), "bindingId")).isEqualTo(studentBindingId);
    assertThat(
            rows(
                "select count(*) as total from archive.student_account where tenant_id=? and student_id=?",
                TENANT,
                STUDENT_A))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);

    // 解绑只停用旧账号；学员可以重新开通一个新的门户账号。
    var reopened =
        post(
            port,
            advisor,
            accountPath(),
            json(
                Map.of(
                    "login",
                    STUDENT_LOGIN + "-2",
                    "password",
                    STUDENT_PASSWORD,
                    "requestId",
                    UUID.randomUUID())));
    assertThat(reopened.statusCode()).as(reopened.body()).isEqualTo(201);
    assertThat(text(reopened.body(), "accountActive")).isEqualTo("true");
  }

  @Test
  @Order(7)
  void accountMaintenanceNeedsItsOwnAction() throws Exception {
    var viewer = login(port, loginName("portal-viewer", TENANT), VIEWER_PASSWORD);
    assertThat(get(port, viewer, portalPath()).statusCode()).isEqualTo(403);
    var response =
        post(
            port,
            viewer,
            accountPath(),
            json(
                Map.of(
                    "login",
                    "portal-denied-" + TENANT,
                    "password",
                    STUDENT_PASSWORD,
                    "requestId",
                    UUID.randomUUID())));
    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(response.body()).contains("ACCESS_DENIED");
  }
}
