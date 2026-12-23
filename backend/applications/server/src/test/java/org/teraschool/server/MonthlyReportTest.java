package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.principal;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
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
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.report.api.MonthlyMetric;
import org.teraschool.report.api.MonthlyReport;
import org.teraschool.report.api.MonthlyReportQueries;
import org.teraschool.report.api.ReportConflict;

/**
 * K03-01 月度运营报告：六个内容块的实时口径、环比、定稿快照、幂等重放与权限边界。
 *
 * <p>月份固定为 2026-03，种子事实同时覆盖上月对照、跨月时区边界与非本月数据；定稿用例单独使用 2026-04，避免 快照影响实时口径断言。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MonthlyReportTest {
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  static final String PERIOD = "2026-03", PREVIOUS = "2026-02", FINAL_PERIOD = "2026-04";
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      CUSTOMER_A = UUID.randomUUID(),
      CUSTOMER_B = UUID.randomUUID(),
      CUSTOMER_PREVIOUS = UUID.randomUUID(),
      ENROLLMENT_A = UUID.randomUUID(),
      ENROLLMENT_B = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CLASS_A = UUID.randomUUID(),
      CLASS_OTHER = UUID.randomUUID(),
      LESSON_1 = UUID.randomUUID(),
      LESSON_2 = UUID.randomUUID(),
      LESSON_PREVIOUS = UUID.randomUUID(),
      LESSON_OTHER = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final UUID FINALIZE_REQUEST = UUID.randomUUID();

  @Autowired MonthlyReportQueries reports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "月度报表机构");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        List.of(
            new Object[] {OPS, "monthly-ops"},
            new Object[] {VIEWER, "monthly-viewer"},
            new Object[] {OUTSIDER, "monthly-outsider"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[1] + "-" + TENANT.toString().substring(0, 8),
          encoder.encode(PASSWORD));
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','月度报表学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','月度报表他校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','月度报表东校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    for (var entry :
        List.of(
            new Object[] {STUDENT_A, "M001", "月度学员甲"}, new Object[] {STUDENT_B, "M002", "月度学员乙"}))
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id)"
              + " values (?,?,?,?,'FEMALE',?,?)",
          entry[0],
          TENANT,
          entry[1],
          entry[2],
          SCHOOL,
          CAMPUS);
    insertCustomer(CUSTOMER_A, "月度咨询甲", "13911110001", at(2026, 3, 5, 9, 0));
    update(
        "update admissions.customer set effective_consult_at=? where tenant_id=? and id=?",
        at(2026, 3, 6, 10, 0),
        TENANT,
        CUSTOMER_A);
    insertCustomer(CUSTOMER_B, "月度咨询乙", "13911110002", at(2026, 3, 10, 9, 0));
    update(
        "update admissions.customer set merged_into_id=?, merged_at=? where tenant_id=? and id=?",
        CUSTOMER_A,
        at(2026, 3, 11, 9, 0),
        TENANT,
        CUSTOMER_B);
    insertCustomer(CUSTOMER_PREVIOUS, "月度咨询丙", "13911110003", at(2026, 2, 20, 9, 0));
    update(
        "update admissions.customer set effective_consult_at=? where tenant_id=? and id=?",
        at(2026, 2, 21, 10, 0),
        TENANT,
        CUSTOMER_PREVIOUS);
    insertLink(CUSTOMER_A, STUDENT_A);
    insertLink(CUSTOMER_PREVIOUS, STUDENT_B);
    insertEnrollment(
        ENROLLMENT_A, STUDENT_A, "雅思强化班", "1000.00", "100.00", "10", at(2026, 3, 8, 8, 0));
    insertEnrollment(
        ENROLLMENT_B, STUDENT_B, "托福基础班", "800.00", "0.00", "8", at(2026, 2, 12, 8, 0));
    insertReceipt(STUDENT_A, ENROLLMENT_A, "600.00", LocalDate.of(2026, 3, 10), "CONFIRMED");
    insertReceipt(STUDENT_A, ENROLLMENT_A, "200.00", LocalDate.of(2026, 3, 20), "CONFIRMED");
    insertReceipt(STUDENT_A, ENROLLMENT_A, "50.00", LocalDate.of(2026, 3, 21), "VOIDED");
    insertReceipt(STUDENT_B, ENROLLMENT_B, "300.00", LocalDate.of(2026, 2, 15), "CONFIRMED");
    insertRefund("100.00", "PAID", at(2026, 3, 25, 15, 0), at(2026, 3, 24, 9, 0), ENROLLMENT_A);
    insertRefund("50.00", "PREPARED", null, at(2026, 3, 28, 9, 0), ENROLLMENT_A);
    // 2026-02-28T16:30Z 在上海时区已是 3 月 1 日 00:30，退款必须按付款地的月份归月。
    insertRefund(
        "10.00",
        "PAID",
        OffsetDateTime.parse("2026-02-28T16:30:00Z"),
        OffsetDateTime.parse("2026-02-28T15:00:00Z"),
        ENROLLMENT_A);
    insertCampaign("月度春季活动", LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 31), "500.00");
    insertCampaign("月度冬季活动", LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28), "400.00");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'月度课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,status,created_at)"
            + " values (?,?,?,?,'月度报表班','STARTED',?)",
        CLASS_A,
        TENANT,
        SCHOOL,
        CURRICULUM,
        at(2026, 3, 1, 7, 0));
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,status,created_at)"
            + " values (?,?,?,?,'他校班','STARTED',?)",
        CLASS_OTHER,
        TENANT,
        OTHER_SCHOOL,
        CURRICULUM,
        at(2026, 3, 1, 7, 0));
    insertLesson(LESSON_1, CLASS_A, LocalDate.of(2026, 3, 12), "王老师", "1.50");
    insertLesson(LESSON_2, CLASS_A, LocalDate.of(2026, 3, 19), "李老师", "2.00");
    insertLesson(LESSON_PREVIOUS, CLASS_A, LocalDate.of(2026, 2, 10), "王老师", "1.00");
    insertLesson(LESSON_OTHER, CLASS_OTHER, LocalDate.of(2026, 3, 12), "他校老师", "3.00");
    update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,lesson_id,hours,amount,settlement_mode,"
            + "price_snapshot,hours_snapshot,posted_at) values (?,?,?,?,'1.50','150.00',1,1000.00,10.00,?)",
        UUID.randomUUID(),
        TENANT,
        ENROLLMENT_A,
        LESSON_1,
        at(2026, 3, 12, 12, 0));
    for (var action : List.of("REPORT_READ", "REPORT_EXPORT", "REPORT_MONTHLY_FINALIZE"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'REPORT_READ','ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'REPORT_READ','ALLOW')",
        TENANT,
        OUTSIDER,
        OTHER_SCHOOL);
  }

  static void insertCustomer(UUID id, String name, String phone, OffsetDateTime createdAt)
      throws Exception {
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + "normalized_phone,created_at) values (?,?,?,?,?,?,?,?,?)",
        id,
        TENANT,
        SCHOOL,
        OPS,
        OPS,
        name,
        phone,
        phone,
        createdAt);
  }

  static void insertLink(UUID customerId, UUID studentId) throws Exception {
    update(
        "insert into admissions.customer_student_link(tenant_id,customer_id,student_id,school_id,"
            + "owner_id,request_id,fingerprint,created_at) values (?,?,?,?,?,?,?,?)",
        TENANT,
        customerId,
        studentId,
        SCHOOL,
        OPS,
        UUID.randomUUID(),
        "0".repeat(64),
        customerId.equals(CUSTOMER_A) ? at(2026, 3, 15, 9, 0) : at(2026, 2, 22, 9, 0));
  }

  static void insertEnrollment(
      UUID id,
      UUID studentId,
      String product,
      String price,
      String fee,
      String hours,
      OffsetDateTime at)
      throws Exception {
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + "curriculum_name,product_name,price,hours,service_fee,settlement_mode,status,campus_id,"
            + "created_at,approved_at) values (?,?,?,?,?,?,?,?,?,?,?,1,'ACTIVE',?,?,?)",
        id,
        TENANT,
        SCHOOL,
        studentId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        product,
        product,
        new BigDecimal(price),
        new BigDecimal(hours),
        new BigDecimal(fee),
        CAMPUS,
        at,
        at);
  }

  static void insertReceipt(
      UUID studentId, UUID enrollmentId, String amount, LocalDate occurredOn, String status)
      throws Exception {
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,intended_enrollment_id,amount,method,"
            + "occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot)"
            + " values (?,?,?,?,?,?,'CASH',?,?,'UNSPECIFIED','现金','预收或历史收款')",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        studentId,
        enrollmentId,
        new BigDecimal(amount),
        occurredOn,
        status);
  }

  static void insertRefund(
      String amount,
      String status,
      OffsetDateTime paidAt,
      OffsetDateTime preparedAt,
      UUID enrollmentId)
      throws Exception {
    var refundId = UUID.randomUUID();
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id)"
            + " values (?,?,?,?,'SETTLED',?)",
        UUID.randomUUID(),
        TENANT,
        STUDENT_A,
        new BigDecimal(amount),
        refundId);
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,reservation_id,"
            + "amount,status,prepared_at,paid_at) values (?,?,?,?,?,(select id from funds.reservation"
            + " where tenant_id=? and refund_id=?),?,?,?,?)",
        refundId,
        TENANT,
        SCHOOL,
        STUDENT_A,
        enrollmentId,
        TENANT,
        refundId,
        new BigDecimal(amount),
        status,
        preparedAt,
        paidAt);
  }

  static void insertCampaign(String name, LocalDate start, LocalDate end, String actual)
      throws Exception {
    update(
        "insert into admissions.marketing_campaign(id,tenant_id,school_id,name,start_date,end_date,status,"
            + "budget_amount,actual_amount,owner_id) values (?,?,?,?,?,?,'CLOSED',?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        name,
        start,
        end,
        new BigDecimal(actual),
        new BigDecimal(actual),
        OPS);
  }

  static void insertLesson(UUID id, UUID classId, LocalDate day, String teacher, String hours)
      throws Exception {
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,teacher_name,"
            + "room_name,topic,hours,status,curriculum_id) values (?,?,?,?,?,?,?,?,?,?,'CONFIRMED',?)",
        id,
        TENANT,
        classId,
        day,
        java.sql.Time.valueOf(day.atTime(9, 0).toLocalTime()),
        java.sql.Time.valueOf(day.atTime(11, 0).toLocalTime()),
        teacher,
        "月度教室",
        "月度课次",
        new BigDecimal(hours),
        CURRICULUM);
  }

  static OffsetDateTime at(int year, int month, int day, int hour, int minute) {
    return LocalDate.of(year, month, day).atTime(hour, minute).atZone(ZONE).toOffsetDateTime();
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  static long scalar(String sql, Object... args) {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      var r = s.executeQuery();
      if (!r.next()) throw new IllegalStateException("没有结果");
      return r.getLong(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  MonthlyReport monthly(UUID account, String period) {
    return asActor(account, () -> reports.monthly(SCHOOL, period));
  }

  static MonthlyMetric metric(MonthlyReport report, String blockKey, String metricKey) {
    var block =
        report.blocks().stream().filter(b -> b.key().equals(blockKey)).findFirst().orElseThrow();
    return block.metrics().stream()
        .filter(m -> m.key().equals(metricKey))
        .findFirst()
        .orElseThrow();
  }

  @Test
  @Order(99)
  void historicalCorrectionRestatesOriginalMonthButRefundFollowsPayment() throws Exception {
    insertReceipt(STUDENT_A, ENROLLMENT_A, "360.00", LocalDate.of(2026, 8, 20), "CONFIRMED");
    assertThat(metric(monthly(OPS, "2026-08"), "ENROLLMENT", "receiptAmount").value())
        .isEqualTo("360.00");
    insertRefund(
        "40.00",
        "PAID",
        OffsetDateTime.parse("2026-08-31T16:00:00Z"),
        OffsetDateTime.parse("2026-08-31T15:59:00Z"),
        ENROLLMENT_A);
    update(
        "insert into funds.receipt_reversal(id,tenant_id,school_id,student_id,receipt_id,amount,reason,period,reversed_by,reversed_at) select ?,tenant_id,school_id,student_id,id,amount,'历史错收','2026-08',?,? from funds.receipt where tenant_id=? and school_id=? and student_id=? and occurred_on=? and amount=360",
        UUID.randomUUID(),
        OPS,
        at(2026, 9, 3, 9, 0),
        TENANT,
        SCHOOL,
        STUDENT_A,
        LocalDate.of(2026, 8, 20));
    insertReceipt(STUDENT_A, ENROLLMENT_A, "300.00", LocalDate.of(2026, 8, 20), "CONFIRMED");
    var august = monthly(OPS, "2026-08");
    var september = monthly(OPS, "2026-09");
    assertThat(metric(august, "ENROLLMENT", "receiptAmount").value()).isEqualTo("300.00");
    assertThat(metric(august, "REFUND", "refundAmount").value()).isEqualTo("0.00");
    assertThat(metric(september, "ENROLLMENT", "receiptAmount").value()).isEqualTo("0.00");
    assertThat(metric(september, "ENROLLMENT", "receiptAmount").previous()).isEqualTo("300.00");
    assertThat(metric(september, "REFUND", "refundAmount").value()).isEqualTo("40.00");
  }

  @Test
  @Order(1)
  void liveReportBreaksDownSixBlocksWithMonthOnMonth() {
    var report = monthly(OPS, PERIOD);
    assertThat(report.schoolName()).isEqualTo("月度报表学校");
    assertThat(report.period()).isEqualTo(PERIOD);
    assertThat(report.status()).isEqualTo("DRAFT");
    assertThat(report.provisional()).isTrue();
    assertThat(report.finalizedAt()).isNull();
    assertThat(report.blocks())
        .extracting(b -> b.key())
        .containsExactly(
            "ADMISSIONS", "ENROLLMENT", "REFUND", "EXPENSE", "CONSUMPTION", "TEACHING");

    assertThat(metric(report, "ADMISSIONS", "registered").value()).isEqualTo("1");
    assertThat(metric(report, "ADMISSIONS", "registered").previous()).isEqualTo("1");
    assertThat(metric(report, "ADMISSIONS", "effectiveConsult").value()).isEqualTo("1");
    assertThat(metric(report, "ADMISSIONS", "converted").value()).isEqualTo("1");
    var conversion = metric(report, "ADMISSIONS", "conversionRate");
    assertThat(conversion.value()).isEqualTo("100.00");
    assertThat(conversion.change()).isEqualTo("0.00");
    assertThat(conversion.unit()).isEqualTo("%");
    assertThat(conversion.changeRate()).isNull();

    assertThat(metric(report, "ENROLLMENT", "enrollmentCount").value()).isEqualTo("1");
    assertThat(metric(report, "ENROLLMENT", "receivable").value()).isEqualTo("1100.00");
    assertThat(metric(report, "ENROLLMENT", "receivable").previous()).isEqualTo("800.00");
    assertThat(metric(report, "ENROLLMENT", "receiptCount").value()).isEqualTo("2");
    assertThat(metric(report, "ENROLLMENT", "receiptAmount").value()).isEqualTo("800.00");
    assertThat(metric(report, "ENROLLMENT", "receiptAmount").previous()).isEqualTo("300.00");
    assertThat(metric(report, "ENROLLMENT", "receiptAmount").changeRate()).isEqualTo("166.67");

    assertThat(metric(report, "REFUND", "refundCount").value()).isEqualTo("2");
    assertThat(metric(report, "REFUND", "refundAmount").value()).isEqualTo("110.00");
    assertThat(metric(report, "REFUND", "refundAmount").previous()).isEqualTo("0.00");
    assertThat(metric(report, "REFUND", "refundAmount").changeRate()).isNull();
    assertThat(metric(report, "REFUND", "pendingRefundCount").value()).isEqualTo("1");

    assertThat(metric(report, "EXPENSE", "campaignCost").value()).isEqualTo("500.00");
    assertThat(metric(report, "EXPENSE", "campaignCost").previous()).isEqualTo("400.00");

    assertThat(metric(report, "CONSUMPTION", "consumptionCount").value()).isEqualTo("1");
    assertThat(metric(report, "CONSUMPTION", "consumptionHours").value()).isEqualTo("1.50");
    assertThat(metric(report, "CONSUMPTION", "consumptionAmount").value()).isEqualTo("150.00");

    assertThat(metric(report, "TEACHING", "lessonCount").value()).isEqualTo("2");
    assertThat(metric(report, "TEACHING", "lessonHours").value()).isEqualTo("3.50");
    assertThat(metric(report, "TEACHING", "teacherCount").value()).isEqualTo("2");
  }

  @Test
  @Order(2)
  void previousMonthIsReadIndependently() {
    var previous = monthly(OPS, PREVIOUS);
    assertThat(previous.period()).isEqualTo(PREVIOUS);
    assertThat(metric(previous, "ADMISSIONS", "registered").value()).isEqualTo("1");
    assertThat(metric(previous, "ADMISSIONS", "converted").value()).isEqualTo("1");
    assertThat(metric(previous, "ENROLLMENT", "receivable").value()).isEqualTo("800.00");
    assertThat(metric(previous, "ENROLLMENT", "receiptAmount").value()).isEqualTo("300.00");
    assertThat(metric(previous, "REFUND", "refundCount").value()).isEqualTo("0");
    assertThat(metric(previous, "TEACHING", "lessonCount").value()).isEqualTo("1");
    assertThat(metric(previous, "TEACHING", "lessonHours").value()).isEqualTo("1.00");
  }

  @Test
  @Order(3)
  void finalizeStoresImmutableSnapshot() throws Exception {
    var finalized =
        asActor(OPS, () -> reports.finalizeMonthly(SCHOOL, FINAL_PERIOD, FINALIZE_REQUEST));
    assertThat(finalized.status()).isEqualTo("FINALIZED");
    assertThat(finalized.provisional()).isFalse();
    assertThat(finalized.period()).isEqualTo(FINAL_PERIOD);
    assertThat(finalized.finalizedAt()).isNotNull();
    assertThat(finalized.finalizedByName()).startsWith("monthly-ops");
    assertThat(metric(finalized, "ENROLLMENT", "receiptAmount").value()).isEqualTo("0.00");

    insertReceipt(STUDENT_A, ENROLLMENT_A, "999.00", LocalDate.of(2026, 4, 15), "CONFIRMED");
    var reread = monthly(OPS, FINAL_PERIOD);
    assertThat(reread.provisional()).isFalse();
    assertThat(reread.status()).isEqualTo("FINALIZED");
    assertThat(metric(reread, "ENROLLMENT", "receiptAmount").value()).isEqualTo("0.00");
    assertThat(metric(reread, "ENROLLMENT", "receiptCount").value()).isEqualTo("0");
    assertThat(
            scalar(
                "select count(*) from report.monthly_report where tenant_id=? and school_id=? and period=?",
                TENANT,
                SCHOOL,
                FINAL_PERIOD))
        .isEqualTo(1L);
    assertThat(
            scalar(
                "select count(*) from audit.query_event where tenant_id=? and school_id=?"
                    + " and action='REPORT_MONTHLY_FINALIZED'",
                TENANT,
                SCHOOL))
        .isEqualTo(1L);
  }

  @Test
  @Order(4)
  void replayingSameRequestReturnsSameSnapshot() {
    var replay =
        asActor(OPS, () -> reports.finalizeMonthly(SCHOOL, FINAL_PERIOD, FINALIZE_REQUEST));
    assertThat(replay.finalizedAt()).isNotNull();
    assertThat(metric(replay, "ENROLLMENT", "receiptAmount").value()).isEqualTo("0.00");
    assertThat(
            scalar(
                "select count(*) from report.monthly_report where tenant_id=? and school_id=?",
                TENANT,
                SCHOOL))
        .isEqualTo(1L);
  }

  @Test
  @Order(5)
  void finalizingAgainWithNewRequestIsRejected() {
    assertThatThrownBy(
            () ->
                asActor(
                    OPS, () -> reports.finalizeMonthly(SCHOOL, FINAL_PERIOD, UUID.randomUUID())))
        .isInstanceOf(ReportConflict.class)
        .satisfies(
            error ->
                assertThat(((ReportConflict) error).code()).isEqualTo("MONTHLY_REPORT_FINALIZED"));
  }

  @Test
  @Order(6)
  void reusingRequestForAnotherPeriodIsFingerprintMismatch() {
    assertThatThrownBy(
            () -> asActor(OPS, () -> reports.finalizeMonthly(SCHOOL, "2026-05", FINALIZE_REQUEST)))
        .isInstanceOf(ReportConflict.class)
        .satisfies(
            error -> assertThat(((ReportConflict) error).code()).isEqualTo("IDEMPOTENCY_MISMATCH"));
  }

  @Test
  @Order(7)
  void permissionBoundariesAreEnforced() {
    assertThat(monthly(VIEWER, PERIOD).blocks()).hasSize(6);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER, () -> reports.finalizeMonthly(SCHOOL, "2026-06", UUID.randomUUID())))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(VIEWER, () -> reports.exportMonthlyCsv(SCHOOL, PERIOD)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> monthly(OUTSIDER, PERIOD)).isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(OPS, () -> reports.monthly(OTHER_SCHOOL, PERIOD)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @Order(8)
  void invalidPeriodsAreRejected() {
    for (var period : List.of("2026-13", "2026-3", "2026/03", "abc"))
      assertThatThrownBy(() -> monthly(OPS, period))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("期间格式无效");
    assertThatThrownBy(() -> asActor(OPS, () -> reports.monthly(null, PERIOD)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> asActor(OPS, () -> reports.finalizeMonthly(SCHOOL, "2026-07", null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("requestId");
  }

  @Test
  @Order(9)
  void exportCsvCoversEveryMetric() {
    var csv = asActor(OPS, () -> reports.exportMonthlyCsv(SCHOOL, PERIOD));
    var lines = csv.split("\r\n");
    assertThat(csv).startsWith("\ufeff区块,指标,本月,上月,变化,变化率,单位");
    // 成本支出块：合并财务流后 finance.expense 上线，运行时并入「费用支出」指标
    assertThat(lines).hasSize(1 + 4 + 4 + 3 + 2 + 3 + 3);
    assertThat(csv).contains("招生,登记人数,1,1,0,0.00,人");
    assertThat(csv).contains("教师课时,课时,3.50,1.00,2.50,250.00,课时");
  }

  @Test
  @Order(10)
  void queryAuditRecordsDomainAndMonth() {
    assertThat(
            scalar(
                "select count(*) from audit.query_event where tenant_id=? and school_id=?"
                    + " and action='REPORT_QUERIED' and domain='MONTHLY'",
                TENANT,
                SCHOOL))
        .isGreaterThanOrEqualTo(1L);
  }
}
