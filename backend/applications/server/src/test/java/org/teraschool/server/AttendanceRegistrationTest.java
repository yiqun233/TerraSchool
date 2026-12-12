package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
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
import org.teraschool.teaching.api.BatchAttendancePreview;
import org.teraschool.teaching.api.BatchLessonIds;
import org.teraschool.teaching.api.ClassView;
import org.teraschool.teaching.api.ConfirmAttendance;
import org.teraschool.teaching.api.CreateClass;
import org.teraschool.teaching.api.CreateLesson;
import org.teraschool.teaching.api.LessonVersion;
import org.teraschool.teaching.api.LessonView;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingQueries;

/** 管理员登记考勤（G01-01）：考勤来源与代签操作人、迟到照常计费、设备来源预留但拒写，以及批量全勤先预览后确认。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AttendanceRegistrationTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPERATOR = UUID.randomUUID();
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
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "考勤登记机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,code)"
            + " values (?,?,?,'SCHOOL',?,'ATT')",
        SCHOOL,
        TENANT,
        SCHOOL,
        "考勤登记学校");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'考勤课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'考勤产品',1)",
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
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        OPERATOR,
        TENANT,
        OPERATOR.toString(),
        encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD",
          "LESSON_CLOSE"
        }) grant(action);
  }

  static void grant(String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        OPERATOR,
        SCHOOL,
        action);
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

  static String adminString(String text, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(text)) {
      bind(s, args);
      try (var r = s.executeQuery()) {
        return r.next() ? r.getString(1) : null;
      }
    }
  }

  static long adminLong(String text, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(text)) {
      bind(s, args);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  static void bind(PreparedStatement statement, Object[] args) throws Exception {
    for (var index = 0; index < args.length; index++) statement.setObject(index + 1, args[index]);
  }

  /** 每个用例独立学员与报名，避免报名编号互相干扰。 */
  UUID enrolled(String name) throws Exception {
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "A" + student.toString().replace("-", "").substring(0, 6),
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
    for (var enrollmentId : enrollmentIds) {
      asActor(OPERATOR, () -> commands.addMember(klass.id(), new AddClassMember(enrollmentId)));
    }
    return klass;
  }

  LessonView publishedLesson(UUID classId, String day, String hours) {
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
                        "考勤课",
                        hours)));
    return asActor(
        OPERATOR, () -> commands.publishLesson(draft.id(), new LessonVersion(draft.version())));
  }

  @Test
  void manualLateAttendanceKeepsSourceAndOperator() throws Exception {
    var enrollment = enrolled("迟到学员");
    var klass = classWith("迟到登记班", enrollment);
    var lesson = publishedLesson(klass.id(), "2026-03-02", "1.00");
    asActor(
        OPERATOR,
        () ->
            commands.confirmAttendance(
                lesson.id(),
                new ConfirmAttendance(
                    lesson.version(),
                    List.of(new AttendanceInput(enrollment, "LATE", null, null, "MANUAL")))));
    assertThat(asActor(OPERATOR, () -> queries.attendance(lesson.id())))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.status()).isEqualTo("LATE");
              assertThat(row.source()).isEqualTo("MANUAL");
              assertThat(row.recordedBy()).isEqualTo(OPERATOR);
              assertThat(row.recordedByLogin()).isEqualTo(OPERATOR.toString());
            });
    // 代签来源与操作人进入审计。
    assertThat(
            adminString(
                "select changed_fields from audit.teaching_event"
                    + " where action='ATTENDANCE_CONFIRMED' and resource_id=?"
                    + " order by happened_at desc limit 1",
                lesson.id()))
        .contains("source=MANUAL");
  }

  @Test
  void lateAttendanceBillsFullHoursAndShowsInReports() throws Exception {
    var enrollment = enrolled("迟到计费学员");
    var klass = classWith("迟到计费班", enrollment);
    var lesson = publishedLesson(klass.id(), "2026-04-07", "1.00");
    var confirmed =
        asActor(
            OPERATOR,
            () ->
                commands.confirmAttendance(
                    lesson.id(),
                    new ConfirmAttendance(
                        lesson.version(), List.of(new AttendanceInput(enrollment, "LATE")))));
    asActor(
        OPERATOR,
        () -> commands.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));
    // 迟到与出勤同价：整节课时与金额照常消耗。
    var reconciliation = asActor(OPERATOR, () -> queries.reconciliation(enrollment));
    assertThat(reconciliation.consumedHours()).isEqualTo("1.00");
    assertThat(reconciliation.consumedAmount()).isEqualTo("100.00");
    var report =
        asActor(OPERATOR, () -> queries.attendanceReport(SCHOOL, "2026-04-01", "2026-04-30"));
    assertThat(report.lessons())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.late()).isEqualTo(1);
              assertThat(row.present()).isZero();
              assertThat(row.recorded()).isEqualTo(1);
            });
    var overview =
        asActor(OPERATOR, () -> queries.teachingOverviewReport(SCHOOL, "2026-04-01", "2026-04-30"));
    assertThat(overview.late()).isEqualTo(1);
    assertThat(overview.present()).isZero();
  }

  @Test
  void deviceSourceIsRejectedAndBlankSourceFallsBackToAdmin() throws Exception {
    var enrollment = enrolled("来源校验学员");
    var klass = classWith("来源校验班", enrollment);
    var lesson = publishedLesson(klass.id(), "2026-05-11", "1.00");
    // 设备签到只留枚举，本批不接硬件：写入即拒。
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        commands.confirmAttendance(
                            lesson.id(),
                            new ConfirmAttendance(
                                lesson.version(),
                                List.of(
                                    new AttendanceInput(
                                        enrollment, "PRESENT", null, null, "DEVICE"))))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("设备签到接口尚未接入");
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        commands.confirmAttendance(
                            lesson.id(),
                            new ConfirmAttendance(
                                lesson.version(),
                                List.of(
                                    new AttendanceInput(
                                        enrollment, "PRESENT", null, null, "OTHER"))))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("考勤来源无效");
    // 来源为空按管理员登记落库，并记录操作人。
    asActor(
        OPERATOR,
        () ->
            commands.confirmAttendance(
                lesson.id(),
                new ConfirmAttendance(
                    lesson.version(), List.of(new AttendanceInput(enrollment, "PRESENT")))));
    assertThat(asActor(OPERATOR, () -> queries.attendance(lesson.id())))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.source()).isEqualTo("ADMIN");
              assertThat(row.recordedBy()).isEqualTo(OPERATOR);
            });
  }

  @Test
  void batchFullAttendancePreviewThenConfirmMarksEveryonePresentAsAdmin() throws Exception {
    var first = enrolled("批量学员甲");
    var second = enrolled("批量学员乙");
    var klass = classWith("批量全勤班", first, second);
    var dayOne = publishedLesson(klass.id(), "2026-06-01", "1.00");
    var dayTwo = publishedLesson(klass.id(), "2026-06-02", "1.00");
    var ids = List.of(dayOne.id(), dayTwo.id());
    // 先预览：两节课都按全员出勤影响扣课，此时不落库。
    var preview =
        asActor(
            OPERATOR,
            () -> commands.previewBatchAttendance(new BatchLessonIds(UUID.randomUUID(), ids)));
    assertThat(preview.skipped()).isEmpty();
    assertThat(preview.lessons())
        .hasSize(2)
        .allSatisfy(
            item -> {
              assertThat(item.usesDraft()).isFalse();
              assertThat(item.members()).isEqualTo(2);
            });
    assertThat(asActor(OPERATOR, () -> queries.attendance(dayOne.id()))).isEmpty();
    Map<UUID, String> tokens =
        preview.lessons().stream()
            .collect(
                Collectors.toMap(
                    BatchAttendancePreview.LessonPreview::lessonId,
                    BatchAttendancePreview.LessonPreview::token));
    var outcome =
        asActor(
            OPERATOR,
            () -> commands.confirmLessons(new BatchLessonIds(UUID.randomUUID(), ids, tokens)));
    assertThat(outcome.done()).isEqualTo(2);
    assertThat(outcome.skipped()).isEmpty();
    for (var id : ids) {
      assertThat(asActor(OPERATOR, () -> queries.attendance(id)))
          .hasSize(2)
          .allSatisfy(
              row -> {
                assertThat(row.status()).isEqualTo("PRESENT");
                assertThat(row.source()).isEqualTo("ADMIN");
                assertThat(row.recordedBy()).isEqualTo(OPERATOR);
              });
      var version = adminLong("select version from teaching.lesson where id=?", id);
      asActor(OPERATOR, () -> commands.closeLesson(id, new LessonVersion(version)));
    }
    var firstReconciliation = asActor(OPERATOR, () -> queries.reconciliation(first));
    assertThat(firstReconciliation.consumedHours()).isEqualTo("2.00");
    assertThat(firstReconciliation.consumedAmount()).isEqualTo("200.00");
    assertThat(asActor(OPERATOR, () -> queries.reconciliation(second)).consumedHours())
        .isEqualTo("2.00");
  }
}
