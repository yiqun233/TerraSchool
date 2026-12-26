package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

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
import org.teraschool.approval.api.*;
import org.teraschool.enrollment.api.*;
import org.teraschool.finance.api.PeriodConflict;

/** 报名原售价纠错（C10-01）：差额回记原报名月台账，跨期锁月拒绝，保留前后值。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PriceCorrectionTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      CORRECTOR = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;
  @Autowired PriceCorrections corrections;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "改价机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','改价学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below,active) values (?,?,'ENROLLMENT_REDUCTION',0,true)",
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'改价课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'改价产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0.00,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var account : List.of(OPS, CORRECTOR))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "price-correction-" + account,
          encoder.encode(PASSWORD));
    for (var action : new String[] {"ENROLLMENT_READ", "ENROLLMENT_MAINTAIN", "ENROLLMENT_APPROVE"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'ENROLLMENT_PRICE_CORRECT','ALLOW')",
        TENANT,
        CORRECTOR,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'ENROLLMENT_READ','ALLOW')",
        TENANT,
        CORRECTOR,
        SCHOOL);
  }

  @Autowired ApprovalCommands approvals;
  @Autowired SettlementQueries settlement;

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

  EnrollmentView activeEnrollment() {
    var student = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          student,
          TENANT,
          "P" + student.toString().replace("-", "").substring(0, 7),
          "改价学员",
          "MALE",
          SCHOOL);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    return asActor(
        OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  UUID courseLine(UUID enrollmentId) {
    try (var connection = EngineeringTest.admin();
        var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "select id::text from enrollment.enrollment_course where enrollment_id='"
                    + enrollmentId
                    + "'")) {
      assertThat(rows.next()).isTrue();
      return UUID.fromString(rows.getString(1));
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  List<String> ledger(UUID correctionId) {
    try (var connection = EngineeringTest.admin();
        var statement = connection.createStatement();
        var result =
            statement.executeQuery(
                "select source_type||'|'||amount_delta::text||'|'||period||'|'||status"
                    + "||'|'||coalesce(reason,'') from finance.difference_ledger where source_id='"
                    + correctionId
                    + "'")) {
      var rows = new ArrayList<String>();
      while (result.next()) rows.add(result.getString(1));
      return rows;
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  /** 锁月用例会写 finance.period，用例结束即解锁，避免污染共用测试库的其它用例。 */
  @AfterEach
  void unlockPeriod() {
    try {
      update(
          "delete from finance.period where tenant_id=? and school_id=? and period=?",
          TENANT,
          SCHOOL,
          YearMonth.now().toString());
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  @Test
  void correctionMovesReceivableAndRecordsDifferenceInOriginalPeriod() {
    var enrollment = activeEnrollment();
    var line = courseLine(enrollment.id());
    var requestId = UUID.randomUUID();
    var correction =
        asActor(
            CORRECTOR,
            () ->
                corrections.correct(
                    enrollment.id(),
                    new PriceCorrections.CorrectEnrollmentPrice(
                        requestId, enrollment.version(), line, "1200", "0", "原价录错，按合同更正")));
    assertThat(correction.previousAmount()).isEqualTo("1000.00");
    assertThat(correction.correctedAmount()).isEqualTo("1200.00");
    assertThat(correction.previousDiscount()).isEqualTo("0.00");
    assertThat(correction.differenceAmount()).isEqualTo("200.00");
    assertThat(correction.differencePeriod()).isEqualTo(YearMonth.now().toString());
    var detail = asActor(CORRECTOR, () -> enrollmentQueries.detail(enrollment.id()));
    assertThat(detail.price()).isEqualTo("1200.00");
    assertThat(detail.netAmount()).isEqualTo("1200.00");
    assertThat(ledger(correction.id()))
        .containsExactly(
            "PRICE_CORRECTION|200.00|" + YearMonth.now() + "|PENDING|报名原售价纠错：原价录错，按合同更正");
    // 同一请求重放返回同一条更正，不再写第二条台账。
    var replay =
        asActor(
            CORRECTOR,
            () ->
                corrections.correct(
                    enrollment.id(),
                    new PriceCorrections.CorrectEnrollmentPrice(
                        requestId, null, line, "1200", "0", "原价录错，按合同更正")));
    assertThat(replay.id()).isEqualTo(correction.id());
    assertThat(ledger(correction.id())).hasSize(1);
    assertThat(asActor(CORRECTOR, () -> corrections.corrections(enrollment.id())))
        .extracting(PriceCorrections.PriceCorrectionView::id)
        .containsExactly(correction.id());
  }

  @Test
  void correctionIsRejectedWhenOriginalMonthIsLocked() {
    var enrollment = activeEnrollment();
    var line = courseLine(enrollment.id());
    try {
      update(
          "insert into finance.period(tenant_id,school_id,period,status) values (?,?,?,'LOCKED')",
          TENANT,
          SCHOOL,
          YearMonth.now().toString());
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    assertThatThrownBy(
            () ->
                asActor(
                    CORRECTOR,
                    () ->
                        corrections.correct(
                            enrollment.id(),
                            new PriceCorrections.CorrectEnrollmentPrice(
                                UUID.randomUUID(), null, line, "1300", "0", "锁月后不得改价"))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");
  }

  @Test
  void offsettingCorrectionKeepsReceivableAndWritesNoLedger() {
    var enrollment = activeEnrollment();
    var line = courseLine(enrollment.id());
    assertThatThrownBy(
            () ->
                asActor(
                    CORRECTOR,
                    () ->
                        corrections.correct(
                            enrollment.id(),
                            new PriceCorrections.CorrectEnrollmentPrice(
                                UUID.randomUUID(), null, line, "1100", "100", "原价与优惠同步更正"))))
        .hasMessageContaining("APPROVAL_REQUIRED");
    var decider = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    var req =
        asActor(
            CORRECTOR,
            () ->
                approvals.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(),
                        enrollment.id(),
                        "ENROLLMENT_REDUCTION",
                        "100",
                        "原价与优惠同步更正",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        new CreateApprovalRequest.Correction(CURRICULUM, "1100", "100"))));
    asActor(
        decider,
        () -> approvals.decide(req.id(), new DecideApproval(req.version(), "APPROVED", "同意")));
    assertThatThrownBy(
            () ->
                asActor(
                    CORRECTOR,
                    () ->
                        corrections.correct(
                            enrollment.id(),
                            new PriceCorrections.CorrectEnrollmentPrice(
                                UUID.randomUUID(),
                                null,
                                line,
                                "1101",
                                "100",
                                "原价与优惠同步更正",
                                req.id()))))
        .hasMessageContaining("APPROVAL_MISMATCH");
    var correction =
        asActor(
            CORRECTOR,
            () ->
                corrections.correct(
                    enrollment.id(),
                    new PriceCorrections.CorrectEnrollmentPrice(
                        UUID.randomUUID(),
                        null,
                        CURRICULUM,
                        "1100",
                        "100",
                        "原价与优惠同步更正",
                        req.id())));
    assertThat(correction.differenceAmount()).isEqualTo("0.00");
    assertThat(correction.previousDiscount()).isEqualTo("0.00");
    assertThat(correction.correctedDiscount()).isEqualTo("100.00");
    assertThat(ledger(correction.id())).isEmpty();
    var preview = asActor(CORRECTOR, () -> settlement.settlementPreview(enrollment.id(), "4"));
    assertThat(preview.discount()).isEqualTo("100.00");
    assertThat(preview.netPrice()).isEqualTo("1000.00");
    assertThat(asActor(CORRECTOR, () -> enrollmentQueries.detail(enrollment.id())).netAmount())
        .isEqualTo("1000.00");
  }
}
