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
 * 家长/学员课表与站内消息（G10-01、I13-01）。
 *
 * <p>可见范围完全由绑定关系推导：学员只看本人，家长只看未解除监护关系的学员；课表里的 studentId 只能收窄， 不能扩大范围。站内消息按收件账号隔离。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PortalTimetableTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      ADVISOR = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CLASS_A = UUID.randomUUID(),
      CLASS_B = UUID.randomUUID(),
      ENROLLMENT_A = UUID.randomUUID(),
      ENROLLMENT_B = UUID.randomUUID(),
      LESSON_A = UUID.randomUUID(),
      LESSON_DRAFT = UUID.randomUUID(),
      LESSON_B = UUID.randomUUID(),
      ACCOUNT_A = UUID.randomUUID(),
      ACCOUNT_B = UUID.randomUUID(),
      ACCOUNT_GUARDIAN = UUID.randomUUID(),
      GUARDIAN = UUID.randomUUID(),
      GUARDIAN_BINDING = UUID.randomUUID(),
      NOTIFICATION_A = UUID.randomUUID(),
      NOTIFICATION_B = UUID.randomUUID();

  static final String ADVISOR_PASSWORD = "Advisor#2026pass1";
  static final String STUDENT_A_LOGIN = loginName("portal-lesson-a", TENANT);
  static final String STUDENT_A_PASSWORD = "Lesson#2026pass1";
  static final String GUARDIAN_LOGIN = loginName("portal-guardian", TENANT);
  static final String GUARDIAN_PASSWORD = "Guardian#2026pass";

  @LocalServerPort int port;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    var today = LocalDate.now();
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "门户课表机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "门户课表学校");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        ADVISOR,
        TENANT,
        loginName("portal-lesson-advisor", TENANT),
        encoder.encode(ADVISOR_PASSWORD));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'STUDENT_READ','ALLOW'),(?,?,?,'STUDENT_MAINTAIN','ALLOW'),"
            + " (?,?,?,'STUDENT_ACCOUNT_MAINTAIN','ALLOW')",
        TENANT,
        ADVISOR,
        SCHOOL,
        TENANT,
        ADVISOR,
        SCHOOL,
        TENANT,
        ADVISOR,
        SCHOOL);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,school_id,sex)"
            + " values (?,?,?,?,?,'UNKNOWN'),(?,?,?,?,?,'UNKNOWN')",
        STUDENT_A,
        TENANT,
        "PT-0001",
        "课表学员甲",
        SCHOOL,
        STUDENT_B,
        TENANT,
        "PT-0002",
        "课表学员乙",
        SCHOOL);

    // 门户账号直接落库：账号开通链路由 StudentAccountTest 覆盖，这里只验证读侧可见范围。
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,account_kind,password_change_required)"
            + " values (?,?,?,?,'STUDENT',false),(?,?,?,?,'STUDENT',false),(?,?,?,?,'GUARDIAN',false)",
        ACCOUNT_A,
        TENANT,
        STUDENT_A_LOGIN,
        encoder.encode(STUDENT_A_PASSWORD),
        ACCOUNT_B,
        TENANT,
        loginName("portal-lesson-b", TENANT),
        encoder.encode("LessonB#2026pass"),
        ACCOUNT_GUARDIAN,
        TENANT,
        GUARDIAN_LOGIN,
        encoder.encode(GUARDIAN_PASSWORD));
    update(
        "insert into archive.student_account(id,tenant_id,student_id,account_id,login,bound_by,request_id,fingerprint)"
            + " values (?,?,?,?,?,?,?,'seed'),(?,?,?,?,?,?,?,'seed')",
        UUID.randomUUID(),
        TENANT,
        STUDENT_A,
        ACCOUNT_A,
        STUDENT_A_LOGIN,
        ADVISOR,
        UUID.randomUUID(),
        UUID.randomUUID(),
        TENANT,
        STUDENT_B,
        ACCOUNT_B,
        loginName("portal-lesson-b", TENANT),
        ADVISOR,
        UUID.randomUUID());
    update(
        "insert into archive.guardian(id,tenant_id,school_id,name,relation,phone,account_id,login,request_id,fingerprint)"
            + " values (?,?,?,'家长乙','MOTHER','13800000001',?,?,?,'seed')",
        GUARDIAN,
        TENANT,
        SCHOOL,
        ACCOUNT_GUARDIAN,
        GUARDIAN_LOGIN,
        UUID.randomUUID());
    update(
        "insert into archive.guardian_student(id,tenant_id,guardian_id,student_id,is_primary,bound_by,request_id,fingerprint)"
            + " values (?,?,?,?,true,?,?,'seed')",
        GUARDIAN_BINDING,
        TENANT,
        GUARDIAN,
        STUDENT_B,
        ADVISOR,
        UUID.randomUUID());

    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        CURRICULUM,
        TENANT,
        SCHOOL,
        "门户课表课程");
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?),(?,?,?,?,?)",
        CLASS_A,
        TENANT,
        SCHOOL,
        CURRICULUM,
        "甲班",
        CLASS_B,
        TENANT,
        SCHOOL,
        CURRICULUM,
        "乙班");
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + " curriculum_name,product_name,price,hours,service_fee,settlement_mode,status)"
            + " values (?,?,?,?,?,?,?,?,100,10,0,0,'ACTIVE'),(?,?,?,?,?,?,?,?,100,10,0,0,'ACTIVE')",
        ENROLLMENT_A,
        TENANT,
        SCHOOL,
        STUDENT_A,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "门户课表课程",
        "门户课表产品",
        ENROLLMENT_B,
        TENANT,
        SCHOOL,
        STUDENT_B,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "门户课表课程",
        "门户课表产品");
    update(
        "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on) values (?,?,?,?),(?,?,?,?)",
        TENANT,
        ENROLLMENT_A,
        CLASS_A,
        today,
        TENANT,
        ENROLLMENT_B,
        CLASS_B,
        today);
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,"
            + " teacher_name,room_name,topic,hours,status)"
            + " values (?,?,?,?,?,time '09:00',time '10:00','张老师','A101','甲班第一课',1,'PUBLISHED'),"
            + " (?,?,?,?,?,time '09:00',time '10:00','张老师','A101','甲班草稿课',1,'DRAFT'),"
            + " (?,?,?,?,?,time '14:00',time '15:00','李老师','B201','乙班专属课',1,'CONFIRMED')",
        LESSON_A,
        TENANT,
        CLASS_A,
        CURRICULUM,
        today.plusDays(1),
        LESSON_DRAFT,
        TENANT,
        CLASS_A,
        CURRICULUM,
        today.plusDays(2),
        LESSON_B,
        TENANT,
        CLASS_B,
        CURRICULUM,
        today.plusDays(3));

    update(
        "insert into teaching.notification(id,tenant_id,school_id,kind,title,body,recipient_account_id)"
            + " values (?,?,?,'LESSON_RESCHEDULED','甲同学调课','周四课次改到周五',?),"
            + " (?,?,?,'LESSON_RESCHEDULED','乙同学调课','周五课次改到周六',?)",
        NOTIFICATION_A,
        TENANT,
        SCHOOL,
        ACCOUNT_A,
        NOTIFICATION_B,
        TENANT,
        SCHOOL,
        ACCOUNT_B);
  }

  @Test
  @Order(1)
  void studentSeesOnlyOwnPublishedLessons() throws Exception {
    var student = login(port, STUDENT_A_LOGIN, STUDENT_A_PASSWORD);
    var students = get(port, student, "/api/portal/students");
    assertThat(students.statusCode()).isEqualTo(200);
    assertThat(students.body()).contains(STUDENT_A.toString());
    assertThat(students.body()).doesNotContain(STUDENT_B.toString());

    var timetable = get(port, student, "/api/portal/timetable");
    assertThat(timetable.statusCode()).isEqualTo(200);
    assertThat(timetable.body()).contains("甲班第一课");
    assertThat(timetable.body()).doesNotContain("甲班草稿课");
    assertThat(timetable.body()).doesNotContain("乙班专属课");
    assertThat(timetable.body()).contains(STUDENT_A.toString());
    assertThat(timetable.body()).contains("张老师").contains("A101");
  }

  @Test
  @Order(1)
  void onlyStudentCanAccessAndSubmitOwnWork() throws Exception {
    var student = login(port, STUDENT_A_LOGIN, STUDENT_A_PASSWORD);
    var guardian = login(port, GUARDIAN_LOGIN, GUARDIAN_PASSWORD);
    var id = UUID.randomUUID();
    update(
        "insert into teaching.homework(id,tenant_id,class_id,lesson_id,title,requirement,status,created_by,request_id) values (?,?,?,?,'甲作业','验算','PUBLISHED',?,?)",
        id,
        TENANT,
        CLASS_A,
        LESSON_A,
        ADVISOR,
        UUID.randomUUID());
    var path = "/api/portal/material?lessonId=" + LESSON_A + "&enrollmentId=" + ENROLLMENT_A;
    assertThat(get(port, student, path).body()).contains("甲作业");
    assertThat(get(port, guardian, path).statusCode()).isEqualTo(403);
    assertThat(
            get(port, student, path.replace(LESSON_A.toString(), LESSON_DRAFT.toString()))
                .statusCode())
        .isEqualTo(403);
    var submit = "/api/portal/homework/" + id;
    var payload =
        String.format(
            "{\"requestId\":\"%s\",\"enrollmentId\":\"%s\",\"content\":\"验算完成\"}",
            UUID.randomUUID(), ENROLLMENT_A);
    assertThat(post(port, guardian, submit, payload).statusCode()).isEqualTo(403);
    assertThat(
            post(
                    port,
                    student,
                    submit,
                    payload.replace(ENROLLMENT_A.toString(), ENROLLMENT_B.toString()))
                .statusCode())
        .isEqualTo(403);
    assertThat(post(port, student, submit, payload).statusCode()).isEqualTo(204);
    assertThat(get(port, student, path).body()).contains("验算完成");
  }

  @Test
  @Order(2)
  void timetableRangeIsValidated() throws Exception {
    var student = login(port, STUDENT_A_LOGIN, STUDENT_A_PASSWORD);
    var today = LocalDate.now();
    var inverted =
        get(port, student, "/api/portal/timetable?from=" + today + "&to=" + today.minusDays(1));
    assertThat(inverted.statusCode()).isEqualTo(400);
    assertThat(inverted.body()).contains("INVALID_INPUT");

    var tooWide =
        get(port, student, "/api/portal/timetable?from=" + today + "&to=" + today.plusDays(200));
    assertThat(tooWide.statusCode()).isEqualTo(400);
    assertThat(tooWide.body()).contains("INVALID_INPUT");
  }

  @Test
  @Order(3)
  void studentCannotWidenScopeThroughStudentId() throws Exception {
    var student = login(port, STUDENT_A_LOGIN, STUDENT_A_PASSWORD);
    var response = get(port, student, "/api/portal/timetable?studentId=" + STUDENT_B);
    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(response.body()).contains("ACCESS_DENIED");
  }

  @Test
  @Order(4)
  void guardianSeesOnlyBoundStudent() throws Exception {
    var guardian = login(port, GUARDIAN_LOGIN, GUARDIAN_PASSWORD);
    var students = get(port, guardian, "/api/portal/students");
    assertThat(students.statusCode()).isEqualTo(200);
    assertThat(students.body()).contains(STUDENT_B.toString());
    assertThat(students.body()).doesNotContain(STUDENT_A.toString());

    var timetable = get(port, guardian, "/api/portal/timetable?studentId=" + STUDENT_B);
    assertThat(timetable.statusCode()).isEqualTo(200);
    assertThat(timetable.body()).contains("乙班专属课");
    assertThat(timetable.body()).doesNotContain("甲班第一课");
  }

  @Test
  @Order(5)
  void unbindingGuardianRemovesPortalAccess() throws Exception {
    var advisor = login(port, loginName("portal-lesson-advisor", TENANT), ADVISOR_PASSWORD);
    var requestId = UUID.randomUUID();
    var path = "/api/archive/bindings/" + GUARDIAN_BINDING + "/unbind";
    var unbound = post(port, advisor, path, json(Map.of("requestId", requestId)));
    assertThat(unbound.statusCode()).as(unbound.body()).isEqualTo(204);
    // 同一请求编号重放仍然成功，且不再改写任何行。
    assertThat(post(port, advisor, path, json(Map.of("requestId", requestId))).statusCode())
        .isEqualTo(204);
    assertThat(
            rows(
                "select count(*) as total from archive.guardian_student where tenant_id=? and id=? and unbound_at is not null",
                TENANT,
                GUARDIAN_BINDING))
        .extracting(row -> ((Number) row.get("total")).longValue())
        .containsExactly(1L);

    var guardian = login(port, GUARDIAN_LOGIN, GUARDIAN_PASSWORD);
    assertThat(get(port, guardian, "/api/portal/students").body()).isEqualTo("[]");
    assertThat(get(port, guardian, "/api/portal/timetable").body()).isEqualTo("[]");
  }

  @Test
  @Order(6)
  void notificationsAreScopedToRecipientAccount() throws Exception {
    var student = login(port, STUDENT_A_LOGIN, STUDENT_A_PASSWORD);
    var unread = get(port, student, "/api/portal/notifications?unreadOnly=true");
    assertThat(unread.statusCode()).isEqualTo(200);
    assertThat(unread.body()).contains("甲同学调课").doesNotContain("乙同学调课");

    var read = post(port, student, "/api/portal/notifications/" + NOTIFICATION_A + "/read", "");
    assertThat(read.statusCode()).as(read.body()).isEqualTo(204);
    assertThat(get(port, student, "/api/portal/notifications?unreadOnly=true").body())
        .isEqualTo("[]");
    assertThat(get(port, student, "/api/portal/notifications").body()).contains("甲同学调课");

    var other = post(port, student, "/api/portal/notifications/" + NOTIFICATION_B + "/read", "");
    assertThat(other.statusCode()).isEqualTo(403);
  }

  @Test
  @Order(7)
  void employeeAccountHasNoPortalStudents() throws Exception {
    var advisor = login(port, loginName("portal-lesson-advisor", TENANT), ADVISOR_PASSWORD);
    assertThat(get(port, advisor, "/api/portal/students").body()).isEqualTo("[]");
    assertThat(get(port, advisor, "/api/portal/timetable").body()).isEqualTo("[]");
  }
}
