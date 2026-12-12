package org.teraschool.server.reports;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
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
import org.teraschool.server.EngineeringTest;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 顾问业绩对账（K19-01）：按顾问/校区归集报名、确认收款与已确认退款，按提成规则算提成， 并覆盖规则维护的幂等、版本、权限、跨校与参数边界。
 *
 * <p>收款归属同时覆盖「直接指定报名」与「有效分摊」两条路径；顾问归属覆盖 「报名顾问」与「客户负责人回落」两条路径；区间外的报名、收款、退款都不计入。
 * 用例共享一份种子数据并按顺序执行：先读无规则的业绩，再建规则并改为净实收提成。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AdvisorPerformanceTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      EAST = UUID.randomUUID(),
      WEST = UUID.randomUUID(),
      EMP_1 = UUID.randomUUID(),
      EMP_2 = UUID.randomUUID(),
      EMP_3 = UUID.randomUUID(),
      ADVISOR = UUID.randomUUID(),
      MGR = UUID.randomUUID(),
      NOBODY = UUID.randomUUID(),
      SOLO = UUID.randomUUID(),
      OWNER_3 = UUID.randomUUID(),
      ST_1 = UUID.randomUUID(),
      ST_2 = UUID.randomUUID(),
      ST_3 = UUID.randomUUID(),
      CUSTOMER_3 = UUID.randomUUID(),
      E_1 = UUID.randomUUID(),
      E_2 = UUID.randomUUID(),
      E_3 = UUID.randomUUID(),
      E_4 = UUID.randomUUID(),
      R_1 = UUID.randomUUID(),
      R_2 = UUID.randomUUID(),
      R_3 = UUID.randomUUID(),
      R_4 = UUID.randomUUID(),
      R_5 = UUID.randomUUID(),
      RES_1 = UUID.randomUUID();
  static final String FROM = "2026-05-01", TO = "2026-05-31";

  static UUID ruleId;

  @Autowired AdvisorPerformanceService service;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "业绩机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','业绩学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','业绩别校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','东校区')",
        EAST,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','西校区')",
        WEST,
        TENANT,
        SCHOOL);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        List.of(
            new Object[] {ADVISOR, "perf-advisor"},
            new Object[] {MGR, "perf-mgr"},
            new Object[] {NOBODY, "perf-nobody"},
            new Object[] {SOLO, "perf-solo"},
            new Object[] {OWNER_3, "perf-owner"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[1],
          encoder.encode(UUID.randomUUID().toString()));
    employee(EMP_1, "顾问甲", ADVISOR);
    employee(EMP_2, "顾问乙", null);
    employee(EMP_3, "顾问丙", OWNER_3);

    student(ST_1, "S001", "学员一");
    student(ST_2, "S002", "学员二");
    student(ST_3, "S003", "学员三");
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,name,phone,normalized_phone,owner_id,in_pool)"
            + " values (?,?,?,?,'客户丙','13900000003','13900000003',?,false)",
        CUSTOMER_3,
        TENANT,
        SCHOOL,
        OWNER_3,
        OWNER_3);
    update(
        "insert into admissions.customer_student_link(tenant_id,customer_id,student_id,school_id,owner_id,request_id,fingerprint)"
            + " values (?,?,?,?,?,?,?)",
        TENANT,
        CUSTOMER_3,
        ST_3,
        SCHOOL,
        OWNER_3,
        UUID.randomUUID(),
        "f".repeat(64));

    // 报名金额 = 价格 + 服务费；只有 created_at 落在区间内的报名参与对账。
    enrollment(E_1, ST_1, "1000", "100", EAST, EMP_1, "2026-05-02 10:00:00");
    enrollment(E_2, ST_2, "500", "0", EAST, EMP_2, "2026-05-10 10:00:00");
    enrollment(E_3, ST_3, "2000", "0", WEST, null, "2026-05-15 10:00:00");
    enrollment(E_4, ST_1, "300", "0", null, EMP_2, "2026-06-01 10:00:00");

    // 直接指定报名的收款、通过有效分摊归属的收款；作废收款与区间外收款都不计。
    receipt(R_1, ST_1, "600", "2026-05-05", "CONFIRMED", E_1);
    receipt(R_2, ST_2, "400", "2026-05-12", "CONFIRMED", null);
    update(
        "insert into funds.allocation(tenant_id,receipt_id,enrollment_id,amount,status) values (?,?,?,?, 'ACTIVE')",
        TENANT,
        R_2,
        E_2,
        new BigDecimal("400"));
    receipt(R_3, ST_1, "300", "2026-05-13", "VOIDED", E_1);
    receipt(R_4, ST_3, "500", "2026-06-02", "CONFIRMED", E_3);
    receipt(R_5, ST_1, "700", "2026-04-30", "CONFIRMED", E_1);

    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id) values (?,?,?,?, 'ACTIVE',?)",
        RES_1,
        TENANT,
        ST_1,
        new BigDecimal("100"),
        UUID.randomUUID());
    // 只有 PAID 状态的退款冲减净实收；PREPARED/CANCELLED 与区间外退款都不计。
    refund(E_1, ST_1, RES_1, "100", "PAID", "2026-05-20 12:00:00", R_1);
    refund(E_2, ST_2, RES_1, "50", "PREPARED", null, R_2);
    refund(E_1, ST_1, RES_1, "20", "CANCELLED", null, R_1);
    refund(E_1, ST_1, RES_1, "30", "PAID", "2026-06-05 12:00:00", R_1);

    for (var action : new String[] {"REPORT_READ", "REPORT_EXPORT", "COMMISSION_RULE_MAINTAIN"})
      grant(MGR, action);
    grant(ADVISOR, "ENROLLMENT_READ");
    // 有招生读取动作但未绑定员工：用于区分“无权限”和“未绑定员工”。
    grant(SOLO, "ENROLLMENT_READ");
  }

  static void employee(UUID id, String name, UUID account) throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        id,
        TENANT,
        SCHOOL,
        name,
        account);
  }

  static void student(UUID id, String no, String name) throws Exception {
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,'UNKNOWN',?)",
        id,
        TENANT,
        no,
        name,
        SCHOOL);
  }

  static void enrollment(
      UUID id,
      UUID studentId,
      String price,
      String fee,
      UUID campus,
      UUID consultant,
      String createdAt)
      throws Exception {
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + " curriculum_name,product_name,price,hours,service_fee,settlement_mode,status,created_at,"
            + " campus_id,consultant_id)"
            + " values (?,?,?,?,?,?,'业绩课程','业绩产品',?,10,?,0,'ACTIVE',?,?,?)",
        id,
        TENANT,
        SCHOOL,
        studentId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        new BigDecimal(price),
        new BigDecimal(fee),
        Timestamp.valueOf(createdAt),
        campus,
        consultant);
  }

  static void receipt(
      UUID id, UUID studentId, String amount, String day, String status, UUID intended)
      throws Exception {
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,status,"
            + " intended_enrollment_id,method_label_snapshot,purpose_label_snapshot)"
            + " values (?,?,?,?,?,'CASH',?,?,?,'现金','未指定')",
        id,
        TENANT,
        SCHOOL,
        studentId,
        new BigDecimal(amount),
        java.time.LocalDate.parse(day),
        status,
        intended);
  }

  static void refund(
      UUID enrollmentId,
      UUID studentId,
      UUID reservationId,
      String amount,
      String status,
      String paidAt,
      UUID sourceReceipt)
      throws Exception {
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,reservation_id,"
            + " amount,status,paid_at,source_receipt_id) values (?,?,?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        studentId,
        enrollmentId,
        reservationId,
        new BigDecimal(amount),
        status,
        paidAt == null ? null : Timestamp.valueOf(paidAt),
        sourceReceipt);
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
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  static AdvisorPerformance.SaveCommissionRule rule(
      String rate, String basis, String effectiveFrom, UUID requestId, Long expectedVersion) {
    return new AdvisorPerformance.SaveCommissionRule(
        SCHOOL, rate, basis, effectiveFrom, requestId, expectedVersion);
  }

  static AdvisorPerformance.AdvisorRow row(
      AdvisorPerformance.AdvisorReport report, UUID consultant) {
    return report.rows().stream()
        .filter(item -> consultant.toString().equals(item.consultantId()))
        .findFirst()
        .orElseThrow();
  }

  @Test
  @Order(1)
  void reconcilesWithoutRuleAndKeepsZeroCommission() {
    var report = asActor(MGR, () -> service.report(SCHOOL, FROM, TO, "CONSULTANT"));
    assertThat(report.noRule()).isTrue();
    assertThat(report.basis()).isEqualTo("COLLECTED");
    assertThat(report.rows()).hasSize(3);
    assertThat(report.totalEnrollAmount()).isEqualTo("3600.00");
    assertThat(report.totalCollected()).isEqualTo("1000.00");
    assertThat(report.totalRefunded()).isEqualTo("100.00");
    assertThat(report.totalNetCollected()).isEqualTo("900.00");
    assertThat(report.totalCommission()).isEqualTo("0.00");

    var first = row(report, EMP_1);
    assertThat(first.consultantName()).isEqualTo("顾问甲");
    assertThat(first.enrollments()).isEqualTo(1);
    assertThat(first.enrollAmount()).isEqualTo("1100.00");
    assertThat(first.collected()).isEqualTo("600.00");
    assertThat(first.refunded()).isEqualTo("100.00");
    assertThat(first.netCollected()).isEqualTo("500.00");
    assertThat(first.commissionRate()).isEmpty();
    assertThat(first.commission()).isEqualTo("0.00");
    assertThat(first.noRule()).isTrue();

    // 收款经有效分摊归属；退款只算 PAID。
    var second = row(report, EMP_2);
    assertThat(second.enrollAmount()).isEqualTo("500.00");
    assertThat(second.collected()).isEqualTo("400.00");
    assertThat(second.refunded()).isEqualTo("0.00");
    assertThat(second.netCollected()).isEqualTo("400.00");

    // 报名没有顾问时回落到客户负责人；区间外的收款不并入。
    var third = row(report, EMP_3);
    assertThat(third.consultantName()).isEqualTo("顾问丙");
    assertThat(third.enrollAmount()).isEqualTo("2000.00");
    assertThat(third.collected()).isEqualTo("0.00");
    assertThat(third.netCollected()).isEqualTo("0.00");
  }

  @Test
  @Order(2)
  void groupsByCampusWithSameTotals() {
    var report = asActor(MGR, () -> service.report(SCHOOL, FROM, TO, "campus"));
    assertThat(report.groupBy()).isEqualTo("CAMPUS");
    assertThat(report.rows()).hasSize(2);
    var east =
        report.rows().stream()
            .filter(r -> EAST.toString().equals(r.campusId()))
            .findFirst()
            .orElseThrow();
    assertThat(east.campusName()).isEqualTo("东校区");
    assertThat(east.enrollments()).isEqualTo(2);
    assertThat(east.enrollAmount()).isEqualTo("1600.00");
    assertThat(east.netCollected()).isEqualTo("900.00");
    var west =
        report.rows().stream()
            .filter(r -> WEST.toString().equals(r.campusId()))
            .findFirst()
            .orElseThrow();
    assertThat(west.enrollments()).isEqualTo(1);
    assertThat(west.enrollAmount()).isEqualTo("2000.00");
    assertThat(report.totalEnrollAmount()).isEqualTo("3600.00");
  }

  @Test
  @Order(3)
  void appliesSelfOnlyAndPermissionBoundaries() {
    var self = asActor(ADVISOR, () -> service.report(SCHOOL, FROM, TO, "CONSULTANT"));
    assertThat(self.rows()).hasSize(1);
    assertThat(self.rows().get(0).consultantId()).isEqualTo(EMP_1.toString());
    assertThat(self.totalEnrollAmount()).isEqualTo("1100.00");
    assertThat(self.totalNetCollected()).isEqualTo("500.00");

    assertThatThrownBy(() -> asActor(NOBODY, () -> service.report(SCHOOL, FROM, TO, "CONSULTANT")))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(SOLO, () -> service.report(SCHOOL, FROM, TO, "CONSULTANT")))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("未绑定员工");
    assertThatThrownBy(
            () -> asActor(MGR, () -> service.report(OTHER_SCHOOL, FROM, TO, "CONSULTANT")))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该学校的顾问业绩权限");
    assertThatThrownBy(() -> asActor(ADVISOR, () -> service.export(SCHOOL, FROM, TO, "CONSULTANT")))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(ADVISOR, () -> service.commissionRules(SCHOOL)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(MGR, () -> service.commissionRules(OTHER_SCHOOL)))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该学校的顾问业绩权限");
  }

  @Test
  @Order(4)
  void createsRuleIdempotentlyAndValidatesInput() {
    assertThat(asActor(MGR, () -> service.commissionRules(SCHOOL))).isEmpty();
    var requestId = UUID.randomUUID();
    var created =
        asActor(
            MGR,
            () ->
                service.create(
                    new AdvisorPerformanceService.SaveRequest(
                        SCHOOL, "0.1", "COLLECTED", "2026-01-01", requestId, null)));
    ruleId = created.id();
    assertThat(created.rate()).isEqualTo("0.1000");
    assertThat(created.basis()).isEqualTo("COLLECTED");
    assertThat(created.schoolName()).isEqualTo("业绩学校");
    assertThat(created.createdByLogin()).isEqualTo("perf-mgr");
    assertThat(created.version()).isZero();

    var replay =
        asActor(
            MGR,
            () ->
                service.create(
                    new AdvisorPerformanceService.SaveRequest(
                        SCHOOL, "0.1", "COLLECTED", "2026-01-01", requestId, null)));
    assertThat(replay.id()).isEqualTo(ruleId);
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.create(
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL, "0.2", "COLLECTED", "2026-01-01", requestId, null))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    // 每校只允许一条规则，换一个 requestId 再建应报已存在。
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.create(
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL,
                                "0.1",
                                "COLLECTED",
                                "2026-01-01",
                                UUID.randomUUID(),
                                null))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("COMMISSION_RULE_EXISTS");
    assertThat(asActor(MGR, () -> service.commissionRules(SCHOOL))).hasSize(1);

    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.create(
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL,
                                "1.5",
                                "COLLECTED",
                                "2026-01-01",
                                UUID.randomUUID(),
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("0 到 1");
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.create(
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL, "0.1", "BOTH", "2026-01-01", UUID.randomUUID(), null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ENROLLED 或 COLLECTED");
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.create(
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL,
                                "0.1",
                                "COLLECTED",
                                "2026/01/01",
                                UUID.randomUUID(),
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("YYYY-MM-DD");
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.create(
                            new AdvisorPerformanceService.SaveRequest(
                                null, "0.1", "COLLECTED", "2026-01-01", UUID.randomUUID(), null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("学校必填");
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.create(
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL, "0.1", "COLLECTED", "2026-01-01", null, null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("requestId 必填");
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.update(
                            null,
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL, "0.1", "COLLECTED", "2026-01-01", null, 0L))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("id 必填");
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.update(
                            UUID.randomUUID(),
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL, "0.1", "COLLECTED", "2026-01-01", null, 0L))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("COMMISSION_RULE_NOT_FOUND");
  }

  @Test
  @Order(5)
  void updatesRuleWithVersionAndUsesEnrolledBasis() {
    var updated =
        asActor(
            MGR,
            () ->
                service.update(
                    ruleId,
                    new AdvisorPerformanceService.SaveRequest(
                        SCHOOL, "0.05", "ENROLLED", "2026-01-01", null, 0L)));
    assertThat(updated.rate()).isEqualTo("0.0500");
    assertThat(updated.basis()).isEqualTo("ENROLLED");
    assertThat(updated.version()).isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.update(
                            ruleId,
                            new AdvisorPerformanceService.SaveRequest(
                                SCHOOL, "0.06", "ENROLLED", "2026-01-01", null, 0L))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("VERSION_CONFLICT");

    var report = asActor(MGR, () -> service.report(SCHOOL, FROM, TO, "CONSULTANT"));
    assertThat(report.noRule()).isFalse();
    assertThat(report.basis()).isEqualTo("ENROLLED");
    var first = row(report, EMP_1);
    assertThat(first.commissionRate()).isEqualTo("0.0500");
    assertThat(first.commission()).isEqualTo("55.00");
    assertThat(row(report, EMP_2).commission()).isEqualTo("25.00");
    assertThat(row(report, EMP_3).commission()).isEqualTo("100.00");
    assertThat(report.totalCommission()).isEqualTo("180.00");

    // 把规则挪到无权限的学校应被拒绝，规则仍在原校。
    assertThatThrownBy(
            () ->
                asActor(
                    MGR,
                    () ->
                        service.update(
                            ruleId,
                            new AdvisorPerformanceService.SaveRequest(
                                OTHER_SCHOOL, "0.05", "ENROLLED", "2026-01-01", null, 1L))))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该学校的顾问业绩权限");
    assertThat(asActor(MGR, () -> service.commissionRules(SCHOOL)).get(0).schoolId())
        .isEqualTo(SCHOOL);

    var exported = asActor(MGR, () -> service.export(SCHOOL, FROM, TO, "CONSULTANT"));
    assertThat(exported.rows()).hasSize(3);
    assertThat(exported.totalCommission()).isEqualTo("180.00");
    var csv =
        asActor(
            MGR,
            () ->
                new AdvisorPerformanceHttp(service)
                    .export(SCHOOL, FROM, TO, "CONSULTANT")
                    .getBody());
    assertThat(csv).startsWith("\ufeff顾问,校区,报名数");
    assertThat(csv).contains("顾问甲").contains("合计").contains("180.00");
  }

  @Test
  @Order(6)
  void refundsOffsetCommissionAndRangeBoundariesHold() {
    var updated =
        asActor(
            MGR,
            () ->
                service.update(
                    ruleId,
                    new AdvisorPerformanceService.SaveRequest(
                        SCHOOL, "0.1", "COLLECTED", "2026-01-01", null, 1L)));
    assertThat(updated.version()).isEqualTo(2);
    var report = asActor(MGR, () -> service.report(SCHOOL, FROM, TO, "CONSULTANT"));
    // 顾问甲净实收 600−100=500，提成 50；若忽略退款会变成 60。
    assertThat(row(report, EMP_1).netCollected()).isEqualTo("500.00");
    assertThat(row(report, EMP_1).commission()).isEqualTo("50.00");
    assertThat(row(report, EMP_2).commission()).isEqualTo("40.00");
    assertThat(row(report, EMP_3).commission()).isEqualTo("0.00");
    assertThat(report.totalCommission()).isEqualTo("90.00");

    assertThatThrownBy(() -> asActor(MGR, () -> service.report(SCHOOL, "", TO, "CONSULTANT")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("必填");
    assertThatThrownBy(
            () -> asActor(MGR, () -> service.report(SCHOOL, "2026-13-01", TO, "CONSULTANT")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("YYYY-MM-DD");
    assertThatThrownBy(() -> asActor(MGR, () -> service.report(SCHOOL, TO, FROM, "CONSULTANT")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("不能早于");
    assertThatThrownBy(
            () ->
                asActor(
                    MGR, () -> service.report(SCHOOL, "2026-01-01", "2027-01-03", "CONSULTANT")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("367");
    assertThatThrownBy(() -> asActor(MGR, () -> service.report(SCHOOL, FROM, TO, "MONTH")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("CONSULTANT 或 CAMPUS");
    // 367 天（含首尾）是允许的上限，区间仍能正常返回。
    var widest =
        asActor(MGR, () -> service.report(SCHOOL, "2026-01-01", "2027-01-02", "CONSULTANT"));
    assertThat(widest.rows()).hasSize(3);
  }
}
