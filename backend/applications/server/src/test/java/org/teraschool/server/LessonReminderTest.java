package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentVersion;
import org.teraschool.teaching.api.AddClassMember;
import org.teraschool.teaching.api.CreateClass;
import org.teraschool.teaching.api.CreateLesson;
import org.teraschool.teaching.api.LessonReminderOperations;
import org.teraschool.teaching.api.LessonReminders;
import org.teraschool.teaching.api.LessonReminders.SaveReminderSetting;
import org.teraschool.teaching.api.LessonReminders.UpdateReminderSetting;
import org.teraschool.teaching.api.LessonVersion;
import org.teraschool.teaching.api.LessonView;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;

/** EX10-01 逐人上课提醒：配置维度、提前量校验、到点只提醒一次、取消课次不提醒。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LessonReminderTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      STUDENT_ACCOUNT = UUID.randomUUID(),
      GUARDIAN_ACCOUNT = UUID.randomUUID();
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
  static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

  record EnrollmentRef(UUID studentId, UUID enrollmentId) {}

  @Autowired LessonReminders reminders;
  @Autowired LessonReminderOperations operations;
  @Autowired TeachingCommands teaching;
  @Autowired org.teraschool.teaching.api.TeachingQueries queries;
  @Autowired EnrollmentCommands enrollments;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "提醒机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "提醒学校");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'提醒课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'提醒产品',1)",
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
                OPS, "remind-ops-" + UUID.randomUUID().toString().substring(0, 8),
                READER, "remind-reader-" + UUID.randomUUID().toString().substring(0, 8))
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode("p" + UUID.randomUUID()));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "LESSON_REMINDER_MAINTAIN"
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
            + " values (?,?,?,'TEACHING_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,account_kind)"
            + " values (?,?,?,?,'STUDENT')",
        STUDENT_ACCOUNT,
        TENANT,
        "remind-student-" + UUID.randomUUID().toString().substring(0, 8),
        encoder.encode("p" + UUID.randomUUID()));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,account_kind)"
            + " values (?,?,?,?,'GUARDIAN')",
        GUARDIAN_ACCOUNT,
        TENANT,
        "remind-guardian-" + UUID.randomUUID().toString().substring(0, 8),
        encoder.encode("p" + UUID.randomUUID()));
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

  EnrollmentRef enrolled() throws Exception {
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "R" + student.toString().replace("-", "").substring(0, 8),
        "提醒学员" + student.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    var approved =
        asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
    update(
        "update enrollment.enrollment set valid_until='2027-12-31'::date where id=?",
        approved.id());
    return new EnrollmentRef(student, approved.id());
  }

  UUID classOf(UUID enrollmentId, String name) {
    var klass =
        asActor(
            OPS,
            () ->
                teaching.createClass(new CreateClass(UUID.randomUUID(), SCHOOL, CURRICULUM, name)));
    EngineeringTest.activateTestClass(klass.id());
    asActor(OPS, () -> teaching.addMember(klass.id(), new AddClassMember(enrollmentId)));
    return klass.id();
  }

  LessonView lesson(UUID classId, LocalDateTime start, LocalDateTime end) {
    var draft =
        asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classId,
                        start.format(DAY),
                        start.format(CLOCK),
                        end.format(CLOCK),
                        null,
                        null,
                        "提醒课次",
                        "1.00")));
    return asActor(
        OPS, () -> teaching.publishLesson(draft.id(), new LessonVersion(draft.version())));
  }

  void bindStudentAccount(UUID student) throws Exception {
    // 每个学员各绑一个账号：同一账号在 ACTIVE 状态下只能绑一名学员。
    var account = UUID.randomUUID();
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,account_kind)"
            + " values (?,?,?,?,'STUDENT')",
        account,
        TENANT,
        "remind-student-" + account.toString().substring(0, 8),
        encoder.encode("p" + UUID.randomUUID()));
    update(
        "insert into archive.student_account(id,tenant_id,student_id,account_id,login,status,"
            + " bound_by,request_id,fingerprint) values (?,?,?,?,?,'ACTIVE',?,?,?)",
        UUID.randomUUID(),
        TENANT,
        student,
        account,
        "remind-student-" + account.toString().substring(0, 8),
        OPS,
        UUID.randomUUID(),
        "seed");
  }

  UUID bindGuardian(UUID student) throws Exception {
    var guardian = UUID.randomUUID();
    update(
        "insert into archive.guardian(id,tenant_id,school_id,name,relation,phone,account_id,login,"
            + "status,request_id,fingerprint) values (?,?,?,?,'MOTHER','13800000000',?,?,'ACTIVE',?,'seed')",
        guardian,
        TENANT,
        SCHOOL,
        "提醒家长",
        GUARDIAN_ACCOUNT,
        "remind-guardian",
        UUID.randomUUID());
    update(
        "insert into archive.guardian_student(tenant_id,guardian_id,student_id,is_primary,bound_by,"
            + " request_id,fingerprint) values (?,?,?,true,?,?,'seed')",
        TENANT,
        guardian,
        student,
        OPS,
        UUID.randomUUID());
    return guardian;
  }

  @Test
  void saveAndUpdateSettingKeepsLeadAndVersion() throws Exception {
    var enrolled = enrolled();
    var command =
        new SaveReminderSetting(
            UUID.randomUUID(), SCHOOL, "STUDENT", enrolled.studentId(), null, 30, true);
    var saved = asActor(OPS, () -> reminders.save(command));
    assertThat(saved.leadMinutes()).isEqualTo(30);
    assertThat(saved.enabled()).isTrue();
    assertThat(saved.targetKind()).isEqualTo("STUDENT");
    assertThat(saved.guardianId()).isNull();
    // 同请求号重放返回同一条配置。
    assertThat(asActor(OPS, () -> reminders.save(command)).id()).isEqualTo(saved.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reminders.save(
                            new SaveReminderSetting(
                                UUID.randomUUID(),
                                SCHOOL,
                                "STUDENT",
                                enrolled.studentId(),
                                null,
                                30,
                                true))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("LESSON_REMINDER_SETTING_EXISTS");
    var leadUpdated =
        asActor(
            OPS,
            () ->
                reminders.update(
                    saved.id(),
                    new UpdateReminderSetting(UUID.randomUUID(), saved.version(), 45, null)));
    assertThat(leadUpdated.leadMinutes()).isEqualTo(45);
    assertThat(leadUpdated.enabled()).isTrue();
    // 只改开关不能把提前量重置为默认值。
    var toggled =
        asActor(
            OPS,
            () ->
                reminders.update(
                    saved.id(),
                    new UpdateReminderSetting(
                        UUID.randomUUID(), leadUpdated.version(), null, false)));
    assertThat(toggled.leadMinutes()).isEqualTo(45);
    assertThat(toggled.enabled()).isFalse();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reminders.update(
                            saved.id(),
                            new UpdateReminderSetting(
                                UUID.randomUUID(), saved.version(), 60, true))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reminders.save(
                            new SaveReminderSetting(
                                UUID.randomUUID(),
                                SCHOOL,
                                "STUDENT",
                                enrolled.studentId(),
                                null,
                                4,
                                true))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("提前量");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reminders.save(
                            new SaveReminderSetting(
                                UUID.randomUUID(),
                                SCHOOL,
                                "FAMILY",
                                enrolled.studentId(),
                                null,
                                60,
                                true))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("提醒对象");
  }

  @Test
  void dueLessonsRemindOnceAndCanceledLessonsStaySilent() throws Exception {
    var enrolled = enrolled();
    bindStudentAccount(enrolled.studentId());
    var guardianId = bindGuardian(enrolled.studentId());
    var classId = classOf(enrolled.enrollmentId(), "提醒班");
    var now = LocalDateTime.now(ZONE);
    var starts = now.plusMinutes(3);
    var ends = starts.plusMinutes(30);
    if (!ends.toLocalDate().equals(starts.toLocalDate()))
      ends = starts.toLocalDate().atTime(23, 59);
    var due = lesson(classId, starts, ends);
    // 取消的课次用另一名学员的班次：同一学员在同一时段两节课本身就会触发 STUDENT_CLASH。
    var silent = enrolled();
    bindStudentAccount(silent.studentId());
    var canceledClassId = classOf(silent.enrollmentId(), "提醒取消班");
    var canceled = lesson(canceledClassId, starts.plusMinutes(1), ends);
    update(
        "insert into teaching.lesson_cancellation(tenant_id,lesson_id,actor_id,request_id,cause,"
            + " reason,preview_token) values (?,?,?,?,'SCHOOL','临时停课','seed')",
        TENANT,
        canceled.id(),
        OPS,
        UUID.randomUUID());
    // 明天才上课的课次未到提醒时点。
    var tomorrow = starts.toLocalDate().plusDays(1).atTime(9, 0);
    lesson(classId, tomorrow, tomorrow.plusMinutes(45));
    asActor(
        OPS,
        () ->
            reminders.save(
                new SaveReminderSetting(
                    UUID.randomUUID(), SCHOOL, "STUDENT", enrolled.studentId(), null, 5, true)));
    asActor(
        OPS,
        () ->
            reminders.save(
                new SaveReminderSetting(
                    UUID.randomUUID(),
                    SCHOOL,
                    "GUARDIAN",
                    enrolled.studentId(),
                    guardianId,
                    5,
                    true)));
    // 取消课次的学员也配置提醒，用于证明取消后才静默，而不是本来就没有配置。
    asActor(
        OPS,
        () ->
            reminders.save(
                new SaveReminderSetting(
                    UUID.randomUUID(), SCHOOL, "STUDENT", silent.studentId(), null, 5, true)));
    var runId = UUID.randomUUID();
    var first = asActor(OPS, () -> operations.run(SCHOOL, runId));
    assertThat(first.lessons()).isEqualTo(2);
    assertThat(first.reminders()).isEqualTo(2);
    assertThat(first.notifications()).isEqualTo(2);
    assertThat(notifications(due.id())).isEqualTo(2);
    assertThat(notifications(canceled.id())).isZero();
    // 同一请求号重放返回首次统计，且不再发新提醒。
    var replay = asActor(OPS, () -> operations.run(SCHOOL, runId));
    assertThat(replay).isEqualTo(first);
    assertThat(notifications(due.id())).isEqualTo(2);
    // 换请求号再扫一次：没有新到点的提醒，重复扫描不会重复生成。
    var again = asActor(OPS, () -> operations.run(SCHOOL, UUID.randomUUID()));
    assertThat(again.reminders()).isZero();
    assertThat(again.notifications()).isZero();
    var inbox = asActor(GUARDIAN_ACCOUNT, () -> queries.notifications(null, false));
    assertThat(inbox).hasSize(1);
    var message = inbox.getFirst();
    assertThat(message.studentId()).isEqualTo(enrolled.studentId());
    update(
        "update archive.guardian_student set unbound_at=now(),unbound_by=? where guardian_id=? and student_id=?",
        OPS,
        guardianId,
        enrolled.studentId());
    assertThat(asActor(GUARDIAN_ACCOUNT, () -> queries.notifications(null, false))).isEmpty();
    assertThatThrownBy(
            () ->
                asActor(
                    GUARDIAN_ACCOUNT,
                    () -> {
                      teaching.markNotificationRead(message.id());
                      return null;
                    }))
        .hasMessage("NOTIFICATION_NOT_FOUND");
    assertThat(notifications(due.id())).isEqualTo(2);
    assertThat(adminLong("select count(*) from teaching.lesson_reminder where tenant_id=?", TENANT))
        .isEqualTo(2);
  }

  long notifications(UUID lessonId) throws Exception {
    return adminLong(
        "select count(*) from teaching.notification where ref_type='LESSON' and ref_id=?"
            + " and kind='LESSON_REMINDER'",
        lessonId);
  }

  static long adminLong(String sql, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (var i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  @Test
  void readerCannotConfigureOrTriggerReminders() throws Exception {
    assertThatThrownBy(() -> asActor(READER, () -> reminders.settings(SCHOOL)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(READER, () -> operations.run(SCHOOL, UUID.randomUUID())))
        .isInstanceOf(AccessDeniedException.class);
  }
}
