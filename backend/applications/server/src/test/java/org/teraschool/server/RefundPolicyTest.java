package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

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
import org.teraschool.teaching.api.*;

/**
 * 退费口径：按「应收 − 优惠 − 已消费」计算可退金额，跨月退款回记原收款月份。
 *
 * <p>覆盖全退、折扣后部分退、消费后部分退、锁月拒绝与解锁后回记、自定义金额上限、服务费退费封顶。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RefundPolicyTest {
  @Autowired org.teraschool.approval.api.ApprovalCommands refundApprovals;

  UUID approvedAction(EnrollmentView enrollment, String amount, String action) {
    return RefundFixture.approved(refundApprovals, TENANT, SCHOOL, enrollment.id(), amount, action);
  }

  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      SERVICE_PRODUCT = UUID.randomUUID(),
      SERVICE_PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID();

  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;
  @Autowired FundsCommands funds;
  @Autowired FundsQueries fundsQueries;
  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries teachingQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "退费口径机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "退费口径学校");
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'退费口径课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'退费口径产品',1)",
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
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'服务费产品',1)",
        SERVICE_PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,500.00,1,'2026-01-01')",
        SERVICE_PRICE,
        TENANT,
        SERVICE_PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        OPS,
        TENANT,
        "refund-policy-" + UUID.randomUUID().toString().substring(0, 8),
        encoder.encode(UUID.randomUUID().toString()));
    for (var action :
        new String[] {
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
          "REFUND_APPLY"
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

  UUID freshStudent() {
    var id = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          id,
          TENANT,
          "RF" + id.toString().replace("-", "").substring(0, 6),
          "退费口径学员" + id.toString().substring(0, 4),
          "FEMALE",
          SCHOOL);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  EnrollmentView activeEnrollment(UUID student, UUID priceId) {
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, priceId, "2026-02-10")));
    return asActor(
        OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  EnrollmentView activeEnrollment(UUID student) {
    return activeEnrollment(student, PRICE);
  }

  Receipt receipt(UUID student, String amount) {
    return asActor(
        OPS,
        () ->
            funds.createReceipt(
                new CreateReceipt(
                    UUID.randomUUID(), SCHOOL, student, amount, "CASH", "2026-02-10")));
  }

  RefundResult cancelHours(EnrollmentView enrollment, String hours) {
    return asActor(
        OPS,
        () ->
            funds.cancelHoursAndReturnToAccount(
                enrollment.id(),
                new CancelHoursAndReturnCommand(
                    UUID.randomUUID(),
                    hours,
                    "部分退课",
                    switch (hours) {
                      case "10.00" ->
                          RefundFixture.approved(
                              refundApprovals,
                              TENANT,
                              SCHOOL,
                              enrollment.id(),
                              "1000",
                              "REFUND_HOURS",
                              null,
                              hours);
                      case "6.00" ->
                          RefundFixture.approved(
                              refundApprovals,
                              TENANT,
                              SCHOOL,
                              enrollment.id(),
                              "480",
                              "REFUND_HOURS",
                              null,
                              hours);
                      case "9.00" ->
                          RefundFixture.approved(
                              refundApprovals,
                              TENANT,
                              SCHOOL,
                              enrollment.id(),
                              "720",
                              "REFUND_HOURS",
                              null,
                              hours);
                      default -> null;
                    })));
  }

  RefundResult cancelHours(EnrollmentView enrollment, String hours, String amount) {
    return asActor(
        OPS,
        () ->
            funds.cancelHoursAndReturnToAccount(
                enrollment.id(),
                new CancelHoursAndReturnCommand(
                    UUID.randomUUID(), hours, "部分退课", null, null, amount)));
  }

  EnrollmentView reduce(EnrollmentView enrollment, String amount) {
    return asActor(
        OPS,
        () ->
            enrollments.applyDiscount(
                enrollment.id(),
                new ApplyDiscount(UUID.randomUUID(), amount, "促销优惠", enrollment.version(), null)));
  }

  void consumedLesson(EnrollmentView enrollment) {
    var classView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "退费口径班" + UUID.randomUUID())));
    activateTestClass(classView.id());
    asActor(OPS, () -> teaching.addMember(classView.id(), new AddClassMember(enrollment.id())));
    var draft =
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
                        "教师甲",
                        "教室甲",
                        "第一课",
                        "1.00")));
    var published =
        asActor(OPS, () -> teaching.publishLesson(draft.id(), new LessonVersion(draft.version())));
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

  void allocate(Receipt receipt, EnrollmentView enrollment, String amount) {
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), amount)));
  }

  long count(String sql, Object... args) {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(sql)) {
      for (var index = 0; index < args.length; index++) statement.setObject(index + 1, args[index]);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  // ------------------------------------------------------------------ 全退

  @Test
  void fullRefundWithoutDiscountUsesGrossPrice() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    allocate(receipt, enrollment, "1000");

    var refund = cancelHours(enrollment, "10.00");
    assertThat(refund.hours()).isEqualTo("10.00");
    assertThat(refund.amount()).isEqualTo("1000.00");
    assertThat(refund.netAmount()).isEqualTo("0.00");
    assertThat(refund.allocated()).isEqualTo("0.00");
    assertThat(refund.balanceTotal()).isEqualTo("1000.00");
    assertThat(refund.balanceAvailable()).isEqualTo("1000.00");
    assertThat(asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id())).cancelledHours())
        .isEqualTo("10.00");
  }

  // -------------------------------------------------- 折扣后部分退（两段）

  @Test
  void discountThenPartialRefundsUseNetUnitPrice() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var reduced = reduce(enrollment, "200.00");
    assertThat(reduced.netAmount()).isEqualTo("800.00");

    var receipt = receipt(student, "1000");
    allocate(receipt, enrollment, "800");

    // 净单价 =（1000 − 200）÷ 10 = 80.00，退 4 课时应退 320.00。
    var first = cancelHours(enrollment, "4.00");
    assertThat(first.amount()).isEqualTo("320.00");
    assertThat(first.netAmount()).isEqualTo("480.00");
    assertThat(first.allocated()).isEqualTo("480.00");
    assertThat(first.balanceTotal()).isEqualTo("520.00");
    assertThat(first.balanceAvailable()).isEqualTo("520.00");

    // 再退剩余 6 课时：模式 4 的尾差公式也要按净应收收口到 0。
    // RefundResult.amount 是累计已退金额（320 + 480 = 800），本次金额看 CancellationView。
    var second = cancelHours(enrollment, "6.00");
    assertThat(second.amount()).isEqualTo("800.00");
    assertThat(second.netAmount()).isEqualTo("0.00");
    assertThat(second.allocated()).isEqualTo("0.00");
    assertThat(second.balanceTotal()).isEqualTo("1000.00");
    assertThat(asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id())).cancelledHours())
        .isEqualTo("10.00");
  }

  // ---------------------------------------- 折扣 + 已消费：只退剩余净额

  @Test
  void discountAndConsumptionRefundOnlyRemainingNetReceivable() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    reduce(enrollment, "200.00");
    var receipt = receipt(student, "1000");
    allocate(receipt, enrollment, "800");
    consumedLesson(enrollment);

    var afterConsumption = asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id()));
    assertThat(afterConsumption.consumedHours()).isEqualTo("1.00");
    assertThat(afterConsumption.consumedAmount()).isEqualTo("80.00");

    // 已消费 80.00，剩余 9 课时可退 720.00，净应收停在已消费金额。
    var refund = cancelHours(enrollment, "9.00");
    assertThat(refund.amount()).isEqualTo("720.00");
    assertThat(refund.netAmount()).isEqualTo("80.00");
    assertThat(refund.allocated()).isEqualTo("80.00");
    assertThat(refund.balanceAvailable()).isEqualTo("920.00");
  }

  // ------------------------------------------------ 跨月：锁月拒绝、解锁后回记

  @Test
  void lockedOriginalMonthAllowsCurrentRefund() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    allocate(receipt, enrollment, "1000");
    try {
      update(
          "insert into finance.period(tenant_id,school_id,period,status) values (?,?,?,'LOCKED')",
          TENANT,
          SCHOOL,
          "2026-02");
      var refund = cancelHours(enrollment, "2.00");
      assertThat(refund.amount()).isEqualTo("200.00");
      assertThat(refund.netAmount()).isEqualTo("800.00");
    } finally {
      update(
          "delete from finance.period where tenant_id=? and school_id=? and period=?",
          TENANT,
          SCHOOL,
          "2026-02");
    }

    assertThat(
            count(
                "select count(*) from enrollment.hours_cancellation where enrollment_id=?",
                enrollment.id()))
        .isEqualTo(1);
  }

  @Test
  void lockedBusinessMonthBlocksCurrentRefund() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    allocate(receipt(student, "1000"), enrollment, "1000");
    var month = java.time.YearMonth.now().toString();
    try {
      update(
          "insert into finance.period(tenant_id,school_id,period,status) values (?,?,?,'LOCKED')",
          TENANT,
          SCHOOL,
          month);
      assertThatThrownBy(() -> cancelHours(enrollment, "2.00"))
          .isInstanceOf(PeriodConflict.class)
          .hasMessage("PERIOD_LOCKED");
    } finally {
      update(
          "delete from finance.period where tenant_id=? and school_id=? and period=?",
          TENANT,
          SCHOOL,
          month);
    }
  }

  // ------------------------------------------------------ 自定义金额不得突破上限

  @Test
  void customAmountAboveNetReceivableIsRejected() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    reduce(enrollment, "200.00");

    // 优惠后净应收 800.00，即使只退 4 课时也不能一次退 900.00。
    assertThatThrownBy(() -> cancelHours(enrollment, "4.00", "900.00"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("HOURS_EXCEED_REFUNDABLE");
    assertThat(
            count(
                "select count(*) from enrollment.hours_cancellation where enrollment_id=?",
                enrollment.id()))
        .isZero();
  }

  // ---------------------------------------------------------------- 服务费退费

  @Test
  void serviceFeeRefundPartialThenCappedByRemaining() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student, SERVICE_PRICE);
    assertThat(enrollment.netAmount()).isEqualTo("1500.00");

    var first =
        asActor(
            OPS,
            () ->
                funds.refundServiceFee(
                    enrollment.id(),
                    new RefundServiceFeeCommand(
                        UUID.randomUUID(),
                        "200.00",
                        "服务费部分退",
                        approvedAction(enrollment, "200", "SERVICE_FEE_REFUND"))));
    assertThat(first.amount()).isEqualTo("200.00");
    assertThat(first.serviceFeeRefunded()).isEqualTo("200.00");
    assertThat(first.netAmount()).isEqualTo("1300.00");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.refundServiceFee(
                            enrollment.id(),
                            new RefundServiceFeeCommand(
                                UUID.randomUUID(), "400.00", "超额服务费退费", null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SERVICE_FEE_REFUND_EXCEEDS_REMAINING");
  }
}
