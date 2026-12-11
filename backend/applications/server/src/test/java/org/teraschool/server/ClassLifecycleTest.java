package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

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
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.*;

/** 班级生命周期：审核、开班、排课锁定与解锁、结班、取消与复制，覆盖状态门禁、幂等重放与权限分支。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClassLifecycleTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      TEACHER_EMPLOYEE = UUID.randomUUID(),
      TEACHER_RESOURCE = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      READER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired TeachingCommands commands;
  @Autowired TeachingQueries queries;
  @Autowired SchedulingOperations scheduling;
  @Autowired TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "班级生命周期机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','生命周期学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        CURRICULUM,
        TENANT,
        SCHOOL,
        "生命周期课程");
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'生命周期产品',1)",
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
    for (var entry : Map.of(TEACHER, "lifecycle-teacher", READER, "lifecycle-reader").entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue() + "-" + entry.getKey().toString().substring(0, 6),
          encoder.encode(PASSWORD));
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,'生命周期教师',?)",
        TEACHER_EMPLOYEE,
        TENANT,
        SCHOOL,
        TEACHER);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,employee_id,name) values (?,?,?,?,?)",
        TEACHER_RESOURCE,
        TENANT,
        SCHOOL,
        TEACHER_EMPLOYEE,
        "生命周期教师");
    for (var action :
        new String[] {
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD",
          "LESSON_CLOSE",
          "CLASS_REVIEW",
          "CLASS_LIFECYCLE",
          "CLASS_COPY"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          TEACHER,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'TEACHING_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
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

  /** 班级名带随机后缀，避免同一库上重复执行用例时撞同校唯一约束。 */
  String unique(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
  }

  /** 直接构造一条已生效报名：本类只测班级生命周期，报名本身由 EnrollmentAndReceiptTest 覆盖。 */
  UUID activeEnrollment() {
    var id = UUID.randomUUID();
    var student = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          student,
          TENANT,
          "SL" + id.toString().replace("-", "").substring(0, 6),
          "生命周期学员" + id.toString().substring(0, 4),
          "FEMALE",
          SCHOOL);
      update(
          "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
              + "price_version_id,curriculum_name,product_name,price,hours,service_fee,settlement_mode,status)"
              + " values (?,?,?,?,?,?,'生命周期课程','生命周期产品',1000.00,10.00,0,1,'ACTIVE')",
          id,
          TENANT,
          SCHOOL,
          student,
          PRODUCT,
          PRICE);
      update(
          "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount) values (?,?,'ORIGINAL',1000.00)",
          TENANT,
          id);
      update(
          "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount)"
              + " values (?,?,?,10.00,1000.00)",
          TENANT,
          id,
          CURRICULUM);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  ClassView newClass(String name) {
    return asActor(
        TEACHER,
        () ->
            commands.createClass(
                new CreateClass(UUID.randomUUID(), SCHOOL, CURRICULUM, name, "NORMAL")));
  }

  ClassView review(ClassView view) {
    return asActor(
        TEACHER,
        () ->
            commands.reviewClass(
                view.id(), new ClassLifecycleCommand(UUID.randomUUID(), view.version())));
  }

  UUID addMember(ClassView view) {
    var enrollment = activeEnrollment();
    asActor(TEACHER, () -> commands.addMember(view.id(), new AddClassMember(enrollment)));
    return enrollment;
  }

  LessonView newLesson(UUID classId, String date) {
    return asActor(
        TEACHER,
        () ->
            commands.createLesson(
                new CreateLesson(
                    UUID.randomUUID(),
                    classId,
                    date,
                    "09:00",
                    "10:00",
                    "生命周期教师",
                    "生命周期教室",
                    "生命周期课次",
                    "1.00",
                    TEACHER_RESOURCE,
                    null)));
  }

  LessonView publish(LessonView draft) {
    return asActor(
        TEACHER, () -> commands.publishLesson(draft.id(), new LessonVersion(draft.version())));
  }

  ClassView open(ClassView view) {
    return asActor(
        TEACHER,
        () ->
            commands.openClass(
                view.id(), new ClassLifecycleCommand(UUID.randomUUID(), view.version())));
  }

  ClassView close(ClassView view) {
    return asActor(
        TEACHER,
        () ->
            commands.closeClass(
                view.id(), new ClassLifecycleCommand(UUID.randomUUID(), view.version())));
  }

  ClassView cancel(ClassView view, String reason) {
    return asActor(
        TEACHER,
        () ->
            commands.cancelClass(
                view.id(), new CancelClass(UUID.randomUUID(), view.version(), reason)));
  }

  /** 已开班班级：审核通过、至少一名在读学员、至少一个已发布课次。 */
  ClassView openedClass(String name, String lessonDate) {
    var reviewed = review(newClass(name));
    addMember(reviewed);
    publish(newLesson(reviewed.id(), lessonDate));
    return open(reviewed);
  }

  UUID membershipOf(UUID classId) {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select enrollment_id from teaching.enrollment_class where class_id=? and active")) {
      s.setObject(1, classId);
      var r = s.executeQuery();
      r.next();
      return r.getObject(1, UUID.class);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  Object column(UUID classId, String column) {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select " + column + " from teaching.class where id=?")) {
      s.setObject(1, classId);
      var r = s.executeQuery();
      r.next();
      return r.getObject(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  long auditCount(UUID resourceId, String action) {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.teaching_event where resource_id=? and action=?")) {
      s.setObject(1, resourceId);
      s.setString(2, action);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  @Test
  void reviewMovesDraftToActiveAndReplaysIdempotently() throws Exception {
    var created = newClass(unique("审核班"));
    assertThat(created.status()).isEqualTo("DRAFT");
    assertThat(created.scheduleLocked()).isFalse();
    var requestId = UUID.randomUUID();
    var command = new ClassLifecycleCommand(requestId, created.version());

    var reviewed = asActor(TEACHER, () -> commands.reviewClass(created.id(), command));

    assertThat(reviewed.status()).isEqualTo("ACTIVE");
    assertThat(reviewed.version()).isEqualTo(created.version() + 1);
    assertThat(column(created.id(), "reviewed_at")).isNotNull();
    assertThat(column(created.id(), "reviewed_by")).isEqualTo(TEACHER);
    assertThat(asActor(TEACHER, () -> commands.reviewClass(created.id(), command)))
        .isEqualTo(reviewed);
    assertThat(auditCount(created.id(), "CLASS_REVIEWED")).isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.reviewClass(
                            created.id(),
                            new ClassLifecycleCommand(requestId, created.version() + 1))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.reviewClass(
                            created.id(),
                            new ClassLifecycleCommand(UUID.randomUUID(), created.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.reviewClass(
                            created.id(),
                            new ClassLifecycleCommand(UUID.randomUUID(), reviewed.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_DRAFT");
  }

  @Test
  void openRequiresActiveMemberAndPublishedLesson() throws Exception {
    var created = newClass(unique("开班条件班"));
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.openClass(
                            created.id(),
                            new ClassLifecycleCommand(UUID.randomUUID(), created.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_ACTIVE");

    var reviewed = review(created);
    var command = new ClassLifecycleCommand(UUID.randomUUID(), reviewed.version());
    assertThatThrownBy(() -> asActor(TEACHER, () -> commands.openClass(reviewed.id(), command)))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_OPEN_REQUIREMENTS_UNMET");

    addMember(reviewed);
    assertThatThrownBy(() -> asActor(TEACHER, () -> commands.openClass(reviewed.id(), command)))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_OPEN_REQUIREMENTS_UNMET");

    var draft = newLesson(reviewed.id(), "2026-11-02");
    assertThatThrownBy(() -> asActor(TEACHER, () -> commands.openClass(reviewed.id(), command)))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_OPEN_REQUIREMENTS_UNMET");

    var published = publish(draft);
    var opened = asActor(TEACHER, () -> commands.openClass(reviewed.id(), command));
    assertThat(opened.status()).isEqualTo("STARTED");
    assertThat(opened.scheduleLocked()).isTrue();
    assertThat(opened.version()).isEqualTo(reviewed.version() + 1);
    assertThat(column(reviewed.id(), "opened_at")).isNotNull();
    assertThat(column(reviewed.id(), "schedule_locked")).isEqualTo(true);
    assertThat(asActor(TEACHER, () -> commands.openClass(reviewed.id(), command)))
        .isEqualTo(opened);
    assertThat(auditCount(reviewed.id(), "CLASS_OPENED")).isEqualTo(1);
    assertThat(published.status()).isEqualTo("PUBLISHED");
  }

  @Test
  void openedClassRejectsScheduleWritesUntilUnlocked() throws Exception {
    var reviewed = review(newClass(unique("排课锁定班")));
    addMember(reviewed);
    var published = publish(newLesson(reviewed.id(), "2026-12-01"));
    var draft = newLesson(reviewed.id(), "2026-12-02");
    var opened = open(reviewed);
    assertThat(opened.scheduleLocked()).isTrue();
    var classId = opened.id();

    assertThatThrownBy(() -> newLesson(classId, "2026-12-03"))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () -> {
                      commands.deleteLesson(draft.id(), draft.version());
                      return draft.id();
                    }))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.rescheduleLesson(
                            published.id(),
                            new RescheduleLesson(
                                UUID.randomUUID(),
                                published.version(),
                                "2026-12-09",
                                "09:00",
                                "10:00",
                                "家长要求"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.assignLessonResources(
                            published.id(),
                            new AssignLessonResources(
                                UUID.randomUUID(),
                                published.version(),
                                TEACHER_RESOURCE,
                                null,
                                CURRICULUM))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.copyWeek(classId, new CopyWeek(UUID.randomUUID(), "2026-12-01"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.shiftLessons(
                            classId,
                            new ShiftLessons(UUID.randomUUID(), "2026-12-01", "2026-12-31", 30))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.createLessons(
                            new BatchLessons(
                                UUID.randomUUID(),
                                classId,
                                "2026-12-07",
                                "2026-12-11",
                                List.of(1),
                                "09:00",
                                "10:00",
                                CURRICULUM,
                                TEACHER_RESOURCE,
                                null,
                                "批量课次",
                                false))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        scheduling.confirm(
                            classId,
                            new ScheduleRule(
                                "2026-12-14",
                                "2026-12-14",
                                List.of(1),
                                "09:00",
                                "10:00",
                                "1.00",
                                "生命周期教师",
                                "生命周期教室",
                                "排课确认"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.reassignTeacher(
                            TEACHER_RESOURCE,
                            new ReassignTeacher(
                                UUID.randomUUID(), "2026-12-01", "2026-12-31", TEACHER_RESOURCE))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_LOCKED");

    var unlockCommand = new ClassLifecycleCommand(UUID.randomUUID(), opened.version());
    var unlocked = asActor(TEACHER, () -> commands.unlockClassSchedule(classId, unlockCommand));
    assertThat(unlocked.status()).isEqualTo("STARTED");
    assertThat(unlocked.scheduleLocked()).isFalse();
    assertThat(column(classId, "schedule_locked")).isEqualTo(false);
    assertThat(asActor(TEACHER, () -> commands.unlockClassSchedule(classId, unlockCommand)))
        .isEqualTo(unlocked);
    assertThat(auditCount(classId, "CLASS_SCHEDULE_UNLOCKED")).isEqualTo(1);
    var afterUnlock = newLesson(classId, "2026-12-04");
    assertThat(afterUnlock.id()).isNotNull();
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.unlockClassSchedule(
                            classId,
                            new ClassLifecycleCommand(UUID.randomUUID(), unlocked.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_SCHEDULE_NOT_LOCKED");
  }

  @Test
  void closeRequiresStartedAndEndsMemberships() throws Exception {
    var notStarted = review(newClass(unique("未开班结班")));
    assertThatThrownBy(() -> close(notStarted))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_STARTED");

    var reviewed = review(newClass(unique("结班班")));
    addMember(reviewed);
    var published = publish(newLesson(reviewed.id(), "2026-12-05"));
    var opened = open(reviewed);
    assertThatThrownBy(() -> close(opened))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_HAS_OPEN_LESSONS");

    var membership = membershipOf(opened.id());
    var confirmed =
        asActor(
            TEACHER,
            () ->
                commands.confirmAttendance(
                    published.id(),
                    new ConfirmAttendance(
                        published.version(), List.of(new AttendanceInput(membership, "PRESENT")))));
    asActor(
        TEACHER,
        () -> commands.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));

    var command = new ClassLifecycleCommand(UUID.randomUUID(), opened.version());
    var closed = asActor(TEACHER, () -> commands.closeClass(opened.id(), command));
    assertThat(closed.status()).isEqualTo("CLOSED");
    assertThat(closed.version()).isEqualTo(opened.version() + 1);
    assertThat(column(opened.id(), "closed_at")).isNotNull();
    assertThat(asActor(TEACHER, () -> queries.members(opened.id())))
        .extracting(ClassMemberView::status)
        .containsExactly("LEFT");
    assertThat(asActor(TEACHER, () -> commands.closeClass(opened.id(), command))).isEqualTo(closed);
    assertThat(auditCount(opened.id(), "CLASS_CLOSED")).isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.closeClass(
                            opened.id(),
                            new ClassLifecycleCommand(UUID.randomUUID(), closed.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_STARTED");
  }

  @Test
  void cancelCoversDraftAndActiveAndRejectsStartedOrClosed() throws Exception {
    var draft = newClass(unique("待定班取消"));
    var command = new CancelClass(UUID.randomUUID(), draft.version(), "招生计划调整");
    var canceled = asActor(TEACHER, () -> commands.cancelClass(draft.id(), command));
    assertThat(canceled.status()).isEqualTo("CANCELED");
    assertThat(canceled.version()).isEqualTo(draft.version() + 1);
    assertThat(column(draft.id(), "canceled_at")).isNotNull();
    assertThat(asActor(TEACHER, () -> commands.cancelClass(draft.id(), command)))
        .isEqualTo(canceled);
    assertThat(auditCount(draft.id(), "CLASS_CANCELED")).isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.cancelClass(
                            draft.id(),
                            new CancelClass(UUID.randomUUID(), canceled.version(), "再次取消"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_CANCELABLE");

    var active = review(newClass(unique("新班取消")));
    addMember(active);
    var canceledActive = cancel(active, "并班");
    assertThat(canceledActive.status()).isEqualTo("CANCELED");
    assertThat(asActor(TEACHER, () -> queries.members(active.id())))
        .extracting(ClassMemberView::status)
        .containsExactly("LEFT");

    var opened = openedClass(unique("已开班取消"), "2026-12-10");
    assertThatThrownBy(() -> cancel(opened, "招生计划调整"))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_CANCELABLE");

    var closed = review(newClass(unique("已结班取消")));
    update("update teaching.class set status='CLOSED' where id=?", closed.id());
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.cancelClass(
                            closed.id(),
                            new CancelClass(UUID.randomUUID(), closed.version(), "结班后取消"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_CANCELABLE");
  }

  @Test
  void copyDuplicatesSettingsWithoutMembersOrLessons() throws Exception {
    var source = review(newClass(unique("复制班")));
    addMember(source);
    newLesson(source.id(), "2026-12-08");

    var requestId = UUID.randomUUID();
    var copied =
        asActor(TEACHER, () -> commands.copyClass(source.id(), new CopyClass(requestId, null)));
    assertThat(copied.status()).isEqualTo("DRAFT");
    assertThat(copied.name()).isEqualTo(source.name() + "-副本");
    assertThat(copied.memberCount()).isZero();
    assertThat(copied.scheduleLocked()).isFalse();
    assertThat(copied.curriculumId()).isEqualTo(CURRICULUM);
    assertThat(copied.capacity()).isEqualTo(source.capacity());
    assertThat(copied.classType()).isEqualTo(source.classType());
    assertThat(asActor(TEACHER, () -> queries.lessons(copied.id()))).isEmpty();
    assertThat(column(copied.id(), "reviewed_at")).isNull();
    assertThat(auditCount(copied.id(), "CLASS_COPIED")).isEqualTo(1);
    assertThat(
            asActor(TEACHER, () -> commands.copyClass(source.id(), new CopyClass(requestId, null))))
        .isEqualTo(copied);
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () -> commands.copyClass(source.id(), new CopyClass(requestId, "另一个名称"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    var second =
        asActor(
            TEACHER, () -> commands.copyClass(source.id(), new CopyClass(UUID.randomUUID(), null)));
    assertThat(second.name()).isEqualTo(source.name() + "-副本-2");
    var third =
        asActor(
            TEACHER, () -> commands.copyClass(source.id(), new CopyClass(UUID.randomUUID(), null)));
    assertThat(third.name()).isEqualTo(source.name() + "-副本-3");

    var namedName = source.name() + "-指定";
    var named =
        asActor(
            TEACHER,
            () -> commands.copyClass(source.id(), new CopyClass(UUID.randomUUID(), namedName)));
    assertThat(named.name()).isEqualTo(namedName);
    var namedAgain =
        asActor(
            TEACHER,
            () -> commands.copyClass(source.id(), new CopyClass(UUID.randomUUID(), namedName)));
    assertThat(namedAgain.name()).isEqualTo(namedName + "-2");

    assertThat(asActor(TEACHER, () -> queries.members(source.id()))).hasSize(1);
    assertThat(asActor(TEACHER, () -> queries.lessons(source.id()))).hasSize(1);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () -> commands.copyClass(source.id(), new CopyClass(UUID.randomUUID(), null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void illegalTransitionsAndMissingRequestIdentityAreRejected() throws Exception {
    var draftForOpen = newClass(unique("非法开班"));
    assertThatThrownBy(() -> open(draftForOpen))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_ACTIVE");
    var draftForClose = newClass(unique("非法结班"));
    assertThatThrownBy(() -> close(draftForClose))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_STARTED");
    var draftForUnlock = newClass(unique("非法解锁"));
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.unlockClassSchedule(
                            draftForUnlock.id(),
                            new ClassLifecycleCommand(
                                UUID.randomUUID(), draftForUnlock.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_STARTED");

    var reviewed = review(newClass(unique("重复审核")));
    assertThatThrownBy(() -> review(reviewed))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_NOT_DRAFT");

    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.reviewClass(
                            draftForOpen.id(),
                            new ClassLifecycleCommand(null, draftForOpen.version()))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.openClass(
                            draftForOpen.id(), new ClassLifecycleCommand(UUID.randomUUID(), null))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        commands.cancelClass(
                            draftForClose.id(),
                            new CancelClass(UUID.randomUUID(), draftForClose.version(), null))))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.reviewClass(
                            draftForOpen.id(),
                            new ClassLifecycleCommand(UUID.randomUUID(), draftForOpen.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.openClass(
                            draftForClose.id(),
                            new ClassLifecycleCommand(UUID.randomUUID(), draftForClose.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.closeClass(
                            draftForUnlock.id(),
                            new ClassLifecycleCommand(
                                UUID.randomUUID(), draftForUnlock.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.unlockClassSchedule(
                            draftForClose.id(),
                            new ClassLifecycleCommand(UUID.randomUUID(), draftForClose.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.cancelClass(
                            draftForOpen.id(),
                            new CancelClass(UUID.randomUUID(), draftForOpen.version(), "只读取消"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }
}
