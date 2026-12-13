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
import java.util.HashMap;
import java.util.List;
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
 * 考试组织与成绩（I06-01）：发布考试、逐人录分、名单约束、成绩发布与统计。
 *
 * <p>未发布考试不能录分；成绩发布后只有 EXAM_READ 的教师也能查分。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ServiceExamTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      MAINTAINER = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      STUDENT_C = UUID.randomUUID();

  static final String MAINTAINER_LOGIN = loginName("service-exam-maintainer", TENANT);
  static final String MAINTAINER_PASSWORD = "Maintainer#2026pass1";
  static final String TEACHER_LOGIN = loginName("service-exam-teacher", TENANT);
  static final String TEACHER_PASSWORD = "Teacher#2026pass1";
  static final String OUTSIDER_LOGIN = loginName("service-exam-outsider", TENANT);
  static final String OUTSIDER_PASSWORD = "Outsider#2026pass1";

  static UUID examId;
  static long examVersion;
  static UUID studentAVersionRequest;

  @LocalServerPort int port;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "考试机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?),"
            + "(?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "考试学校",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL,
        "外校");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?),(?,?,?,?),(?,?,?,?)",
        MAINTAINER,
        TENANT,
        MAINTAINER_LOGIN,
        encoder.encode(MAINTAINER_PASSWORD),
        TEACHER,
        TENANT,
        TEACHER_LOGIN,
        encoder.encode(TEACHER_PASSWORD),
        OUTSIDER,
        TENANT,
        OUTSIDER_LOGIN,
        encoder.encode(OUTSIDER_PASSWORD));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'EXAM_READ','ALLOW'),(?,?,?,'EXAM_MAINTAIN','ALLOW'),"
            + " (?,?,?,'EXAM_RESULT_PUBLISH','ALLOW'),(?,?,?,'EXAM_READ','ALLOW'),"
            + " (?,?,?,'STUDENT_READ','ALLOW'),(?,?,?,'STUDENT_READ','ALLOW')",
        TENANT,
        MAINTAINER,
        SCHOOL,
        TENANT,
        MAINTAINER,
        SCHOOL,
        TENANT,
        MAINTAINER,
        SCHOOL,
        TENANT,
        TEACHER,
        SCHOOL,
        TENANT,
        MAINTAINER,
        SCHOOL,
        TENANT,
        TEACHER,
        SCHOOL);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,school_id,sex)"
            + " values (?,?,?,?,?,'UNKNOWN'),(?,?,?,?,?,'UNKNOWN'),(?,?,?,?,?,'UNKNOWN')",
        STUDENT_A,
        TENANT,
        "EX-0001",
        "考生甲",
        SCHOOL,
        STUDENT_B,
        TENANT,
        "EX-0002",
        "考生乙",
        SCHOOL,
        STUDENT_C,
        TENANT,
        "EX-0003",
        "名单外考生",
        SCHOOL);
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

  static Map<String, Object> exam(String name, List<UUID> studentIds) {
    var body = new HashMap<String, Object>();
    body.put("requestId", UUID.randomUUID());
    body.put("schoolId", SCHOOL);
    body.put("name", name);
    body.put("subject", "数学");
    body.put("fullScore", 100);
    body.put("passScore", 60);
    body.put("examAt", "2026-12-15T14:00");
    body.put("classIds", List.of());
    body.put("studentIds", studentIds);
    return body;
  }

  static Map<String, Object> result(UUID studentId, String status, Object score, long version) {
    var body = new HashMap<String, Object>();
    body.put("requestId", UUID.randomUUID());
    body.put("studentId", studentId);
    body.put("status", status);
    body.put("score", score);
    body.put("comment", "考试评语");
    body.put("expectedVersion", version);
    return body;
  }

  @Test
  @Order(1)
  void createsDraftExamAndPublishesIt() throws Exception {
    var maintainer = login(port, MAINTAINER_LOGIN, MAINTAINER_PASSWORD);
    var created =
        post(
            port,
            maintainer,
            "/api/service-records/exams",
            json(exam("第一学期期末数学考试", List.of(STUDENT_A, STUDENT_B))));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    assertThat(created.body()).contains("DRAFT").contains("第一学期期末数学考试");
    examId = uuid(created.body(), "id");
    var draftVersion = PortalTestSupport.number(created.body(), "version");
    var detail = get(port, maintainer, "/api/service-records/exams/" + examId);
    assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
    assertThat(detail.body()).contains("考生甲").contains("考生乙").contains("PENDING");
    assertThat(detail.body()).doesNotContain("名单外考生");
    var published =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + examId + "/publish",
            json(Map.of("expectedVersion", draftVersion)));
    assertThat(published.statusCode()).as(published.body()).isEqualTo(200);
    assertThat(published.body()).contains("PUBLISHED");
    examVersion = PortalTestSupport.number(published.body(), "version");
    assertThat(get(port, maintainer, "/api/service-records/exams?status=PUBLISHED").body())
        .contains("第一学期期末数学考试");
  }

  @Test
  @Order(2)
  void recordsScoresIdempotentlyAndComputesStats() throws Exception {
    var maintainer = login(port, MAINTAINER_LOGIN, MAINTAINER_PASSWORD);
    var detail = get(port, maintainer, "/api/service-records/exams/" + examId);
    assertThat(detail.body()).contains("考生甲");
    var first = result(STUDENT_A, "RECORDED", 88.5, 1);
    studentAVersionRequest = (UUID) first.get("requestId");
    var recorded =
        post(port, maintainer, "/api/service-records/exams/" + examId + "/results", json(first));
    assertThat(recorded.statusCode()).as(recorded.body()).isEqualTo(200);
    assertThat(recorded.body()).contains("RECORDED").contains("88.5");
    var replay =
        post(port, maintainer, "/api/service-records/exams/" + examId + "/results", json(first));
    assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
    assertThat(replay.body()).contains("88.5");
    assertThat(
            rows(
                "select count(*) as total from servicerecords.exam_result_request where tenant_id=? and request_id=?",
                TENANT,
                studentAVersionRequest))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
    var absent =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + examId + "/results",
            json(result(STUDENT_B, "ABSENT", null, 1)));
    assertThat(absent.statusCode()).as(absent.body()).isEqualTo(200);
    assertThat(absent.body()).contains("ABSENT");
    var stats = get(port, maintainer, "/api/service-records/exams/" + examId + "/stats");
    assertThat(stats.statusCode()).as(stats.body()).isEqualTo(200);
    assertThat(stats.body())
        .contains("\"participants\":2")
        .contains("\"recorded\":1")
        .contains("\"absent\":1")
        .contains("\"pending\":0")
        .contains("\"averageScore\":88.50")
        .contains("\"highestScore\":88.50")
        .contains("\"lowestScore\":88.50")
        .contains("\"passRate\":100.00");
    var published =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + examId + "/results/publish",
            json(Map.of("expectedVersion", examVersion)));
    assertThat(published.statusCode()).as(published.body()).isEqualTo(200);
    assertThat(published.body()).contains("resultsPublishedAt");
    var publishVersion = PortalTestSupport.number(published.body(), "version");
    var again =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + examId + "/results/publish",
            json(Map.of("expectedVersion", publishVersion)));
    assertThat(again.statusCode()).isEqualTo(409);
    assertThat(again.body()).contains("EXAM_RESULTS_ALREADY_PUBLISHED");
    var afterPublish =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + examId + "/results",
            json(result(STUDENT_A, "RECORDED", 90, 1)));
    assertThat(afterPublish.statusCode()).isEqualTo(409);
    assertThat(afterPublish.body()).contains("EXAM_RESULTS_PUBLISHED");
  }

  @Test
  @Order(3)
  void rejectsResultBeforePublishAndStudentsOutsideRoster() throws Exception {
    var maintainer = login(port, MAINTAINER_LOGIN, MAINTAINER_PASSWORD);
    var created =
        post(
            port,
            maintainer,
            "/api/service-records/exams",
            json(exam("未发布考试", List.of(STUDENT_A))));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    var draftId = uuid(created.body(), "id");
    var draftVersion = PortalTestSupport.number(created.body(), "version");
    var early =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + draftId + "/results",
            json(result(STUDENT_A, "RECORDED", 70, 0)));
    assertThat(early.statusCode()).isEqualTo(409);
    assertThat(early.body()).contains("EXAM_NOT_PUBLISHED");
    var published =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + draftId + "/publish",
            json(Map.of("expectedVersion", draftVersion)));
    assertThat(published.statusCode()).as(published.body()).isEqualTo(200);
    var outsider =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + draftId + "/results",
            json(result(STUDENT_C, "RECORDED", 70, 0)));
    assertThat(outsider.statusCode()).isEqualTo(409);
    assertThat(outsider.body()).contains("EXAM_PARTICIPANT_REQUIRED");
    var overscore =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + draftId + "/results",
            json(result(STUDENT_A, "RECORDED", 101, 0)));
    assertThat(overscore.statusCode()).isEqualTo(400);
    assertThat(overscore.body()).contains("INVALID_INPUT");
    var badStatus =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + draftId + "/results",
            json(result(STUDENT_A, "PENDING", null, 0)));
    assertThat(badStatus.statusCode()).isEqualTo(400);
    var stale =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + draftId + "/results",
            json(result(STUDENT_A, "RECORDED", 70, 99)));
    assertThat(stale.statusCode()).isEqualTo(409);
    assertThat(stale.body()).contains("VERSION_CONFLICT");
  }

  @Test
  @Order(4)
  void teacherSeesScoresOnlyAfterResultsPublished() throws Exception {
    var teacher = login(port, TEACHER_LOGIN, TEACHER_PASSWORD);
    var maintainer = login(port, MAINTAINER_LOGIN, MAINTAINER_PASSWORD);
    var draft =
        post(
            port,
            maintainer,
            "/api/service-records/exams",
            json(exam("成绩发布前不可见考试", List.of(STUDENT_A))));
    var draftId = uuid(draft.body(), "id");
    var draftVersion = PortalTestSupport.number(draft.body(), "version");
    var published =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + draftId + "/publish",
            json(Map.of("expectedVersion", draftVersion)));
    var draftExamVersion = PortalTestSupport.number(published.body(), "version");
    assertThat(
            post(
                    port,
                    maintainer,
                    "/api/service-records/exams/" + draftId + "/results",
                    json(result(STUDENT_A, "RECORDED", 88.5, 1)))
                .statusCode())
        .isEqualTo(200);
    var hiddenStats = get(port, teacher, "/api/service-records/exams/" + draftId + "/stats");
    assertThat(hiddenStats.statusCode()).as(hiddenStats.body()).isEqualTo(409);
    assertThat(hiddenStats.body()).contains("EXAM_RESULTS_NOT_PUBLISHED");
    var hiddenDetail = get(port, teacher, "/api/service-records/exams/" + draftId);
    assertThat(hiddenDetail.body()).doesNotContain("88.5");
    var resultsPublished =
        post(
            port,
            maintainer,
            "/api/service-records/exams/" + draftId + "/results/publish",
            json(Map.of("expectedVersion", draftExamVersion)));
    assertThat(resultsPublished.statusCode()).as(resultsPublished.body()).isEqualTo(200);
    var detail = get(port, teacher, "/api/service-records/exams/" + draftId);
    assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
    assertThat(detail.body()).contains("88.5").contains("RECORDED").contains("考生甲");
    var stats = get(port, teacher, "/api/service-records/exams/" + draftId + "/stats");
    assertThat(stats.statusCode()).as(stats.body()).isEqualTo(200);
    assertThat(stats.body()).contains("\"participants\":1").contains("\"passRate\":100.00");
  }

  @Test
  @Order(5)
  void enforcesMaintenancePermissionsAndInputRules() throws Exception {
    var teacher = login(port, TEACHER_LOGIN, TEACHER_PASSWORD);
    var deniedRecord =
        post(
            port,
            teacher,
            "/api/service-records/exams/" + examId + "/results",
            json(result(STUDENT_A, "RECORDED", 90, 1)));
    assertThat(deniedRecord.statusCode()).isEqualTo(403);
    assertThat(deniedRecord.body()).contains("ACCESS_DENIED");
    var deniedPublish =
        post(
            port,
            teacher,
            "/api/service-records/exams/" + examId + "/publish",
            json(Map.of("expectedVersion", examVersion)));
    assertThat(deniedPublish.statusCode()).isEqualTo(403);
    var outsider = login(port, OUTSIDER_LOGIN, OUTSIDER_PASSWORD);
    assertThat(get(port, outsider, "/api/service-records/exams").statusCode()).isEqualTo(403);
    var maintainer = login(port, MAINTAINER_LOGIN, MAINTAINER_PASSWORD);
    var update = new HashMap<String, Object>();
    update.put("expectedVersion", examVersion);
    update.put("name", "改名");
    update.put("subject", "数学");
    update.put("fullScore", 100);
    update.put("passScore", 60);
    update.put("examAt", "2026-12-15T14:00");
    update.put("classIds", List.of());
    update.put("studentIds", List.of(STUDENT_A));
    var editedPublished =
        put(port, maintainer, "/api/service-records/exams/" + examId, json(update));
    assertThat(editedPublished.statusCode()).isEqualTo(409);
    assertThat(editedPublished.body()).contains("EXAM_NOT_EDITABLE");
    var passTooHigh = exam("及格线越界", List.of(STUDENT_A));
    passTooHigh.put("passScore", 120);
    assertThat(post(port, maintainer, "/api/service-records/exams", json(passTooHigh)).statusCode())
        .isEqualTo(400);
    var noRoster = exam("没有名单", List.of());
    assertThat(post(port, maintainer, "/api/service-records/exams", json(noRoster)).statusCode())
        .isEqualTo(400);
    var crossSchool = exam("外校考试", List.of(STUDENT_A));
    crossSchool.put("schoolId", OTHER_SCHOOL);
    assertThat(post(port, maintainer, "/api/service-records/exams", json(crossSchool)).statusCode())
        .isEqualTo(403);
  }
}
