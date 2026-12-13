package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.teraschool.server.EngineeringTest.update;
import static org.teraschool.server.PortalTestSupport.csrf;
import static org.teraschool.server.PortalTestSupport.get;
import static org.teraschool.server.PortalTestSupport.json;
import static org.teraschool.server.PortalTestSupport.login;
import static org.teraschool.server.PortalTestSupport.loginName;
import static org.teraschool.server.PortalTestSupport.post;
import static org.teraschool.server.PortalTestSupport.rows;
import static org.teraschool.server.PortalTestSupport.uuid;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.servicerecords.api.RenewalReminderOperations;

/**
 * 续费意愿登记（I08-01）：意愿维护、一键转招生回访、到期前站内提醒。
 *
 * <p>转回访复用 admissions 的跟进能力，学员无关联客户时明确拒绝。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ServiceRenewalTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      WRITER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      CUSTOMER = UUID.randomUUID();

  static final String WRITER_LOGIN = loginName("service-renewal-writer", TENANT);
  static final String WRITER_PASSWORD = "Writer#2026pass1";
  static final String READER_LOGIN = loginName("service-renewal-reader", TENANT);
  static final String READER_PASSWORD = "Reader#2026pass1";
  static final String OUTSIDER_LOGIN = loginName("service-renewal-outsider", TENANT);
  static final String OUTSIDER_PASSWORD = "Outsider#2026pass1";

  static UUID intentId;
  static UUID handoffRequestId;

  @LocalServerPort int port;

  @Autowired RenewalReminderOperations reminders;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "续费机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?),"
            + "(?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "续费学校",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL,
        "外校");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?),(?,?,?,?),(?,?,?,?)",
        WRITER,
        TENANT,
        WRITER_LOGIN,
        encoder.encode(WRITER_PASSWORD),
        READER,
        TENANT,
        READER_LOGIN,
        encoder.encode(READER_PASSWORD),
        OUTSIDER,
        TENANT,
        OUTSIDER_LOGIN,
        encoder.encode(OUTSIDER_PASSWORD));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'RENEWAL_INTENT_READ','ALLOW'),(?,?,?,'RENEWAL_INTENT_WRITE','ALLOW'),"
            + " (?,?,?,'STUDENT_READ','ALLOW'),(?,?,?,'CUSTOMER_READ','ALLOW'),"
            + " (?,?,?,'RENEWAL_INTENT_READ','ALLOW'),(?,?,?,'STUDENT_READ','ALLOW')",
        TENANT,
        WRITER,
        SCHOOL,
        TENANT,
        WRITER,
        SCHOOL,
        TENANT,
        WRITER,
        SCHOOL,
        TENANT,
        WRITER,
        SCHOOL,
        TENANT,
        READER,
        SCHOOL,
        TENANT,
        READER,
        SCHOOL);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,school_id,sex,owner_id)"
            + " values (?,?,?,?,?,'UNKNOWN',?),(?,?,?,?,?,'UNKNOWN',null)",
        STUDENT_A,
        TENANT,
        "RN-0001",
        "续费学员甲",
        SCHOOL,
        WRITER,
        STUDENT_B,
        TENANT,
        "RN-0002",
        "续费学员乙",
        SCHOOL);
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,normalized_phone)"
            + " values (?,?,?,?,?,?,?,?)",
        CUSTOMER,
        TENANT,
        SCHOOL,
        WRITER,
        WRITER,
        "续费学员甲家长",
        "13900000001",
        "13900000001");
    update(
        "insert into admissions.customer_student_link(tenant_id,customer_id,student_id,school_id,owner_id,request_id,fingerprint,created_at)"
            + " values (?,?,?,?,?,?,?,?)",
        TENANT,
        CUSTOMER,
        STUDENT_A,
        SCHOOL,
        WRITER,
        UUID.randomUUID(),
        "0".repeat(64),
        OffsetDateTime.now());
  }

  static HttpResponse<String> put(int port, HttpClient client, String path, String body)
      throws Exception {
    var token = csrf(port, client);
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header(token.headerName(), token.token())
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static Map<String, Object> intent(UUID studentId, String level, String course, String expected) {
    var body = new HashMap<String, Object>();
    body.put("requestId", UUID.randomUUID());
    body.put("schoolId", SCHOOL);
    body.put("studentId", studentId);
    body.put("level", level);
    body.put("intendedCourse", course);
    body.put("expectedRenewalOn", expected);
    body.put("note", "家长希望续报下一阶段");
    return body;
  }

  @Test
  @Order(1)
  void createsUpdatesAndListsIntentIdempotently() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var body = intent(STUDENT_A, "STRONG", "进阶数学", "2026-12-22");
    var created = post(port, writer, "/api/service-records/renewals", json(body));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    assertThat(created.body()).contains("OPEN").contains("STRONG").contains("进阶数学");
    intentId = uuid(created.body(), "id");
    var replay = post(port, writer, "/api/service-records/renewals", json(body));
    assertThat(replay.statusCode()).as(replay.body()).isEqualTo(201);
    assertThat(uuid(replay.body(), "id")).isEqualTo(intentId);
    var mismatch = intent(STUDENT_A, "STRONG", "换了一门课", "2026-12-22");
    mismatch.put("requestId", body.get("requestId"));
    var rejected = post(port, writer, "/api/service-records/renewals", json(mismatch));
    assertThat(rejected.statusCode()).isEqualTo(409);
    assertThat(rejected.body()).contains("IDEMPOTENCY_MISMATCH");
    var version = PortalTestSupport.number(created.body(), "version");
    var updated =
        put(
            port,
            writer,
            "/api/service-records/renewals/" + intentId,
            json(
                Map.of(
                    "expectedVersion",
                    version,
                    "level",
                    "MEDIUM",
                    "intendedCourse",
                    "进阶数学（调整）",
                    "expectedRenewalOn",
                    "2026-12-25",
                    "note",
                    "家长再考虑一周")));
    assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
    assertThat(updated.body()).contains("MEDIUM").contains("进阶数学（调整）");
    var stale =
        put(
            port,
            writer,
            "/api/service-records/renewals/" + intentId,
            json(
                Map.of(
                    "expectedVersion",
                    version,
                    "level",
                    "WEAK",
                    "intendedCourse",
                    "旧版本",
                    "expectedRenewalOn",
                    "2026-12-25",
                    "note",
                    "旧")));
    assertThat(stale.statusCode()).isEqualTo(409);
    assertThat(stale.body()).contains("VERSION_CONFLICT");
    var listed =
        get(port, writer, "/api/service-records/renewals?studentId=" + STUDENT_A + "&status=OPEN");
    assertThat(listed.statusCode()).as(listed.body()).isEqualTo(200);
    assertThat(listed.body()).contains("进阶数学（调整）");
  }

  @Test
  @Order(2)
  void handsOffToAdmissionsFollowupOnce() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var current = get(port, writer, "/api/service-records/renewals/" + intentId);
    var version = PortalTestSupport.number(current.body(), "version");
    handoffRequestId = UUID.randomUUID();
    var body = new HashMap<String, Object>();
    body.put("requestId", handoffRequestId);
    body.put("expectedVersion", version);
    body.put("content", "已电话沟通，家长计划本月内续报。");
    body.put("occurredOn", "2026-12-13");
    body.put("contactOutcome", "CONTACTED");
    body.put("durationSeconds", 60);
    var handed =
        post(port, writer, "/api/service-records/renewals/" + intentId + "/handoff", json(body));
    assertThat(handed.statusCode()).as(handed.body()).isEqualTo(200);
    assertThat(handed.body()).contains("CONVERTED").contains("handoffFollowupId");
    var followupId = uuid(handed.body(), "handoffFollowupId");
    assertThat(followupId).isNotNull();
    assertThat(
            rows(
                "select count(*) as total from admissions.customer_followup where tenant_id=? and customer_id=? and content=? and contact_outcome='CONTACTED' and duration_seconds=60",
                TENANT,
                CUSTOMER,
                "已电话沟通，家长计划本月内续报。"))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
    var replay =
        post(port, writer, "/api/service-records/renewals/" + intentId + "/handoff", json(body));
    assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
    assertThat(uuid(replay.body(), "handoffFollowupId")).isEqualTo(followupId);
    assertThat(
            rows(
                "select count(*) as total from admissions.customer_followup_request where tenant_id=? and request_id=?",
                TENANT,
                handoffRequestId))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
    var again = new HashMap<>(body);
    again.put("requestId", UUID.randomUUID());
    var rejected =
        post(port, writer, "/api/service-records/renewals/" + intentId + "/handoff", json(again));
    assertThat(rejected.statusCode()).isEqualTo(409);
    assertThat(rejected.body()).contains("RENEWAL_ALREADY_CONVERTED");
    var edited =
        put(
            port,
            writer,
            "/api/service-records/renewals/" + intentId,
            json(
                Map.of(
                    "expectedVersion",
                    PortalTestSupport.number(handed.body(), "version"),
                    "level",
                    "WEAK",
                    "intendedCourse",
                    "已转回访后修改",
                    "expectedRenewalOn",
                    "2026-12-25",
                    "note",
                    "不应成功")));
    assertThat(edited.statusCode()).isEqualTo(409);
    assertThat(edited.body()).contains("RENEWAL_INTENT_NOT_EDITABLE");
  }

  @Test
  @Order(3)
  void handoffRequiresCustomerLink() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var created =
        post(
            port,
            writer,
            "/api/service-records/renewals",
            json(intent(STUDENT_B, "WEAK", "基础英语", "2026-12-22")));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    var id = uuid(created.body(), "id");
    var handed =
        post(
            port,
            writer,
            "/api/service-records/renewals/" + id + "/handoff",
            json(
                Map.of(
                    "requestId",
                    UUID.randomUUID(),
                    "expectedVersion",
                    PortalTestSupport.number(created.body(), "version"),
                    "content",
                    "无客户关联的跟进",
                    "contactOutcome",
                    "NOTE_ONLY")));
    assertThat(handed.statusCode()).isEqualTo(409);
    assertThat(handed.body()).contains("CUSTOMER_LINK_MISSING");
  }

  @Test
  @Order(4)
  void rejectsInvalidInputAndMissingPermissions() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var badLevel = intent(STUDENT_A, "HOT", "进阶数学", "2026-12-22");
    assertThat(post(port, writer, "/api/service-records/renewals", json(badLevel)).statusCode())
        .isEqualTo(400);
    var badDate = intent(STUDENT_A, "STRONG", "进阶数学", "");
    assertThat(post(port, writer, "/api/service-records/renewals", json(badDate)).statusCode())
        .isEqualTo(400);
    var crossSchool = intent(STUDENT_A, "STRONG", "进阶数学", "2026-12-22");
    crossSchool.put("schoolId", OTHER_SCHOOL);
    assertThat(post(port, writer, "/api/service-records/renewals", json(crossSchool)).statusCode())
        .isEqualTo(403);
    var reader = login(port, READER_LOGIN, READER_PASSWORD);
    assertThat(get(port, reader, "/api/service-records/renewals").statusCode()).isEqualTo(200);
    var deniedCreate =
        post(
            port,
            reader,
            "/api/service-records/renewals",
            json(intent(STUDENT_A, "STRONG", "只读创建", "2026-12-22")));
    assertThat(deniedCreate.statusCode()).isEqualTo(403);
    assertThat(deniedCreate.body()).contains("ACCESS_DENIED");
    var deniedHandoff =
        post(
            port,
            reader,
            "/api/service-records/renewals/" + intentId + "/handoff",
            json(
                Map.of(
                    "requestId",
                    UUID.randomUUID(),
                    "expectedVersion",
                    1,
                    "content",
                    "只读转回访",
                    "contactOutcome",
                    "NOTE_ONLY")));
    assertThat(deniedHandoff.statusCode()).isEqualTo(403);
    var outsider = login(port, OUTSIDER_LOGIN, OUTSIDER_PASSWORD);
    assertThat(get(port, outsider, "/api/service-records/renewals").statusCode()).isEqualTo(403);
  }

  @Test
  @Order(5)
  void dispatchDueSendsInSchoolReminderOnce() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var created =
        post(
            port,
            writer,
            "/api/service-records/renewals",
            json(intent(STUDENT_A, "STRONG", "到期提醒课程", "2026-12-22")));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    var id = uuid(created.body(), "id");
    var first = reminders.dispatchDue(TENANT, LocalDate.of(2026, 12, 20));
    assertThat(first).isGreaterThanOrEqualTo(1);
    assertThat(
            rows(
                "select count(*) as total from teaching.notification where tenant_id=? and kind='RENEWAL_INTENT_DUE_REMINDER' and ref_id=? and recipient_account_id=?",
                TENANT,
                id,
                WRITER))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
    assertThat(rows("select reminded_at from servicerecords.renewal_intent where id=?", id))
        .allSatisfy(row -> assertThat(row.get("reminded_at")).isNotNull());
    assertThat(
            rows(
                "select count(*) as total from audit.student_event where tenant_id=? and resource_id=? and action='RENEWAL_INTENT_REMINDED'",
                TENANT,
                id))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
    assertThat(reminders.dispatchDue(TENANT, LocalDate.of(2026, 12, 20))).isZero();
  }
}
