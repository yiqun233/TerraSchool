package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.principal;
import static org.teraschool.server.EngineeringTest.update;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.TeachingQueries;

/**
 * 学员消费明细与汇总（H12-01）：日期过滤、五类消费计入净消费、汇总合计、CSV 与权限门禁。
 *
 * <p>区间只决定明细里各类消费金额的归属；剩余课时与剩余应收是时点余额，始终按全量数据计算。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StudentConsumptionSummaryTest {
  static final LocalDate LESSON_IN = LocalDate.of(2026, 3, 10),
      LESSON_OUT = LocalDate.of(2026, 1, 15),
      SERVICE_IN = LocalDate.of(2026, 4, 5),
      SERVICE_PENDING = LocalDate.of(2026, 4, 6),
      EXTRA_IN = LocalDate.of(2026, 3, 20),
      EXTRA_PENDING = LocalDate.of(2026, 3, 21),
      REFUND_A_ON = LocalDate.of(2026, 3, 15),
      REFUND_B_ON = LocalDate.of(2026, 4, 20),
      JANUARY_FROM = LocalDate.of(2026, 1, 1),
      JANUARY_TO = LocalDate.of(2026, 1, 31);
  static final String FROM = "2026-03-01", TO = "2026-04-30";
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CLASS = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      STUDENT_INJ = UUID.randomUUID(),
      ENROLLMENT_A = UUID.randomUUID(),
      ENROLLMENT_B = UUID.randomUUID(),
      ENROLLMENT_INJ = UUID.randomUUID(),
      SERVICE_ITEM = UUID.randomUUID(),
      EXTRA_CHARGE = UUID.randomUUID(),
      RESERVATION_A = UUID.randomUUID(),
      RESERVATION_B = UUID.randomUUID(),
      OPERATOR = UUID.randomUUID(),
      VIEWER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;
  @Autowired TeachingQueries consumptionReports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "消费机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','消费学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','消费校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'消费课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,'消费班')",
        CLASS,
        TENANT,
        SCHOOL,
        CURRICULUM);
    for (var row :
        List.of(
            new Object[] {STUDENT_A, "S0601", "学员甲"},
            new Object[] {STUDENT_B, "S0602", "学员乙"},
            // 以公式字符开头的姓名用于验证 CSV 防公式注入。
            new Object[] {STUDENT_INJ, "S0603", "=SUM(A1)"}))
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id)"
              + " values (?,?,?,?,'FEMALE',?,?)",
          row[0],
          TENANT,
          row[1],
          row[2],
          SCHOOL,
          CAMPUS);
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,settlement_mode,status,"
            + "campus_id) values (?,?,?,?,?,?,'消费课程','消费产品','1000.00','10',1,'ACTIVE',?)",
        ENROLLMENT_A,
        TENANT,
        SCHOOL,
        STUDENT_A,
        UUID.randomUUID(),
        UUID.randomUUID(),
        CAMPUS);
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,settlement_mode,status,"
            + "campus_id) values (?,?,?,?,?,?,'消费课程','消费产品','500.00','5',2,'ACTIVE',?)",
        ENROLLMENT_B,
        TENANT,
        SCHOOL,
        STUDENT_B,
        UUID.randomUUID(),
        UUID.randomUUID(),
        CAMPUS);
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,settlement_mode,status,"
            + "campus_id) values (?,?,?,?,?,?,'消费课程','消费产品','300.00','3',1,'ACTIVE',?)",
        ENROLLMENT_INJ,
        TENANT,
        SCHOOL,
        STUDENT_INJ,
        UUID.randomUUID(),
        UUID.randomUUID(),
        CAMPUS);
    update(
        "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on)"
            + " values (?,?,?,'2026-01-01')",
        TENANT,
        ENROLLMENT_A,
        CLASS);
    // 课次消费：区间内 2.00 课时 200.00，区间外（1 月）1.00 课时 100.00；B 区间内 1.00 课时 100.00。
    writeLesson(LESSON_IN, "2.00", LESSON_OUT, "1.00");
    update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,lesson_id,hours,amount,"
            + "settlement_mode,price_snapshot,hours_snapshot,source) values"
            + " (?,?,?,(select id from teaching.lesson where tenant_id=? and lesson_date=?),2.00,200.00,1,1000.00,10.00,'LESSON')",
        UUID.randomUUID(),
        TENANT,
        ENROLLMENT_A,
        TENANT,
        LESSON_IN);
    update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,lesson_id,hours,amount,"
            + "settlement_mode,price_snapshot,hours_snapshot,source) values"
            + " (?,?,?,(select id from teaching.lesson where tenant_id=? and lesson_date=?),1.00,100.00,1,1000.00,10.00,'LESSON')",
        UUID.randomUUID(),
        TENANT,
        ENROLLMENT_A,
        TENANT,
        LESSON_OUT);
    update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,lesson_id,hours,amount,"
            + "settlement_mode,price_snapshot,hours_snapshot,source) values"
            + " (?,?,?,(select id from teaching.lesson where tenant_id=? and lesson_date=?),1.00,100.00,2,500.00,5.00,'LESSON')",
        UUID.randomUUID(),
        TENANT,
        ENROLLMENT_B,
        TENANT,
        LESSON_IN.plusDays(2));
    // 服务费：审核通过才计入，待审核单据不计。
    update(
        "insert into enrollment.service_fee_item(id,tenant_id,enrollment_id,name,amount)"
            + " values (?,?,?,'教材服务费','100.00')",
        SERVICE_ITEM,
        TENANT,
        ENROLLMENT_A);
    serviceFee(UUID.randomUUID(), 80, SERVICE_IN, "APPROVED");
    serviceFee(UUID.randomUUID(), 50, SERVICE_PENDING, "PENDING");
    // 额外消费：审核通过挂应收调整，待审核不计。
    update(
        "insert into enrollment.charge(id,tenant_id,enrollment_id,kind,amount,reason)"
            + " values (?,?,?,'ADJUSTMENT','30.00','额外消费') ",
        EXTRA_CHARGE,
        TENANT,
        ENROLLMENT_A);
    extra(UUID.randomUUID(), 30, EXTRA_IN, "APPROVED", EXTRA_CHARGE);
    extra(UUID.randomUUID(), 20, EXTRA_PENDING, "PENDING", null);
    // 差额台账：只计 APPROVED，金额带符号。
    update(
        "insert into finance.difference_ledger(id,tenant_id,school_id,source_type,source_id,"
            + "enrollment_id,period,amount_delta,status,reason,created_by,request_id,fingerprint,"
            + "reviewed_by,reviewed_at) values (?,?,?,'SERVICE_FEE',?,?,'2026-04',15.00,'APPROVED',"
            + "'服务费差额',?,?,'0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',?,now())",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        UUID.randomUUID(),
        ENROLLMENT_A,
        OPERATOR,
        UUID.randomUUID().toString(),
        OPERATOR);
    // 现金退款：只计 PAID，按 Asia/Shanghai 支付日期归属。
    refund(RESERVATION_A, UUID.randomUUID(), STUDENT_A, ENROLLMENT_A, 100, REFUND_A_ON, "PAID");
    refund(RESERVATION_B, UUID.randomUUID(), STUDENT_B, ENROLLMENT_B, 50, REFUND_B_ON, "PAID");
    refund(
        UUID.randomUUID(), UUID.randomUUID(), STUDENT_A, ENROLLMENT_A, 40, REFUND_A_ON, "PREPARED");
    // 退课 1 课时：剩余课时 = 10 − 3 − 1 = 6。
    update(
        "insert into enrollment.hours_cancellation(tenant_id,enrollment_id,hours,amount,reason)"
            + " values (?,?,1.00,100.00,'消费报表退课')",
        TENANT,
        ENROLLMENT_A);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var pair :
        Map.of(OPERATOR, loginName("consume-ops"), VIEWER, loginName("consume-viewer")).entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair.getKey(),
          TENANT,
          pair.getValue(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {"TEACHING_READ", "FUNDS_READ", "FINANCE_REPORT_READ", "ENROLLMENT_READ"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPERATOR,
          SCHOOL,
          action);
    // 报表查看人只有教务与资金读取，缺 FINANCE_REPORT_READ，用于验证三重门禁。
    for (var action : new String[] {"TEACHING_READ", "FUNDS_READ", "ENROLLMENT_READ"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          VIEWER,
          SCHOOL,
          action);
  }

  /** 建两条课次：区间内 3 月 10 日与区间外 1 月 15 日，用于验证按课次日期归属。 */
  static void writeLesson(LocalDate in, String inHours, LocalDate out, String outHours)
      throws Exception {
    for (var pair : new Object[][] {{in, inHours}, {out, outHours}, {in.plusDays(2), "1.00"}})
      update(
          "insert into teaching.lesson(tenant_id,class_id,curriculum_id,lesson_date,starts_at,"
              + "ends_at,hours,status) values (?,?,?,?,'09:00','10:00',?,'CLOSED')",
          TENANT,
          CLASS,
          CURRICULUM,
          pair[0],
          new java.math.BigDecimal((String) pair[1]));
  }

  static void serviceFee(UUID id, int amount, LocalDate consumedOn, String status)
      throws Exception {
    var approved = status.equals("APPROVED");
    update(
        "insert into enrollment.service_fee_consumption(id,tenant_id,enrollment_id,"
            + "service_fee_item_id,amount,consumed_on,status,created_by,request_id,fingerprint,"
            + "reviewed_by,reviewed_at) values (?,?,?,?,?,?,?,?,?,"
            + "'0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',?,?)",
        id,
        TENANT,
        ENROLLMENT_A,
        SERVICE_ITEM,
        new java.math.BigDecimal(amount),
        consumedOn,
        status,
        OPERATOR,
        UUID.randomUUID().toString(),
        approved ? OPERATOR : null,
        approved ? java.time.OffsetDateTime.now() : null);
  }

  static void extra(UUID id, int amount, LocalDate occurredOn, String status, UUID chargeId)
      throws Exception {
    var approved = status.equals("APPROVED");
    update(
        "insert into enrollment.extra_consumption(id,tenant_id,enrollment_id,category,amount,"
            + "occurred_on,status,charge_id,created_by,request_id,fingerprint,reviewed_by,"
            + "reviewed_at) values (?,?,?,'MATERIAL',?,?,?,?,?,?,"
            + "'0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',?,?)",
        id,
        TENANT,
        ENROLLMENT_A,
        new java.math.BigDecimal(amount),
        occurredOn,
        status,
        chargeId,
        OPERATOR,
        UUID.randomUUID().toString(),
        approved ? OPERATOR : null,
        approved ? java.time.OffsetDateTime.now() : null);
  }

  static void refund(
      UUID reservationId,
      UUID refundId,
      UUID studentId,
      UUID enrollmentId,
      int amount,
      LocalDate paidOn,
      String status)
      throws Exception {
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id)"
            + " values (?,?,?,?,'SETTLED',?)",
        reservationId,
        TENANT,
        studentId,
        new java.math.BigDecimal(amount),
        refundId);
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,"
            + "reservation_id,amount,status,paid_at) values (?,?,?,?,?,?,?,?,?)",
        refundId,
        TENANT,
        SCHOOL,
        studentId,
        enrollmentId,
        reservationId,
        new java.math.BigDecimal(amount),
        status,
        status.equals("PAID")
            ? paidOn.atTime(10, 0).atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime()
            : null);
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

  static long scalar(String sql, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      var result = statement.executeQuery();
      if (!result.next()) throw new IllegalStateException("没有结果");
      return result.getLong(1);
    }
  }

  TeachingQueries.StudentConsumptionRow rowOf(
      TeachingQueries.StudentConsumptionPage page, UUID enrollmentId) {
    return page.items().stream()
        .filter(item -> item.enrollmentId().equals(enrollmentId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("没有该报名的明细行"));
  }

  @Test
  @Order(1)
  void dateRangeOnlyMovesAmountsWhileBalancesStayPointInTime() {
    var page =
        asActor(
            OPERATOR,
            () ->
                consumptionReports.studentConsumption(
                    SCHOOL,
                    JANUARY_FROM.toString(),
                    JANUARY_TO.toString(),
                    null,
                    null,
                    null,
                    null,
                    0,
                    50));
    var row = rowOf(page, ENROLLMENT_A);
    assertThat(row.consumedAmount()).isEqualTo("100.00");
    assertThat(row.consumedHours()).isEqualTo("1.00");
    assertThat(row.serviceFeeAmount()).isEqualTo("0.00");
    assertThat(row.extraAmount()).isEqualTo("0.00");
    assertThat(row.differenceAmount()).isEqualTo("0.00");
    assertThat(row.refundedAmount()).isEqualTo("0.00");
    assertThat(row.netConsumption()).isEqualTo("100.00");
    // 剩余课时与剩余应收按全量数据计算：3 课时已消费、1 课时已退、100.00 已退。
    assertThat(row.remainingHours()).isEqualTo("6.00");
    assertThat(row.remainingReceivable()).isEqualTo("475.00");
    // 区间内没有事件的报名仍保留一行零值，保证明细与汇总口径一致。
    assertThat(rowOf(page, ENROLLMENT_INJ).netConsumption()).isEqualTo("0.00");
  }

  @Test
  @Order(2)
  void approvedServiceFeeExtraAndDifferenceJoinNetConsumption() {
    var page =
        asActor(
            OPERATOR,
            () ->
                consumptionReports.studentConsumption(
                    SCHOOL, FROM, TO, null, null, null, null, 0, 50));
    assertThat(page.total()).isEqualTo(3);
    var row = rowOf(page, ENROLLMENT_A);
    assertThat(row.price()).isEqualTo("1000.00");
    assertThat(row.refundedAmount()).isEqualTo("100.00");
    assertThat(row.consumedAmount()).isEqualTo("200.00");
    assertThat(row.consumedHours()).isEqualTo("2.00");
    assertThat(row.serviceFeeAmount()).isEqualTo("80.00");
    assertThat(row.extraAmount()).isEqualTo("30.00");
    assertThat(row.differenceAmount()).isEqualTo("15.00");
    // 净消费 = 200.00 + 80.00 + 30.00 + 15.00，待审核的服务费与额外消费不计入。
    assertThat(row.netConsumption()).isEqualTo("325.00");
    assertThat(row.cancelledHours()).isEqualTo("1.00");
    assertThat(row.remainingHours()).isEqualTo("6.00");
    assertThat(row.remainingReceivable()).isEqualTo("475.00");
    var other = rowOf(page, ENROLLMENT_B);
    assertThat(other.netConsumption()).isEqualTo("100.00");
    assertThat(other.refundedAmount()).isEqualTo("50.00");
    assertThat(other.remainingHours()).isEqualTo("4.00");
    assertThat(other.remainingReceivable()).isEqualTo("350.00");
    var untouched = rowOf(page, ENROLLMENT_INJ);
    assertThat(untouched.netConsumption()).isEqualTo("0.00");
    assertThat(untouched.remainingHours()).isEqualTo("3.00");
    assertThat(untouched.remainingReceivable()).isEqualTo("300.00");
  }

  @Test
  @Order(3)
  void filtersNarrowRowsAndPagingIsBounded() {
    var byStudent =
        asActor(
            OPERATOR,
            () ->
                consumptionReports.studentConsumption(
                    SCHOOL, FROM, TO, STUDENT_B, null, null, null, 0, 50));
    assertThat(byStudent.items())
        .extracting(TeachingQueries.StudentConsumptionRow::enrollmentId)
        .containsExactly(ENROLLMENT_B);
    var byEnrollment =
        asActor(
            OPERATOR,
            () ->
                consumptionReports.studentConsumption(
                    SCHOOL, FROM, TO, null, ENROLLMENT_A, null, null, 0, 50));
    assertThat(byEnrollment.total()).isEqualTo(1);
    var byMode =
        asActor(
            OPERATOR,
            () ->
                consumptionReports.studentConsumption(
                    SCHOOL, FROM, TO, null, null, null, 2, 0, 50));
    assertThat(byMode.items())
        .extracting(TeachingQueries.StudentConsumptionRow::enrollmentId)
        .containsExactly(ENROLLMENT_B);
    var byClass =
        asActor(
            OPERATOR,
            () ->
                consumptionReports.studentConsumption(
                    SCHOOL, FROM, TO, null, null, CLASS, null, 0, 50));
    assertThat(byClass.items())
        .extracting(TeachingQueries.StudentConsumptionRow::enrollmentId)
        .containsExactly(ENROLLMENT_A);
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        consumptionReports.studentConsumption(
                            SCHOOL, FROM, TO, null, null, null, 9, 0, 50)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结算方式无效");
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        consumptionReports.studentConsumption(
                            SCHOOL, FROM, TO, null, null, null, null, 0, 101)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("分页超出范围");
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        consumptionReports.studentConsumption(
                            SCHOOL, "2026-04-30", "2026-03-01", null, null, null, null, 0, 50)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结束日期不能早于起始日期");
  }

  @Test
  @Order(4)
  void summaryGroupsAndTotalMatchDetail() {
    var page =
        asActor(
            OPERATOR,
            () ->
                consumptionReports.studentConsumption(
                    SCHOOL, FROM, TO, null, null, null, null, 0, 100));
    for (var groupBy : List.of("ENROLLMENT", "STUDENT", "MODE", "MONTH")) {
      var summary =
          asActor(
              OPERATOR,
              () -> consumptionReports.studentConsumptionSummary(SCHOOL, FROM, TO, groupBy));
      assertThat(summary.groupBy()).isEqualTo(groupBy);
      assertThat(summary.total().groupKey()).isEqualTo("TOTAL");
      assertThat(summary.total().netConsumption()).isEqualTo("425.00");
      // 合计行的金额必须等于各分组之和。
      var summed =
          summary.rows().stream()
              .map(item -> new java.math.BigDecimal(item.netConsumption()))
              .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
      assertThat(summed).isEqualByComparingTo(new java.math.BigDecimal("425.00"));
      var lessons =
          summary.rows().stream()
              .map(item -> new java.math.BigDecimal(item.lessonAmount()))
              .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
      assertThat(lessons).isEqualByComparingTo(new java.math.BigDecimal("300.00"));
    }
    var byEnrollment =
        asActor(
            OPERATOR,
            () -> consumptionReports.studentConsumptionSummary(SCHOOL, FROM, TO, "ENROLLMENT"));
    assertThat(byEnrollment.rows()).hasSize(3);
    assertThat(byEnrollment.total().studentCount()).isEqualTo(3);
    assertThat(byEnrollment.total().enrollmentCount()).isEqualTo(3);
    assertThat(byEnrollment.total().refundedAmount()).isEqualTo("150.00");
    assertThat(byEnrollment.total().differenceAmount()).isEqualTo("15.00");
    var byMode =
        asActor(
            OPERATOR, () -> consumptionReports.studentConsumptionSummary(SCHOOL, FROM, TO, "MODE"));
    assertThat(byMode.rows()).hasSize(2);
    assertThat(byMode.rows())
        .anySatisfy(
            item -> {
              assertThat(item.groupKey()).isEqualTo("2");
              assertThat(item.groupLabel()).isEqualTo("课程匹配");
              assertThat(item.enrollmentCount()).isEqualTo(1);
              assertThat(item.netConsumption()).isEqualTo("100.00");
            });
    var byMonth =
        asActor(
            OPERATOR,
            () -> consumptionReports.studentConsumptionSummary(SCHOOL, FROM, TO, "MONTH"));
    assertThat(byMonth.rows())
        .extracting(TeachingQueries.StudentConsumptionSummaryRow::groupKey)
        .containsExactly("2026-03", "2026-04");
    assertThat(byMonth.rows().get(0).netConsumption()).isEqualTo("330.00");
    assertThat(byMonth.rows().get(0).refundedAmount()).isEqualTo("100.00");
    assertThat(byMonth.rows().get(1).netConsumption()).isEqualTo("95.00");
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () -> consumptionReports.studentConsumptionSummary(SCHOOL, FROM, TO, "WEEK")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("分组维度须为 ENROLLMENT、STUDENT、MODE 或 MONTH");
    assertThat(page.total()).isEqualTo(3);
  }

  @Test
  @Order(5)
  void csvExportsCarryBomHeaderInjectionGuardAndAudit() throws Exception {
    var detail =
        asActor(
            OPERATOR,
            () ->
                consumptionReports.exportStudentConsumptionCsv(
                    SCHOOL, FROM, TO, null, null, null, null));
    assertThat(detail).startsWith("\ufeff");
    assertThat(detail)
        .contains("学员,报名编号,报名状态,结算方式,应收,已退金额,课次消费金额,课次消费课时,服务费消费金额,额外消费金额,差额,净消费合计,剩余课时,剩余应收");
    // 以公式字符开头的姓名被前置单引号，避免在表格软件里当公式执行。
    assertThat(detail).contains("'=SUM(A1)");
    assertThat(detail).contains("325.00");
    assertThat(
            scalar(
                "select count(*) from audit.teaching_event where tenant_id=? and action='CONSUMPTION_EXPORTED'",
                TENANT))
        .isEqualTo(1);
    var summary =
        asActor(
            OPERATOR,
            () -> consumptionReports.exportStudentConsumptionSummaryCsv(SCHOOL, FROM, TO, "MODE"));
    assertThat(summary).startsWith("\ufeff");
    assertThat(summary).contains("分组,人数,报名数,课次消费课时,课次消费金额,服务费消费金额,额外消费金额,已退金额,差额,净消费合计");
    assertThat(summary).contains("合计,3,3,3.00,300.00,80.00,30.00,150.00,15.00,425.00");
    assertThat(
            scalar(
                "select count(*) from audit.teaching_event where tenant_id=? and"
                    + " action='CONSUMPTION_SUMMARY_EXPORTED'",
                TENANT))
        .isEqualTo(1);
  }

  @Test
  @Order(6)
  void missingReportActionIsRejected() throws Exception {
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        consumptionReports.studentConsumption(
                            SCHOOL, FROM, TO, null, null, null, null, 0, 50)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        // 缺 FINANCE_REPORT_READ 时由权限层直接拒绝，消息可能是「无该动作权限」。
        .hasMessageContaining("权限");
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () -> consumptionReports.studentConsumptionSummary(SCHOOL, FROM, TO, "MODE")))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        consumptionReports.exportStudentConsumptionCsv(
                            SCHOOL, FROM, TO, null, null, null, null)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var anonymous = client();
    var path =
        "/api/teaching/reports/student-consumption?schoolId="
            + SCHOOL
            + "&from="
            + FROM
            + "&to="
            + TO;
    assertThat(get(anonymous, path).statusCode()).isEqualTo(401);
    var operator = loggedIn("consume-ops");
    var body = get(operator, path);
    assertThat(body.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(body.body()).get("items").size()).isEqualTo(3);
    var viewer = loggedIn("consume-viewer");
    assertThat(get(viewer, path).statusCode()).isEqualTo(403);
    var exported =
        get(
            operator,
            "/api/teaching/reports/student-consumption/export?schoolId="
                + SCHOOL
                + "&from="
                + FROM
                + "&to="
                + TO);
    assertThat(exported.statusCode()).isEqualTo(200);
    assertThat(exported.body()).startsWith("\ufeff");
  }

  HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> postForm(HttpClient client, String path, String data, String token)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(data)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static String loginName(String base) {
    return base + "-" + TENANT.toString().substring(0, 8);
  }

  HttpClient loggedIn(String login) throws Exception {
    var client = client();
    var token = JSON.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body = "username=" + loginName(login) + "&password=" + PASSWORD;
    assertThat(postForm(client, "/api/session/login", body, token).statusCode()).isEqualTo(204);
    return client;
  }
}
