package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.*;
import org.teraschool.funds.api.*;
import org.teraschool.product.api.*;
import org.teraschool.teaching.api.*;

/**
 * 模式 4/5（退课后实际费用）：自定义退费额后按「剩余费用 ÷ 剩余课时」重算单价，并在课时耗尽时补齐尾差。
 *
 * <p>参考旧系统帮助文本：100 课时 1000 元，退 50 课时退 200 元 → (1000−200)÷(100−50) = 16 元/课时。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SettlementModeActualCostTest {
  @Autowired org.teraschool.platform.api.TenantTransactions transactions;
  @Autowired org.jooq.DSLContext database;
  @Autowired org.teraschool.approval.api.ApprovalCommands refundApprovals;

  UUID approvedAction(EnrollmentView enrollment, String amount, String action) {
    return RefundFixture.approved(refundApprovals, TENANT, SCHOOL, enrollment.id(), amount, action);
  }

  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CHINESE = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      REVIEWER = UUID.randomUUID(),
      OPS = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired ProductCommands catalog;
  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;
  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries teachingQueries;
  @Autowired FundsCommands funds;
  @Autowired FundsQueries fundsQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "实际费用机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','实际费用学校')",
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
            + " values (?,?,?,?,'实际费用产品',1)",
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
        "actual-ops",
        encoder.encode(PASSWORD));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        REVIEWER,
        TENANT,
        "actual-review",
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
          "REFUND_OVERRIDE",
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

  EnrollmentView enrollment(int mode) throws Exception {
    return enrollment(mode, true);
  }

  EnrollmentView enrollment(int mode, boolean allocate) throws Exception {
    var price =
        asActor(
            OPS,
            () ->
                catalog.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        PRODUCT,
                        "1000.00",
                        "100.00",
                        "0.00",
                        mode,
                        null,
                        "2026-01-01",
                        null)));
    asActor(
        OPS, () -> catalog.publishPriceVersion(price.id(), new ExpectedVersion(price.version())));
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "S8" + student.toString().replace("-", "").substring(0, 6),
        "实际费用学员" + student.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, price.id(), "2026-02-10")));
    var approved =
        asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
    if (!allocate) return approved;
    var receipt =
        asActor(
            OPS,
            () ->
                funds.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(), SCHOOL, student, "1000", "CASH", "2026-02-10")));
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), approved.id(), "1000")));
    return approved;
  }

  private final Map<String, UUID> classes = new HashMap<>();
  private int lessonSeq;

  /** 建班（每门课程一次）并在班里上课关闭，返回累计消费金额。 */
  String consume(EnrollmentView enrollment, String hours) throws Exception {
    return consume(enrollment, hours, new AttendanceInput(enrollment.id(), "PRESENT"));
  }

  String consumePartial(EnrollmentView enrollment, String hours, int attendedMinutes)
      throws Exception {
    return consume(
        enrollment, hours, new AttendanceInput(enrollment.id(), "PARTIAL", attendedMinutes));
  }

  private String consume(EnrollmentView enrollment, String hours, AttendanceInput attendance)
      throws Exception {
    var existing = classes.get("语文");
    if (existing == null) {
      var classView =
          asActor(
              OPS,
              () ->
                  teaching.createClass(
                      new CreateClass(
                          UUID.randomUUID(), SCHOOL, CHINESE, "班" + UUID.randomUUID())));
      activateTestClass(classView.id());
      asActor(OPS, () -> teaching.addMember(classView.id(), new AddClassMember(enrollment.id())));
      existing = classView.id();
      classes.put("语文", existing);
    }
    final UUID classId = existing;
    var day = String.format("2026-04-%02d", ++lessonSeq + 1);
    var lesson =
        asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classId,
                        day,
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
                    new ConfirmAttendance(published.version(), List.of(attendance))));
    asActor(
        OPS, () -> teaching.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));
    return asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id())).consumedAmount();
  }

  UUID approved(EnrollmentView enrollment, String amount, String hours) {
    return RefundFixture.override(
        refundApprovals, TENANT, SCHOOL, OPS, enrollment.id(), amount, null, hours);
  }

  RefundResult refund(EnrollmentView enrollment, String hours, String amount) throws Exception {
    var approval = approved(enrollment, amount, hours);
    return asActor(
        OPS,
        () ->
            funds.cancelHoursAndReturnToAccount(
                enrollment.id(),
                new CancelHoursAndReturnCommand(
                    UUID.randomUUID(), hours, "退课", approval, null, amount)));
  }

  @Test
  void modeFourRecomputesUnitAfterRefund() throws Exception {
    var enrollment = enrollment(4);
    // 100 课时 1000 元，退 50 课时退 200 元 → 剩余 800 元 / 50 课时 = 16 元/课时。
    // （旧帮助文本写的 160 是它自己的算术笔误：800 ÷ 50 = 16。）
    var refunded = refund(enrollment, "50.00", "200.00");
    assertThat(refunded.amount()).isEqualTo("200.00");
    assertThat(refunded.netAmount()).isEqualTo("800.00");
    assertThat(consume(enrollment, "1.00")).isEqualTo("16.00");
  }

  @Test
  void refundRequestFingerprintIncludesAmountCourseAndApproval() throws Exception {
    var enrollment = enrollment(4);
    var requestId = UUID.randomUUID();
    var initial =
        new CancelHoursAndReturnCommand(
            requestId, "1.00", "防重摘要", approved(enrollment, "8.00", "1.00"), null, "8.00");
    var result = asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), initial));
    assertThat(asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), initial)))
        .isEqualTo(result);
    for (var changed :
        List.of(
            new CancelHoursAndReturnCommand(requestId, "1.00", "防重摘要", null, null, "9.00"),
            new CancelHoursAndReturnCommand(requestId, "1.00", "防重摘要", null, CHINESE, "8.00"),
            new CancelHoursAndReturnCommand(
                requestId, "1.00", "防重摘要", UUID.randomUUID(), null, "8.00")))
      assertThatThrownBy(
              () ->
                  asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), changed)))
          .isInstanceOf(FundsConflict.class)
          .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  static Stream<org.junit.jupiter.params.provider.Arguments> modeRefundExpectations() {
    return Stream.of(
        // reconciliation returns cumulative consumed amount: first and second lessons combined.
        org.junit.jupiter.params.provider.Arguments.of(0, "10.00", "20.00"),
        org.junit.jupiter.params.provider.Arguments.of(1, "8.00", "16.00"),
        org.junit.jupiter.params.provider.Arguments.of(2, "10.00", "20.00"),
        org.junit.jupiter.params.provider.Arguments.of(3, "10.00", "20.00"),
        org.junit.jupiter.params.provider.Arguments.of(4, "8.00", "16.00"),
        org.junit.jupiter.params.provider.Arguments.of(5, "10.00", "20.50"));
  }

  @ParameterizedTest
  @MethodSource("modeRefundExpectations")
  void identicalMultiCourseDiscountAndPartialRefundScenarioMatchesModeCase(
      int mode, String expectedBeforeRefund, String expectedAfterRefund) throws Exception {
    lessonSeq = 0;
    classes.clear();
    var enrollment = enrollmentWithTwoCourses(mode);
    asActor(
        OPS,
        () ->
            enrollments.applyDiscount(
                enrollment.id(), new ApplyDiscount(UUID.randomUUID(), "200.00", "同组模式算例")));
    var receipt =
        asActor(
            OPS,
            () ->
                funds.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(),
                        SCHOOL,
                        enrollment.studentId(),
                        "800.00",
                        "CASH",
                        "2026-02-10")));
    asActor(
        OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "800.00")));
    assertThat(consume(enrollment, "1.00")).isEqualTo(expectedBeforeRefund);
    var command =
        new CancelHoursAndReturnCommand(
            UUID.randomUUID(), "10.00", "同组模式算例部分退课", null, CHINESE, null);
    var refund = asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), command));
    // 退课统一按原课程净价，消费仍按冻结模式。
    var expectedRefund = "80.00";
    var expectedNet = "720.00";
    assertThat(refund.amount()).isEqualTo(expectedRefund);
    assertThat(refund.netAmount()).isEqualTo(expectedNet);
    assertThat(refund.hours()).isEqualTo("10.00");
    assertThat(refund.allocated()).isEqualTo(expectedNet);
    assertThat(refund.balanceTotal()).isEqualTo(expectedRefund);
    assertThat(refund.balanceAvailable()).isEqualTo(expectedRefund);
    // 报名创建日为 2026-02-10，当前财务日期在 2026-11；同一请求跨月重放不得重复退费。
    assertThat(asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), command)))
        .isEqualTo(refund);
    assertThat(consume(enrollment, "1.00")).isEqualTo(expectedAfterRefund);
  }

  @Test
  void modeFourFixesTrailingDifference() throws Exception {
    var enrollment = enrollment(4);
    refund(enrollment, "50.00", "200.00");
    assertThat(consume(enrollment, "1.00")).isEqualTo("16.00");
    // 剩余 49 课时一次上完：补齐到剩余应收 800.00。
    assertThat(consume(enrollment, "49.00")).isEqualTo("800.00");
  }

  @Test
  void modeFourStopsAtNetHours() throws Exception {
    var enrollment = enrollment(4);
    refund(enrollment, "50.00", "200.00");
    assertThat(consume(enrollment, "50.00")).isEqualTo("800.00");
    // 净课时 50 已用完，再上课不再消耗。
    assertThat(consume(enrollment, "1.00")).isEqualTo("800.00");
  }

  @Test
  void modeFiveUsesNetCourseAmount() throws Exception {
    var enrollment = enrollment(5);
    var approval = approved(enrollment, "200.00", "50.00");
    var refunded =
        asActor(
            OPS,
            () ->
                funds.cancelHoursAndReturnToAccount(
                    enrollment.id(),
                    new CancelHoursAndReturnCommand(
                        UUID.randomUUID(), "50.00", "退课", approval, CHINESE, "200.00")));
    assertThat(refunded.amount()).isEqualTo("200.00");
    assertThat(consume(enrollment, "1.00")).isEqualTo("16.00");
  }

  @Test
  void refundRejectsAmountAboveRemaining() throws Exception {
    var enrollment = enrollment(4);
    assertThatThrownBy(() -> refund(enrollment, "10.00", "1200.00"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("HOURS_EXCEED_REFUNDABLE");
  }

  @Test
  void modeFourDeductsDiscountBeforeUnitPrice() throws Exception {
    var enrollment = enrollment(4, false);
    // 1000 元 100 课时，先优惠 200 元：应收 800 元，100 课时 → 8.00 元/课时。
    var discounted =
        asActor(
            OPS,
            () ->
                enrollments.applyDiscount(
                    enrollment.id(), new ApplyDiscount(UUID.randomUUID(), "200.00", "开业优惠")));
    assertThat(discounted.netAmount()).isEqualTo("800.00");
    assertThat(consume(enrollment, "1.00")).isEqualTo("8.00");
  }

  @Test
  void modeFourDeductsDiscountAndRefundTogether() throws Exception {
    var enrollment = enrollment(4, false);
    asActor(
        OPS,
        () ->
            enrollments.applyDiscount(
                enrollment.id(), new ApplyDiscount(UUID.randomUUID(), "200.00", "开业优惠")));
    // 优惠后 800 元 100 课时，再退 50 课时退 200 元 → 剩余 600 元 / 50 课时 = 12.00。
    refund(enrollment, "50.00", "200.00");
    assertThat(consume(enrollment, "1.00")).isEqualTo("12.00");
  }

  @Test
  void modeFourTrailingAmountMatchesNetAfterDiscount() throws Exception {
    var enrollment = enrollment(4, false);
    asActor(
        OPS,
        () ->
            enrollments.applyDiscount(
                enrollment.id(), new ApplyDiscount(UUID.randomUUID(), "300.00", "开业优惠")));
    // 700 元 / 100 课时，最后一段一次上完必须正好补齐到 700.00。
    assertThat(consume(enrollment, "100.00")).isEqualTo("700.00");
  }

  @Test
  void combinedDiscountConsumptionRefundAndRetryReconcilesUnderCurrentModeFour() throws Exception {
    var enrollment = enrollmentWithTwoCourses(4);
    var discount = new ApplyDiscount(UUID.randomUUID(), "200.00", "组合算例优惠");
    asActor(OPS, () -> enrollments.applyDiscount(enrollment.id(), discount));
    asActor(OPS, () -> enrollments.applyDiscount(enrollment.id(), discount));
    var receipt =
        asActor(
            OPS,
            () ->
                funds.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(),
                        SCHOOL,
                        enrollment.studentId(),
                        "800",
                        "CASH",
                        "2026-02-10")));
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "800")));
    // 人工预期：首课实际出勤 30/60 分钟，消费 0.50 小时 / 4.00 元；
    // 再退 10 小时、200 元后，总价 600 / 净课时 90 = 6.67 元/课时。
    assertThat(consumePartial(enrollment, "1.00", 30)).isEqualTo("4.00");
    var request =
        new CancelHoursAndReturnCommand(
            UUID.randomUUID(),
            "10.00",
            "组合算例退课",
            RefundFixture.override(
                refundApprovals, TENANT, SCHOOL, OPS, enrollment.id(), "200.00", CHINESE, "10.00"),
            CHINESE,
            "200.00");
    var result = asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), request));
    assertThat(asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), request)))
        .isEqualTo(result);
    assertThat(result.amount()).isEqualTo("200.00");
    assertThat(result.netAmount()).isEqualTo("600.00");
    assertThat(result.allocated()).isEqualTo("600.00");
    assertThat(consume(enrollment, "1.00")).isEqualTo("10.67");
    var reconciliation = asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id()));
    assertThat(reconciliation.consumedHours()).isEqualTo("1.50");
    assertThat(reconciliation.cancelledHours()).isEqualTo("10.00");
    assertThat(reconciliation.remainingHours()).isEqualTo("88.50");
    assertThat(reconciliation.consumedAmount()).isEqualTo("10.67");
    var balance = asActor(OPS, () -> fundsQueries.balance(enrollment.studentId()));
    assertThat(balance.total()).isEqualTo("200.00");
    assertThat(balance.reserved()).isEqualTo("0.00");
    assertThat(balance.available()).isEqualTo("200.00");
    assertThat(balance.allocated()).isEqualTo("600.00");
  }

  @Test
  void modeFiveIgnoresDiscountLikeLegacy() throws Exception {
    // 旧系统模式 5 只减已退费用、不减优惠：语文 500 元 50 课时，优惠 200 后仍是 10.00 元/课时。
    // 这条行为有"消耗可能超过折后应收"的疑点，登记为 Q35；确认前先与旧系统保持一致。
    var enrollment = enrollmentWithTwoCourses(5);
    asActor(
        OPS,
        () ->
            enrollments.applyDiscount(
                enrollment.id(), new ApplyDiscount(UUID.randomUUID(), "200.00", "开业优惠")));
    assertThat(consume(enrollment, "1.00")).isEqualTo("10.00");
  }

  @Test
  void serviceFeeRefundIsBoundToTheFrozenItemAndSchoolConsumptionRule() throws Exception {
    var price =
        asActor(
            OPS,
            () ->
                catalog.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        PRODUCT,
                        "1000",
                        "100",
                        "100",
                        1,
                        null,
                        "2026-01-01",
                        null,
                        List.of(
                            new org.teraschool.product.api.PriceServiceFee("材料", "30"),
                            new org.teraschool.product.api.PriceServiceFee("测评", "70")))));
    asActor(
        OPS, () -> catalog.publishPriceVersion(price.id(), new ExpectedVersion(price.version())));
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "SI" + student.toString().substring(0, 8),
        "项目退款学员",
        "FEMALE",
        SCHOOL);
    var draft =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, price.id(), "2026-02-10")));
    var enrollment =
        asActor(OPS, () -> enrollments.approve(draft.id(), new EnrollmentVersion(draft.version())));
    var items = asActor(OPS, () -> enrollmentQueries.serviceFeeItems(enrollment.id()));
    var material =
        items.stream().filter(item -> item.name().equals("材料")).findFirst().orElseThrow();
    assertThat(material.policyVersion()).isEqualTo(price.id());
    assertThat(material.refundPolicy()).isEqualTo("STANDARD");
    update(
        "update enrollment.service_fee_item set refund_policy='THIRD_PARTY' where id=?",
        material.id());
    assertThatThrownBy(
            () ->
                RefundFixture.approved(
                    refundApprovals,
                    TENANT,
                    SCHOOL,
                    enrollment.id(),
                    "10",
                    "SERVICE_FEE_REFUND",
                    material.id(),
                    "0"))
        .hasMessageContaining("凭据");
    update(
        "update enrollment.service_fee_item set refund_policy='EXTERNAL' where id=?",
        material.id());
    assertThatThrownBy(
            () ->
                RefundFixture.approved(
                    refundApprovals,
                    TENANT,
                    SCHOOL,
                    enrollment.id(),
                    "10",
                    "SERVICE_FEE_REFUND",
                    material.id(),
                    "0"))
        .hasMessage("SERVICE_FEE_ORIGINAL_BUSINESS_REQUIRED");
    update(
        "update enrollment.service_fee_item set refund_policy='STANDARD' where id=?",
        material.id());
    var assessment =
        items.stream().filter(item -> item.name().equals("测评")).findFirst().orElseThrow();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.refundServiceFee(
                            enrollment.id(),
                            new RefundServiceFeeCommand(
                                UUID.randomUUID(), "31", "0", "超过材料费", null, material.id()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SERVICE_FEE_ITEM_REFUND_EXCEEDS_REMAINING");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.refundServiceFee(
                            enrollment.id(),
                            new RefundServiceFeeCommand(UUID.randomUUID(), "1", "未指定项目", null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SERVICE_FEE_ITEM_REQUIRED");
    var request =
        new RefundServiceFeeCommand(
            UUID.randomUUID(),
            "10",
            "5",
            "材料已用",
            RefundFixture.approved(
                refundApprovals,
                TENANT,
                SCHOOL,
                enrollment.id(),
                "10",
                "SERVICE_FEE_REFUND",
                material.id(),
                "5"),
            material.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.refundServiceFee(
                            enrollment.id(),
                            new RefundServiceFeeCommand(
                                UUID.randomUUID(),
                                "10",
                                "5",
                                "错误项目",
                                request.approvalId(),
                                assessment.id()))))
        .hasMessage("APPROVAL_MISMATCH");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.refundServiceFee(
                            enrollment.id(),
                            new RefundServiceFeeCommand(
                                UUID.randomUUID(),
                                "10",
                                "4",
                                "修改额外消费",
                                request.approvalId(),
                                material.id()))))
        .hasMessage("APPROVAL_MISMATCH");
    var saved = asActor(OPS, () -> funds.refundServiceFee(enrollment.id(), request));
    assertThat(asActor(OPS, () -> funds.refundServiceFee(enrollment.id(), request)))
        .isEqualTo(saved);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.refundServiceFee(
                            enrollment.id(),
                            new RefundServiceFeeCommand(
                                request.requestId(), "10", "5", "材料已用", null, assessment.id()))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    // 已发生额外消费的项目，再退时先核履约；第三方项目最后需财务主管。
    update(
        "update enrollment.service_fee_item set refund_policy='THIRD_PARTY' where id=?",
        material.id());
    var applicant = RefundFixture.user(TENANT, SCHOOL, "REFUND_APPLY");
    var business = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    var reviewer = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    var flowManager = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_MANAGE");
    var supervisor = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    var ordinary = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    var grant =
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')";
    update(grant, TENANT, business, SCHOOL, "SERVICE_FEE_BUSINESS_CONFIRM");
    update(grant, TENANT, reviewer, SCHOOL, "SERVICE_FEE_REVIEW");
    update(grant, TENANT, ordinary, SCHOOL, "SERVICE_FEE_FINANCE_APPROVE");
    var feeCommand =
        new org.teraschool.approval.api.CreateApprovalRequest(
            UUID.randomUUID(),
            enrollment.id(),
            "SERVICE_FEE_REFUND",
            "1",
            "部分履约核实",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            material.id(),
            "0",
            null,
            new org.teraschool.approval.api.CreateApprovalRequest.FeeEvidence("对账凭证", "20"));
    assertThatThrownBy(() -> RefundFixture.as(applicant, () -> refundApprovals.request(feeCommand)))
        .hasMessage("APPROVAL_STAGE_NO_APPROVER");
    assertThat(
            transactions.execute(
                TENANT,
                () ->
                    database
                        .fetchOne(
                            "select count(*) from teaching.notification where school_id=? and recipient_account_id=? and event_key like 'approval:coverage:%'",
                            SCHOOL, flowManager)
                        .get(0, Long.class)))
        .isEqualTo(1L);
    update(grant, TENANT, supervisor, SCHOOL, "SERVICE_FEE_FINANCE_SUPERVISE");
    var pending = RefundFixture.as(applicant, () -> refundApprovals.request(feeCommand));
    assertThat(pending.stageCount()).isEqualTo(3);
    java.util.function.BiFunction<UUID, Long, org.teraschool.approval.api.ApprovalRequestView>
        sign =
            (who, version) ->
                RefundFixture.as(
                    who,
                    () ->
                        refundApprovals.decide(
                            pending.id(),
                            new org.teraschool.approval.api.DecideApproval(
                                version, "APPROVED", "复核")));
    assertThatThrownBy(() -> sign.apply(reviewer, pending.version()))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var checked = sign.apply(business, pending.version());
    var reviewed = sign.apply(reviewer, checked.version());
    assertThatThrownBy(() -> sign.apply(ordinary, reviewed.version()))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(sign.apply(supervisor, reviewed.version()).status()).isEqualTo("APPROVED");
    update(
        "update enrollment.service_fee_item set refund_policy='STANDARD' where id=?",
        material.id());
    update(
        "update organization.unit set block_consumed_service_fee_refund=true,"
            + "block_consumed_service_fee_refund_override=true where id=?",
        SCHOOL);
    try {
      assertThatThrownBy(
              () ->
                  asActor(
                      OPS,
                      () ->
                          funds.refundServiceFee(
                              enrollment.id(),
                              new RefundServiceFeeCommand(
                                  UUID.randomUUID(), "1", "0", "已消费项目", null, material.id()))))
          .isInstanceOf(EnrollmentConflict.class)
          .hasMessage("SERVICE_FEE_ITEM_ALREADY_CONSUMED");
      assertThat(
              asActor(
                      OPS,
                      () ->
                          funds.refundServiceFee(
                              enrollment.id(),
                              new RefundServiceFeeCommand(
                                  UUID.randomUUID(),
                                  "1",
                                  "0",
                                  "未消费项目",
                                  RefundFixture.approved(
                                      refundApprovals,
                                      TENANT,
                                      SCHOOL,
                                      enrollment.id(),
                                      "1",
                                      "SERVICE_FEE_REFUND",
                                      assessment.id(),
                                      "0"),
                                  assessment.id())))
                  .amount())
          .isEqualTo("1.00");
    } finally {
      update(
          "update organization.unit set block_consumed_service_fee_refund=false,"
              + "block_consumed_service_fee_refund_override=false where id=?",
          SCHOOL);
    }
  }

  @Test
  void serviceFeeRefundReturnsOnlyFeeBalanceAndIsIdempotent() throws Exception {
    var price =
        asActor(
            OPS,
            () ->
                catalog.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        PRODUCT,
                        "1000.00",
                        "100.00",
                        "100.00",
                        1,
                        null,
                        "2026-01-01",
                        null)));
    asActor(
        OPS, () -> catalog.publishPriceVersion(price.id(), new ExpectedVersion(price.version())));
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "SF" + student.toString().replace("-", "").substring(0, 8),
        "服务费退费学员",
        "FEMALE",
        SCHOOL);
    var draft =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, price.id(), "2026-02-10")));
    var enrollment =
        asActor(OPS, () -> enrollments.approve(draft.id(), new EnrollmentVersion(draft.version())));
    var receipt =
        asActor(
            OPS,
            () ->
                funds.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(), SCHOOL, student, "1100", "CASH", "2026-02-10")));
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1100")));

    var command =
        new RefundServiceFeeCommand(
            UUID.randomUUID(),
            "100.00",
            "25.00",
            "服务费退费附带25元额外消费",
            RefundFixture.approved(
                refundApprovals,
                TENANT,
                SCHOOL,
                enrollment.id(),
                "100",
                "SERVICE_FEE_REFUND",
                null,
                "25"));
    var result = asActor(OPS, () -> funds.refundServiceFee(enrollment.id(), command));
    assertThat(asActor(OPS, () -> funds.refundServiceFee(enrollment.id(), command)))
        .isEqualTo(result);
    assertThat(result.amount()).isEqualTo("100.00");
    assertThat(result.serviceFeeRefunded()).isEqualTo("100.00");
    assertThat(result.netAmount()).isEqualTo("1025.00");
    assertThat(result.allocated()).isEqualTo("1025.00");
    assertThat(result.balanceTotal()).isEqualTo("75.00");
    assertThat(result.balanceAvailable()).isEqualTo("75.00");
    var reversalCommand =
        new ReverseServiceFeeRefundCommand(
            UUID.randomUUID(),
            result.refundId(),
            "误操作冲正",
            approvedAction(enrollment, "75", "SERVICE_FEE_REVERSAL"));

    assertThatThrownBy(
            () ->
                asActor(OPS, () -> funds.reverseServiceFeeRefund(enrollment.id(), reversalCommand)))
        .hasMessage("USE_STAGED_SERVICE_REVERSAL");
    var id = enrollment.id();
    var original = result.refundId();
    var application =
        asActor(
            OPS,
            () ->
                funds.advanceHours(
                    id, original, new HoursReversal.ReversalStep("SUBMIT", "误操作冲正，保留消费")));
    assertThat(application.kind()).isEqualTo("SERVICE");
    assertThat(application.released()).isEqualTo("75.00");
    for (var action : List.of("VERIFY", "APPROVE", "EXECUTE")) {
      var who = RefundFixture.user(TENANT, SCHOOL, "HOURS_REVERSAL_" + action);
      RefundFixture.as(
          who,
          () ->
              funds.advanceHours(
                  id, original, new HoursReversal.ReversalStep(action, "核对原项目和消费记录")));
    }
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.advanceHours(
                            id, original, new HoursReversal.ReversalStep("SUBMIT", "重复申请"))))
        .hasMessage("REVERSAL_STAGE_CHANGED");
    assertThat(asActor(OPS, () -> funds.refundServiceFee(id, command)).netAmount())
        .isEqualTo("1125.00");
    assertThat(asActor(OPS, () -> funds.refundServiceFee(id, command)).allocated())
        .isEqualTo("1100.00");
    assertThat(asActor(OPS, () -> funds.refundServiceFee(id, command)).balanceTotal())
        .isEqualTo("0.00");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.refundServiceFee(
                            enrollment.id(),
                            new RefundServiceFeeCommand(
                                UUID.randomUUID(), "100.01", "超出服务费", null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SERVICE_FEE_REFUND_EXCEEDS_REMAINING");
  }

  /** 两门课程的报名：语文 + 数学各 50 课时 500 元。 */
  EnrollmentView enrollmentWithTwoCourses(int mode) throws Exception {
    return enrollmentWithTwoCourses(mode, false);
  }

  EnrollmentView enrollmentWithTwoCourses(int mode, boolean unequal) throws Exception {
    var math = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        math,
        TENANT,
        SCHOOL,
        "数学" + math.toString().substring(0, 8));
    var bundle = UUID.randomUUID();
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode) values (?,?,?,?,?,?)",
        bundle,
        TENANT,
        SCHOOL,
        CHINESE,
        "双课程包" + bundle,
        mode);
    update(
        "insert into product.product_composition(tenant_id,product_id,curriculum_id,hours,amount) values (?,?,?,?,?),(?,?,?,?,?)",
        TENANT,
        bundle,
        CHINESE,
        unequal ? 40 : 50,
        unequal ? 600 : 500,
        TENANT,
        bundle,
        math,
        unequal ? 60 : 50,
        unequal ? 400 : 500);
    var price =
        asActor(
            OPS,
            () ->
                catalog.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        bundle,
                        "1000.00",
                        "100.00",
                        "0.00",
                        mode,
                        null,
                        "2026-01-01",
                        null)));
    asActor(
        OPS, () -> catalog.publishPriceVersion(price.id(), new ExpectedVersion(price.version())));
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "S9" + student.toString().replace("-", "").substring(0, 6),
        "双课学员",
        "FEMALE",
        SCHOOL);
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(),
                        student,
                        price.id(),
                        "2026-02-10",
                        List.of(
                            new CourseLine(CHINESE, unequal ? "40" : "50", unequal ? "600" : "500"),
                            new CourseLine(
                                math, unequal ? "60" : "50", unequal ? "400" : "500")))));
    return asActor(
        OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  RefundResult automatic(EnrollmentView e, String hours) {
    return asActor(
        OPS,
        () ->
            funds.cancelHoursAndReturnToAccount(
                e.id(),
                new CancelHoursAndReturnCommand(
                    UUID.randomUUID(),
                    hours,
                    "按课程退",
                    switch (hours) {
                      case "30" ->
                          RefundFixture.approved(
                              refundApprovals,
                              TENANT,
                              SCHOOL,
                              e.id(),
                              "360",
                              "REFUND_HOURS",
                              CHINESE,
                              hours);
                      case "18" ->
                          RefundFixture.approved(
                              refundApprovals,
                              TENANT,
                              SCHOOL,
                              e.id(),
                              "179.99",
                              "REFUND_HOURS",
                              CHINESE,
                              hours);
                      default -> null;
                    },
                    CHINESE,
                    null)));
  }

  @Test
  void unequalCoursesKeepOriginalProportions() throws Exception {
    var e = enrollmentWithTwoCourses(2, true);
    asActor(
        OPS,
        () ->
            enrollments.applyDiscount(e.id(), new ApplyDiscount(UUID.randomUUID(), "200", "整单优惠")));
    assertThat(automatic(e, "10").amount()).isEqualTo("120.00");
    assertThat(automatic(e, "30").amount()).isEqualTo("480.00");
    assertThatThrownBy(() -> automatic(e, "1")).hasMessage("HOURS_EXCEED_REFUNDABLE");
  }

  @Test
  void lastCancellationAbsorbsRounding() throws Exception {
    var e = enrollmentWithTwoCourses(2);
    asActor(
        OPS,
        () ->
            enrollments.applyDiscount(e.id(), new ApplyDiscount(UUID.randomUUID(), "0.02", "分币")));
    assertThat(automatic(e, "16").amount()).isEqualTo("160.00");
    assertThat(automatic(e, "16").amount()).isEqualTo("320.00");
    assertThat(automatic(e, "18").amount()).isEqualTo("499.99");
  }

  @Test
  void overrideRequiresApprovalInBothDirections() throws Exception {
    var e = enrollment(4);
    for (var amount : List.of("9", "11")) {
      assertThatThrownBy(
              () ->
                  asActor(
                      OPS,
                      () ->
                          funds.cancelHoursAndReturnToAccount(
                              e.id(),
                              new CancelHoursAndReturnCommand(
                                  UUID.randomUUID(), "1", "改额", null, null, amount))))
          .hasMessage("APPROVAL_REQUIRED");
    }
  }
}
