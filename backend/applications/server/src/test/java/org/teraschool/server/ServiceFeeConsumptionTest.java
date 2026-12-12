package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.*;
import org.teraschool.finance.api.*;
import org.teraschool.funds.api.*;

/** 服务费消费登记与独立审核（H03-01）：累计上限、锁月、独立审核、驳回与退费守卫。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ServiceFeeConsumptionTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      REVIEWER = UUID.randomUUID(),
      LOCKER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired ServiceFeeConsumptions serviceFees;
  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;
  @Autowired FundsCommands funds;
  @Autowired PeriodCommands periodCommands;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "服务费消费机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','服务费消费学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'语文')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'服务费消费产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,100.00,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    Object[][] operators = {{OPS, "fee-ops"}, {REVIEWER, "fee-reviewer"}, {LOCKER, "fee-locker"}};
    for (var entry : operators)
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[0].toString(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE",
          "REFUND_READ",
          "REFUND_APPLY",
          "SERVICE_FEE_REVIEW",
          "PERIOD_READ",
          "PERIOD_UNLOCK"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    for (var action :
        new String[] {"ENROLLMENT_READ", "FUNDS_READ", "SERVICE_FEE_REVIEW", "PERIOD_READ"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          REVIEWER,
          SCHOOL,
          action);
    for (var action : new String[] {"PERIOD_READ", "PERIOD_LOCK"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          LOCKER,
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

  EnrollmentView activeEnrollment() {
    var student = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          student,
          TENANT,
          "F" + student.toString().replace("-", "").substring(0, 7),
          "服务费学员",
          "FEMALE",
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

  ServiceFeeConsumptions.ServiceFeeConsumptionEntry register(
      UUID enrollmentId, String amount, String date, String memo) {
    return asActor(
        OPS,
        () ->
            serviceFees.register(
                enrollmentId,
                new ServiceFeeConsumptions.ServiceFeeConsumptionRegister(
                    null, amount, date, memo, UUID.randomUUID())));
  }

  ServiceFeeConsumptions.ServiceFeeConsumptionEntry registerPending(
      UUID enrollmentId, String amount, String date, String memo, UUID requestId) {
    return asActor(
        OPS,
        () ->
            serviceFees.register(
                enrollmentId,
                new ServiceFeeConsumptions.ServiceFeeConsumptionRegister(
                    null, amount, date, memo, requestId)));
  }

  ServiceFeeConsumptions.ServiceFeeConsumptionEntry review(
      UUID id, String decision, String reason) {
    return asActor(
        REVIEWER,
        () ->
            serviceFees.review(
                id,
                new ServiceFeeConsumptions.ServiceFeeConsumptionReview(decision, reason, null)));
  }

  PeriodView lock(String period) {
    return asActor(
        LOCKER, () -> periodCommands.lock(SCHOOL, new LockPeriod(SCHOOL, period, "月末结账", null)));
  }

  void unlock(String period, long version) {
    asActor(
        OPS, () -> periodCommands.unlock(SCHOOL, new LockPeriod(SCHOOL, period, "更正", version)));
  }

  String refundable(UUID enrollmentId) {
    return asActor(OPS, () -> enrollmentQueries.serviceFeeItems(enrollmentId)).get(0).refundable();
  }

  @Test
  void pendingRegistrationDoesNotConsumeUntilReviewedIndependently() {
    var enrollment = activeEnrollment();
    assertThat(refundable(enrollment.id())).isEqualTo("100.00");
    var requestId = UUID.randomUUID();
    var entry = registerPending(enrollment.id(), "30", "2026-03-10", "材料费", requestId);
    assertThat(entry.status()).isEqualTo("PENDING");
    assertThat(registerPending(enrollment.id(), "30", "2026-03-10", "材料费", requestId).id())
        .isEqualTo(entry.id());
    assertThat(refundable(enrollment.id())).isEqualTo("100.00");
    var approved = review(entry.id(), "APPROVE", "已核对消费");
    assertThat(approved.status()).isEqualTo("APPROVED");
    assertThat(approved.reviewedBy()).isEqualTo(REVIEWER);
    assertThat(refundable(enrollment.id())).isEqualTo("70.00");
    assertThat(asActor(REVIEWER, () -> serviceFees.byEnrollment(enrollment.id()))).hasSize(1);
  }

  @Test
  void registrationCannotExceedItemRemaining() {
    var enrollment = activeEnrollment();
    assertThatThrownBy(() -> register(enrollment.id(), "120", "2026-03-10", "超额"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SERVICE_FEE_CONSUMPTION_EXCEEDS_REMAINING");
  }

  @Test
  void approvedConsumptionCapsLaterRegistrations() {
    var enrollment = activeEnrollment();
    var first = register(enrollment.id(), "60", "2026-03-10", "教材");
    review(first.id(), "APPROVE", "核对通过");
    assertThatThrownBy(() -> register(enrollment.id(), "50", "2026-03-11", "活动"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SERVICE_FEE_CONSUMPTION_EXCEEDS_REMAINING");
    assertThat(register(enrollment.id(), "40", "2026-03-11", "活动").status()).isEqualTo("PENDING");
    assertThat(refundable(enrollment.id())).isEqualTo("40.00");
  }

  @Test
  void lockedMonthBlocksRegistrationAndReview() {
    var enrollment = activeEnrollment();
    var april = lock("2026-04");
    try {
      assertThatThrownBy(() -> register(enrollment.id(), "10", "2026-04-10", "四月消费"))
          .isInstanceOf(PeriodConflict.class)
          .hasMessage("PERIOD_LOCKED");
    } finally {
      unlock("2026-04", april.version());
    }
    var may = register(enrollment.id(), "10", "2026-05-10", "五月消费");
    var lockedMay = lock("2026-05");
    try {
      assertThatThrownBy(() -> review(may.id(), "APPROVE", "跨月审核"))
          .isInstanceOf(PeriodConflict.class)
          .hasMessage("PERIOD_LOCKED");
    } finally {
      unlock("2026-05", lockedMay.version());
    }
    assertThat(review(may.id(), "APPROVE", "解锁后审核").status()).isEqualTo("APPROVED");
  }

  @Test
  void registrantCannotReviewOwnConsumption() {
    var enrollment = activeEnrollment();
    var entry = register(enrollment.id(), "20", "2026-03-10", "自查");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        serviceFees.review(
                            entry.id(),
                            new ServiceFeeConsumptions.ServiceFeeConsumptionReview(
                                "APPROVE", "自己审", null))))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessage("登记人不能审核自己提交的消费");
    assertThat(review(entry.id(), "APPROVE", "独立审核").status()).isEqualTo("APPROVED");
  }

  @Test
  void rejectionLeavesServiceFeeBalanceUntouched() {
    var enrollment = activeEnrollment();
    var entry = register(enrollment.id(), "30", "2026-03-10", "待驳回");
    var rejected = review(entry.id(), "REJECT", "凭证缺失");
    assertThat(rejected.status()).isEqualTo("REJECTED");
    assertThat(rejected.reviewReason()).isEqualTo("凭证缺失");
    assertThat(refundable(enrollment.id())).isEqualTo("100.00");
    assertThat(
            asActor(REVIEWER, () -> serviceFees.byEnrollment(enrollment.id())).stream()
                .filter(row -> row.status().equals("REJECTED"))
                .count())
        .isEqualTo(1);
  }

  @Test
  void approvedConsumptionBlocksServiceFeeRefundWhenSchoolRequiresIt() throws Exception {
    var enrollment = activeEnrollment();
    var entry = register(enrollment.id(), "40", "2026-03-10", "已消费");
    review(entry.id(), "APPROVE", "核对通过");
    var item = asActor(OPS, () -> enrollmentQueries.serviceFeeItems(enrollment.id())).get(0);
    try {
      update(
          "update organization.unit set block_consumed_service_fee_refund=true,"
              + " block_consumed_service_fee_refund_override=true where id=?",
          SCHOOL);
      assertThatThrownBy(
              () ->
                  asActor(
                      OPS,
                      () ->
                          funds.refundServiceFee(
                              enrollment.id(),
                              new RefundServiceFeeCommand(
                                  UUID.randomUUID(), "10", "0", "已消费项目", null, item.id()))))
          .isInstanceOf(EnrollmentConflict.class)
          .hasMessage("SERVICE_FEE_ITEM_ALREADY_CONSUMED");
    } finally {
      update(
          "update organization.unit set block_consumed_service_fee_refund=false,"
              + " block_consumed_service_fee_refund_override=false where id=?",
          SCHOOL);
    }
  }
}
