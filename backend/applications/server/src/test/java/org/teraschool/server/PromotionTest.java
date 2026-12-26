package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.ApplyDiscount;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.EnrollmentQueries;
import org.teraschool.enrollment.api.EnrollmentVersion;
import org.teraschool.enrollment.api.EnrollmentView;
import org.teraschool.enrollment.api.PromotionCommands;
import org.teraschool.enrollment.api.PromotionConflict;
import org.teraschool.enrollment.api.PromotionQueries;

/**
 * 优惠活动与优惠券：百分比/固定额计算、门槛与有效期、总量与券状态、叠加人工减免的上限、幂等与权限。
 *
 * <p>优惠一律落到既有的一次性减免事实上，因此用例同时核对 {@code enrollment.discount}、应收调整行、 核销记录与审计四份证据；券的一次性由状态机与唯一核销索引保证。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PromotionTest {
  static UUID reviewer;
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      FEE_PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      FEE_PRICE = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID();
  static final String ADMIN_PASSWORD = UUID.randomUUID().toString(),
      READER_PASSWORD = UUID.randomUUID().toString(),
      NOBODY_PASSWORD = UUID.randomUUID().toString();
  static final String SUFFIX = TENANT.toString().substring(0, 8),
      ADMIN_LOGIN = "promotion-admin-" + SUFFIX,
      READER_LOGIN = "promotion-reader-" + SUFFIX,
      NOBODY_LOGIN = "promotion-nobody-" + SUFFIX,
      OUTSIDER_LOGIN = "promotion-outsider-" + SUFFIX;
  static final LocalDate TODAY = LocalDate.now();

  @LocalServerPort int port;
  @Autowired PromotionQueries promotionQueries;
  @Autowired PromotionCommands promotions;
  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'优惠机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','优惠学校')",
          school,
          TENANT,
          school);
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into approval.promotion_rule(tenant_id,school_id,min_discount_amount) values (?,?,99999999)",
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'优惠课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'优惠产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'含服务费产品',1)",
        FEE_PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',2000.00,4.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',2000.00,4.00,300.00,1,'2026-01-01')",
        FEE_PRICE,
        TENANT,
        FEE_PRODUCT);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                ADMIN,
                ADMIN_LOGIN,
                READER,
                READER_LOGIN,
                NOBODY,
                NOBODY_LOGIN,
                OUTSIDER,
                OUTSIDER_LOGIN)
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(password(entry.getKey())));
    for (var action :
        new String[] {
          "PROMOTION_READ",
          "PROMOTION_MAINTAIN",
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "ENROLLMENT_DISCOUNT"
        }) grant(ADMIN, SCHOOL, action);
    reviewer = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_CONFIG_REVIEW");
    grant(reviewer, SCHOOL, "PROMOTION_MAINTAIN");
    grant(reviewer, SCHOOL, "PROMOTION_READ");
    grant(READER, SCHOOL, "PROMOTION_READ");
    grant(READER, SCHOOL, "ENROLLMENT_READ");
    grant(OUTSIDER, OTHER_SCHOOL, "PROMOTION_READ");
    employee(ADMIN, SCHOOL, "优惠管理员");
    employee(OUTSIDER, OTHER_SCHOOL, "外校管理员");
  }

  @Test
  void percentageDiscountComputesFromReceivableAndWritesDiscountAuditAndCharge() throws Exception {
    var enrollment = approvedEnrollment(PRICE);
    var campaign = activePromotion("百分比活动", "PERCENTAGE", "10", null, "ALL", "0", 100);

    var result =
        asActor(
            ADMIN,
            () ->
                promotions.redeem(
                    enrollment.id(),
                    new PromotionCommands.ApplyPromotion(
                        UUID.randomUUID(), campaign.id(), null, "开学季优惠", null)));

    assertThat(result.discountAmount()).isEqualTo("200.00");
    assertThat(result.netAmount()).isEqualTo("1800.00");
    assertThat(result.ruleSnapshot()).contains("10%").contains("基数:2000.00");
    assertThat(result.version()).isEqualTo(enrollment.version() + 1);
    assertThat(asActor(ADMIN, () -> enrollmentQueries.detail(enrollment.id())).netAmount())
        .isEqualTo("1800.00");
    assertThat(asActor(ADMIN, () -> promotionQueries.list(SCHOOL, null)))
        .filteredOn(view -> view.id().equals(campaign.id()))
        .singleElement()
        .satisfies(
            view -> {
              assertThat(view.usedCount()).isEqualTo(1);
              assertThat(view.couponCount()).isZero();
            });
    var redemptions = asActor(ADMIN, () -> promotionQueries.redemptions(enrollment.id()));
    assertThat(redemptions).hasSize(1);
    assertThat(redemptions.get(0).baseAmount()).isEqualTo("2000.00");
    assertThat(redemptions.get(0).discountAmount()).isEqualTo("200.00");
    assertThat(redemptions.get(0).reason()).isEqualTo("开学季优惠");
    assertThat(
            count(
                "select count(*) from enrollment.discount where enrollment_id=? and action='PROMOTION'",
                enrollment.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from enrollment.charge where enrollment_id=? and kind='ADJUSTMENT' and amount=-200.00",
                enrollment.id()))
        .isEqualTo(1);
    assertThat(auditCount("PROMOTION_REDEEMED", enrollment.id())).isEqualTo(1);
    assertThat(auditCount("PROMOTION_CREATED", campaign.id())).isEqualTo(1);

    var full = activePromotion("全额活动", "PERCENTAGE", "100", null, "ALL", "0", 10);
    var freeEnrollment = approvedEnrollment(PRICE);
    var free =
        asActor(
            ADMIN,
            () ->
                promotions.redeem(
                    freeEnrollment.id(),
                    new PromotionCommands.ApplyPromotion(
                        UUID.randomUUID(), full.id(), null, "全额减免", null)));
    assertThat(free.discountAmount()).isEqualTo("2000.00");
    assertThat(free.netAmount()).isEqualTo("0.00");
  }

  @Test
  void fixedAmountAndServiceFeeScopeUseRemainingServiceFee() throws Exception {
    var enrollment = approvedEnrollment(FEE_PRICE);
    assertThat(asActor(ADMIN, () -> enrollmentQueries.detail(enrollment.id())).netAmount())
        .isEqualTo("2300.00");
    var feeOnly = activePromotion("服务费立减", "FIXED", null, "50", "SERVICE_FEE", "0", 10);
    var result =
        asActor(
            ADMIN,
            () ->
                promotions.redeem(
                    enrollment.id(),
                    new PromotionCommands.ApplyPromotion(
                        UUID.randomUUID(), feeOnly.id(), null, "服务费优惠", null)));
    assertThat(result.discountAmount()).isEqualTo("50.00");
    assertThat(result.ruleSnapshot()).contains("基数:300.00");
    assertThat(result.netAmount()).isEqualTo("2250.00");
    assertThat(
            count(
                "select count(*) from enrollment.discount where enrollment_id=? and service_share=50 and (pricing_snapshot->>'net')::numeric=2000",
                enrollment.id()))
        .isEqualTo(1);

    var tuition = approvedEnrollment(FEE_PRICE);
    var tuitionOnly = activePromotion("学费立减", "FIXED", null, "200", "TUITION", "0", 10);
    var tuitionResult =
        asActor(
            ADMIN,
            () ->
                promotions.redeem(
                    tuition.id(),
                    new PromotionCommands.ApplyPromotion(
                        UUID.randomUUID(), tuitionOnly.id(), null, "学费优惠", null)));
    assertThat(tuitionResult.ruleSnapshot()).contains("基数:2000.00");
    assertThat(tuitionResult.discountAmount()).isEqualTo("200.00");
  }

  @Test
  void minimumReceivableThresholdIsEnforced() throws Exception {
    var enrollment = approvedEnrollment(PRICE);
    var campaign = activePromotion("满三千活动", "FIXED", null, "100", "ALL", "2500.00", 10);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            enrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), campaign.id(), null, "门槛不足", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_BELOW_MIN_RECEIVABLE"));
    assertThat(asActor(ADMIN, () -> enrollmentQueries.detail(enrollment.id())).netAmount())
        .isEqualTo("2000.00");
    assertThat(auditCount("PROMOTION_REDEEMED", enrollment.id())).isZero();
  }

  @Test
  void campaignValidityWindowIsEnforcedAndCouponsReportExpired() throws Exception {
    var notStarted =
        asActor(
            ADMIN,
            () ->
                promotions.create(
                    new PromotionCommands.PromotionCreate(
                        UUID.randomUUID(),
                        SCHOOL,
                        "未开始活动",
                        "PERCENTAGE",
                        "10",
                        null,
                        "ALL",
                        "0",
                        TODAY.plusDays(1),
                        TODAY.plusDays(30),
                        10)));
    var notStartedVersion = notStarted.version();
    var notStartedOriginalId = notStarted.id();
    notStarted =
        asActor(
            reviewer,
            () ->
                promotions.update(
                    notStartedOriginalId, statusCommand("ACTIVE", notStartedVersion)));
    var notStartedId = notStarted.id();
    var notStartedFirst = approvedEnrollment(PRICE);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            notStartedFirst.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), notStartedId, null, "还没开始", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_NOT_STARTED"));

    var expired =
        asActor(
            ADMIN,
            () ->
                promotions.create(
                    new PromotionCommands.PromotionCreate(
                        UUID.randomUUID(),
                        SCHOOL,
                        "已过期活动",
                        "FIXED",
                        null,
                        "100",
                        "ALL",
                        "0",
                        TODAY.minusDays(10),
                        TODAY.minusDays(1),
                        10)));
    var expiredId = expired.id();
    asActor(
        reviewer, () -> promotions.update(expiredId, statusCommand("ACTIVE", expired.version())));
    var issued =
        asActor(
            ADMIN,
            () ->
                promotions.issueCoupons(
                    expiredId, new PromotionCommands.CouponIssue(UUID.randomUUID(), 1, null)));
    var code = issued.codes().get(0);
    assertThat(asActor(ADMIN, () -> promotionQueries.coupon(code)).status()).isEqualTo("EXPIRED");
    assertThat(asActor(ADMIN, () -> promotionQueries.coupons(expiredId, "EXPIRED")))
        .extracting(PromotionQueries.CouponView::code)
        .containsExactly(code);
    var expiredEnrollment = approvedEnrollment(PRICE);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            expiredEnrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), expiredId, code, "过期券", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class, error -> assertThat(error.code()).isEqualTo("COUPON_EXPIRED"));
  }

  @Test
  void totalLimitCapsRedemptionsAndCannotDropBelowUsed() throws Exception {
    var campaign = activePromotion("限量活动", "FIXED", null, "100", "ALL", "0", 1);
    var first = approvedEnrollment(PRICE);
    asActor(
        ADMIN,
        () ->
            promotions.redeem(
                first.id(),
                new PromotionCommands.ApplyPromotion(
                    UUID.randomUUID(), campaign.id(), null, "限量优惠", null)));
    var second = approvedEnrollment(PRICE);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            second.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), campaign.id(), null, "超量优惠", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_EXHAUSTED"));
    assertThat(asActor(ADMIN, () -> promotionQueries.list(SCHOOL, null)))
        .filteredOn(view -> view.id().equals(campaign.id()))
        .singleElement()
        .satisfies(view -> assertThat(view.usedCount()).isEqualTo(1));

    var wide = activePromotion("宽限活动", "FIXED", null, "10", "ALL", "0", 5);
    for (var enrollment : List.of(approvedEnrollment(PRICE), approvedEnrollment(PRICE)))
      asActor(
          ADMIN,
          () ->
              promotions.redeem(
                  enrollment.id(),
                  new PromotionCommands.ApplyPromotion(
                      UUID.randomUUID(), wide.id(), null, "宽限优惠", null)));
    var wideId = wide.id();
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.update(
                            wideId,
                            new PromotionCommands.PromotionUpdate(
                                UUID.randomUUID(),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                1,
                                null,
                                1))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_LIMIT_BELOW_USED"));
  }

  @Test
  void couponBatchIsUniqueAndRedeemsOnlyOnce() throws Exception {
    var campaign = activePromotion("券活动", "PERCENTAGE", "20", null, "ALL", "0", 100);
    var issued =
        asActor(
            ADMIN,
            () ->
                promotions.issueCoupons(
                    campaign.id(), new PromotionCommands.CouponIssue(UUID.randomUUID(), 3, null)));
    assertThat(issued.codes()).hasSize(3).doesNotHaveDuplicates();
    assertThat(issued.codes()).allSatisfy(code -> assertThat(code).hasSize(12));
    assertThat(
            count(
                "select count(*) from enrollment.promotion_coupon where campaign_id=?",
                campaign.id()))
        .isEqualTo(3);
    var code = issued.codes().get(0);
    var lookup = asActor(ADMIN, () -> promotionQueries.coupon(code));
    assertThat(lookup.campaignId()).isEqualTo(campaign.id());
    assertThat(lookup.status()).isEqualTo("ISSUED");
    assertThat(lookup.percentOff()).isEqualTo("20.00");

    var first = approvedEnrollment(PRICE);
    var result =
        asActor(
            ADMIN,
            () ->
                promotions.redeem(
                    first.id(),
                    new PromotionCommands.ApplyPromotion(
                        UUID.randomUUID(), null, " " + code.toLowerCase() + " ", "券核销", null)));
    assertThat(result.couponCode()).isEqualTo(code);
    assertThat(result.discountAmount()).isEqualTo("400.00");
    assertThat(asActor(ADMIN, () -> promotionQueries.coupon(code)).status()).isEqualTo("REDEEMED");
    var coupons = asActor(ADMIN, () -> promotionQueries.coupons(campaign.id(), "REDEEMED"));
    assertThat(coupons).hasSize(1);
    assertThat(coupons.get(0).redeemedEnrollmentId()).isEqualTo(first.id());

    var second = approvedEnrollment(PRICE);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            second.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), null, code, "重复用券", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("COUPON_ALREADY_REDEEMED"));

    var campaignId = campaign.id();
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.issueCoupons(
                            campaignId,
                            new PromotionCommands.CouponIssue(UUID.randomUUID(), 501, null))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            second.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), null, "NOT-EXISTS", "无效券码", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("COUPON_NOT_FOUND"));
  }

  @Test
  void reviewedPairAndCouponBudgetAreVersionBound() throws Exception {
    var a = activePromotion("组合主活动", "FIXED", null, "100", "ALL", "0", 50);
    var b = activePromotion("组合次活动", "FIXED", null, "50", "ALL", "0", 50);
    var e = approvedEnrollment(PRICE);
    asActor(
        ADMIN,
        () ->
            promotions.redeem(
                e.id(),
                new PromotionCommands.ApplyPromotion(
                    UUID.randomUUID(), a.id(), null, "主活动", null)));
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            e.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), b.id(), null, "未审组合", null))))
        .hasMessage("DISCOUNT_STACKING_NOT_ALLOWED");
    var draft =
        asActor(
            ADMIN,
            () ->
                promotions.update(
                    b.id(),
                    new PromotionCommands.PromotionUpdate(
                        UUID.randomUUID(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        "DRAFT",
                        b.version(),
                        a.id(),
                        1)));
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () -> promotions.update(b.id(), statusCommand("ACTIVE", draft.version()))))
        .hasMessage("PROMOTION_SELF_REVIEW");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.issueCoupons(
                            b.id(), new PromotionCommands.CouponIssue(UUID.randomUUID(), 1, null))))
        .hasMessage("PROMOTION_REVIEW_REQUIRED");
    var approved =
        asActor(
            reviewer, () -> promotions.update(b.id(), statusCommand("ACTIVE", draft.version())));
    assertThat(approved.reviewed()).isTrue();
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.issueCoupons(
                            b.id(), new PromotionCommands.CouponIssue(UUID.randomUUID(), 2, null))))
        .hasMessage("PROMOTION_ISSUE_LIMIT");
    asActor(
        ADMIN,
        () ->
            promotions.redeem(
                e.id(),
                new PromotionCommands.ApplyPromotion(
                    UUID.randomUUID(), b.id(), null, "已审组合", null)));
    assertThat(
            count(
                "select count(*) from enrollment.promotion_redemption where enrollment_id=? and campaign_version is not null",
                e.id()))
        .isEqualTo(2);
  }

  @Test
  void secondRedemptionOnSameEnrollmentAndCampaignConflicts() throws Exception {
    var enrollment = approvedEnrollment(PRICE);
    var campaign = activePromotion("唯一活动", "FIXED", null, "100", "ALL", "0", 10);
    asActor(
        ADMIN,
        () ->
            promotions.redeem(
                enrollment.id(),
                new PromotionCommands.ApplyPromotion(
                    UUID.randomUUID(), campaign.id(), null, "首次核销", null)));
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            enrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), campaign.id(), null, "再次核销", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_ALREADY_APPLIED"));
    assertThat(asActor(ADMIN, () -> enrollmentQueries.detail(enrollment.id())).netAmount())
        .isEqualTo("1900.00");
  }

  @Test
  void promotionThenManualDiscountCannotExceedReceivable() throws Exception {
    var enrollment = approvedEnrollment(PRICE);
    var campaign = activePromotion("叠加活动", "FIXED", null, "500", "ALL", "0", 10);
    var afterPromotion =
        asActor(
            ADMIN,
            () ->
                promotions.redeem(
                    enrollment.id(),
                    new PromotionCommands.ApplyPromotion(
                        UUID.randomUUID(), campaign.id(), null, "活动优先", null)));
    assertThat(afterPromotion.netAmount()).isEqualTo("1500.00");

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        enrollments.applyDiscount(
                            enrollment.id(),
                            new ApplyDiscount(
                                UUID.randomUUID(),
                                "1.00",
                                "未授权叠加",
                                afterPromotion.version(),
                                null))))
        .hasMessage("DISCOUNT_STACKING_NOT_ALLOWED");
    update(
        "update approval.policy set discount_terms='{\"mode\":\"AMOUNT\",\"allowAfterPromotion\":true,\"floors\":[]}'::jsonb where school_id=? and action='ENROLLMENT_DISCOUNT'",
        SCHOOL);
    try {
      var manual =
          asActor(
              ADMIN,
              () ->
                  enrollments.applyDiscount(
                      enrollment.id(),
                      new ApplyDiscount(
                          UUID.randomUUID(), "1500.00", "人工减免", afterPromotion.version(), null)));
      assertThat(manual.netAmount()).isEqualTo("0.00");
      assertThatThrownBy(
              () ->
                  asActor(
                      ADMIN,
                      () ->
                          enrollments.applyDiscount(
                              enrollment.id(),
                              new ApplyDiscount(UUID.randomUUID(), "0.01", "超出应收"))))
          .isInstanceOfSatisfying(
              EnrollmentConflict.class,
              error -> assertThat(error.code()).isEqualTo("DISCOUNT_EXCEED_RECEIVABLE"));

    } finally {
      update(
          "update approval.policy set discount_terms=null where school_id=? and action='ENROLLMENT_DISCOUNT'",
          SCHOOL);
    }
    var extra = activePromotion("再叠加活动", "PERCENTAGE", "10", null, "ALL", "0", 10);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            enrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), extra.id(), null, "应收已清零", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_NO_RECEIVABLE"));

    var over = activePromotion("超额活动", "FIXED", null, "3000", "ALL", "0", 10);
    var overEnrollment = approvedEnrollment(PRICE);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            overEnrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), over.id(), null, "优惠超过可优惠金额", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_EXCEED_BASE"));
  }

  @Test
  void createAndRedeemReplaysAreIdempotentAndChangedFingerprintsConflict() throws Exception {
    var request = UUID.randomUUID();
    var command =
        new PromotionCommands.PromotionCreate(
            request,
            SCHOOL,
            "幂等活动",
            "PERCENTAGE",
            "15",
            null,
            "ALL",
            "0",
            TODAY.minusDays(1),
            TODAY.plusDays(10),
            20);
    var created = asActor(ADMIN, () -> promotions.create(command));
    assertThat(asActor(ADMIN, () -> promotions.create(command)).id()).isEqualTo(created.id());
    assertThat(auditCount("PROMOTION_CREATED", created.id())).isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.create(
                            new PromotionCommands.PromotionCreate(
                                request,
                                SCHOOL,
                                "幂等活动改名",
                                "PERCENTAGE",
                                "15",
                                null,
                                "ALL",
                                "0",
                                TODAY.minusDays(1),
                                TODAY.plusDays(10),
                                20))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));

    var campaignId = created.id();
    asActor(
        reviewer, () -> promotions.update(campaignId, statusCommand("ACTIVE", created.version())));
    var enrollment = approvedEnrollment(PRICE);
    var redeemRequest = UUID.randomUUID();
    var redeem =
        new PromotionCommands.ApplyPromotion(redeemRequest, campaignId, null, "幂等核销", null);
    var first = asActor(ADMIN, () -> promotions.redeem(enrollment.id(), redeem));
    var replay = asActor(ADMIN, () -> promotions.redeem(enrollment.id(), redeem));
    assertThat(replay.discountAmount()).isEqualTo(first.discountAmount());
    assertThat(replay.netAmount()).isEqualTo(first.netAmount());
    assertThat(auditCount("PROMOTION_REDEEMED", enrollment.id())).isEqualTo(1);
    assertThat(
            count(
                "select count(*) from enrollment.discount where enrollment_id=?", enrollment.id()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            enrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                redeemRequest, campaignId, null, "换了原因", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));

    var issueRequest = UUID.randomUUID();
    var issue = new PromotionCommands.CouponIssue(issueRequest, 2, null);
    var issued = asActor(ADMIN, () -> promotions.issueCoupons(campaignId, issue));
    var reissued = asActor(ADMIN, () -> promotions.issueCoupons(campaignId, issue));
    assertThat(reissued.codes()).containsExactlyElementsOf(issued.codes());
    assertThat(
            count(
                "select count(*) from enrollment.promotion_coupon where campaign_id=?", campaignId))
        .isEqualTo(2);
  }

  @Test
  void readAndMaintainPermissionsAreSeparate() throws Exception {
    var campaign = activePromotion("权限活动", "PERCENTAGE", "5", null, "ALL", "0", 10);
    assertThat(asActor(READER, () -> promotionQueries.list(SCHOOL, null)))
        .extracting(PromotionQueries.PromotionView::id)
        .contains(campaign.id());
    assertThat(asActor(READER, () -> promotionQueries.coupons(campaign.id(), null))).isEmpty();
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        promotions.create(
                            new PromotionCommands.PromotionCreate(
                                UUID.randomUUID(),
                                SCHOOL,
                                "越权活动",
                                "PERCENTAGE",
                                "5",
                                null,
                                "ALL",
                                "0",
                                TODAY.minusDays(1),
                                TODAY.plusDays(5),
                                5))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(NOBODY, () -> promotionQueries.list(SCHOOL, null)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(ADMIN, () -> promotionQueries.list(OTHER_SCHOOL, null)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(asActor(OUTSIDER, () -> promotionQueries.list(OTHER_SCHOOL, null))).isEmpty();
    assertThat(asActor(ADMIN, () -> promotionQueries.capabilities()).schools())
        .extracting(PromotionQueries.SchoolOption::id)
        .containsExactly(SCHOOL);
    assertThat(asActor(OUTSIDER, () -> promotionQueries.capabilities()).schools())
        .extracting(PromotionQueries.SchoolOption::id)
        .containsExactly(OTHER_SCHOOL);
    assertThatThrownBy(() -> asActor(NOBODY, () -> promotionQueries.capabilities()))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void nameIsUniquePerSchoolAndUpdatesAreVersioned() throws Exception {
    var campaign = activePromotion("重名活动", "PERCENTAGE", "8", null, "ALL", "0", 10);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.create(
                            new PromotionCommands.PromotionCreate(
                                UUID.randomUUID(),
                                SCHOOL,
                                "重名活动",
                                "FIXED",
                                null,
                                "10",
                                "ALL",
                                "0",
                                TODAY.minusDays(1),
                                TODAY.plusDays(5),
                                5))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_NAME_CONFLICT"));
    var campaignId = campaign.id();
    assertThatThrownBy(
            () -> asActor(ADMIN, () -> promotions.update(campaignId, statusCommand("ACTIVE", 99))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
    var renamed =
        asActor(
            ADMIN,
            () ->
                promotions.update(
                    campaignId,
                    new PromotionCommands.PromotionUpdate(
                        UUID.randomUUID(),
                        "重名活动改名",
                        null,
                        "9",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        campaign.version())));
    assertThat(renamed.name()).isEqualTo("重名活动改名");
    assertThat(renamed.percentOff()).isEqualTo("9.00");
    assertThat(renamed.version()).isEqualTo(campaign.version() + 1);
    var disabled =
        asActor(
            ADMIN,
            () -> promotions.update(campaignId, statusCommand("DISABLED", renamed.version())));
    assertThat(disabled.status()).isEqualTo("DISABLED");
    var disabledEnrollment = approvedEnrollment(PRICE);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            disabledEnrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), campaignId, null, "停用活动", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_NOT_ACTIVE"));
  }

  @Test
  void couponAssignedCustomerMustMatchEnrollmentStudent() throws Exception {
    var campaign = activePromotion("指定客户活动", "FIXED", null, "100", "ALL", "0", 10);
    var customer = UUID.randomUUID();
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + "normalized_phone,created_at) values (?,?,?,?,?,?,?,?,now())",
        customer,
        TENANT,
        SCHOOL,
        ADMIN,
        ADMIN,
        "指定客户",
        "13800009999",
        "13800009999");
    var enrollment = approvedEnrollment(PRICE);
    var issued =
        asActor(
            ADMIN,
            () ->
                promotions.issueCoupons(
                    campaign.id(),
                    new PromotionCommands.CouponIssue(UUID.randomUUID(), 1, customer)));
    var code = issued.codes().get(0);
    assertThat(asActor(ADMIN, () -> promotionQueries.coupon(code)).customerId())
        .isEqualTo(customer);
    var campaignId = campaign.id();
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            enrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), null, code, "客户不符", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("COUPON_CUSTOMER_MISMATCH"));

    update(
        "insert into admissions.customer_student_link(tenant_id,customer_id,student_id,school_id,"
            + "owner_id,request_id,fingerprint) values (?,?,?,?,?,?,?)",
        TENANT,
        customer,
        enrollment.studentId(),
        SCHOOL,
        ADMIN,
        UUID.randomUUID(),
        "0".repeat(64));
    var matched =
        asActor(
            ADMIN,
            () ->
                promotions.redeem(
                    enrollment.id(),
                    new PromotionCommands.ApplyPromotion(
                        UUID.randomUUID(), null, code, "指定客户核销", null)));
    assertThat(matched.discountAmount()).isEqualTo("100.00");

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.issueCoupons(
                            campaignId,
                            new PromotionCommands.CouponIssue(
                                UUID.randomUUID(), 1, UUID.randomUUID()))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("CUSTOMER_NOT_FOUND"));
  }

  @Test
  void httpEndpointsCheckPermissionAndReturnStableConflictCodes() throws Exception {
    assertThat(get(anonymous(), "/api/enrollment/promotions?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(401);
    var admin = login(ADMIN_LOGIN, ADMIN_PASSWORD);
    assertThat(get(admin, "/api/enrollment/promotions?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(200);
    var body =
        MAPPER.writeValueAsString(
            Map.of(
                "requestId",
                UUID.randomUUID().toString(),
                "schoolId",
                SCHOOL.toString(),
                "name",
                "接口优惠活动",
                "kind",
                "PERCENTAGE",
                "percentOff",
                "12.5",
                "appliesTo",
                "ALL",
                "minReceivable",
                "0",
                "validFrom",
                TODAY.minusDays(1).toString(),
                "validTo",
                TODAY.plusDays(10).toString(),
                "totalLimit",
                30));
    var created = post(admin, "/api/enrollment/promotions", body);
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(MAPPER.readTree(created.body()).get("name").asText()).isEqualTo("接口优惠活动");
    assertThat(MAPPER.readTree(created.body()).get("status").asText()).isEqualTo("DRAFT");
    var duplicate =
        MAPPER.writeValueAsString(
            Map.of(
                "requestId",
                UUID.randomUUID().toString(),
                "schoolId",
                SCHOOL.toString(),
                "name",
                "接口优惠活动",
                "kind",
                "PERCENTAGE",
                "percentOff",
                "10",
                "appliesTo",
                "ALL",
                "minReceivable",
                "0",
                "validFrom",
                TODAY.minusDays(1).toString(),
                "validTo",
                TODAY.plusDays(10).toString(),
                "totalLimit",
                30));
    var conflict = post(admin, "/api/enrollment/promotions", duplicate);
    assertThat(conflict.statusCode()).isEqualTo(409);
    assertThat(MAPPER.readTree(conflict.body()).get("code").asText())
        .isEqualTo("PROMOTION_NAME_CONFLICT");
    var invalid =
        MAPPER.writeValueAsString(
            Map.of(
                "requestId",
                UUID.randomUUID().toString(),
                "schoolId",
                SCHOOL.toString(),
                "name",
                "接口无效活动",
                "kind",
                "PERCENTAGE",
                "percentOff",
                "10",
                "appliesTo",
                "ALL",
                "minReceivable",
                "0",
                "validFrom",
                TODAY.minusDays(1).toString(),
                "validTo",
                TODAY.plusDays(10).toString(),
                "totalLimit",
                0));
    assertThat(post(admin, "/api/enrollment/promotions", invalid).statusCode()).isEqualTo(400);
    var reader = login(READER_LOGIN, READER_PASSWORD);
    assertThat(get(reader, "/api/enrollment/promotions?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(200);
    assertThat(post(reader, "/api/enrollment/promotions", body).statusCode()).isEqualTo(403);
    var createdId = MAPPER.readTree(created.body()).get("id").asText();
    assertThat(get(admin, "/api/enrollment/promotions/" + createdId + "/coupons").statusCode())
        .isEqualTo(200);
    var issue =
        MAPPER.writeValueAsString(Map.of("requestId", UUID.randomUUID().toString(), "quantity", 2));
    assertThat(
            post(admin, "/api/enrollment/promotions/" + createdId + "/coupons", issue).statusCode())
        .isEqualTo(409);
    var version = MAPPER.readTree(created.body()).get("version").asInt();
    asActor(
        reviewer,
        () -> promotions.update(UUID.fromString(createdId), statusCommand("ACTIVE", version)));
    var issued = post(admin, "/api/enrollment/promotions/" + createdId + "/coupons", issue);
    assertThat(issued.statusCode()).isEqualTo(201);
    var code = MAPPER.readTree(issued.body()).get("codes").get(0).asText();
    assertThat(get(admin, "/api/enrollment/coupons?code=" + code).statusCode()).isEqualTo(200);
  }

  // ---------------------------------------------------------------- 夹具

  private EnrollmentView approvedEnrollment(UUID priceVersionId) throws Exception {
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "P7" + student.toString().replace("-", "").substring(0, 6),
        "优惠学员" + student.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    var created =
        asActor(
            ADMIN,
            () ->
                enrollments.create(
                    new CreateEnrollment(
                        UUID.randomUUID(), student, priceVersionId, "2026-02-10")));
    return asActor(
        ADMIN, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  private PromotionQueries.PromotionView activePromotion(
      String name,
      String kind,
      String percent,
      String amount,
      String appliesTo,
      String minReceivable,
      int totalLimit)
      throws Exception {
    var created =
        asActor(
            ADMIN,
            () ->
                promotions.create(
                    new PromotionCommands.PromotionCreate(
                        UUID.randomUUID(),
                        SCHOOL,
                        name,
                        kind,
                        percent,
                        amount,
                        appliesTo,
                        minReceivable,
                        TODAY.minusDays(1),
                        TODAY.plusDays(30),
                        totalLimit)));
    return asActor(
        reviewer,
        () -> promotions.update(created.id(), statusCommand("ACTIVE", created.version())));
  }

  private static PromotionCommands.PromotionUpdate statusCommand(String status, int version) {
    return new PromotionCommands.PromotionUpdate(
        UUID.randomUUID(), null, null, null, null, null, null, null, null, null, status, version);
  }

  private long auditCount(String action, UUID resource) throws Exception {
    return count(
        "select count(*) from audit.enrollment_event where tenant_id=? and action=? and resource_id=?",
        TENANT,
        action,
        resource);
  }

  private static long count(String statement, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var prepared = connection.prepareStatement(statement)) {
      for (int index = 0; index < args.length; index++) prepared.setObject(index + 1, args[index]);
      try (var result = prepared.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
    var token = MAPPER.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpClient anonymous() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  private HttpClient login(String username, String password) throws Exception {
    var client = anonymous();
    var csrf = get(client, "/api/session/csrf");
    assertThat(csrf.statusCode()).isEqualTo(200);
    var token = MAPPER.readTree(csrf.body()).get("token").asText();
    var response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", token)
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + URLEncoder.encode(username, StandardCharsets.UTF_8)
                            + "&password="
                            + URLEncoder.encode(password, StandardCharsets.UTF_8)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(204);
    return client;
  }

  private <T> T asActor(UUID user, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(user), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  private static void grant(UUID account, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        school,
        action);
  }

  private static void employee(UUID account, UUID school, String name) throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        school,
        name,
        account);
  }

  private static String password(UUID account) {
    if (account.equals(ADMIN)) return ADMIN_PASSWORD;
    if (account.equals(READER)) return READER_PASSWORD;
    return NOBODY_PASSWORD;
  }

  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
}
