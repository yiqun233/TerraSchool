package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.PayrollOperations;
import org.teraschool.teaching.api.PayrollOperations.PayrollItemView;
import org.teraschool.teaching.api.PayrollOperations.SavePayRule;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 教师课酬（H10-01）：规则优先级、课次与活动取数、NO_RULE、生成/确认、幂等、权限与边界。
 *
 * <p>用例共享一份种子数据并按顺序执行：先生成草稿、验证幂等，再改规则重算，最后确认并读教师本人视角。 规则 C 的生效日刻意放在 6 月，避免改规则把 5 月的 NO_RULE
 * 用例变成有规则。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TeacherPayrollTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CLASS_A = UUID.randomUUID(),
      TEACHER_A = UUID.randomUUID(),
      TEACHER_B = UUID.randomUUID(),
      TEACHER_C = UUID.randomUUID(),
      EMP_A = UUID.randomUUID(),
      ACCOUNT_TEACHER = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID();

  static final String PERIOD = "2026-05";

  static UUID ruleId;
  static UUID payrollId;
  static UUID generateRequestId = UUID.randomUUID();

  @Autowired PayrollOperations pay;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "课酬机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','课酬学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','课酬别校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'课酬课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,class_type) values (?,?,?,?,'课酬班','NORMAL')",
        CLASS_A,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name) values (?,?,?,'绑定老师')",
        EMP_A,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,employee_id,name) values (?,?,?,?,'绑定老师')",
        TEACHER_A,
        TENANT,
        SCHOOL,
        EMP_A);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'班型老师')",
        TEACHER_B,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'无规则老师')",
        TEACHER_C,
        TENANT,
        SCHOOL);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        List.of(
            new Object[] {OPS, "payroll-ops"},
            new Object[] {VIEWER, "payroll-viewer"},
            new Object[] {NOBODY, "payroll-nobody"},
            new Object[] {ACCOUNT_TEACHER, "payroll-teacher"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[1],
          encoder.encode(UUID.randomUUID().toString()));
    update(
        "update organization.employee set account_id=? where tenant_id=? and id=?",
        ACCOUNT_TEACHER,
        TENANT,
        EMP_A);
    for (var action :
        new String[] {"TEACHING_READ", "TEACHING_MAINTAIN", "PAYROLL_READ", "PAYROLL_MAINTAIN"})
      grant(OPS, action);
    grant(VIEWER, "TEACHING_READ");
    grant(VIEWER, "PAYROLL_READ");
    // 有本人查看动作但未绑定教师：用于区分“无权限”和“未绑定”。
    grant(VIEWER, "TEACHING_SELF_READ");
    grant(ACCOUNT_TEACHER, "TEACHING_SELF_READ");

    lesson(lessonId("2026-05-04"), "2026-05-04", "2.00", "CONFIRMED", TEACHER_A);
    lesson(lessonId("2026-05-31"), "2026-05-31", "1.50", "CONFIRMED", TEACHER_B);
    lesson(lessonId("2026-05-06"), "2026-05-06", "1.00", "CONFIRMED", TEACHER_C);
    // 账期外与未上课的课次都不应计入 5 月课酬。
    lesson(lessonId("2026-04-30"), "2026-04-30", "3.00", "CONFIRMED", TEACHER_A);
    lesson(lessonId("2026-06-01"), "2026-06-01", "3.00", "CLOSED", TEACHER_A);
    lesson(lessonId("2026-05-07"), "2026-05-07", "3.00", "DRAFT", TEACHER_A);
    activity(activityId("2026-05-10"), "2026-05-10", "300.00");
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

  static void lesson(UUID id, String day, String hours, String status, UUID teacherId)
      throws Exception {
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,hours,status,teacher_id,curriculum_id)"
            + " values (?,?,?,?,'09:00','10:00',?,?,?,?)",
        id,
        TENANT,
        CLASS_A,
        java.time.LocalDate.parse(day),
        new java.math.BigDecimal(hours),
        status,
        teacherId,
        CURRICULUM);
  }

  static void activity(UUID id, String day, String payAmount) throws Exception {
    update(
        "insert into teaching.teacher_activity(id,tenant_id,school_id,teacher_id,activity_type,title,"
            + " activity_date,starts_at,ends_at,counts_as_teaching,pay_mode,flat_amount,pay_amount,"
            + " status,created_by,request_id,fingerprint)"
            + " values (?,?,?,?,'TRAINING','教研会',?,'09:00','11:00',true,'FLAT',?,?,"
            + " 'RECORDED',?,?,?)",
        id,
        TENANT,
        SCHOOL,
        TEACHER_A,
        java.time.LocalDate.parse(day),
        new java.math.BigDecimal(payAmount),
        new java.math.BigDecimal(payAmount),
        OPS,
        UUID.randomUUID(),
        "f".repeat(64));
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

  private static SavePayRule rule(
      UUID teacherId,
      String classModelCode,
      String lessonRate,
      String activityRate,
      UUID requestId) {
    return new SavePayRule(
        SCHOOL, teacherId, classModelCode, lessonRate, activityRate, "2026-01-01", requestId, null);
  }

  @Test
  @Order(1)
  void generatesPayrollByRulePriority() {
    var exact =
        asActor(
            OPS,
            () ->
                pay.createPayRule(rule(TEACHER_A, "NORMAL", "120.00", "50.00", UUID.randomUUID())));
    ruleId = exact.id();
    asActor(
        OPS, () -> pay.createPayRule(rule(TEACHER_B, null, "60.00", "45.00", UUID.randomUUID())));

    var run = asActor(OPS, () -> pay.generate(SCHOOL, PERIOD, generateRequestId));
    payrollId = run.id();
    assertThat(run.version()).isZero();
    assertThat(run.status()).isEqualTo("DRAFT");
    assertThat(run.itemCount()).isEqualTo(4);
    assertThat(run.noRuleCount()).isEqualTo(1);
    assertThat(run.totalAmount()).isEqualTo("630.00");

    var bySource =
        run.items().stream().collect(Collectors.toMap(PayrollItemView::sourceId, item -> item));
    var lessonA = bySource.get(lessonId("2026-05-04"));
    assertThat(lessonA.amount()).isEqualTo("240.00");
    assertThat(lessonA.rate()).isEqualTo("120.00");
    assertThat(lessonA.sourceType()).isEqualTo("LESSON");
    var lessonB = bySource.get(lessonId("2026-05-31"));
    assertThat(lessonB.amount()).isEqualTo("90.00");
    var lessonC = bySource.get(lessonId("2026-05-06"));
    assertThat(lessonC.amountStatus()).isEqualTo("NO_RULE");
    assertThat(lessonC.amount()).isEqualTo("0.00");
    var activity = bySource.get(activityId("2026-05-10"));
    assertThat(activity.amount()).isEqualTo("300.00");
    assertThat(activity.hours()).isEqualTo("2.00");
    assertThat(activity.sourceType()).isEqualTo("ACTIVITY");
  }

  @Test
  @Order(2)
  void replaysGenerationIdempotently() {
    var replay = asActor(OPS, () -> pay.generate(SCHOOL, PERIOD, generateRequestId));
    assertThat(replay.id()).isEqualTo(payrollId);
    assertThat(replay.version()).isZero();
    assertThat(replay.itemCount()).isEqualTo(4);
    assertThat(asActor(OPS, () -> pay.payrolls(SCHOOL, PERIOD))).hasSize(1);
  }

  @Test
  @Order(5)
  void confirmsPayrollAndRejectsRegeneration() {
    var confirmed = asActor(OPS, () -> pay.confirm(payrollId));
    assertThat(confirmed.status()).isEqualTo("CONFIRMED");
    assertThat(confirmed.confirmedAt()).isNotBlank();
    assertThat(confirmed.items()).allMatch(item -> item.status().equals("CONFIRMED"));
    var again = asActor(OPS, () -> pay.confirm(payrollId));
    assertThat(again.status()).isEqualTo("CONFIRMED");
    assertThatThrownBy(() -> asActor(OPS, () -> pay.generate(SCHOOL, PERIOD, UUID.randomUUID())))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("PAYROLL_ALREADY_CONFIRMED");
  }

  @Test
  @Order(3)
  void payRuleIdempotencyAndVersioning() {
    var requestId = UUID.randomUUID();
    var created =
        asActor(OPS, () -> pay.createPayRule(rule(TEACHER_C, null, "70.00", "30.00", requestId)));
    var replay =
        asActor(OPS, () -> pay.createPayRule(rule(TEACHER_C, null, "70.00", "30.00", requestId)));
    assertThat(replay.id()).isEqualTo(created.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> pay.createPayRule(rule(TEACHER_C, null, "71.00", "30.00", requestId))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    var updated =
        asActor(
            OPS,
            () ->
                pay.updatePayRule(
                    created.id(),
                    new SavePayRule(
                        SCHOOL, TEACHER_C, null, "75.00", "30.00", "2026-06-01", null, 0L)));
    assertThat(updated.version()).isEqualTo(1L);
    assertThat(updated.lessonRate()).isEqualTo("75.00");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        pay.updatePayRule(
                            created.id(),
                            new SavePayRule(
                                SCHOOL,
                                TEACHER_C,
                                null,
                                "80.00",
                                "30.00",
                                "2026-06-01",
                                null,
                                0L))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        pay.createPayRule(
                            rule(TEACHER_C, null, "75.00", "30.00", UUID.randomUUID()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("PAY_RULE_EXISTS");
  }

  @Test
  @Order(4)
  void regeneratesDraftAfterRateChange() {
    asActor(
        OPS,
        () ->
            pay.updatePayRule(
                ruleId,
                new SavePayRule(
                    SCHOOL, TEACHER_A, "NORMAL", "150.00", "50.00", "2026-01-01", null, 0L)));
    var run = asActor(OPS, () -> pay.generate(SCHOOL, PERIOD, UUID.randomUUID()));
    assertThat(run.id()).isEqualTo(payrollId);
    assertThat(run.totalAmount()).isEqualTo("690.00");
    assertThat(run.items()).hasSize(4);
  }

  @Test
  @Order(6)
  void rejectsUnauthorizedAndCrossSchool() {
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        pay.createPayRule(
                            rule(TEACHER_B, "NORMAL", "90.00", "40.00", UUID.randomUUID()))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(NOBODY, () -> pay.payrolls(SCHOOL, PERIOD)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(OPS, () -> pay.generate(OTHER_SCHOOL, PERIOD, UUID.randomUUID())))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(OPS, () -> pay.payRules(OTHER_SCHOOL, null)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @Order(7)
  void validatesRatesPeriodAndDates() {
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        pay.createPayRule(
                            rule(TEACHER_B, null, "1000001", "0", UUID.randomUUID()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("课次费率");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> pay.createPayRule(rule(TEACHER_B, null, "-1", "0", UUID.randomUUID()))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> asActor(OPS, () -> pay.generate(SCHOOL, "2026-13", UUID.randomUUID())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("YYYY-MM");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        pay.createPayRule(
                            new SavePayRule(
                                SCHOOL,
                                TEACHER_B,
                                null,
                                "60",
                                "30",
                                "2026/01/01",
                                UUID.randomUUID(),
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("YYYY-MM-DD");
  }

  @Test
  @Order(8)
  void teacherSeesOnlyOwnPayroll() {
    var mine = asActor(ACCOUNT_TEACHER, () -> pay.myPayroll(PERIOD));
    assertThat(mine.teacherId()).isEqualTo(TEACHER_A);
    assertThat(mine.items()).hasSize(2);
    assertThat(mine.items()).allMatch(item -> item.teacherId().equals(TEACHER_A));
    var total =
        mine.items().stream()
            .map(item -> new java.math.BigDecimal(item.amount()))
            .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
    assertThat(new java.math.BigDecimal(mine.totalAmount())).isEqualByComparingTo(total);
    assertThat(mine.status()).isEqualTo("CONFIRMED");
    assertThatThrownBy(() -> asActor(VIEWER, () -> pay.myPayroll(PERIOD)))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("未绑定教师");
    assertThatThrownBy(() -> asActor(OPS, () -> pay.myPayroll(PERIOD)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(NOBODY, () -> pay.myPayroll(PERIOD)))
        .isInstanceOf(AccessDeniedException.class);
  }

  private static UUID lessonId(String day) {
    return LESSON_IDS.get(day);
  }

  private static UUID activityId(String day) {
    return ACTIVITY_IDS.get(day);
  }

  static final Map<String, UUID> LESSON_IDS = new java.util.HashMap<>();
  static final Map<String, UUID> ACTIVITY_IDS = new java.util.HashMap<>();

  static {
    for (var day :
        List.of("2026-05-04", "2026-05-31", "2026-05-06", "2026-04-30", "2026-06-01", "2026-05-07"))
      LESSON_IDS.put(day, UUID.randomUUID());
    ACTIVITY_IDS.put("2026-05-10", UUID.randomUUID());
  }
}
