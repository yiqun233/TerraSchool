package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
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
import org.teraschool.enrollment.api.DeferralRequests.*;

/** D12-03 报名延期：有效期顺延、审批门槛、在途唯一、次数上限与幂等。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EnrollmentDeferralTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      READER = UUID.randomUUID();

  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries queries;
  @Autowired DeferralRequests deferrals;
  @Autowired ApprovalCommands approvals;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "延期机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "延期学校");
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below,active)"
            + " values (?,?,'ENROLLMENT_DEFER',999999999999.99,true)",
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'延期课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'延期产品',1)",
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
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS, "defer-ops-" + UUID.randomUUID().toString().substring(0, 8),
                APPROVER, "defer-approver-" + UUID.randomUUID().toString().substring(0, 8),
                READER, "defer-reader-" + UUID.randomUUID().toString().substring(0, 8))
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
          "ENROLLMENT_DEFER"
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
            + " values (?,?,?,'APPROVAL_DECIDE','ALLOW')",
        TENANT,
        APPROVER,
        SCHOOL);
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

  UUID freshStudent() throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "D" + id.toString().replace("-", "").substring(0, 8),
        "延期学员" + id.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    return id;
  }

  EnrollmentView activeEnrollment(UUID student) {
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    return asActor(
        OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  void setTerm(UUID enrollmentId, String validUntil) throws Exception {
    update("update enrollment.enrollment set valid_until=?::date where id=?", validUntil, enrollmentId);
  }

  DeferralView requestDeferral(UUID enrollmentId, String until) {
    return asActor(
        OPS,
        () ->
            deferrals.request(
                enrollmentId,
                new RequestDeferral(UUID.randomUUID(), until, "学员申请顺延")));
  }

  UUID approvedDeferral(UUID enrollmentId, LocalDate until) {
    var request =
        asActor(
            OPS,
            () ->
                approvals.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(),
                        enrollmentId,
                        "ENROLLMENT_DEFER",
                        "0.00",
                        "延期审批",
                        until)));
    asActor(
        APPROVER,
        () ->
            approvals.decide(
                request.id(), new DecideApproval(request.version(), "APPROVED", "同意顺延")));
    return request.id();
  }

  @Test
  void rejectsEnrollmentWithoutTerm() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    assertThatThrownBy(() -> requestDeferral(enrollment.id(), "2026-09-30"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_TERM_NOT_CONFIGURED");
  }

  @Test
  void requestAndApplyExtendsTermWithApprovalAndReplays() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    setTerm(enrollment.id(), "2026-06-30");
    var requestId = UUID.randomUUID();
    var command = new RequestDeferral(requestId, "2026-09-30", "学员申请顺延");
    var deferral = asActor(OPS, () -> deferrals.request(enrollment.id(), command));
    assertThat(deferral.status()).isEqualTo("PENDING");
    assertThat(deferral.currentValidUntil()).isEqualTo("2026-06-30");
    assertThat(deferral.requestedValidUntil()).isEqualTo("2026-09-30");
    assertThat(deferral.requestedBy()).isEqualTo(OPS);

    assertThat(asActor(OPS, () -> deferrals.request(enrollment.id(), command)).id())
        .isEqualTo(deferral.id());
    assertThatThrownBy(() -> requestDeferral(enrollment.id(), "2026-10-31"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("DEFERRAL_ALREADY_OPEN");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        deferrals.apply(
                            deferral.id(), new ApplyDeferral(UUID.randomUUID(), null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("DEFERRAL_APPROVAL_REQUIRED");

    var approvalId = approvedDeferral(enrollment.id(), LocalDate.of(2026, 9, 30));
    var applyCommand = new ApplyDeferral(UUID.randomUUID(), approvalId);
    var applied = asActor(OPS, () -> deferrals.apply(deferral.id(), applyCommand));
    assertThat(applied.status()).isEqualTo("APPLIED");
    assertThat(applied.appliedBy()).isEqualTo(OPS);
    assertThat(applied.approvalId()).isEqualTo(approvalId);
    assertThat(applied.appliedAt()).isNotNull();
    assertThat(asActor(OPS, () -> queries.detail(enrollment.id())).validUntil())
        .isEqualTo("2026-09-30");

    var replay = asActor(OPS, () -> deferrals.apply(deferral.id(), applyCommand));
    assertThat(replay.id()).isEqualTo(applied.id());
    assertThat(replay.status()).isEqualTo("APPLIED");
    assertThat(asActor(OPS, () -> deferrals.deferrals(enrollment.id()))).hasSize(1);
  }

  @Test
  void rejectsUntilThatDoesNotExtendTerm() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    setTerm(enrollment.id(), "2026-06-30");
    assertThatThrownBy(() -> requestDeferral(enrollment.id(), "2026-06-30"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("DEFERRAL_DATE_MUST_EXTEND_TERM");
    assertThatThrownBy(() -> requestDeferral(enrollment.id(), "2026-05-31"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("DEFERRAL_DATE_MUST_EXTEND_TERM");
  }

  @Test
  void applyRejectsChangedBaseline() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    setTerm(enrollment.id(), "2026-06-30");
    var deferral = requestDeferral(enrollment.id(), "2026-09-30");
    var approvalId = approvedDeferral(enrollment.id(), LocalDate.of(2026, 9, 30));
    // 申请之后有效期被改动，旧基准不能再生效。
    setTerm(enrollment.id(), "2026-07-31");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        deferrals.apply(
                            deferral.id(), new ApplyDeferral(UUID.randomUUID(), approvalId))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("DEFERRAL_ENROLLMENT_CHANGED");
  }

  @Test
  void rejectsFourthAppliedDeferral() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    setTerm(enrollment.id(), "2026-06-30");
    for (var i = 0; i < 3; i++)
      update(
          "insert into enrollment.deferral_request(tenant_id,school_id,enrollment_id,request_id,"
              + " fingerprint,reason,current_valid_until,requested_valid_until,status,requested_by,applied_at)"
              + " values (?,?,?,?,?,?,?::date,?::date,'APPLIED',?,CURRENT_TIMESTAMP)",
          TENANT,
          SCHOOL,
          enrollment.id(),
          "seed-" + i + "-" + enrollment.id(),
          "a".repeat(64),
          "历史延期",
          "2026-01-31",
          "2026-02-28",
          OPS);
    assertThatThrownBy(() -> requestDeferral(enrollment.id(), "2026-09-30"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("DEFERRAL_LIMIT_EXCEEDED");
  }

  @Test
  void requiresDeferPermissionAndActiveEnrollment() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    setTerm(enrollment.id(), "2026-06-30");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        deferrals.request(
                            enrollment.id(),
                            new RequestDeferral(
                                UUID.randomUUID(), "2026-09-30", "越权延期"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var pending =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(), freshStudentOrThrow(), PRICE, "2026-02-10")));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        deferrals.request(
                            pending.id(),
                            new RequestDeferral(
                                UUID.randomUUID(), "2026-09-30", "未审核延期"))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_NOT_ACTIVE");
  }

  UUID freshStudentOrThrow() {
    try {
      return freshStudent();
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }
}
