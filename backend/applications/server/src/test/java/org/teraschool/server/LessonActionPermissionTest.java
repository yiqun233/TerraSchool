package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentVersion;
import org.teraschool.teaching.api.AddClassMember;
import org.teraschool.teaching.api.AttendanceInput;
import org.teraschool.teaching.api.ClassView;
import org.teraschool.teaching.api.ConfirmAttendance;
import org.teraschool.teaching.api.CreateClass;
import org.teraschool.teaching.api.CreateLesson;
import org.teraschool.teaching.api.LessonVersion;
import org.teraschool.teaching.api.LessonView;
import org.teraschool.teaching.api.SaveAttendance;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingQueries;

/** 业务动作与教务维护权限解耦：财务只持课次关闭、学习顾问只持考勤登记时， 关课与录考勤不能因为课次带教室而额外要求 TEACHING_MAINTAIN。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LessonActionPermissionTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      ROOM = UUID.randomUUID(),
      OPERATOR = UUID.randomUUID(),
      FINANCE = UUID.randomUUID(),
      ADVISOR = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired TeachingCommands commands;
  @Autowired TeachingQueries queries;
  @Autowired EnrollmentCommands enrollments;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "课次动作权限机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,code)"
            + " values (?,?,?,'SCHOOL',?,'LAP')",
        SCHOOL,
        TENANT,
        SCHOOL,
        "课次动作权限学校");
    update(
        "insert into organization.room(id,tenant_id,school_id,name,capacity)"
            + " values (?,?,?,'A101',20)",
        ROOM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'课次动作课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'课次动作产品',1)",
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
    for (var account : new UUID[] {OPERATOR, FINANCE, ADVISOR})
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          account.toString(),
          encoder.encode(PASSWORD));
    // 教务维护账号负责建班建课，课次绑定实体教室。
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD"
        }) grant(OPERATOR, action);
    // 财务只持业务动作：没有 TEACHING_MAINTAIN，也要能关课。
    grant(FINANCE, "ENROLLMENT_READ");
    grant(FINANCE, "LESSON_CLOSE");
    // 学习顾问只持考勤动作：没有 TEACHING_MAINTAIN，也要能录考勤。
    grant(ADVISOR, "TEACHING_READ");
    grant(ADVISOR, "ATTENDANCE_RECORD");
  }

  static void grant(UUID account, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        SCHOOL,
        action);
  }

  static long adminLong(String text, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(text)) {
      for (var index = 0; index < args.length; index++) s.setObject(index + 1, args[index]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, java.util.List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  UUID enrolled(String name) throws Exception {
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "L" + student.toString().replace("-", "").substring(0, 6),
        name + student.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    var created =
        asActor(
            OPERATOR,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    return asActor(
            OPERATOR,
            () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())))
        .id();
  }

  ClassView classWith(String name, UUID... enrollmentIds) {
    var klass =
        asActor(
            OPERATOR,
            () ->
                commands.createClass(new CreateClass(UUID.randomUUID(), SCHOOL, CURRICULUM, name)));
    EngineeringTest.activateTestClass(klass.id());
    for (var enrollmentId : enrollmentIds)
      asActor(OPERATOR, () -> commands.addMember(klass.id(), new AddClassMember(enrollmentId)));
    return klass;
  }

  /** 绑定实体教室的课次：关课/录考勤不应再按教室的校区范围复核权限。 */
  LessonView lessonInRoom(UUID classId, String day, String hours) {
    var draft =
        asActor(
            OPERATOR,
            () ->
                commands.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classId,
                        day,
                        "09:00",
                        "10:00",
                        null,
                        null,
                        "实体教室课",
                        hours,
                        null,
                        ROOM)));
    return asActor(
        OPERATOR, () -> commands.publishLesson(draft.id(), new LessonVersion(draft.version())));
  }

  /** 只有自由文本教室名的课次：同一道教室校验的另一条分支。 */
  LessonView lessonWithRoomName(UUID classId, String day, String hours) {
    var draft =
        asActor(
            OPERATOR,
            () ->
                commands.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classId,
                        day,
                        "11:00",
                        "12:00",
                        null,
                        null,
                        "B202 自习室",
                        hours)));
    return asActor(
        OPERATOR, () -> commands.publishLesson(draft.id(), new LessonVersion(draft.version())));
  }

  @Test
  void financeClosesLessonWithRoomWithoutTeachingMaintain() throws Exception {
    assertThat(
            adminLong(
                "select count(*) from identity.account_permission"
                    + " where account_id=? and action='TEACHING_MAINTAIN'",
                FINANCE))
        .isZero();
    var enrollment = enrolled("财务关课学员");
    var klass = classWith("财务关课班", enrollment);
    var lesson = lessonInRoom(klass.id(), "2026-03-02", "1.00");
    var confirmed =
        asActor(
            OPERATOR,
            () ->
                commands.confirmAttendance(
                    lesson.id(),
                    new ConfirmAttendance(
                        lesson.version(), List.of(new AttendanceInput(enrollment, "PRESENT")))));
    var closed =
        asActor(
            FINANCE,
            () -> commands.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));
    assertThat(closed.status()).isEqualTo("CLOSED");
    var reconciliation = asActor(OPERATOR, () -> queries.reconciliation(enrollment));
    assertThat(reconciliation.consumedHours()).isEqualTo("1.00");
    assertThat(reconciliation.consumedAmount()).isEqualTo("100.00");
  }

  @Test
  void financeClosesLessonWithRoomNameWithoutTeachingMaintain() throws Exception {
    var enrollment = enrolled("自由教室学员");
    var klass = classWith("自由教室班", enrollment);
    var lesson = lessonWithRoomName(klass.id(), "2026-03-03", "1.00");
    var confirmed =
        asActor(
            OPERATOR,
            () ->
                commands.confirmAttendance(
                    lesson.id(),
                    new ConfirmAttendance(
                        lesson.version(), List.of(new AttendanceInput(enrollment, "PRESENT")))));
    var closed =
        asActor(
            FINANCE,
            () -> commands.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));
    assertThat(closed.status()).isEqualTo("CLOSED");
  }

  @Test
  void advisorSavesAttendanceWithoutTeachingMaintain() throws Exception {
    var enrollment = enrolled("顾问暂存学员");
    var klass = classWith("顾问暂存班", enrollment);
    var lesson = lessonInRoom(klass.id(), "2026-03-05", "1.00");
    asActor(
        ADVISOR,
        () ->
            commands.saveAttendance(
                lesson.id(),
                new SaveAttendance(
                    UUID.randomUUID(), List.of(new AttendanceInput(enrollment, "PRESENT")))));
    assertThat(asActor(ADVISOR, () -> queries.attendance(lesson.id())))
        .singleElement()
        .satisfies(row -> assertThat(row.status()).isEqualTo("PRESENT"));
  }

  /** 暂存是业务动作，确认仍属教务：顾问不能替教务确认考勤。 */
  @Test
  void advisorCannotConfirmAttendanceWithoutTeachingMaintain() throws Exception {
    var enrollment = enrolled("顾问确认拦截学员");
    var klass = classWith("顾问确认拦截班", enrollment);
    var lesson = lessonInRoom(klass.id(), "2026-03-04", "1.00");
    var records = List.of(new AttendanceInput(enrollment, "PRESENT"));
    assertThatThrownBy(
            () ->
                asActor(
                    ADVISOR,
                    () ->
                        commands.confirmAttendance(
                            lesson.id(), new ConfirmAttendance(lesson.version(), records))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    asActor(
        OPERATOR,
        () ->
            commands.confirmAttendance(
                lesson.id(), new ConfirmAttendance(lesson.version(), records)));
    assertThat(asActor(ADVISOR, () -> queries.attendance(lesson.id())))
        .singleElement()
        .satisfies(row -> assertThat(row.status()).isEqualTo("PRESENT"));
  }
}
