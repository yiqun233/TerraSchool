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
import org.teraschool.report.api.SalesGroup;
import org.teraschool.report.api.SalesReport;
import org.teraschool.report.api.SalesReportQueries;

/**
 * K05-01 销售额与业务构成：以收款与退款事实计收入，按学校/校区/月份/产品/顾问五个维度分组。
 *
 * <p>种子事实覆盖已确认与作废收款、已付与待付退款、未分配收款、没有报名归属的退款、跨校数据与区间外数据， 便于同时检验金额拆分、净额与未归属分组。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SalesReportTest {
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  static final String FROM = "2026-03-01", TO = "2026-04-30";
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CONSULTANT = UUID.randomUUID(),
      STUDENT = UUID.randomUUID(),
      ENROLLMENT_A = UUID.randomUUID(),
      ENROLLMENT_B = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired SalesReportQueries reports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "销售额报表机构");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        List.of(
            new Object[] {OPS, "sales-ops"},
            new Object[] {VIEWER, "sales-viewer"},
            new Object[] {OUTSIDER, "sales-outsider"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[1] + "-" + TENANT.toString().substring(0, 8),
          encoder.encode(PASSWORD));
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','销售额学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','销售额他校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','销售额东校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.employee(id,tenant_id,school_id,campus_id,name) values (?,?,?,?,'张顾问')",
        CONSULTANT,
        TENANT,
        SCHOOL,
        CAMPUS);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id)"
            + " values (?,?,'S001','销售额学员','FEMALE',?,?)",
        STUDENT,
        TENANT,
        SCHOOL,
        CAMPUS);
    insertEnrollment(ENROLLMENT_A, "雅思强化班", "1000.00", "100.00", CAMPUS, CONSULTANT);
    insertEnrollment(ENROLLMENT_B, "托福基础班", "800.00", "0.00", CAMPUS, null);
    // 已确认收款：一笔走分配、一笔走意向报名、一笔完全没有报名归属。
    var receipt = insertReceipt("1100.00", LocalDate.of(2026, 3, 5), "CONFIRMED", ENROLLMENT_A);
    update(
        "insert into funds.allocation(id,tenant_id,receipt_id,enrollment_id,amount,status)"
            + " values (?,?,?,?,'1100.00','ACTIVE')",
        UUID.randomUUID(),
        TENANT,
        receipt,
        ENROLLMENT_A);
    insertReceipt("550.00", LocalDate.of(2026, 4, 10), "CONFIRMED", ENROLLMENT_A);
    insertReceipt("330.00", LocalDate.of(2026, 4, 20), "CONFIRMED", null);
    insertReceipt("999.00", LocalDate.of(2026, 3, 15), "VOIDED", ENROLLMENT_A);
    insertReceipt("700.00", LocalDate.of(2026, 2, 28), "CONFIRMED", ENROLLMENT_A);
    // 跨校收款不属于本学校口径。
    insertOtherSchoolReceipt();
    insertRefund("220.00", "PAID", at(2026, 4, 5, 10, 0), ENROLLMENT_A);
    insertRefund("100.00", "PREPARED", null, ENROLLMENT_A);
    insertRefund("50.00", "PAID", at(2026, 4, 6, 10, 0), ENROLLMENT_B);
    for (var action : List.of("REPORT_READ", "REPORT_EXPORT"))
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

  static void insertEnrollment(
      UUID id, String product, String price, String fee, UUID campus, UUID consultant)
      throws Exception {
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + "curriculum_name,product_name,price,hours,service_fee,settlement_mode,status,campus_id,"
            + "consultant_id,created_at,approved_at) values (?,?,?,?,?,?,?,?,?,8,?,1,'ACTIVE',?,?,?,?)",
        id,
        TENANT,
        SCHOOL,
        STUDENT,
        UUID.randomUUID(),
        UUID.randomUUID(),
        product,
        product,
        new BigDecimal(price),
        new BigDecimal(fee),
        campus,
        consultant,
        at(2026, 2, 20, 9, 0),
        at(2026, 2, 20, 9, 0));
  }

  static UUID insertReceipt(
      String amount, LocalDate occurredOn, String status, UUID intendedEnrollment)
      throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,intended_enrollment_id,amount,method,"
            + "occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot)"
            + " values (?,?,?,?,?,?,'CASH',?,?,'UNSPECIFIED','现金','预收或历史收款')",
        id,
        TENANT,
        SCHOOL,
        STUDENT,
        intendedEnrollment,
        new BigDecimal(amount),
        occurredOn,
        status);
    return id;
  }

  static void insertOtherSchoolReceipt() throws Exception {
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,intended_enrollment_id,amount,method,"
            + "occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot)"
            + " values (?,?,?,?,null,500.00,'CASH',?,'CONFIRMED','UNSPECIFIED','现金','预收或历史收款')",
        UUID.randomUUID(),
        TENANT,
        OTHER_SCHOOL,
        STUDENT,
        LocalDate.of(2026, 3, 15));
  }

  static void insertRefund(String amount, String status, OffsetDateTime paidAt, UUID enrollmentId)
      throws Exception {
    var refundId = UUID.randomUUID();
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id)"
            + " values (?,?,?,?,'SETTLED',?)",
        UUID.randomUUID(),
        TENANT,
        STUDENT,
        new BigDecimal(amount),
        refundId);
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,reservation_id,"
            + "amount,status,prepared_at,paid_at) values (?,?,?,?,?,(select id from funds.reservation"
            + " where tenant_id=? and refund_id=?),?,?,?,?)",
        refundId,
        TENANT,
        SCHOOL,
        STUDENT,
        enrollmentId,
        TENANT,
        refundId,
        new BigDecimal(amount),
        status,
        paidAt == null ? at(2026, 4, 6, 9, 0) : paidAt.minusDays(1),
        paidAt);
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

  SalesReport report(UUID account, String groupBy) {
    return asActor(account, () -> reports.sales(SCHOOL, FROM, TO, groupBy));
  }

  static SalesGroup group(SalesReport report, String key) {
    return report.rows().stream().filter(r -> r.key().equals(key)).findFirst().orElseThrow();
  }

  @Test
  @Order(1)
  void productGroupingSplitsTuitionAndServiceFee() {
    var report = report(OPS, "PRODUCT");
    assertThat(report.schoolName()).isEqualTo("销售额学校");
    assertThat(report.from()).isEqualTo(FROM);
    assertThat(report.to()).isEqualTo(TO);
    assertThat(report.groupBy()).isEqualTo("PRODUCT");
    assertThat(report.rows()).hasSize(3);
    assertThat(report.rows())
        .extracting(r -> r.key())
        .containsExactly("雅思强化班", "UNASSIGNED", "托福基础班");

    var ielts = group(report, "雅思强化班");
    assertThat(ielts.label()).isEqualTo("雅思强化班");
    assertThat(ielts.receiptCount()).isEqualTo(2);
    assertThat(ielts.collected()).isEqualTo("1650.00");
    assertThat(ielts.tuitionCollected()).isEqualTo("1500.00");
    assertThat(ielts.serviceFeeCollected()).isEqualTo("150.00");
    assertThat(ielts.refundCount()).isEqualTo(1);
    assertThat(ielts.refunded()).isEqualTo("220.00");
    assertThat(ielts.net()).isEqualTo("1430.00");
    assertThat(ielts.tuitionNet()).isEqualTo("1300.00");
    assertThat(ielts.serviceFeeNet()).isEqualTo("130.00");

    var unassigned = group(report, "UNASSIGNED");
    assertThat(unassigned.label()).isEqualTo("未归属产品");
    assertThat(unassigned.receiptCount()).isEqualTo(1);
    assertThat(unassigned.collected()).isEqualTo("330.00");
    assertThat(unassigned.tuitionCollected()).isEqualTo("330.00");
    assertThat(unassigned.serviceFeeCollected()).isEqualTo("0.00");

    var toefl = group(report, "托福基础班");
    assertThat(toefl.receiptCount()).isZero();
    assertThat(toefl.refundCount()).isEqualTo(1);
    assertThat(toefl.refunded()).isEqualTo("50.00");
    assertThat(toefl.net()).isEqualTo("-50.00");
    assertThat(toefl.tuitionNet()).isEqualTo("-50.00");

    assertThat(report.receiptCount()).isEqualTo(3);
    assertThat(report.collected()).isEqualTo("1980.00");
    assertThat(report.tuitionCollected()).isEqualTo("1830.00");
    assertThat(report.serviceFeeCollected()).isEqualTo("150.00");
    assertThat(report.refundCount()).isEqualTo(2);
    assertThat(report.refunded()).isEqualTo("270.00");
    assertThat(report.net()).isEqualTo("1710.00");
    assertThat(report.tuitionNet()).isEqualTo("1580.00");
    assertThat(report.serviceFeeNet()).isEqualTo("130.00");
  }

  @Test
  @Order(2)
  void campusGroupingKeepsUnassignedBucket() {
    var report = report(OPS, "CAMPUS");
    assertThat(report.rows()).hasSize(2);
    var campus = group(report, CAMPUS.toString());
    assertThat(campus.label()).isEqualTo("销售额东校区");
    assertThat(campus.collected()).isEqualTo("1650.00");
    assertThat(campus.refunded()).isEqualTo("270.00");
    assertThat(campus.net()).isEqualTo("1380.00");
    var unassigned = group(report, "UNASSIGNED");
    assertThat(unassigned.label()).isEqualTo("未分校区");
    assertThat(unassigned.collected()).isEqualTo("330.00");
    assertThat(unassigned.net()).isEqualTo("330.00");
  }

  @Test
  @Order(3)
  void consultantGroupingKeepsUnassignedBucket() {
    var report = report(OPS, "CONSULTANT");
    var consultant = group(report, CONSULTANT.toString());
    assertThat(consultant.label()).isEqualTo("张顾问");
    assertThat(consultant.collected()).isEqualTo("1650.00");
    assertThat(consultant.refunded()).isEqualTo("220.00");
    assertThat(consultant.net()).isEqualTo("1430.00");
    var unassigned = group(report, "UNASSIGNED");
    assertThat(unassigned.label()).isEqualTo("未归属顾问");
    assertThat(unassigned.collected()).isEqualTo("330.00");
    assertThat(unassigned.refunded()).isEqualTo("50.00");
    assertThat(unassigned.net()).isEqualTo("280.00");
  }

  @Test
  @Order(4)
  void monthGroupingSortsChronologically() {
    var report = report(OPS, "MONTH");
    assertThat(report.rows()).extracting(r -> r.key()).containsExactly("2026-03", "2026-04");
    var march = report.rows().getFirst();
    assertThat(march.collected()).isEqualTo("1100.00");
    assertThat(march.refunded()).isEqualTo("0.00");
    assertThat(march.net()).isEqualTo("1100.00");
    var april = report.rows().getLast();
    assertThat(april.receiptCount()).isEqualTo(2);
    assertThat(april.collected()).isEqualTo("880.00");
    assertThat(april.refundCount()).isEqualTo(2);
    assertThat(april.refunded()).isEqualTo("270.00");
    assertThat(april.net()).isEqualTo("610.00");
  }

  @Test
  @Order(5)
  void schoolGroupingIsSingleTotalsRow() {
    var report = report(OPS, "SCHOOL");
    assertThat(report.rows()).hasSize(1);
    var school = report.rows().getFirst();
    assertThat(school.label()).isEqualTo("销售额学校");
    assertThat(school.collected()).isEqualTo("1980.00");
    assertThat(school.net()).isEqualTo("1710.00");
    assertThat(report.collected()).isEqualTo("1980.00");
    assertThat(report.net()).isEqualTo("1710.00");
  }

  @Test
  @Order(6)
  void singleDayRangeOnlyCountsThatDay() {
    var single = asActor(OPS, () -> reports.sales(SCHOOL, "2026-04-10", "2026-04-10", "PRODUCT"));
    assertThat(single.receiptCount()).isEqualTo(1);
    assertThat(single.collected()).isEqualTo("550.00");
    assertThat(single.refundCount()).isZero();
  }

  @Test
  @Order(7)
  void permissionBoundariesAreEnforced() {
    assertThat(report(VIEWER, "SCHOOL").rows()).hasSize(1);
    assertThatThrownBy(
            () -> asActor(VIEWER, () -> reports.exportSalesCsv(SCHOOL, FROM, TO, "SCHOOL")))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> report(OUTSIDER, "SCHOOL")).isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(OPS, () -> reports.sales(OTHER_SCHOOL, FROM, TO, "SCHOOL")))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @Order(8)
  void invalidParametersAreRejected() {
    assertThatThrownBy(() -> report(OPS, "DAY"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("分组维度");
    assertThatThrownBy(() -> asActor(OPS, () -> reports.sales(SCHOOL, FROM, TO, "STUDENT")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> asActor(OPS, () -> reports.sales(SCHOOL, "2026-04-30", "2026-03-01", "SCHOOL")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结束日期不能早于起始日期");
    assertThatThrownBy(() -> asActor(OPS, () -> reports.sales(SCHOOL, "2026-13-01", TO, "SCHOOL")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("起始日期格式无效");
    assertThatThrownBy(
            () -> asActor(OPS, () -> reports.sales(SCHOOL, "2025-01-01", "2026-01-03", "SCHOOL")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("367");
    assertThatThrownBy(() -> asActor(OPS, () -> reports.sales(null, FROM, TO, "SCHOOL")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(report(OPS, "school").groupBy()).isEqualTo("SCHOOL");
  }

  @Test
  @Order(9)
  void exportCsvContainsGroupsAndTotalRow() {
    var csv = asActor(OPS, () -> reports.exportSalesCsv(SCHOOL, FROM, TO, "PRODUCT"));
    assertThat(csv).startsWith("\ufeff分组,实收笔数,实收金额,学费实收,服务费实收,退款笔数,退款金额,净额,学费净额,服务费净额");
    var lines = csv.split("\r\n");
    assertThat(lines).hasSize(1 + 3 + 1);
    assertThat(csv).contains("雅思强化班,2,1650.00,1500.00,150.00,1,220.00,1430.00,1300.00,130.00");
    assertThat(csv).contains("合计,3,1980.00,1830.00,150.00,2,270.00,1710.00,1580.00,130.00");
  }

  @Test
  @Order(10)
  void auditRecordsQueryAndExport() {
    assertThat(
            scalar(
                "select count(*) from audit.query_event where tenant_id=? and school_id=?"
                    + " and action='REPORT_QUERIED' and domain='SALES'",
                TENANT,
                SCHOOL))
        .isGreaterThanOrEqualTo(1L);
    assertThat(
            scalar(
                "select count(*) from audit.query_event where tenant_id=? and school_id=?"
                    + " and action='REPORT_EXPORTED' and domain='SALES'",
                TENANT,
                SCHOOL))
        .isGreaterThanOrEqualTo(1L);
  }
}
