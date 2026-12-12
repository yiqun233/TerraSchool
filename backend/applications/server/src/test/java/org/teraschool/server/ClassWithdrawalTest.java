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
import org.teraschool.approval.api.*;
import org.teraschool.enrollment.api.*;
import org.teraschool.enrollment.api.ClassWithdrawals.*;
import org.teraschool.funds.api.*;
import org.teraschool.teaching.api.*;

/** D12-02 退班：申请、建议退费口径、审批门槛、执行结束在班关系、幂等与权限。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClassWithdrawalTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      READER = UUID.randomUUID();

  @Autowired EnrollmentCommands enrollments;
  @Autowired ClassWithdrawals withdrawals;
  @Autowired TeachingCommands teaching;
  @Autowired FundsCommands funds;
  @Autowired ApprovalCommands approvals;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "退班机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "退班学校");
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    for (var action : new String[] {"ENROLLMENT_WITHDRAWAL", "ENROLLMENT_DEFER"})
      update(
          "insert into approval.policy(tenant_id,school_id,action,free_below,active)"
              + " values (?,?,?,999999999999.99,true)",
          TENANT,
          SCHOOL,
          action);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'退班课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'退班产品',1)",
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
                OPS, "withdraw-ops-" + UUID.randomUUID().toString().substring(0, 8),
                APPROVER, "withdraw-approver-" + UUID.randomUUID().toString().substring(0, 8),
                READER, "withdraw-reader-" + UUID.randomUUID().toString().substring(0, 8))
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
          "ENROLLMENT_WITHDRAW",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE"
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
        "W" + id.toString().replace("-", "").substring(0, 8),
        "退班学员" + id.toString().substring(0, 4),
        "MALE",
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

  UUID classWithMember(UUID enrollmentId) {
    var view =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "退班班" + UUID.randomUUID())));
    activateTestClass(view.id());
    asActor(OPS, () -> teaching.addMember(view.id(), new AddClassMember(enrollmentId)));
    return view.id();
  }

  void pay(UUID student, UUID enrollmentId, String amount) {
    var receipt =
        asActor(
            OPS,
            () ->
                funds.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(), SCHOOL, student, amount, "CASH", "2026-02-10")));
    asActor(
        OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollmentId, amount)));
  }

  WithdrawalView requestWithdrawal(UUID enrollmentId, UUID classId) {
    return asActor(
        OPS,
        () ->
            withdrawals.request(
                enrollmentId,
                new RequestWithdrawal(
                    UUID.randomUUID(), classId, "家长申请退班", "2026-03-01", null)));
  }

  @Test
  void requestAndExecuteWithoutFunds() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var classId = classWithMember(enrollment.id());
    var requestId = UUID.randomUUID();
    var command =
        new RequestWithdrawal(requestId, classId, "家长申请退班", "2026-03-01", null);

    var withdrawal = asActor(OPS, () -> withdrawals.request(enrollment.id(), command));
    assertThat(withdrawal.status()).isEqualTo("PENDING");
    assertThat(withdrawal.classId()).isEqualTo(classId);
    assertThat(withdrawal.effectiveOn()).isEqualTo("2026-03-01");
    assertThat(withdrawal.remainingHours()).isEqualTo("10.00");
    assertThat(withdrawal.suggestedRefund()).isEqualTo("1000.00");
    assertThat(withdrawal.className()).startsWith("退班班");
    assertThat(withdrawal.requestedBy()).isEqualTo(OPS);

    assertThat(asActor(OPS, () -> withdrawals.request(enrollment.id(), command)).id())
        .isEqualTo(withdrawal.id());
    assertThatThrownBy(() -> requestWithdrawal(enrollment.id(), classId))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("WITHDRAWAL_ALREADY_OPEN");

    var executed =
        asActor(
            OPS,
            () ->
                withdrawals.execute(
                    withdrawal.id(), new ExecuteWithdrawal(UUID.randomUUID())));
    assertThat(executed.status()).isEqualTo("EXECUTED");
    assertThat(executed.executedBy()).isEqualTo(OPS);
    assertThat(executed.executedAt()).isNotNull();
    assertThat(membershipActive(enrollment.id(), classId)).isFalse();
    assertThat(leftKind(enrollment.id(), classId)).isEqualTo("WITHDRAWN");
    assertThat(asActor(OPS, () -> withdrawals.withdrawals(enrollment.id()))).hasSize(1);
  }

  @Test
  void executeIsIdempotent() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var classId = classWithMember(enrollment.id());
    var withdrawal = requestWithdrawal(enrollment.id(), classId);
    var command = new ExecuteWithdrawal(UUID.randomUUID());
    var executed = asActor(OPS, () -> withdrawals.execute(withdrawal.id(), command));

    var replay = asActor(OPS, () -> withdrawals.execute(withdrawal.id(), command));
    assertThat(replay.id()).isEqualTo(executed.id());
    assertThat(replay.status()).isEqualTo("EXECUTED");
  }

  @Test
  void paidEnrollmentRequiresApprovalBeforeExecute() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var classId = classWithMember(enrollment.id());
    pay(student, enrollment.id(), "1000");
    var withdrawal = requestWithdrawal(enrollment.id(), classId);
    assertThat(withdrawal.status()).isEqualTo("PENDING");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        withdrawals.execute(
                            withdrawal.id(), new ExecuteWithdrawal(UUID.randomUUID()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_WITHDRAWAL_APPROVAL_REQUIRED");
  }

  @Test
  void approvedWithdrawalExecutes() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var classId = classWithMember(enrollment.id());
    pay(student, enrollment.id(), "1000");
    var approval =
        asActor(
            OPS,
            () ->
                approvals.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(),
                        enrollment.id(),
                        "ENROLLMENT_WITHDRAWAL",
                        "0.00",
                        "退班审批")));
    assertThat(approval.status()).isEqualTo("PENDING");
    var decided =
        asActor(
            APPROVER,
            () -> approvals.decide(approval.id(), new DecideApproval(approval.version(), "APPROVED", "同意退班")));
    assertThat(decided.status()).isEqualTo("APPROVED");

    var withdrawal =
        asActor(
            OPS,
            () ->
                withdrawals.request(
                    enrollment.id(),
                    new RequestWithdrawal(
                        UUID.randomUUID(), classId, "已批退班", "2026-03-01", approval.id())));
    assertThat(withdrawal.status()).isEqualTo("APPROVED");
    assertThat(withdrawal.approvalId()).isEqualTo(approval.id());
    var executed =
        asActor(
            OPS,
            () ->
                withdrawals.execute(
                    withdrawal.id(), new ExecuteWithdrawal(UUID.randomUUID())));
    assertThat(executed.status()).isEqualTo("EXECUTED");
    // 审批单只能被消耗一次。
    assertThat(approvalUsedAt(approval.id())).isNotNull();
  }

  @Test
  void suggestedRefundFollowsNetUnitPriceAfterCancelledHours() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var classId = classWithMember(enrollment.id());
    update(
        "insert into enrollment.hours_cancellation(tenant_id,enrollment_id,hours,amount,reason)"
            + " values (?,?,2.00,200.00,'部分退课')",
        TENANT,
        enrollment.id());
    var withdrawal = requestWithdrawal(enrollment.id(), classId);
    assertThat(withdrawal.remainingHours()).isEqualTo("8.00");
    assertThat(withdrawal.suggestedRefund()).isEqualTo("800.00");
  }

  @Test
  void rejectsMissingClassAndInactiveMembership() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    assertThatThrownBy(() -> requestWithdrawal(enrollment.id(), UUID.randomUUID()))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("CLASS_NOT_FOUND");
    var view =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "未进班" + UUID.randomUUID())));
    activateTestClass(view.id());
    assertThatThrownBy(() -> requestWithdrawal(enrollment.id(), view.id()))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("CLASS_MEMBERSHIP_NOT_ACTIVE");
    // 待审核报名不能退班。
    var otherStudent = freshStudent();
    var pending =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(), otherStudent, PRICE, "2026-02-10")));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        withdrawals.request(
                            pending.id(),
                            new RequestWithdrawal(
                                UUID.randomUUID(), view.id(), "未审核退班", "2026-03-01", null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_NOT_ACTIVE");
  }

  @Test
  void requiresWithdrawPermission() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var classId = classWithMember(enrollment.id());
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        withdrawals.request(
                            enrollment.id(),
                            new RequestWithdrawal(
                                UUID.randomUUID(), classId, "越权退班", "2026-03-01", null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  boolean membershipActive(UUID enrollmentId, UUID classId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select active from teaching.enrollment_class where enrollment_id=? and class_id=?")) {
      s.setObject(1, enrollmentId);
      s.setObject(2, classId);
      var r = s.executeQuery();
      assertThat(r.next()).isTrue();
      return r.getBoolean(1);
    }
  }

  String leftKind(UUID enrollmentId, UUID classId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select left_kind from teaching.enrollment_class where enrollment_id=? and class_id=?")) {
      s.setObject(1, enrollmentId);
      s.setObject(2, classId);
      var r = s.executeQuery();
      return r.next() ? r.getString(1) : null;
    }
  }

  Object approvalUsedAt(UUID approvalId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select used_at from approval.request where id=?")) {
      s.setObject(1, approvalId);
      var r = s.executeQuery();
      return r.next() ? r.getObject(1) : null;
    }
  }
}
