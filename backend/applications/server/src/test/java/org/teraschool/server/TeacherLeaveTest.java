package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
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
 * 教师休假审批（F16-01）：申请、额度、审批生成排课占用、撤销恢复与幂等重放。
 *
 * <p>占用直接写 {@code teaching.resource_block}，因此“供排课判断”用既有排课预览验证：审批通过后该日
 * 不可用，撤销后恢复可用。额度只在维护了年度额度时校验，未维护时按旧系统语义不限制。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TeacherLeaveTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      ROOM = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      TEACHER2 = UUID.randomUUID(),
      SELF = UUID.randomUUID(),
      UNLINKED = UUID.randomUUID();

  @Autowired TeacherLeaveOperations leaves;
  @Autowired TeachingCommands teaching;
  @Autowired SchedulingOperations scheduling;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "休假机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','休假学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','别校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'休假课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'休假老师')",
        TEACHER,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'同校另一位老师')",
        TEACHER2,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.room(id,tenant_id,school_id,name,capacity) values (?,?,?,'休假教室',20)",
        ROOM,
        TENANT,
        SCHOOL);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        OPS,
        TENANT,
        "leave-ops",
        encoder.encode(UUID.randomUUID().toString()));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        VIEWER,
        TENANT,
        "leave-viewer",
        encoder.encode(UUID.randomUUID().toString()));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        SELF,
        TENANT,
        "leave-self",
        encoder.encode(UUID.randomUUID().toString()));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        UNLINKED,
        TENANT,
        "leave-unlinked",
        encoder.encode(UUID.randomUUID().toString()));
    // 本人入口靠 employee.account_id 关联：SELF 绑定休假老师，UNLINKED 不绑定任何教师。
    var selfEmployee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        selfEmployee,
        TENANT,
        SCHOOL,
        "休假老师",
        SELF);
    update("update organization.teacher set employee_id=? where id=?", selfEmployee, TEACHER);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        "未关联老师账号",
        UNLINKED);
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
    for (var action : new String[] {"TEACHING_SELF_READ"})
      for (var account : new UUID[] {SELF, UNLINKED})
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
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  UUID newClass() {
    var created =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "休假班" + UUID.randomUUID())));
    activateTestClass(created.id());
    return created.id();
  }

  static ScheduleRule rule(LocalDate day) {
    return new ScheduleRule(
        day.toString(),
        day.toString(),
        List.of(day.getDayOfWeek().getValue()),
        "09:00",
        "10:00",
        "1.00",
        null,
        null,
        "课",
        TEACHER,
        ROOM);
  }

  private LeaveBalanceRow balanceRow(UUID teacher, int year, String type) {
    return asActor(OPS, () -> leaves.leaveBalance(SCHOOL, teacher, year)).rows().stream()
        .filter(row -> row.leaveType().equals(type))
        .findFirst()
        .orElseThrow();
  }

  private List<ResourceBlockView> blocksOn(LocalDate day, boolean includeRevoked) {
    return asActor(
            OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), includeRevoked))
        .stream()
        .filter(block -> TEACHER.equals(teacherOf(block)))
        .toList();
  }

  private static UUID teacherOf(ResourceBlockView block) {
    return block.teacherId();
  }

  @Test
  void approvedLeaveBlocksSchedulingAndCancelRestoresIt() {
    var day = LocalDate.now().plusDays(14);
    var classId = newClass();
    var before = asActor(OPS, () -> scheduling.preview(classId, rule(day)));
    assertThat(before.total()).isEqualTo(1);
    assertThat(before.available()).isEqualTo(1);

    var entitlement =
        asActor(
            OPS,
            () ->
                leaves.setEntitlement(
                    new SetLeaveEntitlement(
                        SCHOOL,
                        TEACHER,
                        "ANNUAL",
                        day.getYear(),
                        new BigDecimal("5"),
                        "年度年假",
                        UUID.randomUUID())));
    assertThat(entitlement.allottedDays()).isEqualByComparingTo("5");

    var created =
        asActor(
            OPS,
            () ->
                leaves.submitLeave(
                    new CreateTeacherLeave(
                        SCHOOL,
                        TEACHER,
                        "ANNUAL",
                        day.toString(),
                        day.toString(),
                        null,
                        null,
                        "年假出行",
                        UUID.randomUUID())));
    assertThat(created.status()).isEqualTo("PENDING");
    assertThat(created.occupancyBlockIds()).isEmpty();
    assertThat(created.teacherName()).isEqualTo("休假老师");
    assertThat(balanceRow(TEACHER, day.getYear(), "ANNUAL").pendingDays())
        .isEqualByComparingTo("1");

    var approved =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    created.id(), new DecideTeacherLeave("APPROVED", "同意", UUID.randomUUID())));
    assertThat(approved.status()).isEqualTo("APPROVED");
    assertThat(approved.occupancyBlockIds()).hasSize(1);
    assertThat(approved.decisionNote()).isEqualTo("同意");
    assertThat(approved.decidedBy()).isNotNull();
    assertThat(balanceRow(TEACHER, day.getYear(), "ANNUAL").approvedDays())
        .isEqualByComparingTo("1");

    var blocks = blocksOn(day, false);
    assertThat(blocks)
        .singleElement()
        .satisfies(
            block -> {
              assertThat(block.reason()).isEqualTo("教师休假：年假");
              assertThat(block.revoked()).isFalse();
              assertThat(block.teacherId()).isEqualTo(TEACHER);
            });
    var blocked = asActor(OPS, () -> scheduling.preview(classId, rule(day)));
    assertThat(blocked.available()).isZero();
    assertThat(blocked.slots())
        .singleElement()
        .satisfies(
            slot -> {
              assertThat(slot.available()).isFalse();
              assertThat(slot.reason()).isEqualTo("TEACHER_UNAVAILABLE");
            });

    var cancelled =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    created.id(), new DecideTeacherLeave("CANCELLED", "教师撤回", UUID.randomUUID())));
    assertThat(cancelled.status()).isEqualTo("CANCELLED");
    assertThat(cancelled.occupancyBlockIds()).isEmpty();
    assertThat(blocksOn(day, false)).isEmpty();
    assertThat(blocksOn(day, true))
        .singleElement()
        .satisfies(block -> assertThat(block.revoked()).isTrue());
    var restored = asActor(OPS, () -> scheduling.preview(classId, rule(day)));
    assertThat(restored.available()).isEqualTo(1);
  }

  @Test
  void replayReturnsSameResultAndDifferentFactsMismatch() {
    var day = LocalDate.now().plusDays(31);
    var request = UUID.randomUUID();
    var command =
        new CreateTeacherLeave(
            SCHOOL, TEACHER, "SICK", day.toString(), day.toString(), null, null, "感冒", request);
    var first = asActor(OPS, () -> leaves.submitLeave(command));
    var replay = asActor(OPS, () -> leaves.submitLeave(command));
    assertThat(replay.id()).isEqualTo(first.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.submitLeave(
                            new CreateTeacherLeave(
                                SCHOOL,
                                TEACHER,
                                "SICK",
                                day.toString(),
                                day.toString(),
                                null,
                                null,
                                "高烧",
                                request))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    var approveRequest = UUID.randomUUID();
    var approved =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    first.id(), new DecideTeacherLeave("APPROVED", "同意", approveRequest)));
    var approveReplay =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    first.id(), new DecideTeacherLeave("APPROVED", "同意", approveRequest)));
    assertThat(approveReplay.occupancyBlockIds()).isEqualTo(approved.occupancyBlockIds());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.decideLeave(
                            first.id(), new DecideTeacherLeave("REJECTED", "同意", approveRequest))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    var cancelRequest = UUID.randomUUID();
    var cancelled =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    first.id(), new DecideTeacherLeave("CANCELLED", "撤回", cancelRequest)));
    assertThat(cancelled.status()).isEqualTo("CANCELLED");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.decideLeave(
                            first.id(),
                            new DecideTeacherLeave("APPROVED", "再批", UUID.randomUUID()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_LEAVE_NOT_PENDING");

    var entitlementRequest = UUID.randomUUID();
    var entitlement =
        asActor(
            OPS,
            () ->
                leaves.setEntitlement(
                    new SetLeaveEntitlement(
                        SCHOOL,
                        TEACHER,
                        "ANNUAL",
                        day.getYear(),
                        new BigDecimal("10"),
                        "年假",
                        entitlementRequest)));
    var entitlementReplay =
        asActor(
            OPS,
            () ->
                leaves.setEntitlement(
                    new SetLeaveEntitlement(
                        SCHOOL,
                        TEACHER,
                        "ANNUAL",
                        day.getYear(),
                        new BigDecimal("10"),
                        "年假",
                        entitlementRequest)));
    assertThat(entitlementReplay.id()).isEqualTo(entitlement.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.setEntitlement(
                            new SetLeaveEntitlement(
                                SCHOOL,
                                TEACHER,
                                "ANNUAL",
                                day.getYear(),
                                new BigDecimal("12"),
                                "年假",
                                entitlementRequest))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void maintainedQuotaRejectsOverdrawButRejectIsAllowed() {
    var day = LocalDate.now().plusDays(45);
    var rangeEnd = day.plusDays(1);
    asActor(
        OPS,
        () ->
            leaves.setEntitlement(
                new SetLeaveEntitlement(
                    SCHOOL,
                    TEACHER,
                    "SICK",
                    day.getYear(),
                    new BigDecimal("1.5"),
                    "病假额度",
                    UUID.randomUUID())));
    var created =
        asActor(
            OPS,
            () ->
                leaves.submitLeave(
                    new CreateTeacherLeave(
                        SCHOOL,
                        TEACHER,
                        "SICK",
                        day.toString(),
                        rangeEnd.toString(),
                        null,
                        null,
                        "住院",
                        UUID.randomUUID())));
    assertThat(balanceRow(TEACHER, day.getYear(), "SICK").pendingDays()).isEqualByComparingTo("2");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.decideLeave(
                            created.id(),
                            new DecideTeacherLeave("APPROVED", "同意", UUID.randomUUID()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_LEAVE_QUOTA_EXCEEDED");
    assertThat(blocksOn(day, true)).isEmpty();

    var rejected =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    created.id(), new DecideTeacherLeave("REJECTED", "超额度", UUID.randomUUID())));
    assertThat(rejected.status()).isEqualTo("REJECTED");
    assertThat(rejected.occupancyBlockIds()).isEmpty();
    assertThat(balanceRow(TEACHER, day.getYear(), "SICK").pendingDays()).isZero();
  }

  @Test
  void halfDayLeaveCountsHalfAndIsValidated() {
    var day = LocalDate.now().plusDays(52);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.submitLeave(
                            new CreateTeacherLeave(
                                SCHOOL,
                                TEACHER,
                                "PERSONAL",
                                day.toString(),
                                day.plusDays(1).toString(),
                                "09:00",
                                "12:00",
                                "跨天半天",
                                UUID.randomUUID()))))
        .isInstanceOf(IllegalArgumentException.class);
    var created =
        asActor(
            OPS,
            () ->
                leaves.submitLeave(
                    new CreateTeacherLeave(
                        SCHOOL,
                        TEACHER,
                        "PERSONAL",
                        day.toString(),
                        day.toString(),
                        "09:00",
                        "12:00",
                        "上午办事",
                        UUID.randomUUID())));
    assertThat(created.startsAt()).isEqualTo("09:00");
    assertThat(created.endsAt()).isEqualTo("12:00");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.submitLeave(
                            new CreateTeacherLeave(
                                SCHOOL,
                                TEACHER,
                                "PERSONAL",
                                day.toString(),
                                day.toString(),
                                null,
                                null,
                                "重复登记",
                                UUID.randomUUID()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_LEAVE_OVERLAP");
    var approved =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    created.id(), new DecideTeacherLeave("APPROVED", "同意", UUID.randomUUID())));
    assertThat(approved.occupancyBlockIds()).hasSize(1);
    assertThat(blocksOn(day, false))
        .singleElement()
        .satisfies(
            block -> {
              assertThat(block.startsAt()).isEqualTo("09:00");
              assertThat(block.endsAt()).isEqualTo("12:00");
            });
  }

  @Test
  void existingOccupancyBlocksApproval() {
    var day = LocalDate.now().plusDays(59);
    asActor(
        OPS,
        () ->
            scheduling.createBlock(
                new ResourceBlock(
                    SCHOOL, TEACHER, null, day.toString(), "08:00", "12:00", "教师活动")));
    var created =
        asActor(
            OPS,
            () ->
                leaves.submitLeave(
                    new CreateTeacherLeave(
                        SCHOOL,
                        TEACHER,
                        "OTHER",
                        day.toString(),
                        day.toString(),
                        null,
                        null,
                        "冲突测试",
                        UUID.randomUUID())));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.decideLeave(
                            created.id(),
                            new DecideTeacherLeave("APPROVED", "同意", UUID.randomUUID()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_LEAVE_OCCUPIED");
    var stillPending =
        asActor(
            OPS, () -> leaves.leaves(SCHOOL, day.toString(), day.toString(), "PENDING", TEACHER));
    assertThat(stillPending)
        .singleElement()
        .satisfies(view -> assertThat(view.status()).isEqualTo("PENDING"));
  }

  @Test
  void permissionScopeAndValidationAreEnforced() {
    var day = LocalDate.now().plusDays(62);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        leaves.submitLeave(
                            new CreateTeacherLeave(
                                SCHOOL,
                                TEACHER,
                                "PERSONAL",
                                day.toString(),
                                day.toString(),
                                null,
                                null,
                                "只读越权",
                                UUID.randomUUID()))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(VIEWER, () -> leaves.leaves(OTHER_SCHOOL, "", "", null, null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(VIEWER, () -> leaves.leaveBalance(OTHER_SCHOOL, TEACHER, day.getYear())))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.submitLeave(
                            new CreateTeacherLeave(
                                SCHOOL,
                                UUID.randomUUID(),
                                "PERSONAL",
                                day.toString(),
                                day.toString(),
                                null,
                                null,
                                "教师不存在",
                                UUID.randomUUID()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_NOT_FOUND");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.submitLeave(
                            new CreateTeacherLeave(
                                SCHOOL,
                                TEACHER,
                                "VACATION",
                                day.toString(),
                                day.toString(),
                                null,
                                null,
                                "假类型",
                                UUID.randomUUID()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("TEACHER_LEAVE_TYPE_INVALID");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        leaves.leaves(
                            SCHOOL, day.toString(), day.minusDays(1).toString(), null, null)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /** 只持 TEACHING_SELF_READ 的教师账号：只能登记与查看本人休假，审批与额度仍归教务。 */
  @Test
  void teacherAccountOnlyManagesOwnLeave() {
    var day = LocalDate.now().plusDays(7);
    var created =
        asActor(
            SELF,
            () ->
                leaves.submitLeave(
                    new CreateTeacherLeave(
                        SCHOOL,
                        null,
                        "PERSONAL",
                        day.toString(),
                        day.toString(),
                        null,
                        null,
                        "本人请假",
                        UUID.randomUUID())));
    assertThat(created.teacherId()).isEqualTo(TEACHER);
    assertThat(created.status()).isEqualTo("PENDING");
    assertThat(created.reason()).isEqualTo("本人请假");
    assertThat(
            asActor(SELF, () -> leaves.leaves(SCHOOL, day.toString(), day.toString(), null, null)))
        .singleElement()
        .satisfies(view -> assertThat(view.teacherId()).isEqualTo(TEACHER));
    var balance = asActor(SELF, () -> leaves.leaveBalance(SCHOOL, null, day.getYear()));
    assertThat(balance.teacherId()).isEqualTo(TEACHER);
    assertThat(balance.teacherName()).isEqualTo("休假老师");
    assertThatThrownBy(
            () ->
                asActor(
                    SELF,
                    () ->
                        leaves.submitLeave(
                            new CreateTeacherLeave(
                                SCHOOL,
                                TEACHER2,
                                "PERSONAL",
                                day.plusDays(1).toString(),
                                day.plusDays(1).toString(),
                                null,
                                null,
                                "替别人请",
                                UUID.randomUUID()))))
        .isInstanceOf(TeacherSelfUnavailableException.class)
        .hasMessageContaining("只能登记或查看本人休假");
    assertThatThrownBy(() -> asActor(UNLINKED, () -> leaves.leaves(SCHOOL, "", "", null, null)))
        .isInstanceOf(TeacherSelfUnavailableException.class)
        .hasMessageContaining("未关联");
    assertThatThrownBy(
            () ->
                asActor(
                    SELF,
                    () ->
                        leaves.decideLeave(
                            created.id(),
                            new DecideTeacherLeave("APPROVED", "本人自批", UUID.randomUUID()))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    SELF,
                    () ->
                        leaves.setEntitlement(
                            new SetLeaveEntitlement(
                                SCHOOL,
                                TEACHER,
                                "PERSONAL",
                                day.getYear(),
                                BigDecimal.TEN,
                                "本人改额度",
                                UUID.randomUUID()))))
        .isInstanceOf(AccessDeniedException.class);
  }

  /** 休假派生的不可用时间不能从「资源不可用」页手工撤销，只能回休假页撤销。 */
  @Test
  void derivedBlockCannotBeDeletedFromSchedulingPage() {
    var day = LocalDate.now().plusDays(8);
    var created =
        asActor(
            OPS,
            () ->
                leaves.submitLeave(
                    new CreateTeacherLeave(
                        SCHOOL,
                        TEACHER,
                        "PERSONAL",
                        day.toString(),
                        day.toString(),
                        null,
                        null,
                        "派生占用",
                        UUID.randomUUID())));
    var approved =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    created.id(), new DecideTeacherLeave("APPROVED", "同意", UUID.randomUUID())));
    assertThat(approved.occupancyBlockIds()).hasSize(1);
    var blockId = approved.occupancyBlockIds().getFirst();
    assertThatThrownBy(() -> asActor(OPS, () -> scheduling.deleteBlock(blockId)))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("TEACHING_BLOCK_DERIVED_BY_LEAVE");
    assertThat(blocksOn(day, false)).hasSize(1);
    var cancelled =
        asActor(
            OPS,
            () ->
                leaves.decideLeave(
                    created.id(), new DecideTeacherLeave("CANCELLED", "改期", UUID.randomUUID())));
    assertThat(cancelled.status()).isEqualTo("CANCELLED");
    assertThat(blocksOn(day, false)).isEmpty();
  }
}
