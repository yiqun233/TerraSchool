package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.approval.api.*;
import org.teraschool.enrollment.api.*;
import org.teraschool.funds.api.*;
import org.teraschool.platform.api.TenantTransactions;

/** 审批流：策略阈值、申请与决定、禁止自批、单据一次性消耗，以及退费闸门。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApprovalWorkflowTest {
  static final UUID TENANT = UUID.randomUUID(),
      OTHER_TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      APPLICANT = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      STAGE_TWO_APPROVER = UUID.randomUUID(),
      APPROVER_ROLE = UUID.randomUUID(),
      MANAGER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired ApprovalCommands approvalCommands;
  @Autowired ApprovalQueries approvalQueries;
  @Autowired EnrollmentCommands enrollments;
  @Autowired FundsCommands funds;
  @Autowired FundsQueries fundsQueries;
  @Autowired org.jooq.DSLContext sql;
  @Autowired TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update(
        "insert into identity.tenant(id,name) values (?,?),(?,?)",
        TENANT,
        "审批机构甲",
        OTHER_TENANT,
        "审批机构乙");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','审批学校甲')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'审批课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'审批产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,study_days,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,180,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS,
                "approval-ops",
                APPLICANT,
                "approval-applicant",
                APPROVER,
                "approval-approver",
                STAGE_TWO_APPROVER,
                "approval-stage-two",
                MANAGER,
                "approval-manager")
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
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
          "REFUND_PAY",
          "APPROVAL_READ"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    for (var action :
        new String[] {"REFUND_READ", "REFUND_APPLY", "APPROVAL_READ", "ENROLLMENT_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          APPLICANT,
          SCHOOL,
          action);
    for (var action : new String[] {"APPROVAL_READ", "APPROVAL_DECIDE"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          APPROVER,
          SCHOOL,
          action);
    for (var action : new String[] {"APPROVAL_READ", "APPROVAL_DECIDE"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          STAGE_TWO_APPROVER,
          SCHOOL,
          action);
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        APPROVER_ROLE,
        TENANT,
        "approval-stage-one",
        "一级审批人");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,'APPROVAL_DECIDE','ALLOW')",
        TENANT,
        APPROVER_ROLE);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        APPROVER,
        APPROVER_ROLE,
        SCHOOL);
    for (var action : new String[] {"APPROVAL_READ", "APPROVAL_MANAGE", "APPROVAL_CONFIG_MANAGE"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          MANAGER,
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
          "S6" + id.toString().replace("-", "").substring(0, 6),
          "审批学员" + id.toString().substring(0, 4),
          "FEMALE",
          SCHOOL);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  /** 已收 1000 并全额分配、可退的报名。 */
  EnrollmentView paidEnrollment(UUID student) {
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    var approved =
        asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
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

  void policy(String action, String freeBelow) {
    try {
      update(
          "delete from approval.policy_stage where policy_id in"
              + " (select id from approval.policy where school_id=? and action=?)",
          SCHOOL,
          action);
    } catch (Exception exception) {
      throw new IllegalStateException("无法重置审批节点测试数据", exception);
    }
    asActor(
        MANAGER,
        () ->
            publish(
                new UpsertPolicy(
                    SCHOOL, action, freeBelow, true, null, null, "9999", "999999", "9999")));
  }

  ApprovalRequestView request(EnrollmentView enrollment, String action, String amount) {
    var requestAmount = "ENROLLMENT_DEFER".equals(action) ? "0.00" : amount;
    return asActor(
        APPLICANT,
        () ->
            approvalCommands.request(
                new CreateApprovalRequest(
                    UUID.randomUUID(),
                    enrollment.id(),
                    action,
                    requestAmount,
                    "测试申请",
                    "ENROLLMENT_DEFER".equals(action)
                        ? java.time.LocalDate.parse(enrollment.validUntil()).plusDays(30)
                        : null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "CASH_REFUND".equals(action) ? "家长" : null,
                    "REFUND_HOURS".equals(action) ? "2" : null,
                    null,
                    null)));
  }

  private CreateApprovalRequest deferCommand(UUID requestId, UUID enrollmentId, String until) {
    return new CreateApprovalRequest(
        requestId,
        enrollmentId,
        "ENROLLMENT_DEFER",
        "0.00",
        "延期申请",
        java.time.LocalDate.parse(until));
  }

  ApprovalRequestView approve(ApprovalRequestView request) {
    return asActor(
        APPROVER,
        () ->
            approvalCommands.decide(
                request.id(), new DecideApproval(request.version(), "APPROVED", "同意")));
  }

  RefundResult refund(EnrollmentView enrollment, String hours, UUID approvalId) {
    return asActor(
        OPS,
        () ->
            funds.cancelHoursAndReturnToAccount(
                enrollment.id(),
                new CancelHoursAndReturnCommand(UUID.randomUUID(), hours, "退课时", approvalId)));
  }

  @Test
  void policyReferencedByRequestCannotBeDeleted() throws Exception {
    policy("REFUND_HOURS", "0");
    var enrollment = paidEnrollment(freshStudent());
    var request = request(enrollment, "REFUND_HOURS", "200.00");
    assertThatThrownBy(
            () ->
                update(
                    "delete from approval.policy where school_id=? and action='REFUND_HOURS'",
                    SCHOOL))
        .isInstanceOf(org.postgresql.util.PSQLException.class)
        .hasMessageContaining("approval_request_policy_fk");
    assertThat(asActor(MANAGER, () -> approvalQueries.policies(SCHOOL)))
        .anySatisfy(policy -> assertThat(policy.action()).isEqualTo("REFUND_HOURS"));
    assertThat(request.policyVersion()).isNotNull();
  }

  @Test
  void disabledPolicyDoesNotGrantApprovalExemption() throws Exception {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "1000");
    update(
        "update approval.policy set active=false where school_id=? and action='REFUND_HOURS'",
        SCHOOL);
    assertThatThrownBy(() -> refund(enrollment, "2.00", null))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_POLICY_NOT_CONFIGURED");
  }

  @Test
  void thresholdControlsApproval() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "100");
    // 200 元超过阈值：无审批单被拒。
    assertThatThrownBy(() -> refund(enrollment, "2.00", null))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_REQUIRED");
    // 50 元低于阈值：免审批。
    assertThat(refund(enrollment, "0.50", null).amount()).isEqualTo("50.00");
  }

  @Test
  void refundHoursAreRequiredOnSubmissionAndCannotBeChangedOrLost() throws Exception {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    assertThatThrownBy(
            () ->
                asActor(
                    APPLICANT,
                    () ->
                        approvalCommands.request(
                            new CreateApprovalRequest(
                                UUID.randomUUID(),
                                enrollment.id(),
                                "REFUND_HOURS",
                                "200",
                                "缺少课时",
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("课时");
    var approved = approve(request(enrollment, "REFUND_HOURS", "200"));
    assertThatThrownBy(() -> refund(enrollment, "1", approved.id()))
        .hasMessage("APPROVAL_MISMATCH");
    update("update approval.request set requested_hours=null where id=?", approved.id());
    assertThatThrownBy(() -> refund(enrollment, "2", approved.id()))
        .hasMessage("APPROVAL_MISMATCH");
  }

  @Test
  void approvedRequestIsConsumedOnce() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    var request = request(enrollment, "REFUND_HOURS", "200.00");
    assertThat(request.status()).isEqualTo("PENDING");
    var approved = approve(request);
    assertThat(approved.status()).isEqualTo("APPROVED");
    assertThat(refund(enrollment, "2.00", approved.id()).amount()).isEqualTo("200.00");
    assertThatThrownBy(() -> refund(enrollment, "2.00", approved.id()))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_ALREADY_USED");
  }

  @Test
  void requestMustMatchAmountAndEnrollment() {
    var first = paidEnrollment(freshStudent());
    var second = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    var approved = approve(request(first, "REFUND_HOURS", "200.00"));
    assertThatThrownBy(() -> refund(first, "3.00", approved.id()))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_MISMATCH");
    assertThatThrownBy(() -> refund(second, "2.00", approved.id()))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_MISMATCH");
  }

  @Test
  void applicantCannotDecideOwnRequest() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    var request = request(enrollment, "REFUND_HOURS", "200.00");
    assertThatThrownBy(
            () ->
                asActor(
                    APPLICANT,
                    () ->
                        approvalCommands.decide(
                            request.id(), new DecideApproval(request.version(), "APPROVED", "自批"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void pendingRequestIsUniquePerEnrollmentAndAction() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    request(enrollment, "REFUND_HOURS", "200.00");
    assertThatThrownBy(() -> request(enrollment, "REFUND_HOURS", "300.00"))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_ALREADY_PENDING");
  }

  @Test
  void requestRetryWithSameIdentityReturnsOriginalApprovalRequest() {
    var enrollment = paidEnrollment(freshStudent());
    var requestId = UUID.randomUUID();
    var command = deferCommand(requestId, enrollment.id(), "2026-09-01");

    var first = asActor(APPLICANT, () -> approvalCommands.request(command));
    var retry = asActor(APPLICANT, () -> approvalCommands.request(command));

    assertThat(retry.id()).isEqualTo(first.id());
    assertThat(retry.status()).isEqualTo(first.status());
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) as n from approval.request where enrollment_id=? and action='ENROLLMENT_DEFER'",
                            enrollment.id())
                        .get("n", Long.class)))
        .isEqualTo(1L);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.notification where tenant_id=? and event_key=?",
                            TENANT,
                            "approval:" + first.id() + ":stage:1:v1")
                        .get(0, Long.class)))
        .isEqualTo(1L);
  }

  @Test
  void requestIdCannotBeReusedForDifferentApprovalContent() {
    var enrollment = paidEnrollment(freshStudent());
    var requestId = UUID.randomUUID();
    asActor(
        APPLICANT,
        () ->
            approvalCommands.request(
                new CreateApprovalRequest(
                    requestId,
                    enrollment.id(),
                    "ENROLLMENT_DEFER",
                    "0.00",
                    "延期申请",
                    java.time.LocalDate.parse("2026-09-01"))));

    assertThatThrownBy(
            () ->
                asActor(
                    APPLICANT,
                    () ->
                        approvalCommands.request(
                            new CreateApprovalRequest(
                                requestId,
                                enrollment.id(),
                                "ENROLLMENT_DEFER",
                                "0.00",
                                "延期申请",
                                java.time.LocalDate.parse("2026-10-01")))))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("IDEMPOTENCY_KEY_REUSED");
  }

  @Test
  void approvedEnrollmentDeferChangesOnlyTheFrozenEndDateAndRetryIsIdempotent() {
    var enrollment = paidEnrollment(freshStudent());
    policy("ENROLLMENT_DEFER", "0");
    var requestedUntil = java.time.LocalDate.parse("2026-09-01");
    var request =
        asActor(
            APPLICANT,
            () ->
                approvalCommands.request(
                    deferCommand(UUID.randomUUID(), enrollment.id(), requestedUntil.toString())));
    var approved = approve(request);

    var deferred =
        asActor(
            OPS,
            () ->
                enrollments.defer(
                    enrollment.id(), new DeferEnrollment(approved.id(), requestedUntil)));
    var retry =
        asActor(
            OPS,
            () ->
                enrollments.defer(
                    enrollment.id(), new DeferEnrollment(approved.id(), requestedUntil)));

    assertThat(enrollment.validUntil()).isEqualTo("2026-08-08");
    assertThat(deferred.validUntil()).isEqualTo("2026-09-01");
    assertThat(retry.version()).isEqualTo(deferred.version());
    assertThat(retry.validUntil()).isEqualTo(deferred.validUntil());
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne("select used_at from approval.request where id=?", approved.id())
                        .get("used_at", java.time.OffsetDateTime.class)))
        .isNotNull();
  }

  @Test
  void approvedDeferCannotChangeItsRequestedDateOrExtendBackward() {
    var enrollment = paidEnrollment(freshStudent());
    policy("ENROLLMENT_DEFER", "0");
    var requestedUntil = java.time.LocalDate.parse("2026-09-01");
    var approved =
        approve(
            asActor(
                APPLICANT,
                () ->
                    approvalCommands.request(
                        deferCommand(
                            UUID.randomUUID(), enrollment.id(), requestedUntil.toString()))));

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        enrollments.defer(
                            enrollment.id(),
                            new DeferEnrollment(approved.id(), requestedUntil.plusDays(1)))))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_MISMATCH");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        enrollments.defer(
                            enrollment.id(),
                            new DeferEnrollment(
                                approved.id(), java.time.LocalDate.parse("2026-08-01")))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("DEFER_DATE_MUST_EXTEND_TERM");
  }

  @Test
  void enrollmentChangeApprovalRequiresEnrollmentMaintenancePermission() {
    var enrollment = paidEnrollment(freshStudent());
    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        approvalCommands.request(
                            new CreateApprovalRequest(
                                UUID.randomUUID(),
                                enrollment.id(),
                                "ENROLLMENT_TRANSFER",
                                "100.00",
                                "转班申请"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void concurrentRequestRetryWithSameIdentityCreatesOneApproval() throws Exception {
    var enrollment = paidEnrollment(freshStudent());
    var command = deferCommand(UUID.randomUUID(), enrollment.id(), "2026-09-01");
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      Callable<ApprovalRequestView> submit =
          () -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
            return asActor(APPLICANT, () -> approvalCommands.request(command));
          };
      var first = pool.submit(submit);
      var second = pool.submit(submit);
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();

      var firstResult = first.get(10, TimeUnit.SECONDS);
      var secondResult = second.get(10, TimeUnit.SECONDS);
      assertThat(secondResult.id()).isEqualTo(firstResult.id());
      assertThat(
              tx.execute(
                  TENANT,
                  () ->
                      sql.fetchOne(
                              "select count(*) as n from approval.request where enrollment_id=? and action='ENROLLMENT_DEFER'",
                              enrollment.id())
                          .get("n", Long.class)))
          .isEqualTo(1L);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void applicantCanWithdrawOnlyTheirOwnPendingRequestAndReapply() {
    var enrollment = paidEnrollment(freshStudent());
    var request = request(enrollment, "ENROLLMENT_TRANSFER", "100.00");
    assertThat(request.status()).isEqualTo("PENDING");
    assertThatThrownBy(
            () ->
                asActor(APPROVER, () -> approvalCommands.withdraw(request.id(), request.version())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(APPLICANT, () -> approvalCommands.withdraw(request.id(), 10L)))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("VERSION_CONFLICT");

    var withdrawn =
        asActor(APPLICANT, () -> approvalCommands.withdraw(request.id(), request.version()));
    assertThat(withdrawn.status()).isEqualTo("WITHDRAWN");
    assertThat(withdrawn.version()).isEqualTo(request.version() + 1);
    assertThat(request(enrollment, "ENROLLMENT_TRANSFER", "120.00").status()).isEqualTo("PENDING");
  }

  @Test
  void approverCanExpireAnotherApplicantsPendingRequestWithReason() {
    var enrollment = paidEnrollment(freshStudent());
    var request = request(enrollment, "ENROLLMENT_DEFER", "50.00");
    assertThatThrownBy(
            () ->
                asActor(
                    APPROVER, () -> approvalCommands.expire(request.id(), request.version(), " ")))
        .isInstanceOf(IllegalArgumentException.class);
    var expired =
        asActor(
            APPROVER, () -> approvalCommands.expire(request.id(), request.version(), "原业务不再办理"));
    assertThat(expired.status()).isEqualTo("EXPIRED");
    assertThat(expired.decidedBy()).isEqualTo(APPROVER);
    assertThat(expired.decisionNote()).isEqualTo("原业务不再办理");
    assertThat(request(enrollment, "ENROLLMENT_DEFER", "60.00").status()).isEqualTo("PENDING");
  }

  @Test
  void decisionRequiresVersionAndPermission() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    var request = request(enrollment, "REFUND_HOURS", "200.00");
    assertThatThrownBy(
            () ->
                asActor(
                    APPROVER,
                    () ->
                        approvalCommands.decide(
                            request.id(), new DecideApproval(99L, "APPROVED", "过期版本"))))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        approvalCommands.decide(
                            request.id(), new DecideApproval(request.version(), "APPROVED", "无权"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(approve(request).status()).isEqualTo("APPROVED");
  }

  @Test
  void sequentialStagesRequireEachConfiguredApproverAndFreezePolicyVersion() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    var current =
        asActor(MANAGER, () -> approvalQueries.policies(SCHOOL)).stream()
            .filter(item -> item.action().equals("REFUND_HOURS"))
            .findFirst()
            .orElseThrow();
    var configured =
        asActor(
            MANAGER,
            () ->
                publish(
                    new UpsertPolicy(
                        SCHOOL,
                        "REFUND_HOURS",
                        "0",
                        true,
                        current.version(),
                        List.of(
                            new ApprovalPolicyStage(APPROVER_ROLE, null),
                            new ApprovalPolicyStage(null, STAGE_TWO_APPROVER)))));
    var request = request(enrollment, "REFUND_HOURS", "200.00");
    assertThat(request.policyVersion()).isEqualTo(configured.version());
    assertThat(request.stageCount()).isEqualTo(2);
    assertThat(request.currentStage()).isEqualTo(1);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetch(
                            "select recipient_account_id from teaching.notification"
                                + " where tenant_id=? and ref_type='APPROVAL' and ref_id=?"
                                + " and kind='APPROVAL_REQUESTED' and todo_status='OPEN'",
                            TENANT,
                            request.id())
                        .map(row -> row.get("recipient_account_id", UUID.class))))
        .containsExactlyInAnyOrder(APPROVER);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.notification where tenant_id=? and ref_id=?"
                                + " and recipient_account_id=? and todo_key is null",
                            TENANT,
                            request.id(),
                            APPLICANT)
                        .get(0, Long.class)))
        .isEqualTo(1L);

    assertThatThrownBy(
            () ->
                asActor(
                    STAGE_TWO_APPROVER,
                    () ->
                        approvalCommands.decide(
                            request.id(), new DecideApproval(request.version(), "APPROVED", "越级"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var first = approve(request);
    assertThat(first.status()).isEqualTo("PENDING");
    assertThat(first.currentStage()).isEqualTo(2);
    assertThat(first.version()).isEqualTo(request.version() + 1);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetch(
                            "select recipient_account_id,todo_status from teaching.notification"
                                + " where tenant_id=? and ref_type='APPROVAL' and ref_id=?"
                                + " and kind='APPROVAL_REQUESTED' and todo_status is not null",
                            TENANT,
                            request.id())
                        .map(
                            row ->
                                row.get("recipient_account_id", UUID.class)
                                    + ":"
                                    + row.get("todo_status", String.class))))
        .containsExactlyInAnyOrder(APPROVER + ":CLOSED", STAGE_TWO_APPROVER + ":OPEN");

    assertThatThrownBy(
            () ->
                asActor(
                    APPROVER,
                    () ->
                        approvalCommands.decide(
                            first.id(), new DecideApproval(first.version(), "APPROVED", "非指定账号"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var finalDecision =
        asActor(
            STAGE_TWO_APPROVER,
            () ->
                approvalCommands.decide(
                    first.id(), new DecideApproval(first.version(), "APPROVED", "同意")));
    assertThat(finalDecision.status()).isEqualTo("APPROVED");
    assertThat(finalDecision.currentStage()).isEqualTo(2);
    assertThat(finalDecision.policyVersion()).isEqualTo(configured.version());
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.notification where tenant_id=? and ref_id=?"
                                + " and todo_status='OPEN'",
                            TENANT,
                            request.id())
                        .get(0, Long.class)))
        .isZero();
  }

  @Test
  void managerCanReassignPendingStageWithReasonAndNewApproverMustDecide() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    var current =
        asActor(MANAGER, () -> approvalQueries.policies(SCHOOL)).stream()
            .filter(item -> item.action().equals("REFUND_HOURS"))
            .findFirst()
            .orElseThrow();
    asActor(
        MANAGER,
        () ->
            publish(
                new UpsertPolicy(
                    SCHOOL,
                    "REFUND_HOURS",
                    "0",
                    true,
                    current.version(),
                    List.of(new ApprovalPolicyStage(null, APPROVER)))));
    var request = request(enrollment, "REFUND_HOURS", "200.00");

    var candidates =
        asActor(MANAGER, () -> approvalQueries.approvers(SCHOOL, "approval-stage-two"));
    assertThat(candidates).extracting(ApprovalApproverOption::id).contains(STAGE_TWO_APPROVER);
    assertThatThrownBy(() -> asActor(APPROVER, () -> approvalQueries.approvers(SCHOOL, "")))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var reassigned =
        asActor(
            MANAGER,
            () ->
                approvalCommands.reassignStage(
                    request.id(),
                    new ReassignApprovalStage(
                        request.version(),
                        new ApprovalPolicyStage(null, STAGE_TWO_APPROVER),
                        "原审批人岗位调整")));
    assertThat(reassigned.version()).isEqualTo(request.version() + 1);
    assertThatThrownBy(
            () ->
                asActor(
                    APPROVER,
                    () ->
                        approvalCommands.decide(
                            reassigned.id(),
                            new DecideApproval(reassigned.version(), "APPROVED", "原审批人"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var approved =
        asActor(
            STAGE_TWO_APPROVER,
            () ->
                approvalCommands.decide(
                    reassigned.id(), new DecideApproval(reassigned.version(), "APPROVED", "接收审批")));
    assertThat(approved.status()).isEqualTo("APPROVED");

    var handoff =
        asActor(
            MANAGER,
            () ->
                tx.execute(
                    TENANT,
                    () ->
                        sql.fetchOne(
                            "select previous_account_id,next_account_id,actor_id,reason"
                                + " from approval.request_stage_handoff where request_id=?",
                            request.id())));
    assertThat(handoff.get("previous_account_id", UUID.class)).isEqualTo(APPROVER);
    assertThat(handoff.get("next_account_id", UUID.class)).isEqualTo(STAGE_TWO_APPROVER);
    assertThat(handoff.get("actor_id", UUID.class)).isEqualTo(MANAGER);
    assertThat(handoff.get("reason", String.class)).isEqualTo("原审批人岗位调整");
  }

  @Test
  void rejectedRequestCannotBeUsed() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    var request = request(enrollment, "REFUND_HOURS", "200.00");
    var rejected =
        asActor(
            APPROVER,
            () ->
                approvalCommands.decide(
                    request.id(), new DecideApproval(request.version(), "REJECTED", "不符合规则")));
    assertThat(rejected.status()).isEqualTo("REJECTED");
    assertThatThrownBy(() -> refund(enrollment, "2.00", rejected.id()))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_NOT_APPROVED");
  }

  @Test
  void cashRefundIsGatedToo() {
    var enrollment = paidEnrollment(freshStudent());
    // 退课时在本用例不设门槛，只验证现金退款被审批拦截。
    policy("REFUND_HOURS", "1000");
    policy("CASH_REFUND", "0");
    refund(enrollment, "2.00", null);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.prepareCashRefund(
                            new PrepareCashRefund(
                                UUID.randomUUID(), enrollment.id(), "200.00", null))))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_REQUIRED");
    var approved = approve(request(enrollment, "CASH_REFUND", "200.00"));
    var prepared =
        asActor(
            OPS,
            () ->
                funds.prepareCashRefund(
                    new PrepareCashRefund(
                        UUID.randomUUID(), enrollment.id(), "200.00", approved.id())));
    assertThat(prepared.status()).isEqualTo("PREPARED");
    assertThat(prepared.amount()).isEqualTo("200.00");
  }

  @Test
  void policyUpdateNeedsVersion() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "100");
    var current =
        asActor(MANAGER, () -> approvalQueries.policies(SCHOOL)).stream()
            .filter(item -> item.action().equals("REFUND_HOURS"))
            .findFirst()
            .orElseThrow();
    assertThat(current.freeBelow()).isEqualTo("100.00");
    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        publish(
                            new UpsertPolicy(
                                SCHOOL, "REFUND_HOURS", "300", true, current.version() + 5))))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("VERSION_CONFLICT");
    var updated =
        asActor(
            MANAGER,
            () ->
                publish(new UpsertPolicy(SCHOOL, "REFUND_HOURS", "300", true, current.version())));
    assertThat(updated.freeBelow()).isEqualTo("300.00");
    assertThat(updated.version()).isEqualTo(current.version() + 1);
    assertThat(enrollment.id()).isNotNull();
  }

  @Test
  void crossTenantWriteRejectedByRls() {
    assertThatThrownBy(
            () ->
                tx.execute(
                    OTHER_TENANT,
                    () ->
                        sql.execute(
                            "insert into approval.policy(tenant_id,school_id,action,free_below)"
                                + " values (?,?,'REFUND_HOURS',0)",
                            TENANT,
                            SCHOOL)))
        .satisfies(
            error -> {
              Throwable cause = error;
              while (cause.getCause() != null) cause = cause.getCause();
              assertThat(cause).isInstanceOf(java.sql.SQLException.class);
              assertThat(((java.sql.SQLException) cause).getSQLState()).isEqualTo("42501");
            });
  }

  @Test
  void gatewayRejectsAmountMismatchBySmallDelta() {
    var enrollment = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "0");
    var approved = approve(request(enrollment, "REFUND_HOURS", "200.00"));
    // 金额必须完全一致：199.99 也不行。
    assertThatThrownBy(() -> refund(enrollment, "1.9999", approved.id()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(approved.amount()).isEqualTo("200.00");
    assertThat(new BigDecimal(approved.amount()).compareTo(new BigDecimal("200.00"))).isZero();
    var view = asActor(APPROVER, () -> approvalQueries.requests(SCHOOL, "APPROVED"));
    assertThat(view).extracting(ApprovalRequestView::status).contains("APPROVED");
  }

  @Test
  void sameDayCapsIncludeCurrentAndAllOperators() throws Exception {
    var e = paidEnrollment(freshStudent());
    policy("REFUND_HOURS", "100");
    update(
        "update approval.policy set refund_hours_limit=1,refund_daily_amount=150,refund_daily_hours=1.5 where school_id=? and action='REFUND_HOURS'",
        SCHOOL);
    assertThat(refund(e, "1", null).amount()).isEqualTo("100.00");
    assertThat(
            asActor(
                    APPLICANT,
                    () ->
                        funds.cancelHoursAndReturnToAccount(
                            e.id(),
                            new CancelHoursAndReturnCommand(
                                UUID.randomUUID(), "0.5", "跨人员累计", null)))
                .amount())
        .isEqualTo("150.00");
    assertThatThrownBy(() -> refund(e, "0.01", null)).hasMessage("APPROVAL_REQUIRED");
    policy("REFUND_HOURS", "0");
  }

  @Test
  void onlyConfigManagersMayChangePolicy() {
    var manager = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_MANAGE");
    assertThatThrownBy(
            () ->
                asActor(
                    manager,
                    () -> publish(new UpsertPolicy(SCHOOL, "REFUND_HOURS", "999", true, null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  private void publishReviewed(UUID id) {
    RefundFixture.as(
        RefundFixture.user(TENANT, SCHOOL, "APPROVAL_CONFIG_PUBLISH"),
        () -> {
          approvalCommands.publishRevision(id);
          return true;
        });
  }

  private org.teraschool.approval.api.ApprovalPolicyView publish(UpsertPolicy cmd) {
    var draft = approvalCommands.upsertPolicy(cmd);
    var reviewer = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_CONFIG_REVIEW");
    RefundFixture.as(
        reviewer,
        () -> {
          approvalCommands.reviewPolicy(
              draft.pendingChangeId(),
              new org.teraschool.approval.api.PolicyRevision.Decision(true, "复核通过"));
          return true;
        });
    publishReviewed(draft.pendingChangeId());
    return approvalQueries.policies(SCHOOL).stream()
        .filter(x -> cmd.action().equals(x.action()))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void reviewMustBeIndependentAndHoursOverrideExemption() throws Exception {
    var author = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_CONFIG_MANAGE");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'APPROVAL_CONFIG_REVIEW','ALLOW')",
        TENANT,
        author,
        SCHOOL);
    var current =
        asActor(MANAGER, () -> approvalQueries.policies(SCHOOL)).stream()
            .filter(p -> p.action().equals("REFUND_HOURS"))
            .findFirst()
            .orElse(null);
    var change =
        RefundFixture.as(
            author,
            () ->
                approvalCommands.upsertPolicy(
                    new UpsertPolicy(
                        SCHOOL,
                        "REFUND_HOURS",
                        "500",
                        true,
                        null,
                        List.of(new ApprovalPolicyStage(null, APPROVER, "HOURS", "2", List.of())),
                        "5",
                        "1000",
                        "8")));
    assertThat(
            asActor(MANAGER, () -> approvalQueries.policies(SCHOOL)).stream()
                .filter(p -> p.action().equals("REFUND_HOURS"))
                .findFirst()
                .orElse(null))
        .isEqualTo(current);
    var reviewer = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_CONFIG_REVIEW");
    Supplier<Boolean> approve =
        () -> {
          approvalCommands.reviewPolicy(
              change.pendingChangeId(), new PolicyRevision.Decision(true, "核对完成"));
          return true;
        };
    assertThatThrownBy(() -> RefundFixture.as(author, approve))
        .hasMessage("APPROVAL_SELF_DECISION");
    RefundFixture.as(reviewer, approve);
    assertThat(
            asActor(MANAGER, () -> approvalQueries.policies(SCHOOL)).stream()
                .filter(p -> p.action().equals("REFUND_HOURS"))
                .findFirst()
                .orElse(null))
        .isEqualTo(current);
    assertThatThrownBy(
            () ->
                RefundFixture.as(
                    reviewer,
                    () -> {
                      approvalCommands.publishRevision(change.pendingChangeId());
                      return true;
                    }))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    update(
        "delete from identity.account_permission where account_id=? and school_id=? and action='APPROVAL_CONFIG_REVIEW'",
        reviewer,
        SCHOOL);
    assertThatThrownBy(() -> publishReviewed(change.pendingChangeId()))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'APPROVAL_CONFIG_REVIEW','ALLOW')",
        TENANT,
        reviewer,
        SCHOOL);
    publishReviewed(change.pendingChangeId());
    assertThatThrownBy(() -> publishReviewed(change.pendingChangeId()))
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(() -> RefundFixture.as(reviewer, approve)).hasMessage("VERSION_CONFLICT");
    var enrollment = paidEnrollment(freshStudent());
    assertThatThrownBy(() -> refund(enrollment, "2", null)).hasMessage("APPROVAL_REQUIRED");
    refund(enrollment, "1", null);
    assertThatThrownBy(() -> refund(enrollment, "1", null)).hasMessage("APPROVAL_REQUIRED");
    policy("REFUND_HOURS", "0");
  }

  @Test
  void roleFloorAndCumulativeManualDiscountAreInclusive() throws Exception {
    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "discount-role",
        "优惠岗");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,'ENROLLMENT_DISCOUNT','ALLOW')",
        TENANT,
        role);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        OPS,
        role,
        SCHOOL);
    var terms = new DiscountTerms("BOTH", false, List.of(new DiscountTerms.RoleFloor(role, "90")));
    asActor(
        MANAGER,
        () ->
            publish(
                new UpsertPolicy(
                    SCHOOL,
                    "ENROLLMENT_DISCOUNT",
                    "150",
                    true,
                    null,
                    null,
                    null,
                    null,
                    null,
                    terms)));
    var draft =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), freshStudent(), PRICE, "2026-02-10")));
    var e =
        asActor(OPS, () -> enrollments.approve(draft.id(), new EnrollmentVersion(draft.version())));
    java.util.function.Function<String, EnrollmentView> apply =
        amount ->
            asActor(
                OPS,
                () ->
                    enrollments.applyDiscount(
                        e.id(), new ApplyDiscount(UUID.randomUUID(), amount, "岗位优惠")));
    apply.apply("60");
    assertThat(apply.apply("40").netAmount()).isEqualTo("900.00");
    assertThatThrownBy(() -> apply.apply("0.01")).hasMessage("APPROVAL_REQUIRED");
    asActor(
        MANAGER,
        () ->
            publish(
                new UpsertPolicy(
                    SCHOOL,
                    "ENROLLMENT_DISCOUNT",
                    "110",
                    true,
                    null,
                    null,
                    null,
                    null,
                    null,
                    new DiscountTerms(
                        "BOTH", false, List.of(new DiscountTerms.RoleFloor(role, "80"))))));
    assertThat(apply.apply("10").netAmount()).isEqualTo("890.00");
    assertThatThrownBy(() -> apply.apply("0.01")).hasMessage("APPROVAL_REQUIRED");
  }
}
