package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.*;
import org.teraschool.enrollment.api.EnrollmentCorrections.*;
import tools.jackson.databind.json.JsonMapper;

/** D12-01 报名更正：白名单字段、事实限制、版本冲突、幂等、权限与 HTTP 403。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EnrollmentCorrectionTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      CROSS = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String LOGIN_SUFFIX = UUID.randomUUID().toString().substring(0, 8);

  @LocalServerPort int port;
  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries queries;
  @Autowired EnrollmentCorrections corrections;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "报名更正机构");
    for (var unit : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          unit,
          TENANT,
          unit,
          "报名更正学校" + unit.toString().substring(0, 4));
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'报名更正课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'报名更正产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS, "correct-ops-" + LOGIN_SUFFIX,
                READER, "correct-reader-" + LOGIN_SUFFIX,
                CROSS, "correct-cross-" + LOGIN_SUFFIX)
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "ENROLLMENT_CORRECT",
          "TEACHING_READ",
          "TEACHING_MAINTAIN"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'ENROLLMENT_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'ENROLLMENT_CORRECT','ALLOW')",
        TENANT,
        CROSS,
        OTHER_SCHOOL);
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  UUID freshStudent() throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "C" + id.toString().replace("-", "").substring(0, 8),
        "更正学员" + id.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    return id;
  }

  EnrollmentView activeEnrollment(UUID student) {
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    return asActor(
        OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  CorrectionView correct(UUID id, CorrectEnrollment command) {
    return asActor(OPS, () -> corrections.correct(id, command));
  }

  static long auditCount(UUID resourceId, String action) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.enrollment_event where resource_id=? and action=?")) {
      s.setObject(1, resourceId);
      s.setString(2, action);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  @Test
  void correctDateAndRemarkWithoutFactsKeepsAmountAndReplays() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var requestId = UUID.randomUUID();
    var command =
        new CorrectEnrollment(
            requestId, enrollment.version(), "报名日期录错", "2026-02-12", null, null, "补录备注", null);

    var correction = correct(enrollment.id(), command);
    assertThat(correction.enrollmentId()).isEqualTo(enrollment.id());
    assertThat(correction.previousVersion()).isEqualTo(enrollment.version());
    assertThat(correction.resultingVersion()).isEqualTo(enrollment.version() + 1);
    assertThat(correction.reason()).isEqualTo("报名日期录错");
    assertThat(correction.changes()).contains("enrolledOn", "2026-02-10", "2026-02-12", "remark");

    var detail = asActor(OPS, () -> queries.detail(enrollment.id()));
    assertThat(detail.validUntil()).isNull();
    assertThat(detail.version()).isEqualTo(enrollment.version() + 1);
    // 更正只改白名单字段，金额与课时不变。
    assertThat(detail.price()).isEqualTo("1000.00");
    assertThat(detail.netAmount()).isEqualTo("1000.00");

    assertThat(auditCount(correction.id(), "ENROLLMENT_CORRECTED")).isEqualTo(1);
    var listing = asActor(OPS, () -> corrections.corrections(enrollment.id()));
    assertThat(listing).hasSize(1);

    // 同一 requestId 重放：返回原更正，不新增记录、不再推进版本。
    var replay = correct(enrollment.id(), command);
    assertThat(replay.id()).isEqualTo(correction.id());
    assertThat(asActor(OPS, () -> queries.detail(enrollment.id())).version())
        .isEqualTo(enrollment.version() + 1);
    assertThat(auditCount(correction.id(), "ENROLLMENT_CORRECTED")).isEqualTo(1);
  }

  @Test
  void factsLimitCorrectionToRemarkOnly() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    update(
        "insert into teaching.consumption(tenant_id,enrollment_id,lesson_id,hours,amount,"
            + " settlement_mode,price_snapshot,hours_snapshot) values (?,?,null,2.00,200.00,1,1000.00,10.00)",
        TENANT,
        enrollment.id());

    assertThatThrownBy(
            () ->
                correct(
                    enrollment.id(),
                    new CorrectEnrollment(
                        UUID.randomUUID(),
                        enrollment.version(),
                        "有消费改日期",
                        "2026-02-12",
                        null,
                        null,
                        null,
                        null)))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_HAS_FACTS");

    var allowed =
        correct(
            enrollment.id(),
            new CorrectEnrollment(
                UUID.randomUUID(),
                enrollment.version(),
                "有消费只补备注",
                null,
                null,
                null,
                "家长要求备注",
                null));
    assertThat(allowed.changes()).contains("remark").doesNotContain("enrolledOn");
  }

  @Test
  void courseHoursCorrectionRecalculatesTotalHours() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var correction =
        correct(
            enrollment.id(),
            new CorrectEnrollment(
                UUID.randomUUID(),
                enrollment.version(),
                "课时录少",
                null,
                null,
                null,
                null,
                List.of(new CourseHours(CURRICULUM, "12.00"))));
    assertThat(correction.changes()).contains("courseHours", "10.00", "12.00");
    var detail = asActor(OPS, () -> queries.detail(enrollment.id()));
    assertThat(detail.hours()).isEqualTo("12.00");
    assertThat(detail.netAmount()).isEqualTo("1000.00");
    assertThat(detail.courses()).hasSize(1);
    assertThat(detail.courses().get(0).hours()).isEqualTo("12.00");
  }

  @Test
  void rejectsStaleVersionUnknownCourseAndNoChange() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    assertThatThrownBy(
            () ->
                correct(
                    enrollment.id(),
                    new CorrectEnrollment(
                        UUID.randomUUID(),
                        enrollment.version() - 1,
                        "版本过期",
                        "2026-02-12",
                        null,
                        null,
                        null,
                        null)))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                correct(
                    enrollment.id(),
                    new CorrectEnrollment(
                        UUID.randomUUID(),
                        enrollment.version(),
                        "改不存在的课程",
                        null,
                        null,
                        null,
                        null,
                        List.of(new CourseHours(UUID.randomUUID(), "5.00")))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_COURSE_NOT_FOUND");
    assertThatThrownBy(
            () ->
                correct(
                    enrollment.id(),
                    new CorrectEnrollment(
                        UUID.randomUUID(),
                        enrollment.version(),
                        "日期没变",
                        "2026-02-10",
                        null,
                        null,
                        null,
                        null)))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_NO_CHANGE");
    assertThatThrownBy(
            () ->
                correct(
                    enrollment.id(),
                    new CorrectEnrollment(
                        UUID.randomUUID(),
                        enrollment.version(),
                        "课时越界",
                        null,
                        null,
                        null,
                        null,
                        List.of(new CourseHours(CURRICULUM, "2000.01")))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("课时须在 1 到 2000 之间");
  }

  @Test
  void requiresCorrectionPermissionAndSchoolScope() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var command =
        new CorrectEnrollment(
            UUID.randomUUID(), enrollment.version(), "越权更正", "2026-02-12", null, null, null, null);
    assertThatThrownBy(() -> asActor(READER, () -> corrections.correct(enrollment.id(), command)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    // 只有其他学校更正权限的账号不能改本校报名。
    assertThatThrownBy(() -> asActor(CROSS, () -> corrections.correct(enrollment.id(), command)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void httpRejectsReaderWith403() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var mapper = JsonMapper.builder().build();
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var token = mapper.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var login =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-CSRF-TOKEN", token)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "username=correct-reader-" + LOGIN_SUFFIX + "&password=" + PASSWORD))
            .build();
    assertThat(client.send(login, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(204);
    token = mapper.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body =
        mapper.writeValueAsString(
            Map.of(
                "requestId",
                UUID.randomUUID().toString(),
                "expectedVersion",
                enrollment.version(),
                "reason",
                "HTTP 越权",
                "enrolledOn",
                "2026-02-12"));
    var response =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + port
                            + "/api/enrollment/enrollments/"
                            + enrollment.id()
                            + "/corrections"))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", token)
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(403);
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
