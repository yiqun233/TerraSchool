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

/** 额外消费单据（H04-01）：计入应收、驳回无应收、冲销与幂等。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExtraConsumptionTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      REVIEWER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired ExtraConsumptions extras;
  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "额外消费机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','额外消费学校')",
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
            + " values (?,?,?,?,'额外消费产品',1)",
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
    for (var entry :
        List.of(new Object[] {OPS, "extra-ops"}, new Object[] {REVIEWER, "extra-reviewer"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[0].toString(),
          encoder.encode(PASSWORD));
    for (var account : List.of(OPS, REVIEWER))
      for (var action :
          new String[] {
            "ENROLLMENT_READ",
            "ENROLLMENT_MAINTAIN",
            "ENROLLMENT_APPROVE",
            "EXTRA_CONSUMPTION_MAINTAIN",
            "PERIOD_READ"
          })
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            TENANT,
            account,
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
          "E" + student.toString().replace("-", "").substring(0, 7),
          "额外消费学员",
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

  ExtraConsumptions.ExtraConsumptionEntry register(
      UUID enrollmentId, String amount, UUID requestId) {
    return asActor(
        OPS,
        () ->
            extras.registerExtra(
                enrollmentId,
                new ExtraConsumptions.ExtraConsumptionRegister(
                    "MATERIAL", null, null, amount, "2026-03-10", "教材费", requestId)));
  }

  ExtraConsumptions.ExtraConsumptionEntry review(UUID id, String decision, String reason) {
    return asActor(
        REVIEWER,
        () ->
            extras.reviewExtra(
                id, new ExtraConsumptions.ExtraConsumptionReview(decision, reason, null)));
  }

  String netAmount(UUID enrollmentId) {
    return asActor(OPS, () -> enrollmentQueries.detail(enrollmentId)).netAmount();
  }

  @Test
  void approvedExtraConsumptionIsAddedToReceivable() {
    var enrollment = activeEnrollment();
    assertThat(netAmount(enrollment.id())).isEqualTo("1100.00");
    var entry = register(enrollment.id(), "50", UUID.randomUUID());
    assertThat(entry.status()).isEqualTo("PENDING");
    assertThat(netAmount(enrollment.id())).isEqualTo("1100.00");
    var approved = review(entry.id(), "APPROVE", "凭证齐全");
    assertThat(approved.status()).isEqualTo("APPROVED");
    assertThat(netAmount(enrollment.id())).isEqualTo("1150.00");
    assertThat(asActor(OPS, () -> extras.byEnrollmentExtra(enrollment.id()))).hasSize(1);
  }

  @Test
  void rejectedExtraConsumptionLeavesNoReceivable() {
    var enrollment = activeEnrollment();
    var entry = register(enrollment.id(), "50", UUID.randomUUID());
    var rejected = review(entry.id(), "REJECT", "无凭证");
    assertThat(rejected.status()).isEqualTo("REJECTED");
    assertThat(netAmount(enrollment.id())).isEqualTo("1100.00");
  }

  @Test
  void registrationIsIdempotentByRequestIdAndFingerprint() {
    var enrollment = activeEnrollment();
    var requestId = UUID.randomUUID();
    var entry = register(enrollment.id(), "50", requestId);
    assertThat(register(enrollment.id(), "50", requestId).id()).isEqualTo(entry.id());
    assertThatThrownBy(() -> register(enrollment.id(), "60", requestId))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(asActor(OPS, () -> extras.byEnrollmentExtra(enrollment.id()))).hasSize(1);
  }

  @Test
  void reversingAnApprovedExtraConsumptionRestoresReceivable() {
    var enrollment = activeEnrollment();
    var entry = register(enrollment.id(), "50", UUID.randomUUID());
    review(entry.id(), "APPROVE", "先通过");
    assertThat(netAmount(enrollment.id())).isEqualTo("1150.00");
    var reversed = review(entry.id(), "REJECT", "单据重复");
    assertThat(reversed.status()).isEqualTo("REJECTED");
    assertThat(netAmount(enrollment.id())).isEqualTo("1100.00");
  }

  @Test
  void registrantCannotReviewAndInvalidCategoryIsRejected() {
    var enrollment = activeEnrollment();
    var entry = register(enrollment.id(), "20", UUID.randomUUID());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        extras.reviewExtra(
                            entry.id(),
                            new ExtraConsumptions.ExtraConsumptionReview("APPROVE", "自审", null))))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessage("登记人不能审核自己提交的消费");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        extras.registerExtra(
                            enrollment.id(),
                            new ExtraConsumptions.ExtraConsumptionRegister(
                                "BOGUS", null, null, "10", "2026-03-10", null, UUID.randomUUID()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("额外消费类别无效");
  }
}
