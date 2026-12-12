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
import org.teraschool.enrollment.api.*;
import org.teraschool.product.api.*;
import org.teraschool.teaching.api.*;

/** 团体培训付款：登记即按人数或课时分摊到成员报名，合计必须等于付款金额（尾差落最后一名成员）； 成员变动只做影响预览不自动改账，重算才整体替换分摊，重复请求号幂等。 */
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
                    payment.id(), new ReallocateGroupPayment(UUID.randomUUID(), "HEADCOUNT")));
    assertThat(reallocated.memberCount()).isEqualTo(2);
    assertThat(reallocated.allocations()).hasSize(2);
    assertThat(total(reallocated.allocations())).isEqualByComparingTo("900.00");
    assertThat(reallocated.unallocatedAmount()).isEqualTo("0.00");
  }
}
