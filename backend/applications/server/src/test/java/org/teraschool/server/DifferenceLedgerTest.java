package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.UUID;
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
import org.teraschool.finance.api.*;
import org.teraschool.teaching.api.*;

/** 差额台账（H05-01）：课次更正自动登记、原月开锁校验、核销与导出。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DifferenceLedgerTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      REVIEWER = UUID.randomUUID(),
      LOCKER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String[] TEACHING_ACTIONS = {
    "ENROLLMENT_READ",
    "ENROLLMENT_MAINTAIN",
    "ENROLLMENT_APPROVE",
    "TEACHING_READ",
    "TEACHING_MAINTAIN",
    "ATTENDANCE_RECORD",
    "LESSON_CLOSE",
    "PERIOD_READ",
    "DIFFERENCE_REVIEW"
  };

  @LocalServerPort int port;
  @Autowired TeachingCommands teaching;
  @Autowired LessonCorrections corrections;
  @Autowired EnrollmentCommands enrollments;
  @Autowired DifferenceQueries differences;
  @Autowired DifferenceCommands differenceCommands;
  @Autowired PeriodCommands periods;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "差额机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','差额学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'语文')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'差额产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0.00,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        List.of(
            new Object[] {OPS, "diff-ops"},
            new Object[] {REVIEWER, "diff-reviewer"},
            new Object[] {LOCKER, "diff-locker"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[0].toString(),
          encoder.encode(PASSWORD));
    for (var action : TEACHING_ACTIONS)
      for (var account : List.of(OPS, REVIEWER))
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            TENANT,
            account,
            SCHOOL,
            action);
    for (var action : new String[] {"PERIOD_READ", "PERIOD_LOCK", "PERIOD_UNLOCK"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          LOCKER,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        REVIEWER,
        SCHOOL,
        "PERIOD_UNLOCK");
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

  EnrollmentView activeEnrollment() {
    var student = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          student,
          TENANT,
          "D" + student.toString().replace("-", "").substring(0, 7),
          "差额学员",
          "FEMALE",
          SCHOOL);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    return asActor(
        OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  LessonView settledLesson(UUID enrollmentId) {
    var klass =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "差额班" + UUID.randomUUID())));
    EngineeringTest.activateTestClass(klass.id());
    asActor(OPS, () -> teaching.addMember(klass.id(), new AddClassMember(enrollmentId)));
    var draft =
        asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        klass.id(),
                        "2026-04-06",
                        "09:00",
                        "10:00",
                        null,
                        null,
                        "课",
                        "1.00")));
    var published =
        asActor(
            OPS,
            () -> teaching.publishLesson(draft.id(), new LessonVersion(draft.version())));
    var confirmed =
        asActor(
            OPS,
            () ->
                teaching.confirmAttendance(
                    published.id(),
                    new ConfirmAttendance(
                        published.version(),
                        List.of(new AttendanceInput(enrollmentId, "PRESENT")))));
    return asActor(
        OPS, () -> teaching.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));
  }

  LessonCorrections.LessonCorrectionEntry requestCorrection(
      UUID lessonId, UUID enrollmentId, long lessonVersion) {
    var change =
        new LessonCorrections.PreviewLessonCorrection(lessonVersion, enrollmentId, "LEAVE", null);
    var preview = asActor(OPS, () -> corrections.preview(lessonId, change));
    assertThat(preview.hoursDelta()).isEqualTo("-1.00");
    assertThat(preview.amountDelta()).isEqualTo("-100.00");
    return asActor(
        OPS,
        () ->
            corrections.request(
                lessonId,
                new LessonCorrections.RequestLessonCorrection(
                    UUID.randomUUID(), change, preview.previewToken(), "更正为请假")));
  }

  List<DifferenceView> pendingDifferences() {
    return asActor(
        OPS, () -> differences.list(SCHOOL, "PENDING", "", "", DifferenceLedger.LESSON_CORRECTION));
  }

  DifferenceView pendingOf(UUID sourceId) {
    return pendingDifferences().stream()
        .filter(entry -> entry.sourceId().equals(sourceId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("未登记差额：" + sourceId));
  }

  PeriodView lock(UUID school, String period) {
    return asActor(
        LOCKER, () -> periods.lock(school, new LockPeriod(school, period, "月末结账", null)));
  }

  @Test
  void lessonCorrectionRegistersPendingDifference() {
    var enrollment = activeEnrollment();
    var lesson = settledLesson(enrollment.id());
    var correction = requestCorrection(lesson.id(), enrollment.id(), lesson.version());
    var entry = pendingOf(correction.id());
    assertThat(entry.enrollmentId()).isEqualTo(enrollment.id());
    assertThat(entry.period()).isEqualTo("2026-04");
    assertThat(entry.amountDelta()).isEqualTo("-100.00");
    assertThat(entry.hoursDelta()).isEqualTo("-1.00");
    assertThat(entry.reason()).contains("课次更正");
  }

  @Test
  void approvingDifferenceRequiresOpenMonthThenAllowsWriteOff() {
    var enrollment = activeEnrollment();
    var lesson = settledLesson(enrollment.id());
    var correction = requestCorrection(lesson.id(), enrollment.id(), lesson.version());
    var difference = pendingOf(correction.id());
    var locked = lock(SCHOOL, "2026-04");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        differenceCommands.review(
                            difference.id(),
                            new DifferenceCommands.ReviewDifference(
                                "APPROVE", "核对无误", difference.version()))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");
    asActor(
        REVIEWER,
        () -> periods.unlock(SCHOOL, new LockPeriod(SCHOOL, "2026-04", "更正", locked.version())));
    var approved =
        asActor(
            OPS,
            () ->
                differenceCommands.review(
                    difference.id(),
                    new DifferenceCommands.ReviewDifference(
                        "APPROVE", "核对无误", difference.version())));
    assertThat(approved.status()).isEqualTo("APPROVED");
    var writtenOff =
        asActor(
            OPS,
            () ->
                differenceCommands.review(
                    difference.id(),
                    new DifferenceCommands.ReviewDifference(
                        "WRITE_OFF", "学员退费无法追回", approved.version())));
    assertThat(writtenOff.status()).isEqualTo("WRITTEN_OFF");
    assertThat(writtenOff.reviewReason()).isEqualTo("学员退费无法追回");
  }

  @Test
  void rejectingCorrectionDropsPendingDifference() {
    var enrollment = activeEnrollment();
    var lesson = settledLesson(enrollment.id());
    var correction = requestCorrection(lesson.id(), enrollment.id(), lesson.version());
    assertThat(pendingOf(correction.id()).status()).isEqualTo("PENDING");
    asActor(
        REVIEWER,
        () ->
            corrections.review(
                lesson.id(),
                correction.id(),
                new LessonCorrections.ReviewLessonCorrection(
                    LessonCorrections.ReviewAction.REJECT, "不予更正")));
    assertThat(pendingDifferences())
        .noneMatch(entry -> entry.sourceId().equals(correction.id()));
  }

  @Test
  void reviewRejectsStaleVersion() {
    var enrollment = activeEnrollment();
    var lesson = settledLesson(enrollment.id());
    var correction = requestCorrection(lesson.id(), enrollment.id(), lesson.version());
    var difference = pendingOf(correction.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        differenceCommands.review(
                            difference.id(),
                            new DifferenceCommands.ReviewDifference(
                                "APPROVE", "核对无误", difference.version() + 9))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThat(pendingOf(correction.id()).status()).isEqualTo("PENDING");
  }

  @Test
  void exportCsvListsDifferenceLedger() {
    var enrollment = activeEnrollment();
    var lesson = settledLesson(enrollment.id());
    requestCorrection(lesson.id(), enrollment.id(), lesson.version());
    var csv =
        asActor(
            OPS,
            () -> differences.exportCsv(SCHOOL, "", "", "", DifferenceLedger.LESSON_CORRECTION));
    assertThat(csv).contains("财务月,来源类型");
    assertThat(csv).contains("课次更正");
    assertThat(csv).contains("-100.00");
  }
}