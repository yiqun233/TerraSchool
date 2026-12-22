package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.*;
import org.teraschool.finance.api.PeriodConflict;
import org.teraschool.funds.api.*;
import org.teraschool.product.api.*;
import org.teraschool.teaching.api.*;

/** 模式 4/5 结算试算：退款前按剩余应收与剩余课时复算实际单价、实际费用与尾差， 退款后自动留一条结算调整记录，并与资金侧退费金额保持同一口径。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SettlementPreviewTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CHINESE = UUID.randomUUID(),
      MATH = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      REVIEWER = UUID.randomUUID(),
      OPS = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired ProductCommands catalog;
  @Autowired EnrollmentCommands enrollments;
  @Autowired TeachingCommands teaching;
  @Autowired FundsCommands funds;
  @Autowired SettlementQueries settlement;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "结算试算机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','结算试算学校')",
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
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'数学')",
        MATH,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'结算试算产品',4)",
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
        "settle-ops",
        encoder.encode(PASSWORD));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        REVIEWER,
        TENANT,
        "preview-review",
        encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "PRODUCT_READ",
          "PRODUCT_MAINTAIN",
          "PRICE_PUBLISH",
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "ENROLLMENT_DISCOUNT",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD",
          "LESSON_CLOSE",
          "REFUND_READ",
          "REFUND_APPLY",
          "REFUND_OVERRIDE"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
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

  UUID publishedPrice(String price, String hours, String serviceFee, int mode) throws Exception {
    var draft =
        asActor(
            OPS,
            () ->
                catalog.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        PRODUCT,
                        price,
                        hours,
                        serviceFee,
                        mode,
                        null,
                        "2026-01-01",
                        null)));
    asActor(
        OPS, () -> catalog.publishPriceVersion(draft.id(), new ExpectedVersion(draft.version())));
    return draft.id();
  }

  EnrollmentView enrollment(int mode, String price, String hours, String receiptAmount)
      throws Exception {
    var priceVersion = publishedPrice(price, hours, "0.00", mode);
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "SP" + student.toString().replace("-", "").substring(0, 6),
        "结算学员" + student.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(), student, priceVersion, "2026-02-10", null)));
    var approved =
        asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
    if (receiptAmount != null) {
      var receipt =
          asActor(
              OPS,
              () ->
                  funds.createReceipt(
                      new CreateReceipt(
                          UUID.randomUUID(),
                          SCHOOL,
                          student,
                          receiptAmount,
                          "CASH",
                          "2026-02-10")));
      asActor(
          OPS,
          () -> funds.allocate(new AllocateReceipt(receipt.id(), approved.id(), receiptAmount)));
    }
    return approved;
  }

  @Autowired org.teraschool.approval.api.ApprovalCommands refundApprovals;

  RefundResult refund(EnrollmentView enrollment, String hours, String amount, UUID curriculumId)
      throws Exception {
    var approval =
        RefundFixture.override(
            refundApprovals, TENANT, SCHOOL, OPS, enrollment.id(), amount, curriculumId, hours);
    return asActor(
        OPS,
        () ->
            funds.cancelHoursAndReturnToAccount(
                enrollment.id(),
                new CancelHoursAndReturnCommand(
                    UUID.randomUUID(), hours, "退课", approval, curriculumId, amount)));
  }

  /** 多课程包报名：价格版本的课程快照来自商品组合，明细必须与组合完全一致。 */
  EnrollmentView bundleEnrollment(int mode, List<CourseLine> courses, String receiptAmount)
      throws Exception {
    var bundle = UUID.randomUUID();
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,?,?)",
        bundle,
        TENANT,
        SCHOOL,
        courses.get(0).curriculumId(),
        "双课程包" + bundle.toString().substring(0, 8),
        mode);
    for (var course : courses)
      update(
          "insert into product.product_composition(tenant_id,product_id,curriculum_id,hours,amount)"
              + " values (?,?,?,?,?)",
          TENANT,
          bundle,
          course.curriculumId(),
          new BigDecimal(course.hours()),
          new BigDecimal(course.amount()));
    var price =
        courses.stream()
            .map(course -> new BigDecimal(course.amount()))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    var hours =
        courses.stream()
            .map(course -> new BigDecimal(course.hours()))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    var draft =
        asActor(
            OPS,
            () ->
                catalog.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        bundle,
                        price.toPlainString(),
                        hours.toPlainString(),
                        "0.00",
                        mode,
                        null,
                        "2026-01-01",
                        null)));
    asActor(
        OPS, () -> catalog.publishPriceVersion(draft.id(), new ExpectedVersion(draft.version())));
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "SB" + student.toString().replace("-", "").substring(0, 6),
        "双课学员" + student.toString().substring(0, 4),
        "MALE",
        SCHOOL);
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(), student, draft.id(), "2026-02-10", courses)));
    var approved =
        asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
    if (receiptAmount != null) {
      var receipt =
          asActor(
              OPS,
              () ->
                  funds.createReceipt(
                      new CreateReceipt(
                          UUID.randomUUID(),
                          SCHOOL,
                          student,
                          receiptAmount,
                          "CASH",
                          "2026-02-10")));
      asActor(
          OPS,
          () -> funds.allocate(new AllocateReceipt(receipt.id(), approved.id(), receiptAmount)));
    }
    return approved;
  }

  /** 上一节课并关课，产生课次消费；模式 4 的消费单价按（原价−优惠）÷ 课时 计。 */
  void consume(EnrollmentView enrollment, String hours) throws Exception {
    var classView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CHINESE, "结算班" + UUID.randomUUID())));
    activateTestClass(classView.id());
    asActor(OPS, () -> teaching.addMember(classView.id(), new AddClassMember(enrollment.id())));
    var lesson =
        asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classView.id(),
                        "2026-03-02",
                        "09:00",
                        "10:00",
                        null,
                        null,
                        "课",
                        hours)));
    var published =
        asActor(
            OPS, () -> teaching.publishLesson(lesson.id(), new LessonVersion(lesson.version())));
    var confirmed =
        asActor(
            OPS,
            () ->
                teaching.confirmAttendance(
                    published.id(),
                    new ConfirmAttendance(
                        published.version(),
                        List.of(new AttendanceInput(enrollment.id(), "PRESENT")))));
    asActor(
        OPS, () -> teaching.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));
  }

  @Test
  void modeFourPreviewKeepsOriginalUnitBeforeRefund() throws Exception {
    var enrollment = enrollment(4, "1000.00", "100.00", "1000.00");
    var preview = asActor(OPS, () -> settlement.settlementPreview(enrollment.id(), "4"));
    assertThat(preview.modeLabel()).contains("模式 4");
    assertThat(preview.originalPrice()).isEqualTo("1000.00");
    assertThat(preview.netPrice()).isEqualTo("1000.00");
    assertThat(preview.purchasedHours()).isEqualTo("100.00");
    assertThat(preview.actualFee()).isEqualTo("1000.00");
    assertThat(preview.unitPrice()).isEqualTo("10.000000");
    assertThat(preview.receivable()).isEqualTo("1000.00");
    assertThat(preview.difference()).isEqualTo("0.00");
    assertThat(preview.refunds()).isEmpty();
    assertThat(preview.courses()).hasSize(1);
  }

  @Test
  void modeFourPreviewRecomputesUnitAfterCustomRefund() throws Exception {
    var enrollment = enrollment(4, "1000.00", "100.00", "1000.00");
    var result = refund(enrollment, "50.00", "200.00", null);
    assertThat(result.amount()).isEqualTo("200.00");
    var preview = asActor(OPS, () -> settlement.settlementPreview(enrollment.id(), "4"));
    assertThat(preview.cancelledHours()).isEqualTo("50.00");
    assertThat(preview.refundedAmount()).isEqualTo("200.00");
    assertThat(preview.remainingHours()).isEqualTo("50.00");
    assertThat(preview.actualFee()).isEqualTo("800.00");
    assertThat(preview.unitPrice()).isEqualTo("16.000000");
    assertThat(preview.receivable()).isEqualTo("800.00");
    assertThat(preview.difference()).isEqualTo("0.00");
    assertThat(preview.refunds()).hasSize(1);
    var basis = preview.refunds().get(0);
    assertThat(basis.basis()).contains("模式 4");
    assertThat(basis.unitPrice()).isEqualTo("10.000000");
    var adjustments = asActor(OPS, () -> settlement.settlementAdjustments(enrollment.id()));
    assertThat(adjustments).hasSize(1);
    assertThat(adjustments.get(0).mode()).isEqualTo(4);
    assertThat(adjustments.get(0).unitPriceAfter()).isEqualTo("16.000000");
    assertThat(adjustments.get(0).amountAfter()).isEqualTo("800.00");
  }

  @Test
  void modeFourPreviewShowsTailDifferenceAfterConsumption() throws Exception {
    var enrollment = enrollment(4, "1000.00", "100.00", "1000.00");
    asActor(
        OPS,
        () ->
            enrollments.applyDiscount(
                enrollment.id(), new ApplyDiscount(UUID.randomUUID(), "100.00", "优惠")));
    consume(enrollment, "10.00");
    // 退 30 课时自定义退 250 元：净费用 900 元 − 已消费 90 元 − 已退 250 元 = 剩余应收 560 元；
    // (900−250)÷(100−30) = 9.285714 元/课时 × 剩余 60 课时 = 557.14 元，尾差 −2.86 元。
    refund(enrollment, "30.00", "250.00", null);
    var preview = asActor(OPS, () -> settlement.settlementPreview(enrollment.id(), "4"));
    assertThat(preview.discount()).isEqualTo("100.00");
    assertThat(preview.consumedHours()).isEqualTo("10.00");
    assertThat(preview.consumedAmount()).isEqualTo("90.00");
    assertThat(preview.actualFee()).isEqualTo("650.00");
    assertThat(preview.unitPrice()).isEqualTo("9.285714");
    assertThat(preview.remainingHours()).isEqualTo("60.00");
    assertThat(preview.receivable()).isEqualTo("560.00");
    assertThat(preview.difference()).isEqualTo("-2.86");
  }

  @Test
  void modeFivePreviewUsesCourseLineBasisAndRefund() throws Exception {
    var enrollment =
        bundleEnrollment(
            5,
            List.of(
                new CourseLine(CHINESE, "60.00", "600.00"),
                new CourseLine(MATH, "40.00", "400.00")),
            "1000.00");
    refund(enrollment, "20.00", "200.00", CHINESE);
    var preview = asActor(OPS, () -> settlement.settlementPreview(enrollment.id(), "5"));
    assertThat(preview.modeLabel()).contains("模式 5");
    assertThat(preview.actualFee()).isEqualTo("800.00");
    assertThat(preview.unitPrice()).isEqualTo("10.000000");
    assertThat(preview.cancelledHours()).isEqualTo("20.00");
    assertThat(preview.courses()).hasSize(2);
    var chinese =
        preview.courses().stream()
            .filter(course -> CHINESE.equals(course.curriculumId()))
            .findFirst()
            .orElseThrow();
    assertThat(chinese.netHours()).isEqualTo("40.00");
    assertThat(chinese.netAmount()).isEqualTo("400.00");
    assertThat(chinese.unitPrice()).isEqualTo("10.000000");
    var adjustments = asActor(OPS, () -> settlement.settlementAdjustments(enrollment.id()));
    assertThat(adjustments).hasSize(1);
    assertThat(adjustments.get(0).mode()).isEqualTo(5);
  }

  @Test
  void modeFiveKeepsEnrollmentDiscountOutOfCourseUnit() throws Exception {
    var enrollment =
        bundleEnrollment(
            5,
            List.of(
                new CourseLine(CHINESE, "60.00", "600.00"),
                new CourseLine(MATH, "40.00", "400.00")),
            "1000.00");
    asActor(
        OPS,
        () ->
            enrollments.applyDiscount(
                enrollment.id(), new ApplyDiscount(UUID.randomUUID(), "100.00", "优惠")));
    var preview = asActor(OPS, () -> settlement.settlementPreview(enrollment.id(), "5"));
    assertThat(preview.discount()).isEqualTo("100.00");
    assertThat(preview.netPrice()).isEqualTo("900.00");
    // 报名级优惠不摊进课程单价：课程口径实际费用仍是 1000 元，单价 10 元/课时。
    assertThat(preview.actualFee()).isEqualTo("1000.00");
    assertThat(preview.unitPrice()).isEqualTo("10.000000");
    assertThat(preview.receivable()).isEqualTo("900.00");
  }

  @Test
  void repeatedRefundOnlyWritesOneAdjustment() throws Exception {
    var enrollment = enrollment(4, "1000.00", "100.00", "1000.00");
    var requestId = UUID.randomUUID();
    var command = new CancelHoursAndReturnCommand(requestId, "10.00", "退课", null, null, "100.00");
    var first = asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), command));
    var replay = asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), command));
    assertThat(replay).isEqualTo(first);
    assertThat(asActor(OPS, () -> settlement.settlementAdjustments(enrollment.id()))).hasSize(1);
  }

  @Test
  void lockedMonthBlocksAdjustmentButNotPreview() throws Exception {
    var enrollment = enrollment(4, "1000.00", "100.00", "1000.00");
    var period = YearMonth.now().toString();
    update(
        "insert into finance.period(tenant_id,school_id,period,status) values (?,?,?,'LOCKED')",
        TENANT,
        SCHOOL,
        period);
    try {
      var preview = asActor(OPS, () -> settlement.settlementPreview(enrollment.id(), "4"));
      assertThat(preview.periodLocked()).isTrue();
      assertThatThrownBy(() -> refund(enrollment, "10.00", "100.00", null))
          .isInstanceOf(PeriodConflict.class)
          .hasMessage("PERIOD_LOCKED");
      assertThat(asActor(OPS, () -> settlement.settlementAdjustments(enrollment.id()))).isEmpty();
    } finally {
      update(
          "delete from finance.period where tenant_id=? and school_id=? and period=?",
          TENANT,
          SCHOOL,
          period);
    }
  }

  @Test
  void unsupportedModeIsRejected() throws Exception {
    var enrollment = enrollment(4, "1000.00", "100.00", "1000.00");
    assertThatThrownBy(() -> asActor(OPS, () -> settlement.settlementPreview(enrollment.id(), "3")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("结算试算只支持模式 4 或 5");
  }
}
