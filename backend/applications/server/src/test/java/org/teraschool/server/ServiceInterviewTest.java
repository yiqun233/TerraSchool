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
 * 学员访谈登记（I04-01）：草稿可改、提交后只留修订痕迹，主管按团队范围查阅。
 *
 * <p>访谈对象二选一（班级/专属学员）；提交后的改动写入 interview_revision，不覆盖原记录。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ServiceInterviewTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      WRITER = UUID.randomUUID(),
      REVIEWER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CLASS = UUID.randomUUID();

  static final String WRITER_LOGIN = loginName("service-interview-writer", TENANT);
  static final String WRITER_PASSWORD = "Writer#2026pass1";
  static final String REVIEWER_LOGIN = loginName("service-interview-reviewer", TENANT);
  static final String REVIEWER_PASSWORD = "Reviewer#2026pass1";
  static final String READER_LOGIN = loginName("service-interview-reader", TENANT);
  static final String READER_PASSWORD = "Reader#2026pass1";

  @LocalServerPort int port;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "访谈机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?),"
            + "(?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "访谈学校",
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
        REVIEWER,
        TENANT,
        REVIEWER_LOGIN,
        encoder.encode(REVIEWER_PASSWORD),
        READER,
        TENANT,
        READER_LOGIN,
        encoder.encode(READER_PASSWORD));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'SERVICE_INTERVIEW_READ','ALLOW'),(?,?,?,'SERVICE_INTERVIEW_WRITE','ALLOW'),"
            + " (?,?,?,'SERVICE_INTERVIEW_READ','ALLOW'),(?,?,?,'SERVICE_INTERVIEW_REVIEW','ALLOW'),"
            + " (?,?,?,'SERVICE_INTERVIEW_READ','ALLOW'),(?,?,?,'STUDENT_READ','ALLOW'),"
            + " (?,?,?,'STUDENT_READ','ALLOW'),(?,?,?,'STUDENT_READ','ALLOW')",
        TENANT,
        WRITER,
        SCHOOL,
        TENANT,
        WRITER,
        SCHOOL,
        TENANT,
        REVIEWER,
        SCHOOL,
        TENANT,
        REVIEWER,
        SCHOOL,
        TENANT,
        READER,
        SCHOOL,
        TENANT,
        WRITER,
        SCHOOL,
        TENANT,
        REVIEWER,
        SCHOOL,
        TENANT,
        READER,
        SCHOOL);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,school_id,sex)"
            + " values (?,?,?,?,?,'UNKNOWN'),(?,?,?,?,?,'UNKNOWN')",
        STUDENT_A,
        TENANT,
        "IV-0001",
        "访谈学员甲",
        SCHOOL,
        STUDENT_B,
        TENANT,
        "IV-0002",
        "访谈学员乙",
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'访谈课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        CLASS,
        TENANT,
        SCHOOL,
        CURRICULUM,
        "访谈班级");
    EngineeringTest.activateTestClass(CLASS);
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

  static Map<String, Object> draft(Map<String, Object> overrides) {
    var body = new HashMap<String, Object>();
    body.put("requestId", UUID.randomUUID());
    body.put("schoolId", SCHOOL);
    body.put("studentId", STUDENT_A);
    body.put("method", "PHONE");
    body.put("topic", "期中学习情况沟通");
    body.put("content", "家长反馈孩子最近作业完成得比较主动，希望加一次课。");
    body.put("nextFollowUpAt", "2026-12-20T10:00");
    body.putAll(overrides);
    return body;
  }

  @Test
  @Order(1)
  void createsDraftSubmitsAndRevisesWithTrace() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var created = post(port, writer, "/api/service-records/interviews", json(draft(Map.of())));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    assertThat(created.body()).contains("DRAFT").contains("访谈学员甲");
    var id = uuid(created.body(), "id");
    var version = PortalTestSupport.number(created.body(), "version");

    var submitted =
        post(
            port,
            writer,
            "/api/service-records/interviews/" + id + "/submit",
            json(Map.of("expectedVersion", version)));
    assertThat(submitted.statusCode()).as(submitted.body()).isEqualTo(200);
    assertThat(submitted.body()).contains("SUBMITTED");
    var submittedVersion = PortalTestSupport.number(submitted.body(), "version");

    var reviewer = login(port, REVIEWER_LOGIN, REVIEWER_PASSWORD);
    var revised =
        post(
            port,
            reviewer,
            "/api/service-records/interviews/" + id + "/revise",
            json(
                Map.of(
                    "expectedVersion",
                    submittedVersion,
                    "topic",
                    "期中学习情况沟通（修订）",
                    "content",
                    "补充：家长确认周末到校试听进阶课。",
                    "nextFollowUpAt",
                    "2026-12-22T15:30")));
    assertThat(revised.statusCode()).as(revised.body()).isEqualTo(200);
    assertThat(revised.body()).contains("（修订）").contains("试听进阶课");

    var history = get(port, reviewer, "/api/service-records/interviews/" + id + "/revisions");
    assertThat(history.statusCode()).as(history.body()).isEqualTo(200);
    assertThat(history.body()).contains("期中学习情况沟通").contains("（修订）").contains("家长确认周末到校试听进阶课");
    assertThat(
            rows(
                "select count(*) as total from audit.student_event where tenant_id=? and resource_id=? and action='INTERVIEW_REVISED'",
                TENANT,
                id))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
  }

  @Test
  @Order(2)
  void sameRequestIdReplaysAndRejectsChangedContent() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var requestId = UUID.randomUUID();
    var body = draft(Map.of("requestId", requestId, "studentId", STUDENT_B, "topic", "回访约谈"));
    var first = post(port, writer, "/api/service-records/interviews", json(body));
    assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
    var replay = post(port, writer, "/api/service-records/interviews", json(body));
    assertThat(replay.statusCode()).as(replay.body()).isEqualTo(201);
    assertThat(uuid(replay.body(), "id")).isEqualTo(uuid(first.body(), "id"));
    assertThat(
            rows(
                "select count(*) as total from servicerecords.interview where tenant_id=? and request_id=?",
                TENANT,
                requestId))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);
    var conflicting =
        draft(Map.of("requestId", requestId, "studentId", STUDENT_B, "topic", "换了主题"));
    var rejected = post(port, writer, "/api/service-records/interviews", json(conflicting));
    assertThat(rejected.statusCode()).isEqualTo(409);
    assertThat(rejected.body()).contains("IDEMPOTENCY_MISMATCH");
  }

  @Test
  @Order(3)
  void rejectsInvalidTargetAndInput() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var both = draft(Map.of("classId", CLASS));
    var rejectedBoth = post(port, writer, "/api/service-records/interviews", json(both));
    assertThat(rejectedBoth.statusCode()).isEqualTo(400);
    assertThat(rejectedBoth.body()).contains("INVALID_INPUT");
    var neither = draft(Map.of("studentId", ""));
    var rejectedNeither = post(port, writer, "/api/service-records/interviews", json(neither));
    assertThat(rejectedNeither.statusCode()).isEqualTo(400);
    var badMethod = draft(Map.of("method", "SMS"));
    assertThat(post(port, writer, "/api/service-records/interviews", json(badMethod)).statusCode())
        .isEqualTo(400);
    var blankTopic = draft(Map.of("topic", " "));
    assertThat(post(port, writer, "/api/service-records/interviews", json(blankTopic)).statusCode())
        .isEqualTo(400);
  }

  @Test
  @Order(4)
  void classTargetedInterviewUsesClassName() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var body = draft(Map.of("studentId", "", "classId", CLASS, "topic", "班级整体访谈"));
    var created = post(port, writer, "/api/service-records/interviews", json(body));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    assertThat(created.body()).contains("CLASS").contains("访谈班级");
    var listed = get(port, writer, "/api/service-records/interviews?classId=" + CLASS);
    assertThat(listed.statusCode()).as(listed.body()).isEqualTo(200);
    assertThat(listed.body()).contains("班级整体访谈").contains("访谈班级");
  }

  @Test
  @Order(5)
  void enforcesStateMachineAndVersion() throws Exception {
    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var reviewer = login(port, REVIEWER_LOGIN, REVIEWER_PASSWORD);
    var created =
        post(
            port, writer, "/api/service-records/interviews", json(draft(Map.of("topic", "状态机访谈"))));
    var id = uuid(created.body(), "id");
    var version = PortalTestSupport.number(created.body(), "version");
    var revisedDraft =
        post(
            port,
            reviewer,
            "/api/service-records/interviews/" + id + "/revise",
            json(Map.of("expectedVersion", version, "topic", "未提交就修订", "content", "x")));
    assertThat(revisedDraft.statusCode()).isEqualTo(409);
    assertThat(revisedDraft.body()).contains("INTERVIEW_NOT_SUBMITTED");
    var submitted =
        post(
            port,
            writer,
            "/api/service-records/interviews/" + id + "/submit",
            json(Map.of("expectedVersion", version)));
    assertThat(submitted.statusCode()).as(submitted.body()).isEqualTo(200);
    var submittedVersion = PortalTestSupport.number(submitted.body(), "version");
    var updated =
        put(
            port,
            writer,
            "/api/service-records/interviews/" + id,
            json(
                Map.of(
                    "expectedVersion",
                    submittedVersion,
                    "studentId",
                    STUDENT_A,
                    "method",
                    "WECHAT",
                    "topic",
                    "提交后直接改",
                    "content",
                    "不应成功")));
    assertThat(updated.statusCode()).isEqualTo(409);
    assertThat(updated.body()).contains("INTERVIEW_NOT_EDITABLE");
    var secondSubmit =
        post(
            port,
            writer,
            "/api/service-records/interviews/" + id + "/submit",
            json(Map.of("expectedVersion", submittedVersion)));
    assertThat(secondSubmit.statusCode()).isEqualTo(409);
    assertThat(secondSubmit.body()).contains("INTERVIEW_ALREADY_SUBMITTED");
    var staleUpdate =
        put(
            port,
            writer,
            "/api/service-records/interviews/" + id,
            json(
                Map.of(
                    "expectedVersion",
                    version,
                    "studentId",
                    STUDENT_A,
                    "method",
                    "PHONE",
                    "topic",
                    "旧版本",
                    "content",
                    "旧版本内容")));
    assertThat(staleUpdate.statusCode()).isEqualTo(409);
  }

  @Test
  @Order(6)
  void reviewAndWriteNeedTheirOwnActions() throws Exception {
    var reader = login(port, READER_LOGIN, READER_PASSWORD);
    assertThat(get(port, reader, "/api/service-records/interviews").statusCode()).isEqualTo(200);
    var deniedWrite =
        post(port, reader, "/api/service-records/interviews", json(draft(Map.of("topic", "只读尝试"))));
    assertThat(deniedWrite.statusCode()).isEqualTo(403);
    assertThat(deniedWrite.body()).contains("ACCESS_DENIED");

    var writer = login(port, WRITER_LOGIN, WRITER_PASSWORD);
    var created =
        post(port, writer, "/api/service-records/interviews", json(draft(Map.of("topic", "待提交"))));
    var id = uuid(created.body(), "id");
    var submitted =
        post(
            port,
            writer,
            "/api/service-records/interviews/" + id + "/submit",
            json(Map.of("expectedVersion", PortalTestSupport.number(created.body(), "version"))));
    assertThat(submitted.statusCode()).as(submitted.body()).isEqualTo(200);
    var deniedRevise =
        post(
            port,
            writer,
            "/api/service-records/interviews/" + id + "/revise",
            json(
                Map.of(
                    "expectedVersion",
                    PortalTestSupport.number(submitted.body(), "version"),
                    "topic",
                    "无审核权限修订",
                    "content",
                    "尝试")));
    assertThat(deniedRevise.statusCode()).isEqualTo(403);
    assertThat(deniedRevise.body()).contains("ACCESS_DENIED");

    var otherSchool =
        post(
            port,
            writer,
            "/api/service-records/interviews",
            json(draft(Map.of("schoolId", OTHER_SCHOOL, "topic", "外校访谈"))));
    assertThat(otherSchool.statusCode()).isEqualTo(403);
  }
}
