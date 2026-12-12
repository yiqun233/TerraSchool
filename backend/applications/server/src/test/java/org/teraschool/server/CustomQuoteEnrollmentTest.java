package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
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
import org.teraschool.enrollment.api.CustomQuotes.*;

/**
 * EX08-01 自选课报名：一次性报价单按课时 × 单价定价，确认后可报名且不依赖任何价格版本。
 *
 * <p>验收重点是「没有价格版本也能报名」：课程只有在售产品、没有 price_version，报价单自身冻结金额， 报名金额必须等于课时 × 单价。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomQuoteEnrollmentTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      QUOTED = UUID.randomUUID(),
      NO_PRODUCT = UUID.randomUUID(),
      PRICED = UUID.randomUUID(),
      QUOTED_PRODUCT = UUID.randomUUID(),
      PRICED_PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      OTHER_OPS = UUID.randomUUID(),
      READER = UUID.randomUUID();

  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries queries;
  @Autowired CustomQuotes quotes;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "自选课机构");
    for (var entry : Map.of(SCHOOL, "自选课学校", OTHER_SCHOOL, "他校").entrySet())
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          entry.getKey(),
          TENANT,
          entry.getKey(),
          entry.getValue());
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    for (var entry : Map.of(QUOTED, "自选课课程", NO_PRODUCT, "无产品课程", PRICED, "标准课程").entrySet())
      update(
          "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          SCHOOL,
          entry.getValue());
    // 自选课课程只登记在售产品，故意不发布任何价格版本。
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'自选课产品',1)",
        QUOTED_PRODUCT,
        TENANT,
        SCHOOL,
        QUOTED);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'标准产品',1)",
        PRICED_PRODUCT,
        TENANT,
        SCHOOL,
        PRICED);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRICED_PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS, "quote-ops-" + UUID.randomUUID().toString().substring(0, 8),
                OTHER_OPS, "quote-other-" + UUID.randomUUID().toString().substring(0, 8),
                READER, "quote-reader-" + UUID.randomUUID().toString().substring(0, 8))
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode("p" + UUID.randomUUID()));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "ENROLLMENT_CUSTOM_QUOTE"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'ENROLLMENT_CUSTOM_QUOTE','ALLOW')",
        TENANT,
        OTHER_OPS,
        OTHER_SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'ENROLLMENT_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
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

  UUID student(UUID school) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "Q" + id.toString().replace("-", "").substring(0, 8),
        "自选学员" + id.toString().substring(0, 4),
        "MALE",
        school);
    return id;
  }

  CustomQuoteView createQuote(UUID student, UUID curriculum, String hours, String unitPrice) {
    return asActor(
        OPS,
        () ->
            quotes.create(
                new CreateCustomQuote(
                    UUID.randomUUID(),
                    SCHOOL,
                    student,
                    curriculum,
                    hours,
                    unitPrice,
                    "一对一自选课报价")));
  }

  CustomQuoteView confirmedQuote(UUID student, String hours, String unitPrice) throws Exception {
    var draft = createQuote(student, QUOTED, hours, unitPrice);
    return asActor(OPS, () -> quotes.confirm(draft.id(), new ConfirmCustomQuote(UUID.randomUUID())));
  }

  EnrollmentView enroll(UUID student, UUID priceVersionId, UUID customQuoteId) {
    return asActor(
        OPS,
        () ->
            enrollments.create(
                new CreateEnrollment(
                    UUID.randomUUID(),
                    student,
                    priceVersionId,
                    "2026-03-01",
                    null,
                    null,
                    null,
                    customQuoteId)));
  }

  @Test
  void createsQuoteFromHoursTimesUnitPrice() throws Exception {
    var student = student(SCHOOL);
    var requestId = UUID.randomUUID();
    var command =
        new CreateCustomQuote(
            requestId, SCHOOL, student, QUOTED, "12", "150.00", "一对一自选课报价");
    var quote = asActor(OPS, () -> quotes.create(command));
    assertThat(quote.status()).isEqualTo("DRAFT");
    assertThat(quote.hours()).isEqualTo("12.00");
    assertThat(quote.unitPrice()).isEqualTo("150.00");
    assertThat(quote.amount()).isEqualTo("1800.00");
    assertThat(quote.curriculumName()).isEqualTo("自选课课程");
    assertThat(quote.studentName()).startsWith("自选学员");
    assertThat(quote.approvedBy()).isNull();
    assertThat(quote.confirmedAt()).isNull();

    assertThat(asActor(OPS, () -> quotes.create(command)).id()).isEqualTo(quote.id());
    // 金额按课时 × 单价四舍五入到分：3.33 × 0.30 = 0.999 → 1.00。
    var rounded = createQuote(student, QUOTED, "3.33", "0.30");
    assertThat(rounded.amount()).isEqualTo("1.00");
    assertThat(asActor(OPS, () -> quotes.quotes(SCHOOL, student))).hasSize(2);
  }

  @Test
  void confirmIsIdempotentAndRejectsSecondConfirm() throws Exception {
    var student = student(SCHOOL);
    var draft = createQuote(student, QUOTED, "8", "200");
    var requestId = UUID.randomUUID();
    var command = new ConfirmCustomQuote(requestId);
    var confirmed = asActor(OPS, () -> quotes.confirm(draft.id(), command));
    assertThat(confirmed.status()).isEqualTo("CONFIRMED");
    assertThat(confirmed.approvedBy()).isEqualTo(OPS);
    assertThat(confirmed.confirmedAt()).isNotNull();

    assertThat(asActor(OPS, () -> quotes.confirm(draft.id(), command)).id())
        .isEqualTo(confirmed.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> quotes.confirm(draft.id(), new ConfirmCustomQuote(UUID.randomUUID()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("CUSTOM_QUOTE_NOT_DRAFT");
  }

  @Test
  void enrollWithConfirmedQuoteNeedsNoPriceVersion() throws Exception {
    var student = student(SCHOOL);
    var quote = confirmedQuote(student, "12", "150.00");
    var requestId = UUID.randomUUID();
    var command =
        new CreateEnrollment(requestId, student, null, "2026-03-01", null, null, null, quote.id());
    var enrollment = asActor(OPS, () -> enrollments.create(command));

    // 课程没有价格版本，金额完全来自报价单：课时 × 单价。
    assertThat(enrollment.priceVersionId()).isNull();
    assertThat(enrollment.price()).isEqualTo("1800.00");
    assertThat(enrollment.hours()).isEqualTo("12.00");
    assertThat(enrollment.serviceFee()).isEqualTo("0.00");
    assertThat(enrollment.netAmount()).isEqualTo("1800.00");
    assertThat(enrollment.curriculumName()).isEqualTo("自选课课程");
    assertThat(enrollment.productName()).isEqualTo("自选课产品");
    assertThat(enrollment.status()).isEqualTo("PENDING_AUDIT");
    assertThat(enrollment.courses()).hasSize(1);
    assertThat(enrollment.courses().get(0).hours()).isEqualTo("12.00");
    assertThat(enrollment.courses().get(0).amount()).isEqualTo("1800.00");
    assertThat(customQuoteId(enrollment.id())).isEqualTo(quote.id());

    var consumed = asActor(OPS, () -> quotes.quotes(SCHOOL, student)).get(0);
    assertThat(consumed.status()).isEqualTo("ENROLLED");
    assertThat(consumed.enrollmentId()).isEqualTo(enrollment.id());

    assertThat(asActor(OPS, () -> enrollments.create(command)).id()).isEqualTo(enrollment.id());
    assertThatThrownBy(() -> enroll(student, null, quote.id()))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("CUSTOM_QUOTE_ALREADY_ENROLLED");

    var approved =
        asActor(
            OPS,
            () ->
                enrollments.approve(
                    enrollment.id(), new EnrollmentVersion(enrollment.version())));
    assertThat(approved.status()).isEqualTo("ACTIVE");
    assertThat(asActor(OPS, () -> queries.detail(enrollment.id())).netAmount())
        .isEqualTo("1800.00");
  }

  @Test
  void enrollRejectsUnconfirmedQuote() throws Exception {
    var student = student(SCHOOL);
    var draft = createQuote(student, QUOTED, "6", "100");
    assertThatThrownBy(() -> enroll(student, null, draft.id()))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("CUSTOM_QUOTE_NOT_CONFIRMED");
  }

  @Test
  void rejectsBothOrNoAmountSource() throws Exception {
    var student = student(SCHOOL);
    var quote = confirmedQuote(student, "4", "50");
    assertThatThrownBy(() -> enroll(student, PRICE, quote.id()))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("CUSTOM_QUOTE_PRICE_VERSION_CONFLICT");
    assertThatThrownBy(() -> enroll(student, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("需要请求身份、学员与价格版本或自选课报价");
  }

  @Test
  void rejectsInvalidQuoteValues() throws Exception {
    var student = student(SCHOOL);
    assertThatThrownBy(() -> createQuote(student, QUOTED, "0", "100"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("课时须在 1 到 2000 之间");
    assertThatThrownBy(() -> createQuote(student, QUOTED, "2001", "100"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("课时须在 1 到 2000 之间");
    assertThatThrownBy(() -> createQuote(student, QUOTED, "10", "0"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("课时单价须大于零");
    assertThatThrownBy(() -> createQuote(student, QUOTED, "10", "1000000000000.00"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("课时单价须为最多两位小数的十进制数");
    // 单价格式合法但课时 × 单价超过金额上限时，按报价金额拒绝。
    assertThatThrownBy(() -> createQuote(student, QUOTED, "2", "999999999999.99"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("报价金额超出上限");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        quotes.create(
                            new CreateCustomQuote(
                                UUID.randomUUID(),
                                SCHOOL,
                                student,
                                QUOTED,
                                "10",
                                "100",
                                "  "))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("需要报价原因");
  }

  @Test
  void rejectsForeignStudentUnknownCurriculumAndMissingProduct() throws Exception {
    var otherStudent = student(OTHER_SCHOOL);
    var foreign = student(SCHOOL);
    assertThatThrownBy(() -> createQuote(otherStudent, QUOTED, "10", "100"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("STUDENT_SCHOOL_MISMATCH");
    assertThatThrownBy(() -> createQuote(foreign, UUID.randomUUID(), "10", "100"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("CURRICULUM_NOT_FOUND");

    // 课程没有任何在售产品：报价可确认，登记报名时明确报缺产品，而不是静默建出无商品报名。
    var draft = createQuote(foreign, NO_PRODUCT, "10", "100");
    asActor(OPS, () -> quotes.confirm(draft.id(), new ConfirmCustomQuote(UUID.randomUUID())));
    assertThatThrownBy(() -> enroll(foreign, null, draft.id()))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("CUSTOM_QUOTE_PRODUCT_MISSING");
  }

  @Test
  void requiresCustomQuotePermissionAndSchoolScope() throws Exception {
    var student = student(SCHOOL);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        quotes.create(
                            new CreateCustomQuote(
                                UUID.randomUUID(),
                                SCHOOL,
                                student,
                                QUOTED,
                                "10",
                                "100",
                                "越权报价"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    OTHER_OPS,
                    () ->
                        quotes.create(
                            new CreateCustomQuote(
                                UUID.randomUUID(),
                                SCHOOL,
                                student,
                                QUOTED,
                                "10",
                                "100",
                                "跨校报价"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(OTHER_OPS, () -> quotes.quotes(SCHOOL, null)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  UUID customQuoteId(UUID enrollmentId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select custom_quote_id from enrollment.enrollment where id=?")) {
      s.setObject(1, enrollmentId);
      var r = s.executeQuery();
      r.next();
      return r.getObject(1, UUID.class);
    }
  }
}
