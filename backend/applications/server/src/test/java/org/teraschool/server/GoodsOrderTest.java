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

/** 报名商品明细（C06-01）：按项目收款与退款不并入报名净应收，消费沿用 V215 双人审核口径。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GoodsOrderTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      REVIEWER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;
  @Autowired GoodsOrders goodsOrders;
  @Autowired GoodsOrderQueries goodsQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "商品报名机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','商品报名学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'商品课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'商品报名产品',1)",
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
    for (var account : List.of(OPS, REVIEWER))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "goods-order-" + account,
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "REFUND_APPLY",
          "EXTRA_CONSUMPTION_MAINTAIN",
          "SERVICE_FEE_REVIEW"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'SERVICE_FEE_REVIEW','ALLOW')",
        TENANT,
        REVIEWER,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'ENROLLMENT_READ','ALLOW')",
        TENANT,
        REVIEWER,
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

  EnrollmentView activeEnrollment() {
    var student = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          student,
          TENANT,
          "G" + student.toString().replace("-", "").substring(0, 7),
          "商品学员",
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

  UUID goods(String code, String name, String kind, String unitPrice, boolean refundable) {
    var id = UUID.randomUUID();
    try {
      update(
          "insert into product.goods(id,tenant_id,school_id,code,name,kind,unit_price,refundable,refund_note)"
              + " values (?,?,?,?,?,?,?,?,'未拆封可退')",
          id,
          TENANT,
          SCHOOL,
          code,
          name,
          kind,
          new java.math.BigDecimal(unitPrice),
          refundable);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  GoodsOrders.GoodsItemView addItem(UUID enrollmentId, UUID goodsId, int quantity) {
    return asActor(
        OPS,
        () ->
            goodsOrders.addItem(
                enrollmentId,
                new GoodsOrders.AddGoodsItem(UUID.randomUUID(), goodsId, quantity, "加购")));
  }

  @Test
  void goodsPaymentAndRefundStayInsideTheirOwnItem() {
    var enrollment = activeEnrollment();
    var book = goods("G_BOOK", "英语教材", "MATERIAL", "120.00", true);
    var item = addItem(enrollment.id(), book, 2);
    assertThat(item.amount()).isEqualTo("240.00");
    assertThat(item.paidAmount()).isEqualTo("0.00");
    var paid =
        asActor(
            OPS,
            () ->
                goodsOrders.recordPayment(
                    enrollment.id(),
                    new GoodsOrders.RecordGoodsPayment(
                        UUID.randomUUID(), item.id(), "100", "2026-02-11", "首付")));
    assertThat(paid.paidAmount()).isEqualTo("100.00");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        goodsOrders.recordPayment(
                            enrollment.id(),
                            new GoodsOrders.RecordGoodsPayment(
                                UUID.randomUUID(), item.id(), "200", null, null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("GOODS_PAYMENT_EXCEEDS_AMOUNT");
    var refunded =
        asActor(
            OPS,
            () ->
                goodsOrders.refundItem(
                    enrollment.id(),
                    new GoodsOrders.RefundGoodsItem(
                        UUID.randomUUID(), item.id(), "50", "退一本", "2026-02-12")));
    assertThat(refunded.refundedAmount()).isEqualTo("50.00");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        goodsOrders.refundItem(
                            enrollment.id(),
                            new GoodsOrders.RefundGoodsItem(
                                UUID.randomUUID(), item.id(), "100", "超额退款", null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("GOODS_REFUND_EXCEEDS_PAID");
    // 商品收款不进入报名净应收：报名仍只有原始报名费一条应收。
    assertThat(asActor(OPS, () -> enrollmentQueries.detail(enrollment.id())).netAmount())
        .isEqualTo("1000.00");
  }

  @Test
  void goodsConsumptionNeedsIndependentReviewAndStaysWithinBalance() {
    var enrollment = activeEnrollment();
    var material = goods("G_SUPPLY", "练习册", "MATERIAL", "60.00", true);
    var item = addItem(enrollment.id(), material, 2);
    asActor(
        OPS,
        () ->
            goodsOrders.recordPayment(
                enrollment.id(),
                new GoodsOrders.RecordGoodsPayment(
                    UUID.randomUUID(), item.id(), "120", null, "全额")));
    var consumption =
        asActor(
            OPS,
            () ->
                goodsOrders.registerConsumption(
                    enrollment.id(),
                    new GoodsOrders.GoodsConsumptionRegister(
                        UUID.randomUUID(), item.id(), "120", "2026-03-01", "已领用")));
    assertThat(consumption.status()).isEqualTo("PENDING");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        goodsOrders.reviewConsumption(
                            consumption.id(),
                            new GoodsOrders.GoodsConsumptionReview(
                                "APPROVE", "自审", consumption.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("登记人不能审核自己提交的消费");
    var approved =
        asActor(
            REVIEWER,
            () ->
                goodsOrders.reviewConsumption(
                    consumption.id(),
                    new GoodsOrders.GoodsConsumptionReview(
                        "APPROVE", "核对无误", consumption.version())));
    assertThat(approved.status()).isEqualTo("APPROVED");
    assertThat(asActor(OPS, () -> goodsQueries.items(enrollment.id())).get(0).consumedAmount())
        .isEqualTo("120.00");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        goodsOrders.registerConsumption(
                            enrollment.id(),
                            new GoodsOrders.GoodsConsumptionRegister(
                                UUID.randomUUID(), item.id(), "10", null, "再领"))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("GOODS_CONSUMPTION_EXCEEDS_REMAINING");
  }

  @Test
  void nonRefundableGoodsCannotBeRefunded() {
    var enrollment = activeEnrollment();
    var service = goods("G_SERVICE", "定制讲义", "SERVICE", "80.00", false);
    var item = addItem(enrollment.id(), service, 1);
    asActor(
        OPS,
        () ->
            goodsOrders.recordPayment(
                enrollment.id(),
                new GoodsOrders.RecordGoodsPayment(
                    UUID.randomUUID(), item.id(), "80", null, null)));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        goodsOrders.refundItem(
                            enrollment.id(),
                            new GoodsOrders.RefundGoodsItem(
                                UUID.randomUUID(), item.id(), "80", "定制不退", null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("GOODS_NOT_REFUNDABLE");
  }
}
