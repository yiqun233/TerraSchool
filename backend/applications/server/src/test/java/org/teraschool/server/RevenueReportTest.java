package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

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
import org.teraschool.enrollment.api.*;
import org.teraschool.finance.api.*;
import org.teraschool.funds.api.*;
import org.teraschool.product.api.*;
import org.teraschool.teaching.api.*;

/** 收入下钻：学费与服务费按报名价费比例拆分收款分配额，团培付款只按分摊计一次， 更正差额按课次更正净差；班级/学校汇总与明细、CSV 合计行与导出审计必须自洽。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RevenueReportTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CHINESE = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      LIMITED = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired ProductCommands catalog;
  @Autowired EnrollmentCommands enrollments;
  @Autowired TeachingCommands teaching;
  @Autowired FundsCommands funds;
  @Autowired GroupTrainingCommands groupCommands;
  @Autowired RevenueReportQueries reports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "收入下钻机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','收入下钻学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'语文')",
        CHINESE,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'收入产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CHINESE);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        OPS,
        TENANT,
        "revenue-ops",
        encoder.encode(PASSWORD));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        LIMITED,
        TENANT,
        "revenue-limited",
        encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "PRODUCT_READ", "PRODUCT_MAINTAIN", "PRICE_PUBLISH", "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN", "ENROLLMENT_APPROVE", "FUNDS_READ", "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE", "TEACHING_READ", "TEACHING_MAINTAIN", "FINANCE_REPORT_READ",
          "PERIOD_READ"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    // 只有报表权限、没有期间权限：收入报表按期间口径，必须被拒绝。
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        LIMITED,
        SCHOOL,
        "FINANCE_REPORT_READ");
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

  UUID aClass(String name, boolean groupTraining) throws Exception {
    return asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CHINESE, name, "NORMAL", groupTraining)))
        .id();
  }

  /** 建报名、收款并分配到报名；分配额才是收入报表的取数口径。 */
  UUID payer(String price, String serviceFee, String receiptAmount, String occurredOn, UUID classId)
      throws Exception {
    var priceVersion =
        asActor(
            OPS,
            () ->
                catalog.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        PRODUCT,
                        price,
                        "100.00",
                        serviceFee,
                        1,
                        null,
                        "2026-01-01",
                        null)));
    asActor(
        OPS,
        () ->
            catalog.publishPriceVersion(
                priceVersion.id(), new ExpectedVersion(priceVersion.version())));
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "RV" + student.toString().replace("-", "").substring(0, 6),
        "收入学员" + student.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(), student, priceVersion.id(), occurredOn, null)));
    var approved =
        asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
    if (classId != null)
      update(
          "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on)"
              + " values (?,?,?,cast(? as date))",
          TENANT,
          approved.id(),
          classId,
          occurredOn);
    var receipt =
        asActor(
            OPS,
            () ->
                funds.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(), SCHOOL, student, receiptAmount, "CASH", occurredOn)));
    asActor(
        OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), approved.id(), receiptAmount)));
    return approved.id();
  }

  static String amount(ClassRevenueReport report, String category) {
    return report.categories().stream()
        .filter(item -> category.equals(item.code()))
        .findFirst()
        .orElseThrow()
        .amount();
  }

  @Test
  void tuitionAndServiceFeeSplitByPriceRatio() throws Exception {
    var classId = aClass("收入班一", false);
    payer("900.00", "100.00", "1000.00", "2026-03-05", classId);
    var report =
        asActor(OPS, () -> reports.classRevenue(SCHOOL, classId, "2026-03-01", "2026-03-31"));
    assertThat(report.className()).isEqualTo("收入班一");
    assertThat(report.total()).isEqualTo("1000.00");
    assertThat(report.count()).isEqualTo(2);
    assertThat(report.categories()).hasSize(4);
    assertThat(amount(report, "TUITION")).isEqualTo("900.00");
    assertThat(amount(report, "SERVICE_FEE")).isEqualTo("100.00");
    assertThat(amount(report, "GROUP_TRAINING")).isEqualTo("0.00");
    assertThat(amount(report, "CORRECTION")).isEqualTo("0.00");
    assertThat(report.details()).hasSize(2);
    assertThat(report.details().get(0).financePeriod()).isEqualTo("2026-03");
    assertThat(report.details().get(0).sourceType()).isEqualTo("RECEIPT");
    assertThat(report.details().get(0).studentName()).startsWith("收入学员");
    assertThat(report.details()).allMatch(row -> "收入班一".equals(row.className()));
  }

  @Test
  void groupPaymentReceiptIsCountedOnceAsGroupTraining() throws Exception {
    var classId = aClass("团培收入班", true);
    var enrollment = payer("500.00", "0.00", "500.00", "2026-04-05", classId);
    var receiptId =
        scalar(
            "select id from funds.receipt where tenant_id='"
                + TENANT
                + "' and occurred_on='2026-04-05'");
    var payment =
        asActor(
            OPS,
            () ->
                groupCommands.recordGroupPayment(
                    classId,
                    new RecordGroupPayment(
                        UUID.randomUUID(),
                        "某某幼儿园",
                        "500.00",
                        "CASH",
                        "2026-04-05",
                        UUID.fromString(receiptId),
                        "HEADCOUNT")));
    assertThat(payment.allocatedAmount()).isEqualTo("500.00");
    var report =
        asActor(OPS, () -> reports.classRevenue(SCHOOL, classId, "2026-04-01", "2026-04-30"));
    assertThat(amount(report, "GROUP_TRAINING")).isEqualTo("500.00");
    // 关联的收款已从个人收款口径剔除，同一笔钱不会同时算学费与团培两份。
    assertThat(amount(report, "TUITION")).isEqualTo("0.00");
    assertThat(amount(report, "SERVICE_FEE")).isEqualTo("0.00");
    assertThat(report.total()).isEqualTo("500.00");
    assertThat(report.count()).isEqualTo(1);
    assertThat(report.details().get(0).sourceType()).isEqualTo("GROUP_PAYMENT");
    assertThat(report.details().get(0).sourceLabel()).contains("某某幼儿园");
    assertThat(report.details().get(0).enrollmentId()).isEqualTo(enrollment);
  }

  @Test
  void schoolRevenueGroupsByClassAndKeepsUnassignedBucket() throws Exception {
    var classId = aClass("收入班二", false);
    payer("900.00", "100.00", "1000.00", "2026-05-06", classId);
    payer("500.00", "0.00", "500.00", "2026-05-07", null);
    var report =
        asActor(OPS, () -> reports.schoolRevenue(SCHOOL, "2026-05-01", "2026-05-31", "CLASS"));
    assertThat(report.groupBy()).isEqualTo("CLASS");
    assertThat(report.total()).isEqualTo("1500.00");
    assertThat(report.groups()).hasSize(2);
    var assigned =
        report.groups().stream()
            .filter(group -> classId.toString().equals(group.key()))
            .findFirst()
            .orElseThrow();
    assertThat(assigned.label()).isEqualTo("收入班二");
    assertThat(assigned.total()).isEqualTo("1000.00");
    var unassigned =
        report.groups().stream()
            .filter(group -> "UNASSIGNED".equals(group.key()))
            .findFirst()
            .orElseThrow();
    assertThat(unassigned.label()).isEqualTo("未分班");
    assertThat(unassigned.total()).isEqualTo("500.00");
    var groupTotal =
        report.groups().stream()
            .map(SchoolRevenueGroup::total)
            .map(java.math.BigDecimal::new)
            .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
    assertThat(groupTotal).isEqualByComparingTo(report.total());
    assertThat(report.details()).hasSize(Math.toIntExact(report.count()));
    var month =
        asActor(OPS, () -> reports.schoolRevenue(SCHOOL, "2026-05-01", "2026-05-31", "MONTH"));
    assertThat(month.groups()).hasSize(1);
    assertThat(month.groups().get(0).key()).isEqualTo("2026-05");
  }

  @Test
  void csvExportCarriesBomHeaderTotalAndAudit() throws Exception {
    var classId = aClass("收入班三", false);
    payer("900.00", "100.00", "1000.00", "2026-06-08", classId);
    var csv =
        asActor(
            OPS, () -> reports.exportClassRevenueCsv(SCHOOL, classId, "2026-06-01", "2026-06-30"));
    assertThat(csv).startsWith("﻿");
    assertThat(csv).contains("类别,学员,报名编号,来源类型,来源单据,财务月,发生日期,校区,班级,金额");
    assertThat(csv).contains("合计,,,,,,,,,1000.00");
    assertThat(csv).contains("收款单");
    var audits =
        scalar(
            "select count(*) from audit.period_event where tenant_id='"
                + TENANT
                + "' and action='REVENUE_EXPORTED'");
    assertThat(Integer.parseInt(audits)).isGreaterThanOrEqualTo(1);
  }

  @Test
  void reportRequiresPeriodReadPermission() throws Exception {
    var classId = aClass("收入班四", false);
    assertThatThrownBy(
            () ->
                asActor(
                    LIMITED,
                    () -> reports.classRevenue(SCHOOL, classId, "2026-07-01", "2026-07-31")))
        // 先由动作校验拦下（缺 PERIOD_READ），文案为通用「无该动作权限」，此处只断言拒绝类型。
        .isInstanceOf(AccessDeniedException.class);
  }

  static String scalar(String sql) {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(sql);
        var result = statement.executeQuery()) {
      result.next();
      return result.getString(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }
}
