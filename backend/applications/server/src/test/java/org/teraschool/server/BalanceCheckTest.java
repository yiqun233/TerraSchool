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
import org.teraschool.finance.api.BalanceCheckQueries;
import org.teraschool.finance.api.BalanceCheckReport;
import org.teraschool.finance.api.BalanceCheckRow;

/**
 * 资金、课时与差异核对（H14-01）：差异命中、分组小计、汇总恒等式、锁月可查、CSV 与权限门禁。
 *
 * <p>资金差异 = 已收 − 已分配：收款已确认却没有分配、或收款撤销而分配仍有效时会暴露。课时差异 = 已购课时 − 已取消课时 − 已排课程课时合计：超排或少排课程时暴露。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BalanceCheckTest {
  static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Shanghai")),
      DAY = TODAY.minusDays(10),
      FROM_DATE = TODAY.minusDays(20);
  static final String FROM = FROM_DATE.toString(), TO = TODAY.toString();
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL_A = UUID.randomUUID(),
      CAMPUS_A = UUID.randomUUID(),
      SCHOOL_B = UUID.randomUUID(),
      CAMPUS_B = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      STUDENT_OK = UUID.randomUUID(),
      STUDENT_FUND = UUID.randomUUID(),
      STUDENT_HOURS = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      ENROLLMENT_OK = UUID.randomUUID(),
      ENROLLMENT_FUND = UUID.randomUUID(),
      ENROLLMENT_HOURS = UUID.randomUUID(),
      ENROLLMENT_BAL = UUID.randomUUID(),
      RECEIPT_OK = UUID.randomUUID(),
      RECEIPT_FUND = UUID.randomUUID(),
      RECEIPT_BAL = UUID.randomUUID(),
      RESERVATION_OK = UUID.randomUUID(),
      REFUND_OK = UUID.randomUUID(),
      OPERATOR = UUID.randomUUID(),
      VIEWER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;
  @Autowired BalanceCheckQueries balanceChecks;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "对账机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','对账学校')",
        SCHOOL_A,
        TENANT,
        SCHOOL_A);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','对账校区')",
        CAMPUS_A,
        TENANT,
        SCHOOL_A);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','对账学校二')",
        SCHOOL_B,
        TENANT,
        SCHOOL_B);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','对账校区二')",
        CAMPUS_B,
        TENANT,
        SCHOOL_B);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'对账课程')",
        CURRICULUM,
        TENANT,
        SCHOOL_A);
    for (var row :
        List.of(
            new Object[] {STUDENT_OK, "S0701", "学员丙", SCHOOL_A, CAMPUS_A},
            new Object[] {STUDENT_FUND, "S0702", "学员丁", SCHOOL_A, CAMPUS_A},
            // 以公式字符开头的姓名用于验证 CSV 防公式注入。
            new Object[] {STUDENT_HOURS, "S0703", "=1+1", SCHOOL_A, CAMPUS_A},
            new Object[] {STUDENT_B, "S0704", "学员戊", SCHOOL_B, CAMPUS_B}))
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id)"
              + " values (?,?,?,?,'FEMALE',?,?)",
          row[0],
          TENANT,
          row[1],
          row[2],
          row[3],
          row[4]);
    // 报名：三所在对账学校 A，一所在无差异学校 B。
    enrollment(ENROLLMENT_OK, STUDENT_OK, SCHOOL_A, CAMPUS_A, "1000.00", "10", 1);
    enrollment(ENROLLMENT_FUND, STUDENT_FUND, SCHOOL_A, CAMPUS_A, "500.00", "5", 1);
    enrollment(ENROLLMENT_HOURS, STUDENT_HOURS, SCHOOL_A, CAMPUS_A, "200.00", "5", 2);
    enrollment(ENROLLMENT_BAL, STUDENT_B, SCHOOL_B, CAMPUS_B, "300.00", "3", 1);
    // 已排课程课时：报名的购买课时应与课程课时合计一致，第 3 条故意少排 2 课时。
    course(ENROLLMENT_OK, "10.00", "1000.00");
    course(ENROLLMENT_FUND, "5.00", "500.00");
    course(ENROLLMENT_HOURS, "3.00", "200.00");
    course(ENROLLMENT_BAL, "3.00", "300.00");
    // 收款与分配：第 2 条只分配 300.00，留下 200.00 未分配的资金差异。
    receipt(RECEIPT_OK, STUDENT_OK, SCHOOL_A, "1000.00");
    receipt(RECEIPT_FUND, STUDENT_FUND, SCHOOL_A, "500.00");
    receipt(RECEIPT_BAL, STUDENT_B, SCHOOL_B, "300.00");
    allocation(RECEIPT_OK, ENROLLMENT_OK, "1000.00");
    allocation(RECEIPT_FUND, ENROLLMENT_FUND, "300.00");
    // 另外 200.00 的分配已释放：收款仍确认，但不再落在有效分配上，形成资金差异。
    releasedAllocation(RECEIPT_FUND, ENROLLMENT_FUND, "200.00");
    allocation(RECEIPT_BAL, ENROLLMENT_BAL, "300.00");
    // 期初消费：A 已消费 10.00 课时 1000.00，B 已消费 3.00 课时 300.00。
    opening(ENROLLMENT_OK, "10.00", "1000.00", 1);
    opening(ENROLLMENT_BAL, "3.00", "300.00", 1);
    // 现金退款只影响汇总的已退总额与账面差异，不影响按报名的资金差异。
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id)"
            + " values (?,?,?,'100.00','SETTLED',?)",
        RESERVATION_OK,
        TENANT,
        STUDENT_OK,
        REFUND_OK);
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,"
            + "reservation_id,amount,status,paid_at) values (?,?,?,?,?,?,'100.00','PAID',?)",
        REFUND_OK,
        TENANT,
        SCHOOL_A,
        STUDENT_OK,
        ENROLLMENT_OK,
        RESERVATION_OK,
        DAY.atTime(10, 0).atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime());
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var pair :
        Map.of(OPERATOR, loginName("balance-ops"), VIEWER, loginName("balance-viewer")).entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair.getKey(),
          TENANT,
          pair.getValue(),
          encoder.encode(PASSWORD));
    // 对账覆盖两所学校，运营账号需在两校都拿到资金与财务报表动作。
    for (var school : new UUID[] {SCHOOL_A, SCHOOL_B})
      for (var action : new String[] {"FUNDS_READ", "FINANCE_REPORT_READ"})
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            TENANT,
            OPERATOR,
            school,
            action);
    // 对账查看人只有资金读取，缺 FINANCE_REPORT_READ，用于验证双动作门禁。
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'FUNDS_READ','ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL_A);
  }

  static void enrollment(
      UUID id, UUID studentId, UUID schoolId, UUID campusId, String price, String hours, int mode)
      throws Exception {
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,settlement_mode,status,"
            + "campus_id) values (?,?,?,?,?,?,'对账课程','对账产品',?::numeric,?::numeric,?,'ACTIVE',?)",
        id,
        TENANT,
        schoolId,
        studentId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        price,
        hours,
        mode,
        campusId);
  }

  static void course(UUID enrollmentId, String hours, String amount) throws Exception {
    update(
        "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount)"
            + " values (?,?,?,?::numeric,?::numeric)",
        TENANT,
        enrollmentId,
        CURRICULUM,
        hours,
        amount);
  }

  static void receipt(UUID id, UUID studentId, UUID schoolId, String amount) throws Exception {
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,"
            + "status,method_label_snapshot,purpose,purpose_label_snapshot)"
            + " values (?,?,?,?,?::numeric,'CASH',?,'CONFIRMED','现金','UNSPECIFIED','未指定')",
        id,
        TENANT,
        schoolId,
        studentId,
        amount,
        DAY);
  }

  static void allocation(UUID receiptId, UUID enrollmentId, String amount) throws Exception {
    update(
        "insert into funds.allocation(tenant_id,receipt_id,enrollment_id,amount,status)"
            + " values (?,?,?,?::numeric,'ACTIVE')",
        TENANT,
        receiptId,
        enrollmentId,
        amount);
  }

  static void releasedAllocation(UUID receiptId, UUID enrollmentId, String amount)
      throws Exception {
    update(
        "insert into funds.allocation(tenant_id,receipt_id,enrollment_id,amount,status)"
            + " values (?,?,?,?::numeric,'RELEASED')",
        TENANT,
        receiptId,
        enrollmentId,
        amount);
  }

  /** 期初消费：系统升级导入的历史消费，没有关联课次，只带 opening_occurred_on 归日。 */
  static void opening(UUID enrollmentId, String hours, String amount, int mode) throws Exception {
    update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,hours,amount,settlement_mode,"
            + "price_snapshot,hours_snapshot,source,opening_occurred_on) values"
            + " (?,?,?,?::numeric,?::numeric,?,0,0,'OPENING',?)",
        UUID.randomUUID(),
        TENANT,
        enrollmentId,
        hours,
        amount,
        mode,
        DAY);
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

  BalanceCheckReport report(UUID schoolId, String filter, int page, int size) {
    return asActor(
        OPERATOR, () -> balanceChecks.balanceCheck(schoolId, FROM, TO, filter, page, size));
  }

  BalanceCheckRow rowOf(BalanceCheckReport report, UUID enrollmentId) {
    return report.rows().stream()
        .filter(item -> item.enrollmentId().equals(enrollmentId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("没有该报名的对账行"));
  }

  @Test
  @Order(1)
  void balancedSchoolHasNoMismatch() {
    var report = report(SCHOOL_B, "mismatch", 0, 50);
    assertThat(report.rows()).isEmpty();
    assertThat(report.total()).isZero();
    assertThat(report.settlementModeGroups()).isEmpty();
    assertThat(report.campusGroups()).isEmpty();
    var summary = report.summary();
    assertThat(summary.receiptAmount()).isEqualTo("300.00");
    assertThat(summary.allocatedAmount()).isEqualTo("300.00");
    assertThat(summary.accountBalanceAmount()).isEqualTo("0.00");
    assertThat(summary.consumedAmount()).isEqualTo("300.00");
    // 账实一致：实收 300.00 − 退款 0.00 − 已消费 300.00 − 账户余额 0.00 = 0.00。
    assertThat(summary.bookDifferenceAmount()).isEqualTo("0.00");
    assertThat(summary.purchasedHours()).isEqualTo("3.0");
    assertThat(summary.consumedHours()).isEqualTo("3.0");
    assertThat(summary.remainingHours()).isEqualTo("0.0");
    // filter=all 时同一所学校仍然只有一条报名，且资金与课时差异都为 0。
    var all = report(SCHOOL_B, "all", 0, 50);
    assertThat(all.rows()).hasSize(1);
    assertThat(all.rows().get(0).fundDifferenceAmount()).isEqualTo("0.00");
    assertThat(all.rows().get(0).hoursDifference()).isEqualTo("0.0");
  }

  @Test
  @Order(2)
  void fundDifferenceDetected() {
    var report = report(SCHOOL_A, "mismatch", 0, 50);
    var row = rowOf(report, ENROLLMENT_FUND);
    assertThat(row.receivedAmount()).isEqualTo("500.00");
    assertThat(row.allocatedAmount()).isEqualTo("300.00");
    // 资金差异 = 已收 500.00 − 已分配 300.00 = 200.00。
    assertThat(row.fundDifferenceAmount()).isEqualTo("200.00");
    assertThat(row.hoursDifference()).isEqualTo("0.0");
    assertThat(row.studentName()).isEqualTo("学员丁");
    assertThat(row.campusName()).isEqualTo("对账校区");
    assertThat(report.rows())
        .extracting(BalanceCheckRow::enrollmentId)
        .doesNotContain(ENROLLMENT_OK);
    assertThat(report.total()).isEqualTo(2);
  }

  @Test
  @Order(3)
  void hoursDifferenceDetected() {
    var row = rowOf(report(SCHOOL_A, "mismatch", 0, 50), ENROLLMENT_HOURS);
    assertThat(row.purchasedHours()).isEqualTo("5.0");
    assertThat(row.consumedHours()).isEqualTo("0.0");
    assertThat(row.remainingHours()).isEqualTo("5.0");
    // 课时差异 = 已购 5.0 − 已取消 0.0 − 已排课程课时 3.0 = 2.0。
    assertThat(row.hoursDifference()).isEqualTo("2.0");
    assertThat(row.fundDifferenceAmount()).isEqualTo("0.00");
  }

  @Test
  @Order(4)
  void groupsBySettlementModeAndCampus() {
    var report = report(SCHOOL_A, "mismatch", 0, 50);
    assertThat(report.settlementModeGroups()).hasSize(2);
    assertThat(report.settlementModeGroups())
        .anySatisfy(
            group -> {
              assertThat(group.dimension()).isEqualTo("SETTLEMENT_MODE");
              assertThat(group.key()).isEqualTo("1");
              assertThat(group.label()).isEqualTo("平均价格");
              assertThat(group.rowCount()).isEqualTo(1);
              assertThat(group.fundDifferenceAmount()).isEqualTo("200.00");
              assertThat(group.hoursDifference()).isEqualTo("0.0");
            });
    assertThat(report.settlementModeGroups())
        .anySatisfy(
            group -> {
              assertThat(group.key()).isEqualTo("2");
              assertThat(group.label()).isEqualTo("课程匹配");
              assertThat(group.fundDifferenceAmount()).isEqualTo("0.00");
              assertThat(group.hoursDifference()).isEqualTo("2.0");
            });
    assertThat(report.campusGroups()).hasSize(1);
    var campus = report.campusGroups().get(0);
    assertThat(campus.dimension()).isEqualTo("CAMPUS");
    assertThat(campus.label()).isEqualTo("对账校区");
    assertThat(campus.rowCount()).isEqualTo(2);
    assertThat(campus.fundDifferenceAmount()).isEqualTo("200.00");
    assertThat(campus.hoursDifference()).isEqualTo("2.0");
  }

  @Test
  @Order(5)
  void summaryRecomputesBookDifferenceAndHours() {
    var summary = report(SCHOOL_A, "mismatch", 0, 50).summary();
    assertThat(summary.schoolId()).isEqualTo(SCHOOL_A);
    assertThat(summary.from()).isEqualTo(FROM);
    assertThat(summary.to()).isEqualTo(TO);
    assertThat(summary.openingAmount()).isEqualTo("0.00");
    assertThat(summary.receiptAmount()).isEqualTo("1500.00");
    assertThat(summary.cashRefundAmount()).isEqualTo("100.00");
    assertThat(summary.allocatedAmount()).isEqualTo("1300.00");
    assertThat(summary.accountBalanceAmount()).isEqualTo("0.00");
    assertThat(summary.receivableAmount()).isEqualTo("1700.00");
    assertThat(summary.consumedAmount()).isEqualTo("1000.00");
    assertThat(summary.refundedAmount()).isEqualTo("100.00");
    // 账面差异 = 实收 1500.00 − 退款 100.00 − 已消费 1000.00 − 账户余额 0.00 = 400.00。
    assertThat(summary.bookDifferenceAmount()).isEqualTo("400.00");
    assertThat(summary.purchasedHours()).isEqualTo("20.0");
    assertThat(summary.consumedHours()).isEqualTo("10.0");
    assertThat(summary.cancelledHours()).isEqualTo("0.0");
    assertThat(summary.remainingHours()).isEqualTo("10.0");
  }

  @Test
  @Order(6)
  void allFilterReturnsEveryEnrollmentAndPagingIsBounded() {
    var all = report(SCHOOL_A, "all", 0, 2);
    assertThat(all.total()).isEqualTo(3);
    assertThat(all.rows()).hasSize(2);
    // 差异最大的排在最前，保证分页顺序稳定。
    assertThat(all.rows().get(0).enrollmentId()).isEqualTo(ENROLLMENT_FUND);
    var next = report(SCHOOL_A, "all", 1, 2);
    assertThat(next.rows()).hasSize(1);
    assertThat(next.total()).isEqualTo(3);
    assertThatThrownBy(() -> report(SCHOOL_A, "mismatch", 0, 201))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("分页超出范围");
    assertThatThrownBy(() -> report(SCHOOL_A, "weird", 0, 50))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("对账过滤须为 mismatch 或 all");
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        balanceChecks.balanceCheck(SCHOOL_A, "2026-13-01", TO, "mismatch", 0, 50)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("起始日期格式无效，应为 YYYY-MM-DD");
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        balanceChecks.balanceCheck(
                            SCHOOL_A, FROM_DATE.minusDays(400).toString(), TO, "mismatch", 0, 50)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("对账日期范围不能超过367天");
  }

  @Test
  @Order(7)
  void lockedPeriodStillQueryable() throws Exception {
    update(
        "insert into finance.period(tenant_id,school_id,period,status,locked_at,reason)"
            + " values (?,?,?,'LOCKED',now(),'对账查看锁月')",
        TENANT,
        SCHOOL_A,
        TODAY.toString().substring(0, 7));
    // 对账报表只读，不看锁月：锁定当期仍能查区间汇总与差异明细。
    var report = report(SCHOOL_A, "mismatch", 0, 50);
    assertThat(report.summary().receiptAmount()).isEqualTo("1500.00");
    assertThat(report.total()).isEqualTo(2);
  }

  @Test
  @Order(8)
  void csvExportCarriesBomHeaderInjectionAndAudit() throws Exception {
    var detail =
        asActor(OPERATOR, () -> balanceChecks.exportBalanceCheckCsv(SCHOOL_A, FROM, TO, "all"));
    assertThat(detail).startsWith("\ufeff");
    assertThat(detail).contains("报名,学员,校区,结算方式,应收,已收,已分配,已消费,已退,账户余额,资金差异,已购课时,已消费课时,剩余课时,课时差异");
    // 以公式字符开头的姓名被前置单引号，避免在表格软件里当公式执行。
    assertThat(detail).contains("'=1+1");
    assertThat(detail).contains("200.00");
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and"
                    + " action='BALANCE_CHECK_EXPORTED'",
                TENANT))
        .isEqualTo(1);
    var mismatch =
        asActor(
            OPERATOR, () -> balanceChecks.exportBalanceCheckCsv(SCHOOL_A, FROM, TO, "mismatch"));
    // mismatch 只导出有差异的报名：资金差异与课时差异各一行，公式开头姓名仍被转义。
    assertThat(mismatch).contains("200.00");
    assertThat(mismatch).contains("'=1+1");
    assertThat(mismatch).doesNotContain(",=1+1");
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and"
                    + " action='BALANCE_CHECK_EXPORTED'",
                TENANT))
        .isEqualTo(2);
  }

  @Test
  @Order(9)
  void permissionDeniedAndHttpWiring() throws Exception {
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () -> balanceChecks.balanceCheck(SCHOOL_A, FROM, TO, "mismatch", 0, 50)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () -> balanceChecks.exportBalanceCheckCsv(SCHOOL_A, FROM, TO, "mismatch")))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var path =
        "/api/finance/reports/balance-check?schoolId=" + SCHOOL_A + "&from=" + FROM + "&to=" + TO;
    assertThat(get(client(), path).statusCode()).isEqualTo(401);
    var operator = loggedIn("balance-ops");
    var body = get(operator, path);
    assertThat(body.statusCode()).isEqualTo(200);
    var tree = JSON.readTree(body.body());
    assertThat(tree.get("summary").get("receiptAmount").asText()).isEqualTo("1500.00");
    assertThat(tree.get("rows").size()).isEqualTo(2);
    var viewer = loggedIn("balance-viewer");
    assertThat(get(viewer, path).statusCode()).isEqualTo(403);
    var exported =
        get(
            operator,
            "/api/finance/reports/balance-check/export?schoolId="
                + SCHOOL_A
                + "&from="
                + FROM
                + "&to="
                + TO);
    assertThat(exported.statusCode()).isEqualTo(200);
    assertThat(exported.body()).startsWith("\ufeff");
  }

  @Test
  @Order(10)
  void refundAndReallocationDoNotDuplicateReceiptsOrCancelledHours() throws Exception {
    var id = UUID.randomUUID();
    var payment = UUID.randomUUID();
    var refund = UUID.randomUUID();
    var reservation = UUID.randomUUID();
    enrollment(id, STUDENT_B, SCHOOL_B, CAMPUS_B, "9600", "120", 1);
    course(id, "120", "9600");
    receipt(payment, STUDENT_B, SCHOOL_B, "9600");
    releasedAllocation(payment, id, "9600");
    allocation(payment, id, "9520");
    opening(id, "2", "160", 1);
    update(
        "insert into enrollment.hours_cancellation(tenant_id,enrollment_id,hours,amount)"
            + " values (?,?,1,80)",
        TENANT,
        id);
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id)"
            + " values (?,?,?,80,'SETTLED',?)",
        reservation,
        TENANT,
        STUDENT_B,
        refund);
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,"
            + "reservation_id,amount,status,paid_at,source_receipt_id)"
            + " values (?,?,?,?,?,?,80,'PAID',now(),?)",
        refund,
        TENANT,
        SCHOOL_B,
        STUDENT_B,
        id,
        reservation,
        payment);
    var row =
        report(SCHOOL_B, "all", 0, 50).rows().stream()
            .filter(item -> item.enrollmentId().equals(id))
            .findFirst()
            .orElseThrow();
    assertThat(row.receivedAmount()).isEqualTo("9520.00");
    assertThat(row.accountBalanceAmount()).isEqualTo("9360.00");
    assertThat(row.remainingHours()).isEqualTo("117.0");
    assertThat(report(SCHOOL_B, "mismatch", 0, 50).rows()).isEmpty();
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
