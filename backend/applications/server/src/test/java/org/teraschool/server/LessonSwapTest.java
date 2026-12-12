package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.sql.PreparedStatement;
import java.util.List;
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
import org.teraschool.finance.api.DifferenceLedger;
import org.teraschool.finance.api.DifferenceQueries;
import org.teraschool.finance.api.DifferenceView;
import org.teraschool.teaching.api.AddClassMember;
import org.teraschool.teaching.api.AttendanceInput;
import org.teraschool.teaching.api.ClassView;
import org.teraschool.teaching.api.ConfirmAttendance;
import org.teraschool.teaching.api.CreateClass;
import org.teraschool.teaching.api.CreateLesson;
import org.teraschool.teaching.api.GuestMakeup;
import org.teraschool.teaching.api.GuestMakeup.GuestMakeupReservation;
import org.teraschool.teaching.api.GuestMakeup.ScheduleGuestMakeup;
import org.teraschool.teaching.api.LessonSwap;
import org.teraschool.teaching.api.LessonSwap.LessonSwapView;
import org.teraschool.teaching.api.LessonVersion;
import org.teraschool.teaching.api.LessonView;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;
import org.teraschool.teaching.api.TeachingQueries;

/**
 * 换课（G05-01）：容量校验与超额例外、差价补收/退差落到差额台账、换出换入关系查询与导出。
 *
 * <p>换课沿用旧系统 H_CS_Item_Swap_Student 的单学员课次互换口径：把学员从一个已关课课次换到另一个未开课课次， 记操作人、时间与原因；差价只落 PENDING
 * 台账，不自动改结算。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LessonSwapTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      OVERGRANT = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired TeachingCommands commands;
  @Autowired TeachingQueries queries;
  @Autowired EnrollmentCommands enrollments;
  @Autowired GuestMakeup makeups;
  @Autowired LessonSwap swaps;
  @Autowired DifferenceQueries differences;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "换课机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,code)"
            + " values (?,?,?,'SCHOOL',?,'SWP')",
        SCHOOL,
        TENANT,
        SCHOOL,
        "换课学校");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,code)"
            + " values (?,?,?,'SCHOOL',?,'SWX')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL,
        "外校");
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'换课课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'换课产品',1)",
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
    for (var account : List.of(OPS, OVERGRANT, VIEWER, NOBODY))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          account.toString(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD",
          "LESSON_CLOSE",
          "DIFFERENCE_REVIEW"
        }) {
      grant(OPS, action);
      grant(OVERGRANT, action);
    }
    // 超额换入是例外权限：只单独授给特批账号。
    grant(OVERGRANT, "TEACHING_SWAP_OVERCAPACITY");
    grant(VIEWER, "TEACHING_READ");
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

  UUID enrolled(String name) throws Exception {
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "S" + student.toString().replace("-", "").substring(0, 6),
        name + student.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    return asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())))
        .id();
  }

  ClassView classWith(String name, Integer capacity, UUID... enrollmentIds) {
    var klass =
        asActor(
            OPS,
            () ->
                commands.createClass(
                    capacity == null
                        ? new CreateClass(UUID.randomUUID(), SCHOOL, CURRICULUM, name)
                        : new CreateClass(
                            UUID.randomUUID(),
                            SCHOOL,
                            CURRICULUM,
                            name,
                            "NORMAL",
                            false,
                            capacity)));
    EngineeringTest.activateTestClass(klass.id());
    for (var enrollmentId : enrollmentIds) {
      asActor(OPS, () -> commands.addMember(klass.id(), new AddClassMember(enrollmentId)));
    }
    return klass;
  }

  LessonView publishedLesson(UUID classId, String day, String hours) {
    var draft =
        asActor(
            OPS,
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
                        "换课课次",
                        hours)));
    return asActor(
        OPS, () -> commands.publishLesson(draft.id(), new LessonVersion(draft.version())));
  }

  record Fixture(
      UUID enrollment,
      LessonView sourceLesson,
      ClassView sourceClass,
      LessonView targetLesson,
      ClassView targetClass) {}

  /**
   * 建一套换课场景：源课次已登记缺勤并关课（可换出），目标课次已发布且日期在源课之后。
   *
   * <p>目标课次日期固定在 2027-03-10，保证晚于当前时间与服务端“未开始”判定。
   */
  Fixture fixture(
      String sourceDay,
      String sourceHours,
      String targetHours,
      Integer targetCapacity,
      boolean fillTarget)
      throws Exception {
    var enrollment = enrolled("换课学员");
    var tag = UUID.randomUUID().toString().substring(0, 4);
    var sourceClass = classWith("换出班" + tag, null, enrollment);
    var sourceLesson = publishedLesson(sourceClass.id(), sourceDay, sourceHours);
    var confirmed =
        asActor(
            OPS,
            () ->
                commands.confirmAttendance(
                    sourceLesson.id(),
                    new ConfirmAttendance(
                        sourceLesson.version(),
                        List.of(new AttendanceInput(enrollment, "ABSENT")))));
    var closed =
        asActor(
            OPS,
            () -> commands.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));
    var targetClass = classWith("换入班" + tag, targetCapacity);
    if (fillTarget) {
      var filler = enrolled("占位学员");
      asActor(OPS, () -> commands.addMember(targetClass.id(), new AddClassMember(filler)));
    }
    var targetLesson = publishedLesson(targetClass.id(), "2027-03-10", targetHours);
    return new Fixture(enrollment, closed, sourceClass, targetLesson, targetClass);
  }

  GuestMakeupReservation swap(Fixture fixture, UUID requestId, String reason) {
    return asActor(
        OPS,
        () ->
            makeups.schedule(
                fixture.sourceLesson().id(),
                new ScheduleGuestMakeup(
                    requestId, fixture.targetLesson().id(), fixture.enrollment(), reason)));
  }

  /** 只取本用例学员的换课差额，避免同一学校里其它用例的台账互相干扰。 */
  List<DifferenceView> swapLedger(UUID enrollment) {
    return asActor(
            OPS, () -> differences.list(SCHOOL, "PENDING", "", "", DifferenceLedger.LESSON_SWAP))
        .stream()
        .filter(row -> row.enrollmentId().equals(enrollment))
        .toList();
  }

  @Test
  void swapRegistersPendingDifferenceFromFrozenSnapshot() throws Exception {
    var fixture = fixture("2026-04-06", "1.00", "3.00", null, false);
    var reservation = swap(fixture, UUID.randomUUID(), "家长申请换到进度更快的班");
    assertThat(reservation.hoursDelta()).isEqualByComparingTo("2.00");
    assertThat(reservation.amountDelta()).isEqualByComparingTo("200.00");
    assertThat(reservation.overCapacity()).isFalse();
    // 差额只落 PENDING 台账，原月与原结算行不动。
    assertThat(swapLedger(fixture.enrollment()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.period()).isEqualTo("2026-04");
              assertThat(row.amountDelta()).isEqualTo("200.00");
              assertThat(row.hoursDelta()).isEqualTo("2.00");
              assertThat(row.status()).isEqualTo("PENDING");
              assertThat(row.reason()).contains("换课差额").contains("冻结结算快照");
            });
    assertThat(asActor(OPS, () -> queries.reconciliation(fixture.enrollment())).consumedHours())
        .isEqualTo("0.00");
    var swapId =
        adminString(
            "select id::text from teaching.lesson_makeup_guest where enrollment_id=?",
            fixture.enrollment());
    assertThat(
            adminString(
                "select changed_fields from audit.teaching_event"
                    + " where action='LESSON_SWAP_CREATED' and resource_id=?",
                UUID.fromString(swapId)))
        .contains("overCapacity=false");
    assertThat(
            adminString(
                "select difference_id::text from teaching.lesson_makeup_guest where id=?",
                UUID.fromString(swapId)))
        .isNotNull();
  }

  @Test
  void swapDifferenceUsesCurrentPriceWhenSnapshotMissing() throws Exception {
    var snapshot = fixture("2026-04-13", "1.00", "3.00", null, false);
    // 冻结结算快照优先：改快照单价后差额跟着变。
    update(
        "update teaching.lesson_settlement_basis set price_snapshot=1200.00"
            + " where lesson_id=? and enrollment_id=?",
        snapshot.sourceLesson().id(),
        snapshot.enrollment());
    assertThat(swap(snapshot, UUID.randomUUID(), "按快照单价补收").amountDelta())
        .isEqualByComparingTo("240.00");
    // 没有快照时回退当前有效价，并在台账原因里写明取值来源。
    var fallback = fixture("2026-04-14", "1.00", "3.00", null, false);
    update(
        "delete from teaching.lesson_settlement_basis where lesson_id=? and enrollment_id=?",
        fallback.sourceLesson().id(),
        fallback.enrollment());
    assertThat(swap(fallback, UUID.randomUUID(), "无快照按当前有效价").amountDelta())
        .isEqualByComparingTo("200.00");
    assertThat(swapLedger(fallback.enrollment()))
        .singleElement()
        .satisfies(row -> assertThat(row.reason()).contains("当前有效价"));
  }

  @Test
  void equalHoursSwapWritesNoDifferenceAndNoApproval() throws Exception {
    var fixture = fixture("2026-04-20", "2.00", "2.00", null, false);
    var reservation = swap(fixture, UUID.randomUUID(), "同课时换班");
    assertThat(reservation.hoursDelta()).isEqualByComparingTo("0.00");
    assertThat(reservation.amountDelta()).isEqualByComparingTo("0.00");
    assertThat(swapLedger(fixture.enrollment())).isEmpty();
    assertThat(
            adminString(
                "select coalesce(difference_id::text,'none') from teaching.lesson_makeup_guest"
                    + " where enrollment_id=?",
                fixture.enrollment()))
        .isEqualTo("none");
  }

  @Test
  void overCapacityRequiresDedicatedActionAndLeavesReason() throws Exception {
    // 目标班容量 1 且已有 1 人：常规账号不能换入，超额换入需专用动作。
    update(
        "insert into teaching.schedule_policy(tenant_id,school_id,swap_capacity_check)"
            + " values (?,?,true) on conflict (tenant_id,school_id)"
            + " do update set swap_capacity_check=true",
        TENANT,
        SCHOOL);
    var fixture = fixture("2026-05-06", "1.00", "3.00", 1, true);
    var options = asActor(OPS, () -> makeups.options(fixture.sourceLesson().id()));
    assertThat(options.overCapacityAllowed()).isFalse();
    assertThat(options.lessons())
        .filteredOn(item -> item.lessonId().equals(fixture.targetLesson().id()))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.capacity()).isEqualTo(1);
              assertThat(item.rosterSize()).isEqualTo(1);
            });
    assertThatThrownBy(() -> swap(fixture, UUID.randomUUID(), "常规账号超额换入"))
        .isInstanceOf(TeachingConflict.class)
        .hasMessageContaining("MAKEUP_TARGET_CAPACITY_REACHED");
    var granted =
        asActor(
            OVERGRANT,
            () ->
                makeups.schedule(
                    fixture.sourceLesson().id(),
                    new ScheduleGuestMakeup(
                        UUID.randomUUID(),
                        fixture.targetLesson().id(),
                        fixture.enrollment(),
                        "校长批准超额换入")));
    assertThat(granted.overCapacity()).isTrue();
    assertThat(granted.hoursDelta()).isEqualByComparingTo("2.00");
    assertThat(
            adminString(
                "select over_capacity||'/'||capacity_snapshot||'/'||roster_snapshot"
                    + " from teaching.lesson_makeup_guest where enrollment_id=?",
                fixture.enrollment()))
        .isEqualTo("true/1/1");
    var swapId =
        adminString(
            "select id::text from teaching.lesson_makeup_guest where enrollment_id=?",
            fixture.enrollment());
    assertThat(
            adminString(
                "select changed_fields from audit.teaching_event"
                    + " where action='LESSON_SWAP_CREATED' and resource_id=?",
                UUID.fromString(swapId)))
        .contains("overCapacity=true");
  }

  @Test
  void capacityCheckCanBeDisabledByPolicy() throws Exception {
    update(
        "insert into teaching.schedule_policy(tenant_id,school_id,swap_capacity_check)"
            + " values (?,?,false) on conflict (tenant_id,school_id)"
            + " do update set swap_capacity_check=false",
        TENANT,
        SCHOOL);
    var fixture = fixture("2026-05-07", "1.00", "3.00", 1, true);
    assertThat(swap(fixture, UUID.randomUUID(), "关闭容量校验后换入").overCapacity()).isTrue();
    assertThat(
            adminString(
                "select over_capacity::text from teaching.lesson_makeup_guest where enrollment_id=?",
                fixture.enrollment()))
        .isEqualTo("true");
  }

  @Test
  void swapReplayIsIdempotentAndRejectsChangedPayload() throws Exception {
    var fixture = fixture("2026-05-08", "1.00", "3.00", null, false);
    var requestId = UUID.randomUUID();
    var first = swap(fixture, requestId, "家长申请换课");
    var replay = swap(fixture, requestId, "家长申请换课");
    assertThat(replay.hoursDelta()).isEqualByComparingTo(first.hoursDelta());
    assertThat(replay.amountDelta()).isEqualByComparingTo(first.amountDelta());
    assertThat(
            adminLong(
                "select count(*) from teaching.lesson_makeup_guest where enrollment_id=?",
                fixture.enrollment()))
        .isEqualTo(1);
    assertThat(swapLedger(fixture.enrollment())).hasSize(1);
    assertThatThrownBy(() -> swap(fixture, requestId, "换了原因的重复请求"))
        .isInstanceOf(TeachingConflict.class)
        .hasMessageContaining("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void journalAndExportDescribeOriginalLessonRelation() throws Exception {
    var fixture = fixture("2026-06-08", "1.00", "3.00", null, false);
    assertThat(swap(fixture, UUID.randomUUID(), "家长申请换到进度更快的班").overCapacity()).isFalse();
    var journal = asActor(OPS, () -> swaps.journal(SCHOOL, "2026-06-01", "2026-06-30"));
    assertThat(journal.from()).isEqualTo("2026-06-01");
    assertThat(journal.overCapacityAllowed()).isFalse();
    LessonSwapView row = journal.swaps().getFirst();
    assertThat(row.studentName()).startsWith("换课学员");
    assertThat(row.sourceClassName()).startsWith("换出班");
    assertThat(row.sourceLessonDate()).isEqualTo("2026-06-08");
    assertThat(row.sourceHours()).isEqualByComparingTo("1.00");
    assertThat(row.targetClassName()).startsWith("换入班");
    assertThat(row.targetLessonDate()).isEqualTo("2027-03-10");
    assertThat(row.targetHours()).isEqualByComparingTo("3.00");
    assertThat(row.hoursDelta()).isEqualByComparingTo("2.00");
    assertThat(row.amountDelta()).isEqualByComparingTo("200.00");
    assertThat(row.overCapacity()).isFalse();
    assertThat(row.operatorLogin()).isEqualTo(OPS.toString());
    assertThat(row.reason()).isEqualTo("家长申请换到进度更快的班");
    assertThat(row.operatedAt()).isNotBlank();
    var csv = asActor(OPS, () -> swaps.exportCsv(SCHOOL, "2026-06-01", "2026-06-30"));
    assertThat(csv).contains("换课单号,学员").contains(row.studentName()).contains("家长申请换到进度更快的班");
    // 只有查看权限的账号也能查与导出；无权限账号被拒。
    assertThat(asActor(VIEWER, () -> swaps.journal(SCHOOL, "2026-06-01", "2026-06-30")).swaps())
        .hasSize(1);
    assertThatThrownBy(
            () -> asActor(NOBODY, () -> swaps.journal(SCHOOL, "2026-06-01", "2026-06-30")))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(OPS, () -> swaps.journal(OTHER_SCHOOL, "2026-06-01", "2026-06-30")))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("换课查看权限");
    assertThatThrownBy(() -> asActor(OPS, () -> swaps.journal(SCHOOL, "2026-07-01", "2026-06-01")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("起始日期不能晚于结束日期");
    assertThatThrownBy(() -> asActor(OPS, () -> swaps.journal(SCHOOL, "2025-01-01", "2026-12-31")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("366");
  }
}
