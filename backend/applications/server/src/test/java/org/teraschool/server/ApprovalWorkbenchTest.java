package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.approval.api.*;
import org.teraschool.enrollment.api.*;

/** 审批与办公：我的申请/待我审批/我已审批三工作台、统一筛选、节点时间线与未读角标； 优惠核销接入审批（阈值/券类型触发、通过才核销、驳回保留券）；全量审计查询与导出。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApprovalWorkbenchTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      APPLICANT = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      MANAGER = UUID.randomUUID(),
      AUDITOR = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String APPLICANT_LOGIN = "approval-workbench-applicant",
      ADMIN_LOGIN = "approval-workbench-admin",
      MANAGER_LOGIN = "approval-workbench-manager",
      AUDITOR_LOGIN = "approval-workbench-auditor";
  static final LocalDate TODAY = LocalDate.now();
  static final ObjectMapper MAPPER = new ObjectMapper();

  @LocalServerPort int port;
  @Autowired ApprovalCommands approvalCommands;
  @Autowired ApprovalQueries approvalQueries;
  @Autowired ApprovalWorkbenchQueries workbenchQueries;
  @Autowired ApprovalWorkbenchCommands workbenchCommands;
  @Autowired EnrollmentCommands enrollments;
  @Autowired PromotionCommands promotions;
  @Autowired PromotionQueries promotionQueries;
  @Autowired org.teraschool.funds.api.FundsCommands funds;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'审批工作台机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','审批工作台学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'审批工作台课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'审批工作台产品',1)",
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
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below,active) values (?,?,'ENROLLMENT_DISCOUNT',0,true)",
        TENANT,
        SCHOOL);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                ADMIN, ADMIN_LOGIN,
                APPLICANT, APPLICANT_LOGIN,
                APPROVER, "approval-workbench-approver",
                MANAGER, MANAGER_LOGIN,
                AUDITOR, AUDITOR_LOGIN)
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
          "ENROLLMENT_DISCOUNT",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE",
          "PROMOTION_READ",
          "PROMOTION_MAINTAIN",
          "APPROVAL_READ"
        }) grant(ADMIN, action);
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "REFUND_READ",
          "REFUND_APPLY",
          "PROMOTION_READ",
          "PROMOTION_MAINTAIN",
          "APPROVAL_READ"
        }) grant(APPLICANT, action);
    grant(APPROVER, "PROMOTION_MAINTAIN");
    grant(APPROVER, "APPROVAL_CONFIG_REVIEW");
    for (var action : new String[] {"APPROVAL_READ", "APPROVAL_DECIDE"}) grant(APPROVER, action);
    for (var action :
        new String[] {
          "APPROVAL_READ",
          "APPROVAL_MANAGE",
          "APPROVAL_CONFIG_MANAGE",
          "APPROVAL_AUDIT",
          "PROMOTION_READ"
        }) grant(MANAGER, action);
    for (var action : new String[] {"APPROVAL_READ", "APPROVAL_AUDIT", "APPROVAL_AUDIT_EXPORT"})
      grant(AUDITOR, action);
  }

  @Test
  void tenantFloorAndMissingApproverWarningsAreSchoolScoped() throws Exception {
    policy("REFUND_HOURS", "0");
    var enrollment = paidEnrollment(freshStudent());
    var floor = UUID.randomUUID();
    update(
        "insert into approval.control_floor(id,tenant_id,action,required_from,min_stages,basis,author,reviewer) values (?,?,'REFUND_HOURS',200,2,'集团要求',?,?)",
        floor,
        TENANT,
        MANAGER,
        APPROVER);
    try {
      assertThatThrownBy(() -> request(enrollment, "REFUND_HOURS", "200", null, null))
          .hasMessage("APPROVAL_BELOW_CONTROL_FLOOR");
      update("update approval.control_floor set school_id=? where id=?", SCHOOL, floor);
      assertThatThrownBy(() -> request(enrollment, "REFUND_HOURS", "200", null, null))
          .hasMessage("APPROVAL_BELOW_CONTROL_FLOOR");
      var pending = request(enrollment, "REFUND_HOURS", "199", null, null);
      update(
          "update approval.request_stage set target_account_id=? where request_id=? and stage_number=1",
          APPLICANT,
          pending.id());
      assertThat(asActor(MANAGER, () -> workbenchQueries.coverageWarnings(SCHOOL)))
          .anyMatch(x -> x.contains(pending.id().toString()));
      assertThatThrownBy(() -> asActor(APPLICANT, () -> workbenchQueries.coverageWarnings(SCHOOL)))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
      update(
          "update approval.request_stage set target_account_id=? where request_id=? and stage_number=1",
          APPROVER,
          pending.id());
      assertThat(asActor(MANAGER, () -> workbenchQueries.coverageWarnings(SCHOOL)))
          .noneMatch(x -> x.contains(pending.id().toString()));
      update("update approval.request set stage_count=2 where id=?", pending.id());
      update(
          "insert into approval.request_stage(tenant_id,request_id,stage_number,target_account_id) values (?,?,2,?)",
          TENANT,
          pending.id(),
          APPROVER);
      assertThat(asActor(MANAGER, () -> workbenchQueries.coverageWarnings(SCHOOL)))
          .anyMatch(x -> x.contains(pending.id().toString()) && x.contains("第 2 级"));
      update(
          "delete from approval.request_stage where request_id=? and stage_number=2", pending.id());
      update("update approval.request set stage_count=1 where id=?", pending.id());
      approve(pending);
    } finally {
      update("delete from approval.control_floor where id=?", floor);
    }
  }

  @Test
  void workbenchBoxesFiltersTimelineAndUnread() throws Exception {
    policy("REFUND_HOURS", "0");
    var enrollment = paidEnrollment(freshStudent());
    var request = request(enrollment, "REFUND_HOURS", "200.00", null, null);

    var mine =
        asActor(
            APPLICANT,
            () ->
                workbenchQueries.workbench(
                    new ApprovalWorkbenchFilter(
                        SCHOOL, "MINE", "REFUND_HOURS", null, null, null, null, 0, 50)));
    assertThat(mine.total()).isEqualTo(1);
    assertThat(mine.items())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.id()).isEqualTo(request.id());
              assertThat(row.requestedBy()).isEqualTo(APPLICANT);
              assertThat(row.requestedByName()).isEqualTo(APPLICANT_LOGIN);
              assertThat(row.studentName()).startsWith("审批学员");
              assertThat(row.currentStage()).isEqualTo(1);
              assertThat(row.stageCount()).isEqualTo(1);
              assertThat(row.unread()).isFalse();
            });

    var pending =
        asActor(
            APPROVER,
            () ->
                workbenchQueries.workbench(
                    new ApprovalWorkbenchFilter(
                        SCHOOL,
                        "PENDING",
                        "REFUND_HOURS",
                        "PENDING",
                        "approval-workbench-applicant",
                        TODAY.minusDays(1),
                        TODAY.plusDays(1),
                        0,
                        50)));
    assertThat(pending.total()).isEqualTo(1);
    assertThat(pending.items()).singleElement().satisfies(row -> assertThat(row.unread()).isTrue());
    assertThat(asActor(APPROVER, () -> workbenchQueries.unread()).pending()).isEqualTo(1);

    var before = asActor(APPROVER, () -> workbenchQueries.timeline(request.id()));
    assertThat(before.stages())
        .singleElement()
        .satisfies(
            stage -> {
              assertThat(stage.stageNumber()).isEqualTo(1);
              assertThat(stage.status()).isEqualTo("PENDING");
              assertThat(stage.durationSeconds()).isNull();
            });
    assertThat(before.events()).extracting(ApprovalTimeline.Event::action).contains("REQUESTED");

    asActor(
        APPROVER,
        () -> {
          workbenchCommands.markRead(request.id());
          return null;
        });
    assertThat(asActor(APPROVER, () -> workbenchQueries.unread()).pending()).isZero();
    assertThat(
            asActor(
                    APPROVER,
                    () ->
                        workbenchQueries.workbench(
                            new ApprovalWorkbenchFilter(
                                SCHOOL, "PENDING", "REFUND_HOURS", null, null, null, null, 0, 50)))
                .items())
        .singleElement()
        .satisfies(row -> assertThat(row.unread()).isFalse());

    approve(request);
    var decided =
        asActor(
            APPROVER,
            () ->
                workbenchQueries.workbench(
                    new ApprovalWorkbenchFilter(
                        SCHOOL, "DECIDED", "REFUND_HOURS", "APPROVED", null, null, null, 0, 50)));
    assertThat(decided.total()).isEqualTo(1);
    assertThat(decided.items())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.decidedBy()).isEqualTo(APPROVER);
              assertThat(row.status()).isEqualTo("APPROVED");
            });
    var after = asActor(APPROVER, () -> workbenchQueries.timeline(request.id()));
    assertThat(after.request().status()).isEqualTo("APPROVED");
    assertThat(after.stages())
        .singleElement()
        .satisfies(
            stage -> {
              assertThat(stage.status()).isEqualTo("APPROVED");
              assertThat(stage.decidedBy()).isEqualTo(APPROVER);
              assertThat(stage.decisionNote()).isEqualTo("同意");
              assertThat(stage.durationSeconds()).isNotNull().isGreaterThanOrEqualTo(0L);
            });
    assertThat(after.events())
        .extracting(ApprovalTimeline.Event::action)
        .contains("REQUESTED", "APPROVED");
    assertThat(
            asActor(
                    APPLICANT,
                    () ->
                        workbenchQueries.workbench(
                            new ApprovalWorkbenchFilter(
                                SCHOOL,
                                "MINE",
                                "REFUND_HOURS",
                                "REJECTED",
                                null,
                                null,
                                null,
                                0,
                                50)))
                .total())
        .isZero();
  }

  @Test
  void promotionRedemptionNeedsApprovedRequestBeforeWritingDiscount() throws Exception {
    configureRule("0.00", false, false, true);
    var campaign = activePromotion("审批优惠活动", "PERCENTAGE", "10", null, "ALL", "0", 100);
    var enrollment = paidEnrollment(freshStudent());

    var quote =
        asActor(
            ADMIN,
            () -> promotionQueries.quote(enrollment.id(), new QuotePromotion(campaign.id(), null)));
    assertThat(quote.promotionId()).isEqualTo(campaign.id());
    assertThat(quote.baseAmount()).isEqualTo("1000.00");
    assertThat(quote.discountAmount()).isEqualTo("100.00");
    assertThat(quote.netAmount()).isEqualTo("900.00");
    assertThat(quote.approvalRequired()).isTrue();
    assertThat(quote.approvedApprovalId()).isNull();

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            enrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), campaign.id(), null, "审批优惠", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_APPROVAL_REQUIRED"));

    var request =
        asActor(
            APPLICANT,
            () ->
                approvalCommands.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(),
                        enrollment.id(),
                        "PROMOTION_REDEMPTION",
                        quote.discountAmount(),
                        "活动优惠核销审批",
                        null,
                        campaign.id(),
                        null)));
    assertThat(request.status()).isEqualTo("PENDING");
    assertThat(request.amount()).isEqualTo("100.00");
    assertThat(request.promotionId()).isEqualTo(campaign.id());
    assertThat(
            asActor(
                    ADMIN,
                    () ->
                        promotionQueries.quote(
                            enrollment.id(), new QuotePromotion(campaign.id(), null)))
                .approvedApprovalId())
        .isNull();

    approve(request);
    var approvedQuote =
        asActor(
            ADMIN,
            () -> promotionQueries.quote(enrollment.id(), new QuotePromotion(campaign.id(), null)));
    assertThat(approvedQuote.approvedApprovalId()).isEqualTo(request.id());

    var result =
        asActor(
            ADMIN,
            () ->
                promotions.redeem(
                    enrollment.id(),
                    new PromotionCommands.ApplyPromotion(
                        UUID.randomUUID(), campaign.id(), null, "审批优惠", null, request.id())));
    assertThat(result.discountAmount()).isEqualTo("100.00");
    assertThat(result.netAmount()).isEqualTo("900.00");
    assertThat(
            count(
                "select count(*) from enrollment.discount where enrollment_id=? and action='PROMOTION'",
                enrollment.id()))
        .isEqualTo(1);
    assertThat(auditCount("CONSUMED", request.id())).isEqualTo(1);
    var row =
        asActor(
                APPLICANT,
                () ->
                    workbenchQueries.workbench(
                        new ApprovalWorkbenchFilter(
                            SCHOOL, "MINE", "PROMOTION_REDEMPTION", null, null, null, null, 0, 50)))
            .items()
            .get(0);
    assertThat(row.usedAt()).isNotNull();
    assertThat(row.promotionId()).isEqualTo(campaign.id());
  }

  @Test
  void rejectedCouponApprovalKeepsCouponIssuedAndBlocksRedemption() throws Exception {
    configureRule("99999.00", true, false, true);
    var campaign = activePromotion("券审批活动", "PERCENTAGE", "10", null, "ALL", "0", 100);
    var enrollment = paidEnrollment(freshStudent());
    var code =
        asActor(
                ADMIN,
                () ->
                    promotions.issueCoupons(
                        campaign.id(),
                        new PromotionCommands.CouponIssue(UUID.randomUUID(), 1, null)))
            .codes()
            .get(0);

    var quote =
        asActor(
            ADMIN, () -> promotionQueries.quote(enrollment.id(), new QuotePromotion(null, code)));
    assertThat(quote.approvalRequired()).isTrue();
    assertThat(quote.couponCode()).isEqualTo(code);

    var request =
        asActor(
            APPLICANT,
            () ->
                approvalCommands.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(),
                        enrollment.id(),
                        "PROMOTION_REDEMPTION",
                        quote.discountAmount(),
                        "优惠券核销审批",
                        null,
                        null,
                        code)));
    asActor(
        APPROVER,
        () ->
            approvalCommands.decide(
                request.id(), new DecideApproval(request.version(), "REJECTED", "金额过高")));

    assertThat(asActor(ADMIN, () -> promotionQueries.coupon(code)).status()).isEqualTo("ISSUED");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        promotions.redeem(
                            enrollment.id(),
                            new PromotionCommands.ApplyPromotion(
                                UUID.randomUUID(), null, code, "券核销", null))))
        .isInstanceOfSatisfying(
            PromotionConflict.class,
            error -> assertThat(error.code()).isEqualTo("PROMOTION_APPROVAL_REQUIRED"));
    assertThat(
            count(
                "select count(*) from enrollment.discount where enrollment_id=? and action='PROMOTION'",
                enrollment.id()))
        .isZero();
    assertThat(auditCount("REJECTED", request.id())).isEqualTo(1);
  }

  @Test
  void auditQueriesExportsAndPermissionBoundary() throws Exception {
    policy("CASH_REFUND", "0");
    var enrollment = paidEnrollment(freshStudent());
    grant(ADMIN, "REFUND_APPLY");
    update(
        "insert into approval.policy(tenant_id,school_id,action,active,free_below,refund_hours_limit,refund_daily_amount,refund_daily_hours) values (?,?,'REFUND_HOURS',true,1000,5,1000,5) on conflict(tenant_id,school_id,action) do update set active=true,free_below=1000,refund_hours_limit=5,refund_daily_amount=1000,refund_daily_hours=5",
        TENANT,
        SCHOOL);
    asActor(
        ADMIN,
        () ->
            funds.cancelHoursAndReturnToAccount(
                enrollment.id(),
                new org.teraschool.funds.api.CancelHoursAndReturnCommand(
                    UUID.randomUUID(), "3", "退课", null)));
    var request = request(enrollment, "CASH_REFUND", "300.00", null, null);
    approve(request);

    var filter = new ApprovalEventFilter(SCHOOL, request.id(), null, null, null, 0, 50);
    var events = asActor(AUDITOR, () -> workbenchQueries.events(filter));
    assertThat(events.items())
        .extracting(ApprovalEventRow::action)
        .contains("REQUESTED", "APPROVED");
    assertThat(events.items().get(0).traceId()).isNotBlank();

    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        workbenchQueries.exportRequests(
                            new ApprovalWorkbenchFilter(
                                SCHOOL, "ALL", null, null, null, null, null, 0, 50))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(MANAGER, () -> workbenchQueries.exportEvents(filter)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(asActor(MANAGER, () -> workbenchQueries.events(filter)).items()).isNotEmpty();
    var requestCsv =
        asActor(
            AUDITOR,
            () ->
                workbenchQueries.exportRequests(
                    new ApprovalWorkbenchFilter(
                        SCHOOL, "ALL", "CASH_REFUND", null, null, null, null, 0, 50)));
    assertThat(requestCsv)
        .contains("付款状态")
        .contains("READY")
        .contains("审批单号")
        .contains(request.id().toString())
        .contains("现金退款");
    var eventCsv = asActor(AUDITOR, () -> workbenchQueries.exportEvents(filter));
    assertThat(eventCsv).contains("动作").contains("REQUESTED");
    assertThat(auditCount("EXPORTED", SCHOOL)).isGreaterThanOrEqualTo(2);

    var auditorCaps = asActor(AUDITOR, () -> approvalQueries.capabilities());
    assertThat(auditorCaps.canAudit()).isTrue();
    assertThat(asActor(APPLICANT, () -> approvalQueries.capabilities()).canAudit()).isFalse();
    assertThatThrownBy(() -> asActor(APPLICANT, () -> workbenchQueries.events(filter)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    APPLICANT,
                    () -> workbenchQueries.workbench(new ApprovalWorkbenchFilter(SCHOOL, "ALL"))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void promotionApprovalRuleUpsertRejectsStaleVersion() throws Exception {
    var before = asActor(MANAGER, () -> workbenchQueries.promotionRule(SCHOOL));
    var expected = before.version() == 0 ? null : before.version();
    var saved =
        asActor(
            MANAGER,
            () ->
                workbenchCommands.upsertPromotionRule(
                    new UpsertPromotionApprovalRule(
                        SCHOOL,
                        "50.00",
                        true,
                        false,
                        true,
                        before.version() == 0 ? null : before.version())));
    assertThat(saved.pendingChangeId()).isNotNull();
    assertThat(asActor(MANAGER, () -> workbenchQueries.promotionRule(SCHOOL))).isEqualTo(before);
    reviewRule(saved);
    saved = asActor(MANAGER, () -> workbenchQueries.promotionRule(SCHOOL));
    assertThat(saved.minDiscountAmount()).isEqualTo("50.00");
    assertThat(saved.requireCoupon()).isTrue();
    assertThat(saved.requireCampaign()).isFalse();
    assertThat(saved.version()).isEqualTo(before.version() + 1);
    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        workbenchCommands.upsertPromotionRule(
                            new UpsertPromotionApprovalRule(
                                SCHOOL, "10.00", null, null, null, before.version()))))
        .isInstanceOfSatisfying(
            ApprovalConflict.class,
            error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
    assertThat(
            count(
                "select count(*) from audit.approval_event where action='PROMOTION_RULE_UPDATED' and school_id=?",
                SCHOOL))
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  void httpExposesWorkbenchTimelineUnreadAndPromotionQuote() throws Exception {
    policy("REFUND_HOURS", "0");
    var enrollment = paidEnrollment(freshStudent());
    var request = request(enrollment, "REFUND_HOURS", "120.00", null, null);
    var campaign = activePromotion("接口报价活动", "FIXED", null, "80", "ALL", "0", 10);
    configureRule("1000.00", false, false, true);

    var applicant = login(APPLICANT_LOGIN);
    assertThat(get(applicant, "/api/approval/capabilities").statusCode()).isEqualTo(200);
    var workbench = get(applicant, "/api/approval/workbench?schoolId=" + SCHOOL + "&box=MINE");
    assertThat(workbench.statusCode()).isEqualTo(200);
    assertThat(MAPPER.readTree(workbench.body()).get("items").isArray()).isTrue();
    assertThat(get(applicant, "/api/approval/unread").statusCode()).isEqualTo(200);
    var timeline = get(applicant, "/api/approval/requests/" + request.id() + "/timeline");
    assertThat(timeline.statusCode()).isEqualTo(200);
    assertThat(MAPPER.readTree(timeline.body()).get("stages").size()).isEqualTo(1);
    assertThat(
            post(applicant, "/api/approval/requests/" + request.id() + "/read", null).statusCode())
        .isEqualTo(204);

    var admin = login(ADMIN_LOGIN);
    assertThat(
            get(
                    admin,
                    "/api/enrollment/enrollments/"
                        + enrollment.id()
                        + "/promotions/quote?promotionId="
                        + campaign.id())
                .statusCode())
        .isEqualTo(200);
    var auditor = login(AUDITOR_LOGIN);
    var export = get(auditor, "/api/approval/requests/export.csv?schoolId=" + SCHOOL + "&box=ALL");
    assertThat(export.statusCode()).isEqualTo(200);
    assertThat(export.headers().firstValue("Content-Disposition").orElse(""))
        .contains("attachment");
  }

  // ---------------------------------------------------------------- 夹具

  private static void grant(UUID account, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        SCHOOL,
        action);
  }

  private <T> T asActor(UUID account, Supplier<T> work) {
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

  private UUID freshStudent() throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "W7" + id.toString().replace("-", "").substring(0, 6),
        "审批学员" + id.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    return id;
  }

  private EnrollmentView paidEnrollment(UUID student) {
    var created =
        asActor(
            ADMIN,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    var approved =
        asActor(
            ADMIN,
            () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
    var receipt =
        asActor(
            ADMIN,
            () ->
                funds.createReceipt(
                    new org.teraschool.funds.api.CreateReceipt(
                        UUID.randomUUID(), SCHOOL, student, "1000", "CASH", "2026-02-10")));
    asActor(
        ADMIN,
        () ->
            funds.allocate(
                new org.teraschool.funds.api.AllocateReceipt(receipt.id(), approved.id(), "1000")));
    return approved;
  }

  private void policy(String action, String freeBelow) throws Exception {
    update(
        "delete from approval.policy_stage where policy_id in"
            + " (select id from approval.policy where school_id=? and action=?)",
        SCHOOL,
        action);
    asActor(MANAGER, () -> publish(new UpsertPolicy(SCHOOL, action, freeBelow, true, null)));
  }

  private ApprovalRequestView request(
      EnrollmentView enrollment,
      String action,
      String amount,
      UUID promotionId,
      String couponCode) {
    return asActor(
        APPLICANT,
        () ->
            approvalCommands.request(
                new CreateApprovalRequest(
                    UUID.randomUUID(),
                    enrollment.id(),
                    action,
                    amount,
                    "测试申请",
                    null,
                    promotionId,
                    couponCode,
                    null,
                    null,
                    null,
                    "CASH_REFUND".equals(action) ? "家长" : null,
                    "REFUND_HOURS".equals(action) ? "2" : null,
                    null,
                    null)));
  }

  private ApprovalRequestView approve(ApprovalRequestView request) {
    return asActor(
        APPROVER,
        () ->
            approvalCommands.decide(
                request.id(), new DecideApproval(request.version(), "APPROVED", "同意")));
  }

  private void configureRule(
      String minDiscountAmount, boolean requireCoupon, boolean requireCampaign, boolean active) {
    var current = asActor(MANAGER, () -> workbenchQueries.promotionRule(SCHOOL));
    var submitted =
        asActor(
            MANAGER,
            () ->
                workbenchCommands.upsertPromotionRule(
                    new UpsertPromotionApprovalRule(
                        SCHOOL,
                        minDiscountAmount,
                        requireCoupon,
                        requireCampaign,
                        active,
                        current.version() == 0 ? null : current.version())));
    reviewRule(submitted);
  }

  private void reviewRule(PromotionApprovalRuleView proposal) {
    var reviewer = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_CONFIG_REVIEW");
    RefundFixture.as(
        reviewer,
        () -> {
          approvalCommands.reviewPolicy(
              proposal.pendingChangeId(), new PolicyRevision.Decision(true, "复核活动核销规则"));
          return true;
        });
    publishReviewed(proposal.pendingChangeId());
  }

  private PromotionQueries.PromotionView activePromotion(
      String name,
      String kind,
      String percent,
      String amount,
      String appliesTo,
      String minReceivable,
      int totalLimit) {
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
        APPROVER,
        () ->
            promotions.update(
                created.id(),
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
                    "ACTIVE",
                    created.version())));
  }

  private long auditCount(String action, UUID resource) throws Exception {
    return count(
        "select count(*) from audit.approval_event where tenant_id=? and action=? and resource_id=?",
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
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("X-CSRF-TOKEN", token);
    if (body == null) builder.POST(BodyPublishers.noBody());
    else {
      builder.header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpClient login(String username) throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL))
            .build();
    var csrf = get(client, "/api/session/csrf");
    var token = MAPPER.readTree(csrf.body()).get("token").asText();
    var response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", token)
                .POST(
                    BodyPublishers.ofString(
                        "username="
                            + URLEncoder.encode(username, StandardCharsets.UTF_8)
                            + "&password="
                            + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(204);
    return client;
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
}
