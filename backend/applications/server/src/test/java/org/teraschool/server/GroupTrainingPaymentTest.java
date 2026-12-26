package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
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
import org.teraschool.funds.api.*;
import org.teraschool.product.api.*;
import org.teraschool.teaching.api.*;

/** 团体培训付款：登记即按人数或课时分摊到成员报名，合计必须等于付款金额（按累计金额取整）； 成员变动只做影响预览不自动改账，重算追加版本，重复请求号幂等。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GroupTrainingPaymentTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CHINESE = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      OPS = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired ProductCommands catalog;
  @Autowired EnrollmentCommands enrollments;
  @Autowired TeachingCommands teaching;
  @Autowired GroupTrainingQueries groupQueries;
  @Autowired GroupTrainingCommands groupCommands;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "团培分摊机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','团培分摊学校')",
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
            + " values (?,?,?,?,'团培产品',1)",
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
        "group-ops",
        encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "PRODUCT_READ", "PRODUCT_MAINTAIN", "PRICE_PUBLISH", "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN", "ENROLLMENT_APPROVE", "FUNDS_READ", "FUNDS_RECEIPT",
          "TEACHING_READ", "TEACHING_MAINTAIN"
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

  UUID groupClass(String name) throws Exception {
    return asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(UUID.randomUUID(), SCHOOL, CHINESE, name, "NORMAL", true)))
        .id();
  }

  /** 建一条已审核报名并直接进班：成员关系是本模块分摊的唯一来源。 */
  UUID member(UUID classId, String price, String hours) throws Exception {
    return member(classId, price, hours, null);
  }

  UUID member(UUID classId, String price, String hours, UUID[] priceOut) throws Exception {
    var priceVersion =
        asActor(
            OPS,
            () ->
                catalog.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        PRODUCT,
                        price,
                        hours,
                        "0.00",
                        1,
                        null,
                        "2026-01-01",
                        null)));
    asActor(
        OPS,
        () ->
            catalog.publishPriceVersion(
                priceVersion.id(), new ExpectedVersion(priceVersion.version())));
    if (priceOut != null) priceOut[0] = priceVersion.id();
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "GP" + student.toString().replace("-", "").substring(0, 6),
        "团培学员" + student.toString().substring(0, 4),
        "MALE",
        SCHOOL);
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(), student, priceVersion.id(), "2026-02-10", null)));
    var approved =
        asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
    if (classId != null)
      update(
          "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on)"
              + " values (?,?,?,'2026-02-10')",
          TENANT,
          approved.id(),
          classId);
    return approved.id();
  }

  GroupPaymentView record(UUID classId, String amount, String method) throws Exception {
    return asActor(
        OPS,
        () ->
            groupCommands.recordGroupPayment(
                classId,
                new RecordGroupPayment(
                    UUID.randomUUID(), "某某幼儿园", amount, "CASH", "2026-02-10", null, method)));
  }

  static BigDecimal total(List<GroupAllocationView> allocations) {
    var total = BigDecimal.ZERO;
    for (var allocation : allocations) total = total.add(new BigDecimal(allocation.amount()));
    return total;
  }

  @Test
  void oneStudentTwoEnrollmentsIsOnePerson() throws Exception {
    var id = groupClass("三人四单");
    var first = member(id, "4000", "20");
    var second = member(id, "4000", "20");
    member(id, "4000", "20");
    member(id, "4000", "20");
    update(
        "update enrollment.enrollment set student_id=(select student_id from enrollment.enrollment where id=?) where id=?",
        first,
        second);
    var result = record(id, "12000.00", "HEADCOUNT");
    assertThat(result.memberCount()).isEqualTo(3);
    assertThat(result.allocations())
        .extracting(GroupAllocationView::amount)
        .containsExactlyInAnyOrder("2000.00", "2000.00", "4000.00", "4000.00");
  }

  @Test
  void consumedShareSurvivesExitAndOldPreviewCannotReplay() throws Exception {
    var id = groupClass("已消保留");
    var first = member(id, "4000", "20");
    member(id, "4000", "20");
    var pay = record(id, "8000.00", "HEADCOUNT");
    var before = asActor(OPS, () -> groupQueries.groupImpact(pay.id(), "HEADCOUNT"));
    update(
        "insert into teaching.consumption(tenant_id,enrollment_id,hours,amount,settlement_mode,price_snapshot,hours_snapshot,source,opening_occurred_on) values (?,?,8,1600,1,4000,20,'OPENING',CURRENT_DATE)",
        TENANT,
        first);
    update("update teaching.enrollment_class set active=false where enrollment_id=?", first);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        groupCommands.reallocateGroupPayment(
                            pay.id(),
                            new ReallocateGroupPayment(
                                UUID.randomUUID(), "HEADCOUNT", before.previewToken()))))
        .hasMessageContaining("GROUP_PREVIEW_CHANGED");
    var impact = asActor(OPS, () -> groupQueries.groupImpact(pay.id(), "HEADCOUNT"));
    var result =
        asActor(
            OPS,
            () ->
                groupCommands.reallocateGroupPayment(
                    pay.id(),
                    new ReallocateGroupPayment(
                        UUID.randomUUID(), "HEADCOUNT", impact.previewToken())));
    assertThat(result.allocations())
        .extracting(GroupAllocationView::amount)
        .containsExactlyInAnyOrder("1600.00", "6400.00");
    assertThat(result.allocatedAmount()).isEqualTo("8000.00");
  }

  @Test
  void headcountSplitKeepsRemainderOnLastMember() throws Exception {
    var classId = groupClass("人数分摊班");
    member(classId, "1000.00", "100.00");
    member(classId, "1000.00", "100.00");
    member(classId, "1000.00", "100.00");
    var payment = record(classId, "1000.00", "HEADCOUNT");
    assertThat(payment.amount()).isEqualTo("1000.00");
    assertThat(payment.allocatedAmount()).isEqualTo("1000.00");
    assertThat(payment.unallocatedAmount()).isEqualTo("0.00");
    assertThat(payment.memberCount()).isEqualTo(3);
    assertThat(payment.allocations()).hasSize(3);
    var amounts = payment.allocations().stream().map(GroupAllocationView::amount).sorted().toList();
    assertThat(amounts).containsExactly("333.33", "333.33", "333.34");
    assertThat(total(payment.allocations())).isEqualByComparingTo("1000.00");
    assertThat(payment.allocations().get(0).method()).isEqualTo("HEADCOUNT");
    assertThat(payment.allocations().get(0).studentName()).isNotBlank();
  }

  @Test
  void hoursSplitUsesRemainingHours() throws Exception {
    var classId = groupClass("课时分摊班");
    member(classId, "1000.00", "100.00");
    member(classId, "3000.00", "300.00");
    var payment = record(classId, "400.00", "HOURS");
    var amounts = payment.allocations().stream().map(GroupAllocationView::amount).sorted().toList();
    assertThat(amounts).containsExactly("100.00", "300.00");
    assertThat(total(payment.allocations())).isEqualByComparingTo("400.00");
  }

  @Test
  void repeatedRequestReturnsSamePayment() throws Exception {
    var classId = groupClass("幂等团培班");
    member(classId, "1000.00", "100.00");
    var requestId = UUID.randomUUID();
    var command =
        new RecordGroupPayment(
            requestId, "某某幼儿园", "800.00", "CASH", "2026-02-10", null, "HEADCOUNT");
    var first = asActor(OPS, () -> groupCommands.recordGroupPayment(classId, command));
    var replay = asActor(OPS, () -> groupCommands.recordGroupPayment(classId, command));
    assertThat(replay.id()).isEqualTo(first.id());
    assertThat(asActor(OPS, () -> groupQueries.groupPayments(classId))).hasSize(1);
    assertThat(asActor(OPS, () -> groupQueries.groupPayments(classId)).get(0).allocatedAmount())
        .isEqualTo("800.00");
  }

  @Test
  void nonGroupTrainingClassIsRejected() throws Exception {
    var classId =
        asActor(
                OPS,
                () ->
                    teaching.createClass(
                        new CreateClass(
                            UUID.randomUUID(), SCHOOL, CHINESE, "普通班" + UUID.randomUUID())))
            .id();
    activateTestClass(classId);
    assertThatThrownBy(() -> record(classId, "500.00", "HEADCOUNT"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("GROUP_TRAINING_REQUIRED");
  }

  @Test
  void impactShowsNewcomerWithoutChangingBooks() throws Exception {
    var classId = groupClass("成员变动班");
    member(classId, "1000.00", "100.00");
    member(classId, "1000.00", "100.00");
    var payment = record(classId, "600.00", "HEADCOUNT");
    assertThat(payment.allocations()).hasSize(2);
    member(classId, "1000.00", "100.00");
    var impact = asActor(OPS, () -> groupQueries.groupImpact(payment.id(), "HEADCOUNT"));
    assertThat(impact.members()).hasSize(3);
    assertThat(impact.members()).filteredOn(GroupImpactPreview.MemberImpact::newcomer).hasSize(1);
    assertThat(
            impact.members().stream()
                .filter(m -> m.newcomer())
                .findFirst()
                .orElseThrow()
                .currentAmount())
        .isEqualTo("0.00");
    var next =
        impact.members().stream()
            .map(GroupImpactPreview.MemberImpact::nextAmount)
            .map(BigDecimal::new)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    assertThat(next).isEqualByComparingTo("600.00");
    // 预览不改账：账面仍是两人分摊。
    assertThat(asActor(OPS, () -> groupQueries.groupAllocations(payment.id()))).hasSize(2);
  }

  @Test
  void reallocateAfterMemberLeftReplacesAllocations() throws Exception {
    var classId = groupClass("成员退出班");
    var first = member(classId, "1000.00", "100.00");
    member(classId, "1000.00", "100.00");
    member(classId, "1000.00", "100.00");
    var payment = record(classId, "900.00", "HEADCOUNT");
    assertThat(payment.allocations()).hasSize(3);
    update(
        "update teaching.enrollment_class set active=false where tenant_id=? and class_id=? and enrollment_id=?",
        TENANT,
        classId,
        first);
    var impact = asActor(OPS, () -> groupQueries.groupImpact(payment.id(), "HEADCOUNT"));
    assertThat(impact.members()).filteredOn(GroupImpactPreview.MemberImpact::left).hasSize(1);
    var reallocated =
        asActor(
            OPS,
            () ->
                groupCommands.reallocateGroupPayment(
                    payment.id(),
                    new ReallocateGroupPayment(
                        UUID.randomUUID(), "HEADCOUNT", impact.previewToken())));
    assertThat(reallocated.memberCount()).isEqualTo(2);
    assertThat(reallocated.allocations()).hasSize(2);
    assertThat(total(reallocated.allocations())).isEqualByComparingTo("900.00");
    assertThat(reallocated.unallocatedAmount()).isEqualTo("0.00");
  }

  @Test
  void mixedSourcesAndReplacementPreserveHistory() throws Exception {
    var room = groupClass("共同承担班");
    update("update teaching.class set status='ACTIVE' where id=?", room);
    var first = member(room, "4000.00", "20.00");
    var a = record(room, "3200.00", "CONTRACT");
    var b = record(room, "800.00", "AGREED");
    update(
        "insert into teaching.consumption(tenant_id,enrollment_id,hours,amount,settlement_mode,price_snapshot,hours_snapshot,source,opening_occurred_on) values (?,?,8,1600,1,4000,20,'OPENING',CURRENT_DATE)",
        TENANT,
        first);
    var preview = asActor(OPS, () -> groupQueries.groupReturnPreview(room, first, "2000.00"));
    assertThat(preview)
        .extracting(GroupTrainingQueries.GroupReturnSource::proposed)
        .containsExactlyInAnyOrder("1600.00", "400.00");
    assertThatThrownBy(
            () -> asActor(OPS, () -> groupQueries.groupReturnPreview(room, first, "2400.01")))
        .hasMessageContaining("GROUP_RETURN_OVER_LIMIT");
    var price = new UUID[1];
    var target = member(null, "2400.00", "12.00", price);
    var approval = UUID.randomUUID();
    var finance = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        finance,
        TENANT,
        "group-review",
        "{noop}unused");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'RECEIPT_REVIEW','ALLOW')",
        TENANT,
        finance,
        SCHOOL);
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below,active) values (?,?,'ENROLLMENT_TRANSFER',0,true)",
        TENANT,
        SCHOOL);
    update(
        "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,decided_by,decided_at) values (?,?,?,'ENROLLMENT_TRANSFER',?,0,'团培换人','APPROVED',?,?,CURRENT_TIMESTAMP)",
        approval,
        TENANT,
        SCHOOL,
        first,
        OPS,
        finance);
    var c = new TransferClassMember(UUID.randomUUID(), room, room, price[0], approval, "合同换人");
    var plan =
        new TransferPlan(
            c, target, null, java.time.LocalDate.now(), "REPLACE", null, false, "核对团培合同 123");
    var staged = asActor(OPS, () -> teaching.planTransfer(first, plan));
    assertThat(staged.credit()).isEqualByComparingTo("2400");
    assertThat(staged.outHours()).isEqualByComparingTo("12");
    asActor(
        finance,
        () ->
            teaching.decideTransfer(
                staged.id(), new TransferPlan.TransferDecision("APPROVE", null)));
    asActor(
        OPS,
        () ->
            teaching.decideTransfer(
                staged.id(), new TransferPlan.TransferDecision("EXECUTE", null)));
    assertThat(asActor(OPS, () -> groupQueries.groupAllocations(a.id())))
        .extracting(GroupAllocationView::amount)
        .containsExactlyInAnyOrder("1280.00", "1920.00");
    assertThat(asActor(OPS, () -> groupQueries.groupAllocations(b.id())))
        .extracting(GroupAllocationView::amount)
        .containsExactlyInAnyOrder("320.00", "480.00");
    assertThat(asActor(OPS, () -> groupQueries.groupPayments(room))).hasSize(2);
  }

  @Autowired ApprovalCommands approvals;
  @Autowired ApprovalWorkbenchQueries desk;
  @Autowired FundsQueries fundQueries;
  @Autowired FundsCommands funds;

  @Test
  void groupReturnHoldsAndSettlesEachOriginalSource() throws Exception {
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below,active) values (?,?,'CASH_REFUND',0,true) on conflict do nothing",
        TENANT,
        SCHOOL);
    var room = groupClass("团培退款双控");
    var member = member(room, "4000", "20");
    var a = record(room, "3200", "HEADCOUNT");
    var b = record(room, "800", "HEADCOUNT");
    var reviewer = RefundFixture.user(TENANT, SCHOOL, "RECEIPT_REVIEW");
    for (var payment : List.of(a, b))
      asActor(
          reviewer,
          () -> {
            groupCommands.confirmReturnLimit(
                payment.id(),
                new GroupTrainingCommands.GroupReturnLimit(
                    member, payment == a ? "1600" : "400", "合同解除单 A01"));
            return true;
          });
    var applicant = RefundFixture.user(TENANT, SCHOOL, "REFUND_APPLY");
    var approver = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    var executor = RefundFixture.user(TENANT, SCHOOL, "REFUND_EXECUTE");
    var payer = RefundFixture.user(TENANT, SCHOOL, "REFUND_PAY");
    Supplier<CreateApprovalRequest> cmd =
        () ->
            new CreateApprovalRequest(
                UUID.randomUUID(),
                member,
                "CASH_REFUND",
                "2000",
                "解除合同",
                null,
                null,
                null,
                null,
                null,
                List.of(
                    new CreateApprovalRequest.RefundSource(null, "1600", a.id()),
                    new CreateApprovalRequest.RefundSource(null, "400", b.id())),
                "原付款方");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'REFUND_RECONCILE','ALLOW')",
        TENANT,
        payer,
        SCHOOL);
    var bad =
        new CreateApprovalRequest(
            UUID.randomUUID(),
            member,
            "CASH_REFUND",
            "2001",
            "测试逐来源回滚",
            null,
            null,
            null,
            null,
            null,
            List.of(
                new CreateApprovalRequest.RefundSource(null, "1600", a.id()),
                new CreateApprovalRequest.RefundSource(null, "401", b.id())),
            "原付款方");
    assertThatThrownBy(() -> asActor(applicant, () -> approvals.request(bad)))
        .hasMessageContaining("GROUP_RETURN_OVER_LIMIT");
    var rejected = asActor(applicant, () -> approvals.request(cmd.get()));
    asActor(
        approver,
        () ->
            approvals.decide(
                rejected.id(), new DecideApproval(rejected.version(), "REJECTED", "退回")));
    var withdraw = asActor(applicant, () -> approvals.request(cmd.get()));
    assertThatThrownBy(() -> asActor(applicant, () -> approvals.request(cmd.get())))
        .hasMessageContaining("GROUP_RETURN_OVER_LIMIT");
    asActor(applicant, () -> approvals.withdraw(withdraw.id(), withdraw.version()));
    var req = asActor(applicant, () -> approvals.request(cmd.get()));
    asActor(
        approver,
        () -> approvals.decide(req.id(), new DecideApproval(req.version(), "APPROVED", "原路退")));
    var ready =
        asActor(OPS, () -> fundQueries.cashRefunds(member)).stream()
            .filter(r -> req.id().equals(r.approvalId()))
            .toList();
    assertThat(ready).hasSize(2);
    var reader = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_AUDIT");
    Supplier<ApprovalWorkbenchRow> trace =
        () -> asActor(reader, () -> desk.timeline(req.id()).request());
    assertThat(trace.get().payments()).hasSize(2);
    for (var r : ready) {
      assertThat(r.groupPaymentId()).isIn(a.id(), b.id());
      var paying =
          asActor(
              executor,
              () ->
                  funds.confirmCashRefundPaid(
                      r.id(), new ConfirmCashRefund(r.version(), "付款-" + r.id(), "EXECUTE")));
      var unknown =
          asActor(
              payer,
              () ->
                  funds.confirmCashRefundPaid(
                      r.id(), new ConfirmCashRefund(paying.version(), "回执待核", "UNKNOWN")));
      assertThat(trace.get().paymentStatus()).isEqualTo("UNKNOWN");
      assertThatThrownBy(
              () ->
                  asActor(
                      executor,
                      () ->
                          funds.confirmCashRefundPaid(
                              r.id(), new ConfirmCashRefund(unknown.version(), "重复执行", "EXECUTE"))))
          .hasMessageContaining("REFUND_RESULT_UNKNOWN");
      var held = asActor(OPS, () -> groupQueries.groupReturnPreview(room, member, "0"));
      assertThat(held)
          .filteredOn(x -> x.paymentId().equals(r.groupPaymentId()))
          .extracting(GroupTrainingQueries.GroupReturnSource::frozen)
          .containsExactly(r.amount());
      var paid =
          asActor(
              payer,
              () ->
                  funds.confirmCashRefundPaid(
                      r.id(),
                      new ConfirmCashRefund(
                          unknown.version(),
                          "回执-" + r.id(),
                          "VERIFIED_PAID",
                          java.time.OffsetDateTime.now())));
      assertThat(paid.status()).isEqualTo("PAID");
    }
    assertThat(trace.get().paymentStatus()).isEqualTo("PAID");
    var summary = asActor(OPS, () -> groupQueries.groupReturnPreview(room, member, "0"));
    assertThat(summary)
        .extracting(GroupTrainingQueries.GroupReturnSource::paid)
        .containsExactlyInAnyOrder("1600.00", "400.00");
    assertThat(summary)
        .allMatch(
            x ->
                new BigDecimal(x.frozen()).signum() == 0
                    && new BigDecimal(x.available()).signum() == 0);
    assertThatThrownBy(
            () -> asActor(OPS, () -> groupQueries.groupReturnPreview(room, member, "0.01")))
        .hasMessageContaining("GROUP_RETURN_OVER_LIMIT");
  }
}
