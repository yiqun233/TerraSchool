package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.teraschool.server.EngineeringTest.update;
import static org.teraschool.server.PortalTestSupport.get;
import static org.teraschool.server.PortalTestSupport.json;
import static org.teraschool.server.PortalTestSupport.login;
import static org.teraschool.server.PortalTestSupport.loginName;
import static org.teraschool.server.PortalTestSupport.post;
import static org.teraschool.server.PortalTestSupport.rows;

import java.time.LocalDate;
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
 * 学习跟进回访（I02-01）。
 *
 * <p>回访只追加：一条记录就是一次沟通事实。到期待办取每位学员最近一条填写了下次回访日期的记录， 补一条带新计划的记录会覆盖旧计划，历史记录本身不被改写。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StudentFollowupTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      ADVISOR = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      STUDENT_OTHER = UUID.randomUUID();

  static final String ADVISOR_LOGIN = loginName("portal-followup-advisor", TENANT);
  static final String ADVISOR_PASSWORD = "Advisor#2026pass1";
  static final String READER_LOGIN = loginName("portal-followup-reader", TENANT);
  static final String READER_PASSWORD = "Reader#2026pass1";

  @LocalServerPort int port;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "回访机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?),"
            + "(?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "回访学校",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL,
        "外校");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?),(?,?,?,?)",
        ADVISOR,
        TENANT,
        ADVISOR_LOGIN,
        encoder.encode(ADVISOR_PASSWORD),
        READER,
        TENANT,
        READER_LOGIN,
        encoder.encode(READER_PASSWORD));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'STUDENT_READ','ALLOW'),(?,?,?,'STUDENT_FOLLOWUP_READ','ALLOW'),"
            + " (?,?,?,'STUDENT_FOLLOWUP_MAINTAIN','ALLOW'),(?,?,?,'STUDENT_READ','ALLOW'),"
            + " (?,?,?,'STUDENT_FOLLOWUP_READ','ALLOW')",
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
        READER,
        SCHOOL,
        TENANT,
        READER,
        SCHOOL);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,school_id,sex)"
            + " values (?,?,?,?,?,'UNKNOWN'),(?,?,?,?,?,'UNKNOWN'),(?,?,?,?,?,'UNKNOWN')",
        STUDENT_A,
        TENANT,
        "PF-0001",
        "回访学员甲",
        SCHOOL,
        STUDENT_B,
        TENANT,
        "PF-0003",
        "回访学员乙",
        SCHOOL,
        STUDENT_OTHER,
        TENANT,
        "PF-0002",
        "外校学员",
        OTHER_SCHOOL);
  }

  @Test
  @Order(1)
  void registersFollowupAndKeepsTimeline() throws Exception {
    var advisor = login(port, ADVISOR_LOGIN, ADVISOR_PASSWORD);
    var today = LocalDate.now();
    var created =
        post(
            port,
            advisor,
            "/api/archive/students/" + STUDENT_A + "/followups",
            json(
                Map.of(
                    "kind",
                    "PHONE",
                    "summary",
                    "家长反馈作业完成情况良好",
                    "followedOn",
                    today.minusDays(3).toString(),
                    "nextFollowUpOn",
                    today.minusDays(1).toString(),
                    "requestId",
                    UUID.randomUUID())));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    assertThat(created.body()).contains("家长反馈作业完成情况良好");
    assertThat(created.body()).contains("PHONE");

    var timeline = get(port, advisor, "/api/archive/students/" + STUDENT_A + "/followups");
    assertThat(timeline.statusCode()).isEqualTo(200);
    assertThat(timeline.body()).contains("家长反馈作业完成情况良好");
    assertThat(
            rows(
                "select count(*) as total from audit.student_event where tenant_id=? and action='STUDENT_FOLLOWUP_CREATED'",
                TENANT))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
  }

  @Test
  @Order(2)
  void sameRequestIdDoesNotWriteTwice() throws Exception {
    var advisor = login(port, ADVISOR_LOGIN, ADVISOR_PASSWORD);
    var requestId = UUID.randomUUID();
    var body =
        json(
            Map.of(
                "kind",
                "VISIT",
                "summary",
                "上门家访一次",
                "followedOn",
                LocalDate.now().minusDays(2).toString(),
                "nextFollowUpOn",
                LocalDate.now().plusDays(10).toString(),
                "requestId",
                requestId));
    var path = "/api/archive/students/" + STUDENT_A + "/followups";
    var first = post(port, advisor, path, body);
    assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
    var replayed = post(port, advisor, path, body);
    assertThat(replayed.statusCode()).as(replayed.body()).isEqualTo(201);
    assertThat(PortalTestSupport.uuid(replayed.body(), "id"))
        .isEqualTo(PortalTestSupport.uuid(first.body(), "id"));
    assertThat(
            rows(
                "select count(*) as total from archive.student_followup where tenant_id=? and request_id=?",
                TENANT,
                requestId))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);

    var conflicting =
        json(
            Map.of(
                "kind",
                "VISIT",
                "summary",
                "换了内容的同一次请求",
                "followedOn",
                LocalDate.now().minusDays(2).toString(),
                "requestId",
                requestId));
    var rejected = post(port, advisor, path, conflicting);
    assertThat(rejected.statusCode()).isEqualTo(409);
    assertThat(rejected.body()).contains("IDEMPOTENCY_MISMATCH");
  }

  @Test
  @Order(3)
  void rejectsInvalidKindAndBackwardsPlan() throws Exception {
    var advisor = login(port, ADVISOR_LOGIN, ADVISOR_PASSWORD);
    var path = "/api/archive/students/" + STUDENT_A + "/followups";
    var badKind =
        post(
            port,
            advisor,
            path,
            json(Map.of("kind", "SMS", "summary", "短信回访", "requestId", UUID.randomUUID())));
    assertThat(badKind.statusCode()).isEqualTo(400);
    assertThat(badKind.body()).contains("INVALID_INPUT");

    var today = LocalDate.now();
    var backwards =
        post(
            port,
            advisor,
            path,
            json(
                Map.of(
                    "kind",
                    "ONLINE",
                    "summary",
                    "线上沟通",
                    "followedOn",
                    today.toString(),
                    "nextFollowUpOn",
                    today.minusDays(1).toString(),
                    "requestId",
                    UUID.randomUUID())));
    assertThat(backwards.statusCode()).isEqualTo(400);
    assertThat(backwards.body()).contains("INVALID_INPUT");
  }

  @Test
  @Order(4)
  void dueFollowupsUseLatestPlanPerStudent() throws Exception {
    var advisor = login(port, ADVISOR_LOGIN, ADVISOR_PASSWORD);
    var today = LocalDate.now();
    // 学员乙此前没有计划：先登记一条已到期（昨天就该回访）的，到期待办里就能看到他。
    var overdue =
        post(
            port,
            advisor,
            "/api/archive/students/" + STUDENT_B + "/followups",
            json(
                Map.of(
                    "kind",
                    "PHONE",
                    "summary",
                    "约好回访但一直拖到现在",
                    "followedOn",
                    today.minusDays(5).toString(),
                    "nextFollowUpOn",
                    today.minusDays(1).toString(),
                    "requestId",
                    UUID.randomUUID())));
    assertThat(overdue.statusCode()).as(overdue.body()).isEqualTo(201);
    var dueNow = get(port, advisor, "/api/archive/students/followups/due");
    assertThat(dueNow.statusCode()).as(dueNow.body()).isEqualTo(200);
    assertThat(dueNow.body()).contains("回访学员乙").contains("PF-0003");
    // 学员甲最近一次约定的是二十天后再回访，不因为更早的逾期计划出现在到期待办里。
    assertThat(dueNow.body()).doesNotContain("PF-0001");

    var fresh =
        post(
            port,
            advisor,
            "/api/archive/students/" + STUDENT_B + "/followups",
            json(
                Map.of(
                    "kind",
                    "PHONE",
                    "summary",
                    "改约到下周再联系",
                    "followedOn",
                    today.toString(),
                    "nextFollowUpOn",
                    today.plusDays(30).toString(),
                    "requestId",
                    UUID.randomUUID())));
    assertThat(fresh.statusCode()).as(fresh.body()).isEqualTo(201);
    var dueAfter = get(port, advisor, "/api/archive/students/followups/due");
    assertThat(dueAfter.body()).doesNotContain("PF-0003");

    // 只看到期日：until 收窄到今天之前，未来的计划不会出现。
    var empty =
        get(port, advisor, "/api/archive/students/followups/due?until=" + today.minusDays(10));
    assertThat(empty.body()).isEqualTo("[]");
  }

  @Test
  @Order(5)
  void followupsNeedTheirOwnActionsAndSchoolScope() throws Exception {
    var reader = login(port, READER_LOGIN, READER_PASSWORD);
    var read = get(port, reader, "/api/archive/students/" + STUDENT_A + "/followups");
    assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
    var write =
        post(
            port,
            reader,
            "/api/archive/students/" + STUDENT_A + "/followups",
            json(Map.of("kind", "PHONE", "summary", "只读账号尝试登记", "requestId", UUID.randomUUID())));
    assertThat(write.statusCode()).isEqualTo(403);
    assertThat(write.body()).contains("ACCESS_DENIED");

    var advisor = login(port, ADVISOR_LOGIN, ADVISOR_PASSWORD);
    var otherSchool = get(port, advisor, "/api/archive/students/" + STUDENT_OTHER + "/followups");
    assertThat(otherSchool.statusCode()).isEqualTo(403);
    var otherDue =
        get(port, advisor, "/api/archive/students/followups/due?schoolId=" + OTHER_SCHOOL);
    assertThat(otherDue.statusCode()).isEqualTo(403);
  }

  @Test
  @Order(6)
  void followupsAreIsolatedAcrossStudents() throws Exception {
    var advisor = login(port, ADVISOR_LOGIN, ADVISOR_PASSWORD);
    var today = LocalDate.now();
    var created =
        post(
            port,
            advisor,
            "/api/archive/students/" + STUDENT_B + "/followups",
            json(
                Map.of(
                    "kind",
                    "VISIT",
                    "summary",
                    "学员乙专属家访",
                    "followedOn",
                    today.toString(),
                    "requestId",
                    UUID.randomUUID())));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);

    var studentA = get(port, advisor, "/api/archive/students/" + STUDENT_A + "/followups");
    assertThat(studentA.statusCode()).isEqualTo(200);
    assertThat(studentA.body()).contains(STUDENT_A.toString()).doesNotContain("学员乙专属家访");
    var studentB = get(port, advisor, "/api/archive/students/" + STUDENT_B + "/followups");
    assertThat(studentB.body()).contains("学员乙专属家访").doesNotContain("家长反馈作业完成情况良好");
    assertThat(
            rows(
                "select count(*) as total from archive.student_followup"
                    + " where tenant_id=? and student_id=? and summary=?",
                TENANT,
                STUDENT_B,
                "学员乙专属家访"))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
  }
}
