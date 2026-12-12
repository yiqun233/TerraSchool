package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.*;
import org.teraschool.teaching.api.TeacherLeaveOperations.*;

/**
 * 教师活动与非教务课时（F16-02）：按小时或固定额计算酬劳、有效课时统计、占用冲突、撤销与幂等。
 *
 * <p>活动登记同时写 {@code teaching.resource_block} 阻止排课；酬劳报表只统计未撤销的活动， 有效课时只累加 counts_as_teaching
 * 的活动，并带出同期已批准休假天数。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TeacherActivityPayrollTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID();

  @Autowired TeacherLeaveOperations leaves;
  @Autowired SchedulingOperations scheduling;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "活动机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','活动学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','别校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'活动老师')",
        TEACHER,
        TENANT,
        SCHOOL);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        OPS,
        TENANT,
        "activity-ops",
        encoder.encode(UUID.randomUUID().toString()));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        VIEWER,
        TENANT,
        "activity-viewer",
        encoder.encode(UUID.randomUUID().toString()));
    for (var action : new String[] {"TEACHING_READ", "TEACHING_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL,
        "TEACHING_READ");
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

  /** 登记一条活动；时间、酬劳方式与费率由调用方给全。 */
  private TeacherActivityView record(
      String type,
      String title,
      LocalDate day,
      String startsAt,
      String endsAt,
      boolean counts,
      String payMode,
      String hourlyRate,
      String flatAmount) {
    return asActor(
        OPS,
        () ->
            leaves.recordActivity(
                new CreateTeacherActivity(
                    SCHOOL,
                    TEACHER,
                    type,
                    title,
                    day.toString(),
                    startsAt,
                    endsAt,
                    counts,
                    payMode,
                    hourlyRate == null ? null : new BigDecimal(hourlyRate),
                    flatAmount == null ? null : new BigDecimal(flatAmount),
                    null,
                    UUID.randomUUID())));
  }

  private List<ResourceBlockView> blocksOn(LocalDate day, boolean includeRevoked) {
    return asActor(
            OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), includeRevoked))
        .stream()
        .filter(block -> TEACHER.equals(block.teacherId()))
        .toList();
  }

  private PayrollReport payroll(LocalDate from, LocalDate to) {
    return asActor(OPS, () -> leaves.payroll(SCHOOL, from.toString(), to.toString()));
  }

  @Test
  void hourlyAndFlatActivitiesFeedPayroll() {
    var firstDay = LocalDate.now().plusDays(20);
    var secondDay = firstDay.plusDays(1);
    var hourly =
        record("TRAINING", "教研培训", firstDay, "09:00", "11:00", true, "HOURLY", "100", null);
    assertThat(hourly.payMode()).isEqualTo("HOURLY");
    assertThat(hourly.hours()).isEqualByComparingTo("2");
    assertThat(hourly.payAmount()).isEqualByComparingTo("200");
    assertThat(hourly.countsAsTeaching()).isTrue();
    assertThat(hourly.status()).isEqualTo("RECORDED");
    assertThat(hourly.occupancyBlockId()).isNotNull();
    assertThat(hourly.teacherName()).isEqualTo("活动老师");
    assertThat(blocksOn(firstDay, false))
        .singleElement()
        .satisfies(
            block -> {
              assertThat(block.reason()).isEqualTo("教师活动：教研培训");
              assertThat(block.startsAt()).isEqualTo("09:00");
              assertThat(block.revoked()).isFalse();
            });

    var flat = record("MEETING", "家长会", secondDay, "14:00", "16:00", false, "FLAT", null, "150");
    assertThat(flat.payAmount()).isEqualByComparingTo("150");
    assertThat(flat.flatAmount()).isEqualByComparingTo("150");
    assertThat(flat.hours()).isEqualByComparingTo("2");

    var report = payroll(firstDay, secondDay);
    assertThat(report.rows())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.teacherId()).isEqualTo(TEACHER);
              assertThat(row.teacherName()).isEqualTo("活动老师");
              assertThat(row.activityCount()).isEqualTo(2);
              assertThat(row.payTotal()).isEqualByComparingTo("350");
              assertThat(row.teachingHours()).isEqualByComparingTo("2");
              assertThat(row.leaveDays()).isEqualByComparingTo("0");
            });
    assertThat(report.totalPay()).isEqualByComparingTo("350");
    assertThat(report.totalTeachingHours()).isEqualByComparingTo("2");

    var leaveDay = secondDay.plusDays(1);
    var leave =
        asActor(
            OPS,
            () ->
                leaves.submitLeave(
                    new CreateTeacherLeave(
                        SCHOOL,
                        TEACHER,
                        "PERSONAL",
                        leaveDay.toString(),
                        leaveDay.toString(),
                        null,
                        null,
                        "办事",
                        UUID.randomUUID())));
    asActor(
        OPS,
        () ->
            leaves.decideLeave(
                leave.id(), new DecideTeacherLeave("APPROVED", "同意", UUID.randomUUID())));
    assertThat(payroll(firstDay, leaveDay).rows())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.leaveDays()).isEqualByComparingTo("1");
              assertThat(row.activityCount()).isEqualTo(2);
            });
  }

  @Test
  void overlappingSecondActivityIsRejected() {
    var day = LocalDate.now().plusDays(25);
    record("DUTY", "值勤", day, "09:00", "12:00", false, "FLAT", null, "50");
    assertThatThrownBy(
            () -> record("MEETING", "年级会", day, "11:00", "13:00", false, "FLAT", null, "50"))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_ACTIVITY_OCCUPIED");
    assertThat(blocksOn(day, false)).hasSize(1);
    var listed =
        asActor(OPS, () -> leaves.activities(SCHOOL, day.toString(), day.toString(), TEACHER));
    assertThat(listed).hasSize(1);
  }

  @Test
  void replayIsIdempotentAndCancelRemovesFromPayroll() {
    var day = LocalDate.now().plusDays(28);
    var request = UUID.randomUUID();
    var command =
        new CreateTeacherActivity(
            SCHOOL,
            TEACHER,
            "TRAINING",
            "专题培训",
            day.toString(),
            "09:00",
            "10:00",
            true,
            "HOURLY",
            new BigDecimal("120"),
            null,
            "半天培训",
            request);
    var first = asActor(OPS, () -> leaves.recordActivity(command));
    var replay = asActor(OPS, () -> leaves.recordActivity(command));
    assertThat(replay.id()).isEqualTo(first.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.recordActivity(
                            new CreateTeacherActivity(
                                SCHOOL,
                                TEACHER,
                                "TRAINING",
                                "专题培训（改）",
                                day.toString(),
                                "09:00",
                                "10:00",
                                true,
                                "HOURLY",
                                new BigDecimal("120"),
                                null,
                                "半天培训",
                                request))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(payroll(day, day).totalPay()).isEqualByComparingTo("120");
    // 活动派生的不可用时间只能回活动页撤销，不能从资源不可用页手工撤销。
    assertThatThrownBy(() -> asActor(OPS, () -> scheduling.deleteBlock(first.occupancyBlockId())))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("TEACHING_BLOCK_DERIVED_BY_LEAVE");

    asActor(
        OPS,
        () -> {
          leaves.cancelActivity(first.id());
          return null;
        });
    assertThat(blocksOn(day, false)).isEmpty();
    assertThat(blocksOn(day, true))
        .singleElement()
        .satisfies(block -> assertThat(block.revoked()).isTrue());
    assertThat(payroll(day, day).rows()).isEmpty();
    assertThat(
            asActor(OPS, () -> leaves.activities(SCHOOL, day.toString(), day.toString(), TEACHER)))
        .singleElement()
        .satisfies(view -> assertThat(view.status()).isEqualTo("CANCELLED"));
    // 撤销是幂等的：再次撤销不报错，也不会重复记工时
    asActor(
        OPS,
        () -> {
          leaves.cancelActivity(first.id());
          return null;
        });
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> {
                      leaves.cancelActivity(UUID.randomUUID());
                      return null;
                    }))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_ACTIVITY_NOT_FOUND");
  }

  @Test
  void permissionScopeAndValidationAreEnforced() {
    var day = LocalDate.now().plusDays(33);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        leaves.recordActivity(
                            new CreateTeacherActivity(
                                SCHOOL,
                                TEACHER,
                                "DUTY",
                                "只读越权",
                                day.toString(),
                                "09:00",
                                "10:00",
                                false,
                                "FLAT",
                                null,
                                new BigDecimal("10"),
                                null,
                                UUID.randomUUID()))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(VIEWER, () -> leaves.payroll(OTHER_SCHOOL, day.toString(), day.toString())))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> record("MEMO", "未知类型", day, "09:00", "10:00", false, "FLAT", null, "10"))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_ACTIVITY_TYPE_INVALID");
    assertThatThrownBy(
            () -> record("DUTY", "未知酬劳方式", day, "09:00", "10:00", false, "BONUS", null, "10"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> record("DUTY", "缺费率", day, "09:00", "10:00", false, "HOURLY", null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("小时酬劳");
    assertThatThrownBy(
            () -> record("DUTY", "时间倒置", day, "11:00", "10:00", false, "FLAT", null, "10"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS, () -> leaves.payroll(SCHOOL, day.toString(), day.minusDays(1).toString())))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
