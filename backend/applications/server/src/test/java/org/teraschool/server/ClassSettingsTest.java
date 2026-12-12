package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Supplier;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.*;
import org.teraschool.teaching.api.ClassSettingsOperations.*;

/** 班级设置、名册统计与重新开班：覆盖设置修改与版本冲突、责任人校验、计划续期边界、名册统计与退出证据、 课程计划集合替换、教师候选限制自动排课、取消影响预览，以及转班/取消留下的退出证据。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClassSettingsTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      EXTRA_CURRICULUM = UUID.randomUUID(),
      FOREIGN_CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      ROOM = UUID.randomUUID(),
      TEACHER_EMPLOYEE = UUID.randomUUID(),
      TEACHER_RESOURCE = UUID.randomUUID(),
      CANDIDATE_EMPLOYEE = UUID.randomUUID(),
      CANDIDATE_RESOURCE = UUID.randomUUID(),
      FOREIGN_EMPLOYEE = UUID.randomUUID(),
      FOREIGN_TEACHER = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NO_ACCESS = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  /** 候选甲排在候选乙之前，自动排课默认选甲；把候选限制为乙即可证明候选表生效。 */
  static final String CANDIDATE_A = "AAA候选老师";

  static final String CANDIDATE_B = "ZZZ候选老师";
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

  @Autowired ClassSettingsOperations settings;
  @Autowired TeachingCommands commands;
  @Autowired TeachingQueries queries;
  @Autowired SchedulingOperations scheduling;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "班级设置机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','设置学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','他校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        CURRICULUM,
        TENANT,
        SCHOOL,
        "设置主课程");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        EXTRA_CURRICULUM,
        TENANT,
        SCHOOL,
        "设置扩展课程");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        FOREIGN_CURRICULUM,
        TENANT,
        OTHER_SCHOOL,
        "他校课程");
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'设置产品',1)",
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
        Map.of(TEACHER, "settings-teacher", READER, "settings-reader", NO_ACCESS, "settings-nobody")
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue() + "-" + entry.getKey().toString().substring(0, 6),
          encoder.encode(PASSWORD));
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id)"
            + " values (?,?,?,'设置教师',?)",
        TEACHER_EMPLOYEE,
        TENANT,
        SCHOOL,
        TEACHER);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,employee_id,name)"
            + " values (?,?,?,?,?)",
        TEACHER_RESOURCE,
        TENANT,
        SCHOOL,
        TEACHER_EMPLOYEE,
        CANDIDATE_A);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name) values (?,?,?,'候选教师')",
        CANDIDATE_EMPLOYEE,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,employee_id,name)"
            + " values (?,?,?,?,?)",
        CANDIDATE_RESOURCE,
        TENANT,
        SCHOOL,
        CANDIDATE_EMPLOYEE,
        CANDIDATE_B);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name) values (?,?,?,'他校教师')",
        FOREIGN_EMPLOYEE,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,employee_id,name)"
            + " values (?,?,?,?,?)",
        FOREIGN_TEACHER,
        TENANT,
        OTHER_SCHOOL,
        FOREIGN_EMPLOYEE,
        "他校老师");
    update(
        "insert into organization.room(id,tenant_id,school_id,name) values (?,?,?,'设置教室')",
        ROOM,
        TENANT,
        SCHOOL);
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
    // 退班与转班都走审批闸门，零金额需要 free_below 大于 0 才免批。
    for (var action : new String[] {"ENROLLMENT_WITHDRAWAL", "ENROLLMENT_TRANSFER"})
      update(
          "insert into approval.policy(tenant_id,school_id,action,free_below,active)"
              + " values (?,?,?,100.00,true)",
          TENANT,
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

  /** 班级名带随机后缀，避免同一库重复执行用例撞同校唯一约束。 */
  String unique(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
  }

  UUID activeEnrollment() {
    var id = UUID.randomUUID();
    var student = UUID.randomUUID();
    exec(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "CS" + id.toString().replace("-", "").substring(0, 6),
        "设置学员" + id.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    exec(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,service_fee,"
            + "settlement_mode,status)"
            + " values (?,?,?,?,?,?,'设置主课程','设置产品',1000.00,10.00,0,1,'ACTIVE')",
        id,
        TENANT,
        SCHOOL,
        student,
        PRODUCT,
        PRICE);
    exec(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount)"
            + " values (?,?,'ORIGINAL',1000.00)",
        TENANT,
        id);
    exec(
        "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount)"
            + " values (?,?,?,10.00,1000.00)",
        TENANT,
        id,
        CURRICULUM);
    return id;
  }

  ClassView newClass(String name) {
    return newClass(name, null, null, null);
  }

  ClassView newClass(String name, Integer capacity, String beginsOn, String endsOn) {
    return asActor(
        TEACHER,
        () ->
            commands.createClass(
                new CreateClass(
                    UUID.randomUUID(),
                    SCHOOL,
                    CURRICULUM,
                    name,
                    "NORMAL",
                    false,
                    capacity,
                    null,
                    beginsOn,
                    endsOn)));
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

  UUID lesson(UUID classId, String date, UUID curriculumId, String status) {
    var id = UUID.randomUUID();
    exec(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,hours,"
            + "status,curriculum_id) values (?,?,?,?,'09:00','10:00',1.00,?,?)",
        id,
        TENANT,
        classId,
        LocalDate.parse(date),
        status,
        curriculumId);
    return id;
  }

  void preassign(UUID classId, UUID enrollmentId) {
    exec(
        "insert into teaching.class_preassignment(tenant_id,school_id,enrollment_id,class_id,"
            + "request_id,fingerprint,created_by) values (?,?,?,?,?,?,?)",
        TENANT,
        SCHOOL,
        enrollmentId,
        classId,
        UUID.randomUUID(),
        "0".repeat(64),
        TEACHER);
  }

  long version(UUID classId) {
    return asActor(TEACHER, () -> settings.classSettings(classId).version());
  }

  List<String> optionNames(UUID classId) {
    return asActor(
            TEACHER,
            () ->
                queries.teacherOptions(
                    classId,
                    LocalDate.now(ZONE).plusDays(1).toString(),
                    "09:00",
                    "10:00",
                    CURRICULUM))
        .stream()
        .map(TeacherOption::name)
        .toList();
  }

  ScheduleRule autoRule(String startDate) {
    return new ScheduleRule(
        startDate,
        LocalDate.parse(startDate).plusDays(6).toString(),
        List.of(1, 2, 3, 4, 5, 6, 7),
        "09:00",
        "10:00",
        "1.00",
        null,
        null,
        "候选过滤课次",
        null,
        null,
        true);
  }

  void assertConflict(ThrowingCallable call, String code) {
    assertThatThrownBy(call).isInstanceOf(TeachingConflict.class).hasMessage(code);
  }

  void exec(String sql, Object... args) {
    try {
      update(sql, args);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  String text(String sql, Object... args) {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (var i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      var r = s.executeQuery();
      r.next();
      return r.getString(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  String loginOf(UUID account) {
    return text("select login from identity.account where id=?", account);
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

  Object membershipColumn(UUID classId, UUID enrollmentId, String column) {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select "
                    + column
                    + " from teaching.enrollment_class where class_id=? and enrollment_id=?")) {
      s.setObject(1, classId);
      s.setObject(2, enrollmentId);
      var r = s.executeQuery();
      r.next();
      return r.getObject(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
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

  long count(String sql, Object... args) {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (var i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  long auditCount(UUID resourceId, String action) {
    return count(
        "select count(*) from audit.teaching_event where resource_id=? and action=?",
        resourceId,
        action);
  }

  long changeCount(UUID classId, String changeKind) {
    return count(
        "select count(*) from teaching.class_curriculum_change where class_id=? and change_kind=?",
        classId,
        changeKind);
  }

  /**
   * 造一张已通过的退班审批单。
   *
   * <p>退班写入 class_withdrawal 时 approval_id 非空且外键指向 approval.request，免批策略只跳过审批校验，不豁免这两条约束。
   */
  UUID approvedWithdrawal(UUID enrollmentId) {
    var approvalId = UUID.randomUUID();
    exec(
        "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,reason,status,"
            + "requested_by,decided_by,decided_at)"
            + " values (?,?,?,'ENROLLMENT_WITHDRAWAL',?,0.00,'退班审批','APPROVED',?,?,CURRENT_TIMESTAMP)",
        approvalId,
        TENANT,
        SCHOOL,
        enrollmentId,
        TEACHER,
        READER);
    return approvalId;
  }

  @Test
  void settingsUpdateKeepsVersionAndIdempotency() {
    var view = review(newClass(unique("设置班")));
    var renamed = unique("改名班");
    var requestId = UUID.randomUUID();
    var updated =
        asActor(
            TEACHER,
            () ->
                settings.updateClassSettings(
                    view.id(),
                    new UpdateClassSettings(
                        requestId, view.version(), renamed, READER.toString(), "家长联系人备注")));
    assertThat(updated.name()).isEqualTo(renamed);
    assertThat(updated.ownerAccountId()).isEqualTo(READER);
    assertThat(updated.ownerAccountName()).isEqualTo(loginOf(READER));
    assertThat(updated.note()).isEqualTo("家长联系人备注");
    assertThat(updated.status()).isEqualTo("ACTIVE");
    assertThat(updated.version()).isEqualTo(view.version() + 1);

    var readable = asActor(READER, () -> settings.classSettings(view.id()));
    assertThat(readable.note()).isEqualTo("家长联系人备注");
    assertThat(asActor(TEACHER, () -> settings.ownerOptions(view.id())))
        .extracting(OwnerOption::accountId)
        .contains(READER, TEACHER);

    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        settings.updateClassSettings(
                            view.id(),
                            new UpdateClassSettings(
                                UUID.randomUUID(), view.version(), null, null, "越权"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    // 同请求号同载荷重放：不再写审计，返回当前视图。
    var replay =
        asActor(
            TEACHER,
            () ->
                settings.updateClassSettings(
                    view.id(),
                    new UpdateClassSettings(
                        requestId, view.version(), renamed, READER.toString(), "家长联系人备注")));
    assertThat(replay.version()).isEqualTo(updated.version());
    assertThat(auditCount(view.id(), "CLASS_SETTINGS_UPDATED")).isEqualTo(1);

    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.updateClassSettings(
                        view.id(),
                        new UpdateClassSettings(
                            UUID.randomUUID(), view.version(), unique("旧版本"), null, null))),
        "VERSION_CONFLICT");
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.updateClassSettings(
                        view.id(),
                        new UpdateClassSettings(
                            requestId,
                            view.version(),
                            unique("换名"),
                            READER.toString(),
                            "家长联系人备注"))),
        "IDEMPOTENCY_MISMATCH");

    // 责任人传空串表示清空，null 表示不改。
    var cleared =
        asActor(
            TEACHER,
            () ->
                settings.updateClassSettings(
                    view.id(),
                    new UpdateClassSettings(
                        UUID.randomUUID(), version(view.id()), null, "", null)));
    assertThat(cleared.ownerAccountId()).isNull();
    assertThat(cleared.ownerAccountName()).isNull();
    assertThat(cleared.name()).isEqualTo(renamed);
    assertThat(cleared.note()).isEqualTo("家长联系人备注");

    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        settings.updateClassSettings(
                            view.id(),
                            new UpdateClassSettings(
                                UUID.randomUUID(), version(view.id()), null, "不是账号", null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("责任人账号格式不正确");
  }

  @Test
  void settingsRejectInvalidOwnerAndBlankName() {
    var view = review(newClass(unique("责任人班")));
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        settings.updateClassSettings(
                            view.id(),
                            new UpdateClassSettings(
                                UUID.randomUUID(),
                                view.version(),
                                null,
                                UUID.randomUUID().toString(),
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("责任人必须是本校启用账号");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        settings.updateClassSettings(
                            view.id(),
                            new UpdateClassSettings(
                                UUID.randomUUID(),
                                view.version(),
                                null,
                                NO_ACCESS.toString(),
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("责任人必须在本校具备教务读取权限");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        settings.updateClassSettings(
                            view.id(),
                            new UpdateClassSettings(
                                UUID.randomUUID(), view.version(), "  ", null, null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("班级名称不能为空");
    assertThat(version(view.id())).isEqualTo(view.version());
  }

  @Test
  void extendPlanGuardsAndDoesNotBlockLessons() {
    var draft = newClass(unique("续期班"), 6, "2026-03-02", "2026-03-20");
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.extendClassPlan(
                        draft.id(),
                        new ExtendClassPlan(
                            UUID.randomUUID(), draft.version(), "2026-03-25", "延期"))),
        "CLASS_NOT_ACTIVE");

    var active = review(draft);
    // 结束日之后已有已发布课次，续期不阻断排课。
    lesson(active.id(), "2026-04-01", CURRICULUM, "PUBLISHED");
    var extended =
        asActor(
            TEACHER,
            () ->
                settings.extendClassPlan(
                    active.id(),
                    new ExtendClassPlan(
                        UUID.randomUUID(), active.version(), "2026-03-25", "家长要求延长")));
    assertThat(extended.endsOn()).isEqualTo("2026-03-25");
    assertThat(extended.version()).isEqualTo(active.version() + 1);
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        settings.extendClassPlan(
                            active.id(),
                            new ExtendClassPlan(
                                UUID.randomUUID(), version(active.id()), "2026-03-25", "同日"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("新的结束日期必须晚于当前结束日期");
    assertThatThrownBy(
            () ->
                asActor(
                    TEACHER,
                    () ->
                        settings.extendClassPlan(
                            active.id(),
                            new ExtendClassPlan(
                                UUID.randomUUID(), version(active.id()), "2026-04-01", "  "))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("需要续期原因");
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.extendClassPlan(
                        active.id(),
                        new ExtendClassPlan(
                            UUID.randomUUID(), active.version(), "2026-03-30", "旧版本"))),
        "VERSION_CONFLICT");
    assertThat(auditCount(active.id(), "CLASS_PLAN_EXTENDED")).isEqualTo(1);
  }

  @Test
  void rosterStatsCountsMembersLeftAndProgress() {
    var view = review(newClass(unique("统计班"), 5, null, null));
    addMember(view);
    addMember(view);
    var leftEnrollment = addMember(view);
    asActor(
        TEACHER,
        () ->
            commands.withdrawMember(
                leftEnrollment,
                new WithdrawClassMember(
                    UUID.randomUUID(), view.id(), approvedWithdrawal(leftEnrollment), "家庭搬迁")));
    preassign(view.id(), activeEnrollment());
    asActor(
        TEACHER,
        () ->
            settings.saveCurriculumPlan(
                view.id(),
                new SaveCurriculumPlan(
                    UUID.randomUUID(),
                    version(view.id()),
                    List.of(new CurriculumPlanItem(CURRICULUM, "10.00", 4)))));
    lesson(view.id(), LocalDate.now(ZONE).plusDays(10).toString(), CURRICULUM, "DRAFT");

    var stats = asActor(TEACHER, () -> settings.rosterStats(view.id()));
    assertThat(stats.activeMembers()).isEqualTo(2);
    assertThat(stats.leftMembers()).isEqualTo(1);
    assertThat(stats.pendingMembers()).isEqualTo(1);
    assertThat(stats.capacity()).isEqualTo(5);
    assertThat(stats.remainingSeats()).isEqualTo(3);
    assertThat(stats.leftKinds())
        .extracting(LeftKindCount::leftKind, LeftKindCount::count)
        .containsExactly(tuple("WITHDRAWN", 1));
    assertThat(stats.curricula())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.curriculumId()).isEqualTo(CURRICULUM);
              assertThat(row.plannedLessons()).isEqualTo(4);
              assertThat(row.scheduledLessons()).isEqualTo(1);
            });
  }

  @Test
  void memberHistoryPagesExitedMembership() {
    var view = review(newClass(unique("历史班")));
    var stay = addMember(view);
    var gone = addMember(view);
    asActor(
        TEACHER,
        () ->
            commands.withdrawMember(
                gone,
                new WithdrawClassMember(
                    UUID.randomUUID(), view.id(), approvedWithdrawal(gone), "转去外地")));

    var page = asActor(TEACHER, () -> settings.memberHistory(view.id(), 0, 20));
    assertThat(page.total()).isEqualTo(2);
    assertThat(page.page()).isZero();
    assertThat(page.size()).isEqualTo(20);
    var exited = page.items().stream().filter(row -> !row.active()).findFirst().orElseThrow();
    assertThat(exited.enrollmentId()).isEqualTo(gone);
    assertThat(exited.leftOn()).isEqualTo(LocalDate.now(ZONE).toString());
    assertThat(exited.leftKind()).isEqualTo("WITHDRAWN");
    assertThat(exited.leftReason()).isEqualTo("转去外地");
    var inside = page.items().stream().filter(MemberHistoryEntry::active).findFirst().orElseThrow();
    assertThat(inside.enrollmentId()).isEqualTo(stay);
    assertThat(inside.leftKind()).isNull();
    assertThat(inside.leftOn()).isNull();
    assertThat(asActor(TEACHER, () -> settings.memberHistory(view.id(), 1, 1)).items()).hasSize(1);
    assertThatThrownBy(() -> asActor(TEACHER, () -> settings.memberHistory(view.id(), 0, 201)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("每页条数");
    assertThatThrownBy(() -> asActor(TEACHER, () -> settings.memberHistory(view.id(), -1, 20)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("页码不能为负");
  }

  @Test
  void reopenOnlyClosedClassAndKeepsMembersEnded() {
    var view = newClass(unique("复课班"));
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () -> settings.reopenClass(view.id(), new ReopenClass(UUID.randomUUID(), "复课"))),
        "CLASS_NOT_CLOSED");

    var active = review(view);
    var membership = addMember(active);
    var draft =
        asActor(
            TEACHER,
            () ->
                commands.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        active.id(),
                        "2026-06-01",
                        "09:00",
                        "10:00",
                        CANDIDATE_A,
                        "设置教室",
                        "结班课次",
                        "1.00",
                        TEACHER_RESOURCE,
                        ROOM)));
    var published =
        asActor(
            TEACHER, () -> commands.publishLesson(draft.id(), new LessonVersion(draft.version())));
    asActor(
        TEACHER,
        () ->
            commands.openClass(
                active.id(), new ClassLifecycleCommand(UUID.randomUUID(), version(active.id()))));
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
    var closed =
        asActor(
            TEACHER,
            () ->
                commands.closeClass(
                    active.id(),
                    new ClassLifecycleCommand(UUID.randomUUID(), version(active.id()))));
    assertThat(closed.status()).isEqualTo("CLOSED");
    assertThat(column(active.id(), "closed_at")).isNotNull();
    var ended = asActor(TEACHER, () -> settings.rosterStats(active.id()));
    assertThat(ended.activeMembers()).isZero();
    assertThat(ended.leftKinds()).extracting(LeftKindCount::leftKind).contains("CLASS_CLOSED");
    assertThat(String.valueOf(column(active.id(), "closed_at"))).isNotBlank();

    var requestId = UUID.randomUUID();
    var reopened =
        asActor(
            TEACHER, () -> settings.reopenClass(active.id(), new ReopenClass(requestId, "家长要求复课")));
    assertThat(reopened.status()).isEqualTo("ACTIVE");
    assertThat(reopened.version()).isEqualTo(closed.version() + 1);
    assertThat(column(active.id(), "closed_at")).isNull();
    var replay =
        asActor(
            TEACHER, () -> settings.reopenClass(active.id(), new ReopenClass(requestId, "家长要求复课")));
    assertThat(replay.version()).isEqualTo(reopened.version());
    assertThat(auditCount(active.id(), "CLASS_REOPENED")).isEqualTo(1);
    // 重新开班不恢复成员：成员仍需重新报名入班。
    assertThat(asActor(TEACHER, () -> settings.rosterStats(active.id())).activeMembers()).isZero();
  }

  @Test
  void curriculumPlanReplacesRowsAndRejectsInUseCourse() {
    var view = review(newClass(unique("课程计划班")));
    var requestId = UUID.randomUUID();
    var rows =
        asActor(
            TEACHER,
            () ->
                settings.saveCurriculumPlan(
                    view.id(),
                    new SaveCurriculumPlan(
                        requestId,
                        version(view.id()),
                        List.of(
                            new CurriculumPlanItem(CURRICULUM, "12.50", 6),
                            new CurriculumPlanItem(EXTRA_CURRICULUM, "8.00", 0)))));
    assertThat(rows).hasSize(2);
    assertThat(rows)
        .extracting(CurriculumPlanRow::curriculumId)
        .containsExactlyInAnyOrder(CURRICULUM, EXTRA_CURRICULUM);
    var primary =
        rows.stream()
            .filter(row -> row.curriculumId().equals(CURRICULUM))
            .findFirst()
            .orElseThrow();
    assertThat(primary.hours()).isEqualTo("12.50");
    assertThat(primary.plannedLessons()).isEqualTo(6);
    // 建班已落一条主课程行：主课程是 UPDATE，扩展课程是 ADD。
    assertThat(changeCount(view.id(), "UPDATE")).isEqualTo(1);
    assertThat(changeCount(view.id(), "ADD")).isEqualTo(1);

    // 同请求号同载荷重放：不重复写变更记录。
    asActor(
        TEACHER,
        () ->
            settings.saveCurriculumPlan(
                view.id(),
                new SaveCurriculumPlan(
                    requestId,
                    view.version(),
                    List.of(
                        new CurriculumPlanItem(CURRICULUM, "12.50", 6),
                        new CurriculumPlanItem(EXTRA_CURRICULUM, "8.00", 0)))));
    assertThat(changeCount(view.id(), "ADD")).isEqualTo(1);
    assertThat(changeCount(view.id(), "UPDATE")).isEqualTo(1);

    var extraLesson = lesson(view.id(), "2026-07-01", EXTRA_CURRICULUM, "DRAFT");
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.saveCurriculumPlan(
                        view.id(),
                        new SaveCurriculumPlan(
                            UUID.randomUUID(),
                            version(view.id()),
                            List.of(new CurriculumPlanItem(CURRICULUM, "12.50", 6))))),
        "CLASS_CURRICULUM_IN_USE");
    exec("update teaching.lesson set status='CANCELLED' where id=?", extraLesson);

    var removed =
        asActor(
            TEACHER,
            () ->
                settings.saveCurriculumPlan(
                    view.id(),
                    new SaveCurriculumPlan(
                        UUID.randomUUID(),
                        version(view.id()),
                        List.of(new CurriculumPlanItem(CURRICULUM, "12.50", 8)))));
    assertThat(removed)
        .singleElement()
        .satisfies(row -> assertThat(row.plannedLessons()).isEqualTo(8));
    assertThat(changeCount(view.id(), "REMOVE")).isEqualTo(1);

    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.saveCurriculumPlan(
                        view.id(),
                        new SaveCurriculumPlan(
                            UUID.randomUUID(),
                            version(view.id()),
                            List.of(new CurriculumPlanItem(EXTRA_CURRICULUM, "8.00", 0))))),
        "CLASS_CURRICULUM_PRIMARY_REQUIRED");
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.saveCurriculumPlan(
                        view.id(),
                        new SaveCurriculumPlan(
                            UUID.randomUUID(),
                            version(view.id()),
                            List.of(
                                new CurriculumPlanItem(CURRICULUM, "12.50", 8),
                                new CurriculumPlanItem(FOREIGN_CURRICULUM, "3.00", 1))))),
        "CURRICULUM_NOT_VISIBLE");
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.saveCurriculumPlan(
                        view.id(),
                        new SaveCurriculumPlan(
                            UUID.randomUUID(),
                            view.version(),
                            List.of(new CurriculumPlanItem(CURRICULUM, "12.50", 9))))),
        "VERSION_CONFLICT");
    assertThat(auditCount(view.id(), "CLASS_CURRICULUM_UPDATED")).isEqualTo(2);
  }

  @Test
  void newClassSeedsPrimaryCurriculumPlan() {
    var view = newClass(unique("初始课程班"));
    var plan = asActor(TEACHER, () -> settings.curriculumPlan(view.id()));
    assertThat(plan)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.curriculumId()).isEqualTo(CURRICULUM);
              // 建班按该课程当前已发布价格版本的课时初始化，计划课次留 0。
              assertThat(row.hours()).isEqualTo("10.00");
              assertThat(row.plannedLessons()).isZero();
              assertThat(row.scheduledLessons()).isZero();
            });

    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.saveCurriculumPlan(
                        view.id(),
                        new SaveCurriculumPlan(
                            UUID.randomUUID(),
                            version(view.id()),
                            List.of(new CurriculumPlanItem(EXTRA_CURRICULUM, "8.00", 0))))),
        "CLASS_CURRICULUM_PRIMARY_REQUIRED");
    // 拒绝后主课程行仍在，课程计划不会变成空表。
    assertThat(asActor(TEACHER, () -> settings.curriculumPlan(view.id()))).hasSize(1);
  }

  @Test
  void teacherCandidatesReplaceAndRestrictAutoScheduling() {
    var view = review(newClass(unique("候选班"), 8, "2026-03-02", "2026-03-08"));
    assertThat(optionNames(view.id())).contains(CANDIDATE_A, CANDIDATE_B);

    var requestId = UUID.randomUUID();
    var saved =
        asActor(
            TEACHER,
            () ->
                settings.saveTeacherCandidates(
                    view.id(), new SaveTeacherCandidates(requestId, List.of(CANDIDATE_RESOURCE))));
    assertThat(saved)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.teacherId()).isEqualTo(CANDIDATE_RESOURCE);
              assertThat(row.name()).isEqualTo(CANDIDATE_B);
              assertThat(row.shared()).isFalse();
            });
    assertThat(optionNames(view.id())).containsExactly(CANDIDATE_B);
    var preview =
        asActor(
            TEACHER,
            () ->
                scheduling.preview(
                    view.id(), autoRule(LocalDate.now(ZONE).plusDays(20).toString())));
    assertThat(preview.teacherName()).isEqualTo(CANDIDATE_B);

    // 重放幂等，同请求号换载荷报冲突。
    asActor(
        TEACHER,
        () ->
            settings.saveTeacherCandidates(
                view.id(), new SaveTeacherCandidates(requestId, List.of(CANDIDATE_RESOURCE))));
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.saveTeacherCandidates(
                        view.id(), new SaveTeacherCandidates(requestId, List.of()))),
        "IDEMPOTENCY_MISMATCH");
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.saveTeacherCandidates(
                        view.id(),
                        new SaveTeacherCandidates(UUID.randomUUID(), List.of(FOREIGN_TEACHER)))),
        "TEACHER_NOT_IN_SCHOOL");
    exec("update organization.teacher set active=false where id=?", CANDIDATE_RESOURCE);
    assertConflict(
        () ->
            asActor(
                TEACHER,
                () ->
                    settings.saveTeacherCandidates(
                        view.id(),
                        new SaveTeacherCandidates(UUID.randomUUID(), List.of(CANDIDATE_RESOURCE)))),
        "TEACHER_INACTIVE");
    exec("update organization.teacher set active=true where id=?", CANDIDATE_RESOURCE);

    asActor(
        TEACHER,
        () ->
            settings.saveTeacherCandidates(
                view.id(), new SaveTeacherCandidates(UUID.randomUUID(), List.of())));
    assertThat(optionNames(view.id())).contains(CANDIDATE_A, CANDIDATE_B);
    assertThat(auditCount(view.id(), "CLASS_TEACHER_CANDIDATES_UPDATED")).isEqualTo(2);
  }

  @Test
  void cancelImpactPreviewReadsLessonStates() {
    var view = review(newClass(unique("取消影响班"), 4, null, null));
    addMember(view);
    addMember(view);
    var today = LocalDate.now(ZONE);
    lesson(view.id(), today.toString(), CURRICULUM, "CONFIRMED");
    lesson(view.id(), today.plusDays(30).toString(), CURRICULUM, "DRAFT");
    lesson(view.id(), today.plusDays(37).toString(), CURRICULUM, "PUBLISHED");
    var before = count("select count(*) from teaching.lesson where class_id=?", view.id());

    var impact = asActor(TEACHER, () -> settings.cancelImpact(view.id()));
    assertThat(impact.activeMembers()).isEqualTo(2);
    assertThat(impact.futureLessons()).isEqualTo(2);
    assertThat(impact.settledLessons()).isEqualTo(1);
    assertThat(impact.requiresCloseFirst()).isFalse();

    // 已开班需要先结班才能取消，预览只读不写库。
    exec("update teaching.class set status='STARTED' where id=?", view.id());
    assertThat(asActor(TEACHER, () -> settings.cancelImpact(view.id())).requiresCloseFirst())
        .isTrue();
    assertThat(count("select count(*) from teaching.lesson where class_id=?", view.id()))
        .isEqualTo(before);
    assertThat(auditCount(view.id(), "CLASS_CANCELED")).isZero();
  }

  @Test
  void endsMembershipsWithLeftEvidence() {
    var source = review(newClass(unique("转出班")));
    var target = review(newClass(unique("转入班")));
    var enrollment = addMember(source);
    asActor(
        TEACHER,
        () ->
            commands.transferMember(
                enrollment,
                new TransferClassMember(
                    UUID.randomUUID(), source.id(), target.id(), null, null, "家长换班")));
    assertThat(membershipColumn(source.id(), enrollment, "active")).isEqualTo(false);
    assertThat(membershipColumn(source.id(), enrollment, "left_kind")).isEqualTo("TRANSFERRED");
    assertThat(String.valueOf(membershipColumn(source.id(), enrollment, "left_on")))
        .isEqualTo(LocalDate.now(ZONE).toString());
    assertThat(membershipColumn(source.id(), enrollment, "left_reason")).isEqualTo("家长换班");
    assertThat(membershipColumn(target.id(), enrollment, "active")).isEqualTo(true);
    assertThat(membershipColumn(target.id(), enrollment, "left_kind")).isNull();

    asActor(
        TEACHER,
        () ->
            commands.cancelClass(
                target.id(), new CancelClass(UUID.randomUUID(), version(target.id()), "整班撤销")));
    assertThat(membershipColumn(target.id(), enrollment, "active")).isEqualTo(false);
    assertThat(membershipColumn(target.id(), enrollment, "left_kind")).isEqualTo("CLASS_CANCELED");
    assertThat(membershipColumn(target.id(), enrollment, "left_reason")).isEqualTo("整班撤销");
    assertThat(String.valueOf(membershipColumn(target.id(), enrollment, "left_on")))
        .isEqualTo(LocalDate.now(ZONE).toString());
  }
}
