package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.teraschool.server.EngineeringTest.update;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.DepositCommands;

/** 独立定金单：登记、抵扣、退款、幂等、版本与权限的端到端验证。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DepositTest {

  static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");
  static final UUID SCHOOL = UUID.fromString("22222222-2222-2222-2222-222222222222");
  static final UUID OTHER_SCHOOL = UUID.fromString("33333333-3333-3333-3333-333333333333");
  static final UUID CLERK = UUID.fromString("44444444-4444-4444-4444-444444444444");
  static final UUID READER = UUID.fromString("55555555-5555-5555-5555-555555555555");
  static final UUID CUSTOMER_A = UUID.fromString("66666666-6666-6666-6666-666666666666");
  static final UUID CUSTOMER_B = UUID.fromString("77777777-7777-7777-7777-777777777777");
  static final UUID STUDENT_A = UUID.fromString("88888888-8888-8888-8888-888888888888");
  static final UUID STUDENT_B = UUID.fromString("99999999-9999-9999-9999-999999999999");
  static final UUID ENROLLMENT_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  static final UUID ENROLLMENT_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  static final UUID ENROLLMENT_OTHER = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String CLERK_LOGIN = "deposit-clerk";
  static final String READER_LOGIN = "deposit-reader";
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

  @LocalServerPort int port;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "定金测试租户");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "定金测试学校");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL,
        "定金测试他校");
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        CLERK,
        TENANT,
        CLERK_LOGIN,
        encoder.encode(PASSWORD));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        READER,
        TENANT,
        READER_LOGIN,
        encoder.encode(PASSWORD));
    grant(CLERK, "ENROLLMENT_READ", SCHOOL);
    grant(CLERK, "ENROLLMENT_MAINTAIN", SCHOOL);
    grant(READER, "ENROLLMENT_READ", SCHOOL);
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + " normalized_phone) values (?,?,?,?,?,?,?,?)",
        CUSTOMER_A,
        TENANT,
        SCHOOL,
        CLERK,
        CLERK,
        "张三",
        "13800000001",
        "8613800000001");
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + " normalized_phone) values (?,?,?,?,?,?,?,?)",
        CUSTOMER_B,
        TENANT,
        SCHOOL,
        CLERK,
        CLERK,
        "李四",
        "13800000002",
        "8613800000002");
    seedStudent(STUDENT_A, "D-STU-A", "张三学员", SCHOOL);
    seedStudent(STUDENT_B, "D-STU-B", "李四学员", SCHOOL);
    update(
        "insert into admissions.customer_student_link(tenant_id,customer_id,student_id,school_id,"
            + " owner_id,request_id,fingerprint) values (?,?,?,?,?,?,?)",
        TENANT,
        CUSTOMER_A,
        STUDENT_A,
        SCHOOL,
        CLERK,
        UUID.randomUUID(),
        "0".repeat(64));
    seedEnrollment(ENROLLMENT_A, SCHOOL, STUDENT_A, "E-DEP-A");
    seedEnrollment(ENROLLMENT_B, SCHOOL, STUDENT_B, "E-DEP-B");
    seedEnrollment(ENROLLMENT_OTHER, OTHER_SCHOOL, STUDENT_B, "E-DEP-O");
  }

  static void seedStudent(UUID id, String number, String name, UUID school) throws Exception {
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,'FEMALE',?)",
        id,
        TENANT,
        number,
        name,
        school);
  }

  static void seedEnrollment(UUID id, UUID school, UUID student, String no) throws Exception {
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + " price_version_id,curriculum_name,product_name,price,hours,service_fee,"
            + " settlement_mode,status,enrollment_no) values (?,?,?,?,?,?,?,?,1000.00,10.00,0,0,"
            + " 'PENDING_AUDIT',?)",
        id,
        TENANT,
        school,
        student,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "测试课程",
        "测试产品",
        no);
  }

  static void grant(UUID account, String action, UUID school) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW') on conflict do nothing",
        TENANT,
        account,
        school,
        action);
  }

  @Test
  @Order(1)
  void httpCreateReplaysWithoutDuplicating() throws Exception {
    var client = login(CLERK_LOGIN);
    var token = csrf(client);
    var requestId = UUID.randomUUID();
    var first =
        post(
            client,
            "/api/enrollment/deposits",
            json()
                .writeValueAsString(
                    new DepositCommands.DepositCreate(
                        requestId, CUSTOMER_A, "500.00", "CASH", "SK-001", today(), null, "首期定金")),
            token);
    assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
    var created = json().readTree(first.body());
    assertThat(created.get("status").asText()).isEqualTo("HOLD");
    assertThat(created.get("amount").asText()).isEqualTo("500.00");
    assertThat(created.get("customerName").asText()).isEqualTo("张三");
    assertThat(created.get("version").asInt()).isZero();
    assertThat(created.get("paidAt").asText()).isEqualTo(today());
    var id = UUID.fromString(created.get("id").asText());
    var replay =
        post(
            client,
            "/api/enrollment/deposits",
            json()
                .writeValueAsString(
                    new DepositCommands.DepositCreate(
                        requestId, CUSTOMER_A, "500.00", "CASH", "SK-001", today(), null, "首期定金")),
            token);
    // 与既有多数写接口一致：幂等重放仍以 201 返回同一张定金单。
    assertThat(replay.statusCode()).isEqualTo(201);
    assertThat(json().readTree(replay.body()).get("id").asText()).isEqualTo(id.toString());
    var mismatch =
        post(
            client,
            "/api/enrollment/deposits",
            json()
                .writeValueAsString(
                    new DepositCommands.DepositCreate(
                        requestId, CUSTOMER_A, "600.00", "CASH", "SK-001", today(), null, "首期定金")),
            token);
    assertThat(mismatch.statusCode()).isEqualTo(409);
    assertThat(json().readTree(mismatch.body()).get("code").asText())
        .isEqualTo("IDEMPOTENCY_MISMATCH");
    assertThat(
            scalar(
                "select count(*) from audit.enrollment_event"
                    + " where action='DEPOSIT_CREATED' and resource_id=?",
                id))
        .isEqualTo(1L);
  }

  @Test
  @Order(2)
  void httpApplyLinksEnrollment() throws Exception {
    var client = login(CLERK_LOGIN);
    var token = csrf(client);
    var id = createDeposit(client, token, CUSTOMER_A, "800.00", today(), null);
    var mismatch =
        post(
            client,
            "/api/enrollment/deposits/" + id + "/apply",
            "{\"expectedVersion\":0,\"enrollmentId\":\"" + ENROLLMENT_B + "\"}",
            token);
    assertThat(mismatch.statusCode()).isEqualTo(409);
    assertThat(json().readTree(mismatch.body()).get("code").asText())
        .isEqualTo("DEPOSIT_ENROLLMENT_MISMATCH");
    var applied =
        post(
            client,
            "/api/enrollment/deposits/" + id + "/apply",
            "{\"expectedVersion\":0,\"enrollmentId\":\"" + ENROLLMENT_A + "\"}",
            token);
    assertThat(applied.statusCode()).isEqualTo(200);
    var view = json().readTree(applied.body());
    assertThat(view.get("status").asText()).isEqualTo("APPLIED");
    assertThat(view.get("enrollmentId").asText()).isEqualTo(ENROLLMENT_A.toString());
    assertThat(view.get("enrollmentNo").asText()).isEqualTo("E-DEP-A");
    assertThat(view.get("version").asInt()).isEqualTo(1);
    assertThat(
            scalar(
                "select count(*) from audit.enrollment_event"
                    + " where action='DEPOSIT_APPLIED' and resource_id=?",
                id))
        .isEqualTo(1L);
    var again =
        post(
            client,
            "/api/enrollment/deposits/" + id + "/apply",
            "{\"expectedVersion\":1,\"enrollmentId\":\"" + ENROLLMENT_A + "\"}",
            token);
    assertThat(again.statusCode()).isEqualTo(409);
    assertThat(json().readTree(again.body()).get("code").asText()).isEqualTo("DEPOSIT_NOT_HOLD");
  }

  @Test
  @Order(3)
  void httpRefundClosesHold() throws Exception {
    var client = login(CLERK_LOGIN);
    var token = csrf(client);
    var id = createDeposit(client, token, CUSTOMER_B, "300.00", today(), day(3));
    var refunded =
        post(
            client,
            "/api/enrollment/deposits/" + id + "/refund",
            "{\"expectedVersion\":0,\"reason\":\"客户放弃报名\"}",
            token);
    assertThat(refunded.statusCode()).isEqualTo(200);
    var view = json().readTree(refunded.body());
    assertThat(view.get("status").asText()).isEqualTo("REFUNDED");
    assertThat(view.get("version").asInt()).isEqualTo(1);
    assertThat(
            scalar(
                "select count(*) from audit.enrollment_event"
                    + " where action='DEPOSIT_REFUNDED' and resource_id=?"
                    + " and changed_fields like '%客户放弃报名%'",
                id))
        .isEqualTo(1L);
    var apply =
        post(
            client,
            "/api/enrollment/deposits/" + id + "/apply",
            "{\"expectedVersion\":1,\"enrollmentId\":\"" + ENROLLMENT_A + "\"}",
            token);
    assertThat(apply.statusCode()).isEqualTo(409);
    assertThat(json().readTree(apply.body()).get("code").asText()).isEqualTo("DEPOSIT_NOT_HOLD");
  }

  @Test
  @Order(4)
  void httpStaleVersionIsConflict() throws Exception {
    var client = login(CLERK_LOGIN);
    var token = csrf(client);
    var id = createDeposit(client, token, CUSTOMER_A, "450.00", today(), null);
    var apply =
        post(
            client,
            "/api/enrollment/deposits/" + id + "/apply",
            "{\"expectedVersion\":9,\"enrollmentId\":\"" + ENROLLMENT_A + "\"}",
            token);
    assertThat(apply.statusCode()).isEqualTo(409);
    assertThat(json().readTree(apply.body()).get("code").asText()).isEqualTo("VERSION_CONFLICT");
    var refund =
        post(
            client,
            "/api/enrollment/deposits/" + id + "/refund",
            "{\"expectedVersion\":9,\"reason\":\"退单\"}",
            token);
    assertThat(refund.statusCode()).isEqualTo(409);
    assertThat(json().readTree(refund.body()).get("code").asText()).isEqualTo("VERSION_CONFLICT");
    var list =
        json()
            .readTree(
                get(
                        client,
                        "/api/enrollment/deposits?schoolId=" + SCHOOL + "&customerId=" + CUSTOMER_A)
                    .body());
    var item = find(list, id);
    assertThat(item.get("status").asText()).isEqualTo("HOLD");
    assertThat(item.get("version").asInt()).isZero();
  }

  @Test
  @Order(5)
  void httpInvalidAmountIsBadRequest() throws Exception {
    var client = login(CLERK_LOGIN);
    var token = csrf(client);
    for (var amount : new String[] {"12.345", "0", "-5"}) {
      var response =
          post(
              client,
              "/api/enrollment/deposits",
              json()
                  .writeValueAsString(
                      new DepositCommands.DepositCreate(
                          UUID.randomUUID(),
                          CUSTOMER_A,
                          amount,
                          "CASH",
                          null,
                          today(),
                          null,
                          null)),
              token);
      assertThat(response.statusCode()).as("金额 %s", amount).isEqualTo(400);
      assertThat(json().readTree(response.body()).get("code").asText()).isEqualTo("INVALID_INPUT");
    }
    var missingPaidAt =
        post(
            client,
            "/api/enrollment/deposits",
            json()
                .writeValueAsString(
                    new DepositCommands.DepositCreate(
                        UUID.randomUUID(), CUSTOMER_A, "100.00", "CASH", null, null, null, null)),
            token);
    assertThat(missingPaidAt.statusCode()).isEqualTo(400);
  }

  @Test
  @Order(6)
  void httpReaderCannotMaintain() throws Exception {
    var client = login(READER_LOGIN);
    var token = csrf(client);
    var list = get(client, "/api/enrollment/deposits?schoolId=" + SCHOOL);
    assertThat(list.statusCode()).isEqualTo(200);
    var forbidden =
        post(
            client,
            "/api/enrollment/deposits",
            json()
                .writeValueAsString(
                    new DepositCommands.DepositCreate(
                        UUID.randomUUID(),
                        CUSTOMER_A,
                        "100.00",
                        "CASH",
                        null,
                        today(),
                        null,
                        null)),
            token);
    assertThat(forbidden.statusCode()).isEqualTo(403);
    assertThat(json().readTree(forbidden.body()).get("code").asText()).isEqualTo("ACCESS_DENIED");
  }

  @Test
  @Order(7)
  void httpExpiringBeforeFiltersAndFlagsOverdue() throws Exception {
    var client = login(CLERK_LOGIN);
    var token = csrf(client);
    var overdueId = createDeposit(client, token, CUSTOMER_A, "200.00", day(-5), day(-3));
    var futureId = createDeposit(client, token, CUSTOMER_A, "260.00", today(), day(3));
    var page =
        json()
            .readTree(
                get(
                        client,
                        "/api/enrollment/deposits?schoolId="
                            + SCHOOL
                            + "&status=HOLD&expiringBefore="
                            + today())
                    .body());
    assertThat(page.get("total").asLong()).isPositive();
    var overdue = find(page, overdueId);
    assertThat(overdue.get("overdue").asBoolean()).isTrue();
    assertThat(overdue.get("expiresAt").asText()).isEqualTo(day(-3));
    assertThat(contains(page, futureId)).isFalse();
    var all =
        json()
            .readTree(
                get(client, "/api/enrollment/deposits?schoolId=" + SCHOOL + "&status=HOLD").body());
    assertThat(find(all, futureId).get("overdue").asBoolean()).isFalse();
  }

  private UUID createDeposit(
      HttpClient client,
      String token,
      UUID customer,
      String amount,
      String paidAt,
      String expiresAt)
      throws Exception {
    var response =
        post(
            client,
            "/api/enrollment/deposits",
            json()
                .writeValueAsString(
                    new DepositCommands.DepositCreate(
                        UUID.randomUUID(),
                        customer,
                        amount,
                        "CASH",
                        null,
                        paidAt,
                        expiresAt,
                        null)),
            token);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return UUID.fromString(json().readTree(response.body()).get("id").asText());
  }

  private static JsonNode find(JsonNode page, UUID id) {
    for (var item : page.get("items")) {
      if (item.get("id").asText().equals(id.toString())) return item;
    }
    throw new AssertionError("定金单不在列表中：" + id);
  }

  private static boolean contains(JsonNode page, UUID id) {
    for (var item : page.get("items")) {
      if (item.get("id").asText().equals(id.toString())) return true;
    }
    return false;
  }

  private static long scalar(String sql, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(sql)) {
      for (var index = 0; index < args.length; index++) statement.setObject(index + 1, args[index]);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static String today() {
    return day(0);
  }

  private static String day(int offset) {
    return LocalDate.now(ZONE).plusDays(offset).toString();
  }

  private static JsonMapper json() {
    return JsonMapper.builder().build();
  }

  private HttpClient login(String username) throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var csrf = json().readTree(get(client, "/api/session/csrf").body());
    var login =
        post(
            client,
            "/api/session/login",
            "username=" + username + "&password=" + PASSWORD,
            csrf.get("token").asText());
    assertThat(login.statusCode()).isEqualTo(204);
    return client;
  }

  private String csrf(HttpClient client) throws Exception {
    return json().readTree(get(client, "/api/session/csrf").body()).get("token").asText();
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(HttpClient client, String path, String body, String token)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header(
                "Content-Type",
                path.endsWith("login") ? "application/x-www-form-urlencoded" : "application/json");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
