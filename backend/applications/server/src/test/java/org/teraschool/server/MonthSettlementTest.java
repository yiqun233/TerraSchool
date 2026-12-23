package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.finance.api.LockPeriod;
import org.teraschool.finance.api.MonthSettlementCommands;
import org.teraschool.finance.api.MonthSettlementCommands.ConfirmMonthSettlement;
import org.teraschool.finance.api.MonthSettlementCommands.CreateMonthSettlement;
import org.teraschool.finance.api.MonthSettlementCommands.ReopenMonthSettlement;
import org.teraschool.finance.api.MonthSettlementQueries;
import org.teraschool.finance.api.PeriodCommands;
import org.teraschool.finance.api.PeriodConflict;
import tools.jackson.databind.json.JsonMapper;

/**
 * 月结与预结算（H08-01）：口径、幂等、确认只读、重开权限与已锁月拒绝，以及 HTTP 契约。
 *
 * <p>测试数据集中在 2026-10：原始应收 1000 + 调整 -100 = 应收 900，实收 600（另有一张已作废与跨月收款必须排除）， 退费 100，余额 500；购买 10
 * 课时、消费 3、退课时 1，剩余 6。2026-09 只有跨月收款 200 与消费 2，用于验证边界月份。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MonthSettlementTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID SCHOOL = UUID.randomUUID();
  private static final UUID CAMPUS = UUID.randomUUID();
  private static final UUID SCHOOL_B = UUID.randomUUID();
  private static final UUID CAMPUS_B = UUID.randomUUID();
  private static final UUID STUDENT_A = UUID.randomUUID();
  private static final UUID STUDENT_B = UUID.randomUUID();
  private static final UUID ENROLLMENT_A = UUID.randomUUID();
  private static final UUID ENROLLMENT_OLD = UUID.randomUUID();
  private static final UUID ENROLLMENT_B = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();
  private static final UUID FINANCE = UUID.randomUUID();
  private static final UUID VIEWER = UUID.randomUUID();
  private static final UUID NOBODY = UUID.randomUUID();
  private static final String PASSWORD = "Passw0rd!Settle";
  private static final String PERIOD = "2026-10";
  private static final String LOCKED_PERIOD = "2026-11";

  @LocalServerPort int port;

  @Autowired MonthSettlementCommands settlementCommands;
  @Autowired MonthSettlementQueries settlementQueries;
  @Autowired PeriodCommands periodCommands;
  @Autowired org.teraschool.funds.api.ReceiptReviewCommands receiptCommands;
  @Autowired org.teraschool.funds.api.ReceiptReviewQueries receiptQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    EngineeringTest.update("insert into identity.tenant(id,name) values (?,?)", TENANT, "月结测试机构");
    for (var row :
        List.of(
            new Object[] {SCHOOL, SCHOOL, "SCHOOL", "月结主校"},
            new Object[] {CAMPUS, SCHOOL, "CAMPUS", "月结主校区"},
            new Object[] {SCHOOL_B, SCHOOL_B, "SCHOOL", "月结分校"},
            new Object[] {CAMPUS_B, SCHOOL_B, "CAMPUS", "月结分校区"}))
      EngineeringTest.update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,?,?)",
          row[0],
          TENANT,
          row[1],
          row[2],
          row[3]);

    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var row :
        List.of(
            new Object[] {ADMIN, "settle-admin"},
            new Object[] {FINANCE, "settle-finance"},
            new Object[] {VIEWER, "settle-viewer"},
            new Object[] {NOBODY, "settle-nobody"}))
      EngineeringTest.update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          row[0],
          TENANT,
          loginName((String) row[1]),
          encoder.encode(PASSWORD));

    grant(
        ADMIN,
        SCHOOL,
        "FINANCE_SETTLEMENT_READ",
        "FINANCE_SETTLEMENT_MAINTAIN",
        "FINANCE_SETTLEMENT_REOPEN",
        "EXPENSE_READ",
        "EXPENSE_MAINTAIN",
        "PERIOD_READ",
        "PERIOD_LOCK");
    grant(
        FINANCE,
        SCHOOL,
        "FINANCE_SETTLEMENT_READ",
        "FINANCE_SETTLEMENT_MAINTAIN",
        "EXPENSE_READ",
        "EXPENSE_MAINTAIN");
    grant(FINANCE, SCHOOL, "FUNDS_READ", "RECEIPT_REVIEW", "RECEIPT_REVIEW_WITHDRAW");
    grant(VIEWER, SCHOOL, "FINANCE_SETTLEMENT_READ");
    grant(
        ADMIN,
        SCHOOL_B,
        "FINANCE_SETTLEMENT_READ",
        "FINANCE_SETTLEMENT_MAINTAIN",
        "FINANCE_SETTLEMENT_REOPEN",
        "EXPENSE_READ",
        "EXPENSE_MAINTAIN");

    student(STUDENT_A, SCHOOL, CAMPUS, "S-001");
    student(STUDENT_B, SCHOOL_B, CAMPUS_B, "S-002");

    enrollment(
        ENROLLMENT_A, SCHOOL, CAMPUS, STUDENT_A, "1000.00", "10", "2026-10-03T10:00:00+08:00");
    enrollment(
        ENROLLMENT_B, SCHOOL_B, CAMPUS_B, STUDENT_B, "500.00", "5", "2026-10-09T10:00:00+08:00");
    charge(ENROLLMENT_A, "ORIGINAL", "1000.00", "2026-10-03T11:00:00+08:00");
    charge(ENROLLMENT_A, "ADJUSTMENT", "-100.00", "2026-10-04T09:00:00+08:00");
    charge(ENROLLMENT_B, "ORIGINAL", "500.00", "2026-10-09T11:00:00+08:00");
    // 整笔冲正保留原收款，月结实收仍只有下面的 600，不能再计入这 99 或列为正常退款。
    receipt(STUDENT_A, SCHOOL, "99.00", "2026-10-09", "CONFIRMED");
    EngineeringTest.update(
        "insert into funds.receipt_reversal(id,tenant_id,school_id,student_id,receipt_id,amount,reason,period,reversed_by) select ?,tenant_id,school_id,student_id,id,amount,'重复','2026-10',? from funds.receipt where school_id=? and occurred_on='2026-10-09' and amount=99",
        UUID.randomUUID(),
        ADMIN,
        SCHOOL);
    receipt(STUDENT_A, SCHOOL, "600.00", "2026-10-10", "CONFIRMED");
    receipt(STUDENT_A, SCHOOL, "300.00", "2026-10-11", "VOIDED");
    receipt(STUDENT_A, SCHOOL, "200.00", "2026-09-05", "CONFIRMED");
    receipt(STUDENT_A, SCHOOL, "300.00", "2026-11-07", "CONFIRMED");
    receipt(STUDENT_B, SCHOOL_B, "400.00", "2026-10-10", "CONFIRMED");
    refund(STUDENT_A, SCHOOL, ENROLLMENT_A, "100.00", "2026-10-20T10:00:00+08:00");
    consumption(ENROLLMENT_A, "3", "3.00", "2026-10-25T09:00:00+08:00");
    enrollment(
        ENROLLMENT_OLD, SCHOOL, CAMPUS, STUDENT_A, "500.00", "5", "2026-09-01T10:00:00+08:00");
    consumption(ENROLLMENT_OLD, "2", "2.00", "2026-09-10T09:00:00+08:00");
    hoursCancellation(ENROLLMENT_A, "1", "100.00", "2026-10-27T10:00:00+08:00");
  }

  @Test
  @Order(1)
  void previewComputesMonthMetricsAndKeepsSchoolsIsolated() {
    var preview = asActor(ADMIN, () -> settlementQueries.preview(SCHOOL, PERIOD));
    assertThat(preview.period()).isEqualTo(PERIOD);
    assertThat(preview.generatedAt()).isNotBlank();
    assertThat(preview.receivable()).isEqualTo("900.00");
    assertThat(preview.receivableOriginal()).isEqualTo("1000.00");
    assertThat(preview.receivableAdjustment()).isEqualTo("-100.00");
    assertThat(preview.collected()).isEqualTo("600.00");
    assertThat(preview.refunded()).isEqualTo("100.00");
    assertThat(preview.balance()).isEqualTo("500.00");
    assertThat(preview.lessonsPurchased()).isEqualTo("10.00");
    assertThat(preview.lessonsConsumed()).isEqualTo("3.00");
    assertThat(preview.lessonsRemaining()).isEqualTo("6.00");
    assertThat(preview.chargeCount()).isEqualTo(2);
    assertThat(preview.enrollmentCount()).isEqualTo(1);
    assertThat(preview.receiptCount()).isEqualTo(1);
    assertThat(preview.pendingReceiptCount()).isEqualTo(1);
    assertThat(preview.refundCount()).isEqualTo(1);
    assertThat(preview.consumptionCount()).isEqualTo(1);
    assertThat(preview.settlement()).isNull();

    var previous = asActor(ADMIN, () -> settlementQueries.preview(SCHOOL, "2026-09"));
    assertThat(previous.receivable()).isEqualTo("0.00");
    assertThat(previous.collected()).isEqualTo("200.00");
    assertThat(previous.lessonsConsumed()).isEqualTo("2.00");
    assertThat(previous.lessonsPurchased()).isEqualTo("5.00");
    assertThat(previous.lessonsRemaining()).isEqualTo("3.00");

    var other = asActor(ADMIN, () -> settlementQueries.preview(SCHOOL_B, PERIOD));
    assertThat(other.receivable()).isEqualTo("500.00");
    assertThat(other.collected()).isEqualTo("400.00");
    assertThat(other.lessonsPurchased()).isEqualTo("5.00");

    var audited = asActor(ADMIN, () -> auditCount("MONTH_SETTLEMENT_PREVIEWED", SCHOOL));
    assertThat(audited).isGreaterThanOrEqualTo(2);
  }

  @Test
  @Order(2)
  void createIsIdempotentPerSchoolMonth() {
    var requestId = UUID.randomUUID();
    var created =
        asActor(
            ADMIN,
            () -> settlementCommands.create(new CreateMonthSettlement(requestId, SCHOOL, PERIOD)));
    assertThat(created.status()).isEqualTo("DRAFT");
    assertThat(created.version()).isZero();
    assertThat(created.receivable()).isEqualTo("900.00");
    assertThat(created.collected()).isEqualTo("600.00");
    assertThat(created.refunded()).isEqualTo("100.00");
    assertThat(created.balance()).isEqualTo("500.00");
    assertThat(created.lessonsPurchased()).isEqualTo("10.00");
    assertThat(created.lessonsConsumed()).isEqualTo("3.00");
    assertThat(created.lessonsRemaining()).isEqualTo("6.00");
    assertThat(created.snapshot())
        .contains("\"receivableOriginal\": \"1000.00\"")
        .contains("\"receivableAdjustment\": \"-100.00\"")
        .contains("\"chargeCount\": 2")
        .contains("\"lessonsRemaining\": \"6.00\"");
    assertThat(created.schoolId()).isEqualTo(SCHOOL);

    var replay =
        asActor(
            ADMIN,
            () -> settlementCommands.create(new CreateMonthSettlement(requestId, SCHOOL, PERIOD)));
    assertThat(replay.id()).isEqualTo(created.id());
    assertThat(replay.version()).isZero();

    var anotherRequest =
        asActor(
            ADMIN,
            () ->
                settlementCommands.create(
                    new CreateMonthSettlement(UUID.randomUUID(), SCHOOL, PERIOD)));
    assertThat(anotherRequest.id()).isEqualTo(created.id());
    assertThat(asActor(ADMIN, () -> settlementQueries.list(SCHOOL, PERIOD))).hasSize(1);
    assertThat(asActor(ADMIN, () -> settlementQueries.list(SCHOOL, "2026-07"))).isEmpty();
  }

  @Test
  @Order(3)
  void confirmFreezesSnapshotAndRejectsStaleVersion() throws Exception {
    var draft =
        asActor(ADMIN, () -> settlementQueries.list(SCHOOL, PERIOD)).stream()
            .filter(view -> "DRAFT".equals(view.status()))
            .findFirst()
            .orElseThrow();
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        settlementCommands.confirm(
                            draft.id(), new ConfirmMonthSettlement(UUID.randomUUID(), 99L))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("VERSION_CONFLICT");

    var confirmRequest = UUID.randomUUID();
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        settlementCommands.confirm(
                            draft.id(),
                            new ConfirmMonthSettlement(confirmRequest, draft.version()))))
        .hasMessage("SETTLEMENT_RECEIPT_REVIEW_REQUIRED");
    assertThat(asActor(ADMIN, () -> settlementQueries.list(SCHOOL, PERIOD)).getFirst().version())
        .isEqualTo(draft.version());
    EngineeringTest.update(
        "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,trace_id) select tenant_id,?,'RECEIPT_CONFIRMED',id,school_id,uuidv7() from funds.receipt where school_id=? and amount in (600,300) and status='CONFIRMED'",
        ADMIN,
        SCHOOL);
    EngineeringTest.update(
        "insert into funds.receipt_review(tenant_id,receipt_id,reviewed_by) select tenant_id,id,? from funds.receipt where school_id=? and amount in (600,300) and status='CONFIRMED'",
        FINANCE,
        SCHOOL);
    var confirmed =
        asActor(
            ADMIN,
            () ->
                settlementCommands.confirm(
                    draft.id(), new ConfirmMonthSettlement(confirmRequest, draft.version())));
    assertThat(confirmed.status()).isEqualTo("CONFIRMED");
    assertThat(confirmed.version()).isEqualTo(draft.version() + 1);
    assertThat(confirmed.confirmedAt()).isNotBlank();
    assertThat(confirmed.confirmedBy()).isEqualTo(ADMIN.toString());

    var replay =
        asActor(
            ADMIN,
            () ->
                settlementCommands.confirm(
                    draft.id(), new ConfirmMonthSettlement(confirmRequest, draft.version())));
    assertThat(replay.status()).isEqualTo("CONFIRMED");
    assertThat(replay.version()).isEqualTo(confirmed.version());

    var again =
        asActor(
            ADMIN,
            () ->
                settlementCommands.confirm(
                    draft.id(),
                    new ConfirmMonthSettlement(UUID.randomUUID(), confirmed.version())));
    assertThat(again.version()).isEqualTo(confirmed.version());

    receipt(STUDENT_A, SCHOOL, "50.00", "2026-10-15", "CONFIRMED");
    var live = asActor(ADMIN, () -> settlementQueries.preview(SCHOOL, PERIOD));
    assertThat(live.collected()).isEqualTo("650.00");
    var frozen = asActor(ADMIN, () -> settlementQueries.list(SCHOOL, PERIOD)).get(0);
    assertThat(frozen.status()).isEqualTo("CONFIRMED");
    assertThat(frozen.collected()).isEqualTo("600.00");
    assertThat(frozen.version()).isEqualTo(confirmed.version());
    assertThat(asActor(ADMIN, () -> auditCount("MONTH_SETTLEMENT_CONFIRMED", SCHOOL)))
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  @Order(4)
  void reopenNeedsIndependentActionReasonAndOpenPeriod() throws Exception {
    var confirmed = asActor(ADMIN, () -> settlementQueries.list(SCHOOL, PERIOD)).get(0);
    assertThat(confirmed.status()).isEqualTo("CONFIRMED");

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        settlementCommands.reopen(
                            confirmed.id(),
                            new ReopenMonthSettlement(UUID.randomUUID(), "重新核对", 42L))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        settlementCommands.reopen(
                            confirmed.id(),
                            new ReopenMonthSettlement(
                                UUID.randomUUID(), " ", confirmed.version()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("重开必须填写原因");
    assertThatThrownBy(
            () ->
                asActor(
                    FINANCE,
                    () ->
                        settlementCommands.reopen(
                            confirmed.id(),
                            new ReopenMonthSettlement(
                                UUID.randomUUID(), "财务想重开", confirmed.version()))))
        .isInstanceOf(AccessDeniedException.class);

    var reopenRequest = UUID.randomUUID();
    var reopened =
        asActor(
            ADMIN,
            () ->
                settlementCommands.reopen(
                    confirmed.id(),
                    new ReopenMonthSettlement(reopenRequest, "客户补交凭证", confirmed.version())));
    assertThat(reopened.status()).isEqualTo("DRAFT");
    assertThat(reopened.confirmedAt()).isNull();
    assertThat(reopened.reopenedBy()).isEqualTo(ADMIN.toString());
    assertThat(reopened.reopenReason()).isEqualTo("客户补交凭证");
    assertThat(reopened.version()).isEqualTo(confirmed.version() + 1);

    var replay =
        asActor(
            ADMIN,
            () ->
                settlementCommands.reopen(
                    confirmed.id(),
                    new ReopenMonthSettlement(reopenRequest, "客户补交凭证", confirmed.version())));
    assertThat(replay.status()).isEqualTo("DRAFT");
    assertThat(replay.version()).isEqualTo(reopened.version());

    var locked =
        asActor(
            ADMIN,
            () ->
                settlementCommands.create(
                    new CreateMonthSettlement(UUID.randomUUID(), SCHOOL, LOCKED_PERIOD)));
    var lockedConfirmed =
        asActor(
            ADMIN,
            () ->
                settlementCommands.confirm(
                    locked.id(), new ConfirmMonthSettlement(UUID.randomUUID(), locked.version())));
    assertThat(lockedConfirmed.status()).isEqualTo("CONFIRMED");
    asActor(
        ADMIN,
        () -> periodCommands.lock(SCHOOL, new LockPeriod(SCHOOL, LOCKED_PERIOD, "月末结账", null)));

    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        settlementCommands.reopen(
                            locked.id(),
                            new ReopenMonthSettlement(
                                UUID.randomUUID(), "锁月后重开", lockedConfirmed.version()))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");
    assertThat(asActor(ADMIN, () -> auditCount("MONTH_SETTLEMENT_REOPENED", SCHOOL)))
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  @Order(5)
  void permissionsAndCrossSchoolScopeAreEnforced() {
    assertThatThrownBy(() -> asActor(FINANCE, () -> settlementQueries.preview(SCHOOL_B, PERIOD)))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该学校的月结查看权限");
    assertThatThrownBy(
            () ->
                asActor(
                    FINANCE,
                    () ->
                        settlementCommands.create(
                            new CreateMonthSettlement(UUID.randomUUID(), SCHOOL_B, PERIOD))))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该学校的月结维护权限");
    assertThatThrownBy(() -> asActor(NOBODY, () -> settlementQueries.preview(SCHOOL, PERIOD)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(NOBODY, () -> settlementQueries.preview(SCHOOL_B, PERIOD)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        settlementCommands.create(
                            new CreateMonthSettlement(UUID.randomUUID(), SCHOOL, "2026-12"))))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该动作权限");

    var financeRead = asActor(FINANCE, () -> settlementQueries.preview(SCHOOL, PERIOD));
    assertThat(financeRead.collected()).isEqualTo("650.00");
  }

  @Test
  @Order(6)
  void httpRoutesPublishContractAndEnforceAuth() throws Exception {
    var anonymous = client();
    var unauthorized =
        anonymous.send(
            get("/api/finance/month-settlements/preview?schoolId=" + SCHOOL + "&period=" + PERIOD),
            HttpResponse.BodyHandlers.ofString());
    assertThat(unauthorized.statusCode()).isEqualTo(401);

    var admin = login(loginName("settle-admin"));
    var previewResponse =
        admin
            .client()
            .send(
                get(
                    "/api/finance/month-settlements/preview?schoolId="
                        + SCHOOL
                        + "&period="
                        + PERIOD),
                HttpResponse.BodyHandlers.ofString());
    assertThat(previewResponse.statusCode()).isEqualTo(200);
    var previewJson = mapper.readTree(previewResponse.body());
    assertThat(previewJson.get("collected").asText()).isEqualTo("650.00");

    var listResponse =
        admin
            .client()
            .send(
                get("/api/finance/month-settlements?schoolId=" + SCHOOL + "&period=" + PERIOD),
                HttpResponse.BodyHandlers.ofString());
    assertThat(listResponse.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(listResponse.body()).size()).isEqualTo(1);

    var createRequest = UUID.randomUUID();
    var createBody =
        "{\"requestId\":\""
            + createRequest
            + "\",\"schoolId\":\""
            + SCHOOL
            + "\",\"period\":\"2026-08\"}";
    var created =
        admin
            .client()
            .send(
                post("/api/finance/month-settlements", createBody, admin.csrf()),
                HttpResponse.BodyHandlers.ofString());
    assertThat(created.statusCode()).isEqualTo(201);
    var createdId = mapper.readTree(created.body()).get("id").asText();
    var replay =
        admin
            .client()
            .send(
                post("/api/finance/month-settlements", createBody, admin.csrf()),
                HttpResponse.BodyHandlers.ofString());
    assertThat(replay.statusCode()).isEqualTo(201);
    assertThat(mapper.readTree(replay.body()).get("id").asText()).isEqualTo(createdId);

    var lockedExpense =
        "{\"requestId\":\""
            + UUID.randomUUID()
            + "\",\"schoolId\":\""
            + SCHOOL
            + "\",\"category\":\"RENT\",\"amount\":\"100.00\",\"occurredOn\":\""
            + LOCKED_PERIOD
            + "-02\"}";
    var blocked =
        admin
            .client()
            .send(
                post("/api/finance/expenses", lockedExpense, admin.csrf()),
                HttpResponse.BodyHandlers.ofString());
    assertThat(blocked.statusCode()).isEqualTo(409);
    assertThat(mapper.readTree(blocked.body()).get("code").asText()).isEqualTo("PERIOD_LOCKED");

    var recordedExpense =
        "{\"requestId\":\""
            + UUID.randomUUID()
            + "\",\"schoolId\":\""
            + SCHOOL
            + "\",\"category\":\"PROMOTION\",\"amount\":\"180.00\",\"occurredOn\":\"2026-09-10\"}";
    var recorded =
        admin
            .client()
            .send(
                post("/api/finance/expenses", recordedExpense, admin.csrf()),
                HttpResponse.BodyHandlers.ofString());
    assertThat(recorded.statusCode()).isEqualTo(201);
    assertThat(mapper.readTree(recorded.body()).get("categoryLabel").asText()).isEqualTo("推广");

    var summary =
        admin
            .client()
            .send(
                get(
                    "/api/finance/expenses/summary?schoolId="
                        + SCHOOL
                        + "&from=2026-09-01&to=2026-09-30&groupBy=CATEGORY"),
                HttpResponse.BodyHandlers.ofString());
    assertThat(summary.statusCode()).isEqualTo(200);
    var summaryJson = mapper.readTree(summary.body());
    assertThat(summaryJson.get("total").asText()).isEqualTo("180.00");
    assertThat(summaryJson.get("count").asLong()).isEqualTo(1);

    var viewer = login(loginName("settle-viewer"));
    var forbidden =
        viewer
            .client()
            .send(
                post(
                    "/api/finance/month-settlements",
                    "{\"requestId\":\""
                        + UUID.randomUUID()
                        + "\",\"schoolId\":\""
                        + SCHOOL
                        + "\",\"period\":\"2026-07\"}",
                    viewer.csrf()),
                HttpResponse.BodyHandlers.ofString());
    assertThat(forbidden.statusCode()).isEqualTo(403);

    var openapi = admin.client().send(get("/v3/api-docs"), HttpResponse.BodyHandlers.ofString());
    assertThat(openapi.statusCode()).isEqualTo(200);
    var paths = mapper.readTree(openapi.body()).path("paths");
    assertThat(paths.has("/api/finance/month-settlements")).isTrue();
    assertThat(paths.has("/api/finance/month-settlements/preview")).isTrue();
    assertThat(paths.has("/api/finance/month-settlements/{id}/confirm")).isTrue();
    assertThat(paths.has("/api/finance/month-settlements/{id}/reopen")).isTrue();
    assertThat(paths.has("/api/finance/expenses")).isTrue();
    assertThat(paths.has("/api/finance/expenses/summary")).isTrue();
    assertThat(paths.has("/api/finance/expenses/export")).isTrue();
    assertThat(paths.has("/api/finance/expenses/{id}/void")).isTrue();
    var schemas = mapper.readTree(openapi.body()).path("components").path("schemas");
    assertThat(schemas.has("MonthSettlementView")).isTrue();
    assertThat(schemas.has("MonthSettlementPreview")).isTrue();
    assertThat(schemas.has("ExpenseView")).isTrue();
    assertThat(schemas.has("ExpenseSummary")).isTrue();
    assertThat(schemas.has("ExpenseReport")).isTrue();
  }

  @Test
  @Order(20)
  void previewThenNewReceiptAndConcurrentWithdrawalCannotLeaveConfirmedMonthPending()
      throws Exception {
    var period = "2026-07";
    var draft =
        asActor(
            ADMIN,
            () ->
                settlementCommands.create(
                    new CreateMonthSettlement(UUID.randomUUID(), SCHOOL, period)));
    receipt(STUDENT_A, SCHOOL, "42.00", "2026-07-12", "CONFIRMED");
    var cmd = new ConfirmMonthSettlement(UUID.randomUUID(), draft.version());
    assertThatThrownBy(() -> asActor(ADMIN, () -> settlementCommands.confirm(draft.id(), cmd)))
        .hasMessage("SETTLEMENT_RECEIPT_REVIEW_REQUIRED");
    EngineeringTest.update(
        "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,trace_id) select tenant_id,?,'RECEIPT_CONFIRMED',id,school_id,uuidv7() from funds.receipt where school_id=? and amount=42",
        ADMIN,
        SCHOOL);
    var id =
        asActor(FINANCE, () -> receiptQueries.details(SCHOOL, "2026-07-12", "2026-07-12"))
            .getFirst()
            .receiptId();
    asActor(
        FINANCE,
        () ->
            receiptCommands.confirmBatch(
                new org.teraschool.funds.api.ConfirmReceiptReviews(
                    UUID.randomUUID(), List.of(id))));
    var at =
        asActor(FINANCE, () -> receiptQueries.details(SCHOOL, "2026-07-12", "2026-07-12"))
            .getFirst()
            .reviewedAt();
    var withdraw =
        new org.teraschool.funds.api.WithdrawReceiptReview(UUID.randomUUID(), id, at, "凭证待复核");
    var barrier = new java.util.concurrent.CyclicBarrier(2);
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var closing =
          pool.submit(
              () -> {
                barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                try {
                  asActor(ADMIN, () -> settlementCommands.confirm(draft.id(), cmd));
                  return "closed";
                } catch (PeriodConflict ex) {
                  return ex.getMessage();
                }
              });
      var undo =
          pool.submit(
              () -> {
                barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                try {
                  asActor(FINANCE, () -> receiptCommands.withdraw(withdraw));
                  return "withdrawn";
                } catch (org.teraschool.funds.api.FundsConflict ex) {
                  return ex.getMessage();
                }
              });
      var closed = closing.get(30, java.util.concurrent.TimeUnit.SECONDS);
      var undone = undo.get(30, java.util.concurrent.TimeUnit.SECONDS);
      if ("closed".equals(closed)) assertThat(undone).isEqualTo("RECEIPT_REVIEW_CLOSED");
      else {
        assertThat(closed).isEqualTo("SETTLEMENT_RECEIPT_REVIEW_REQUIRED");
        assertThat(undone).isEqualTo("withdrawn");
        asActor(
            FINANCE,
            () ->
                receiptCommands.confirmBatch(
                    new org.teraschool.funds.api.ConfirmReceiptReviews(
                        UUID.randomUUID(), List.of(id))));
        asActor(ADMIN, () -> settlementCommands.confirm(draft.id(), cmd));
      }
    }
    var result = asActor(ADMIN, () -> settlementQueries.preview(SCHOOL, period));
    assertThat(result.pendingReceiptCount()).isZero();
    assertThat(result.settlement().collected()).isEqualTo("42.00");
    assertThat(result.settlement().status()).isEqualTo("CONFIRMED");
  }

  private static final JsonMapper mapper = JsonMapper.builder().build();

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

  private long auditCount(String action, UUID schoolId) {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.period_event where tenant_id=? and school_id=? and action=?")) {
      s.setObject(1, TENANT);
      s.setObject(2, schoolId);
      s.setString(3, action);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    } catch (Exception error) {
      throw new RuntimeException(error);
    }
  }

  private static String loginName(String base) {
    return base + "-" + TENANT.toString().substring(0, 8);
  }

  private static void grant(UUID account, UUID schoolId, String... actions) throws Exception {
    for (var action : actions)
      EngineeringTest.update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          account,
          TENANT,
          schoolId,
          action);
  }

  private static void student(UUID id, UUID schoolId, UUID campusId, String no) throws Exception {
    EngineeringTest.update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id)"
            + " values (?,?,?,'月结学员','FEMALE',?,?)",
        id,
        TENANT,
        no,
        schoolId,
        campusId);
  }

  private static void enrollment(
      UUID id,
      UUID schoolId,
      UUID campusId,
      UUID studentId,
      String price,
      String hours,
      String createdAt)
      throws Exception {
    EngineeringTest.update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,settlement_mode,status,"
            + "campus_id,created_at) values (?,?,?,?,?,?,'月结课程','月结产品',?::numeric,?::numeric,0,"
            + "'ACTIVE',?,cast(? as timestamptz))",
        id,
        TENANT,
        schoolId,
        studentId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        price,
        hours,
        campusId,
        createdAt);
  }

  private static void charge(UUID enrollmentId, String kind, String amount, String createdAt)
      throws Exception {
    EngineeringTest.update(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,created_at)"
            + " values (?,?,?,?::numeric,cast(? as timestamptz))",
        TENANT,
        enrollmentId,
        kind,
        amount,
        createdAt);
  }

  private static void receipt(
      UUID studentId, UUID schoolId, String amount, String occurredOn, String status)
      throws Exception {
    EngineeringTest.update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,"
            + "status,method_label_snapshot,purpose,purpose_label_snapshot)"
            + " values (?,?,?,?,?::numeric,'CASH',?,?,'现金','UNSPECIFIED','未指定')",
        UUID.randomUUID(),
        TENANT,
        schoolId,
        studentId,
        amount,
        LocalDate.parse(occurredOn),
        status);
  }

  private static void refund(
      UUID studentId, UUID schoolId, UUID enrollmentId, String amount, String paidAt)
      throws Exception {
    var reservationId = UUID.randomUUID();
    EngineeringTest.update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id)"
            + " values (?,?,?,?::numeric,'SETTLED',?)",
        reservationId,
        TENANT,
        studentId,
        amount,
        UUID.randomUUID());
    EngineeringTest.update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,"
            + "reservation_id,amount,status,paid_at) values (?,?,?,?,?,?,?::numeric,'PAID',"
            + "cast(? as timestamptz))",
        UUID.randomUUID(),
        TENANT,
        schoolId,
        studentId,
        enrollmentId,
        reservationId,
        amount,
        paidAt);
  }

  private static void consumption(UUID enrollmentId, String hours, String amount, String postedAt)
      throws Exception {
    EngineeringTest.update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,hours,amount,settlement_mode,"
            + "price_snapshot,hours_snapshot,source,opening_occurred_on,posted_at) values"
            + " (?,?,?,?::numeric,?::numeric,0,0,0,'OPENING',"
            + "cast(? as date),cast(? as timestamptz))",
        UUID.randomUUID(),
        TENANT,
        enrollmentId,
        hours,
        amount,
        LocalDate.parse(postedAt.substring(0, 10)),
        postedAt);
  }

  private static void hoursCancellation(
      UUID enrollmentId, String hours, String amount, String appliedAt) throws Exception {
    EngineeringTest.update(
        "insert into enrollment.hours_cancellation(id,tenant_id,enrollment_id,hours,amount,reason,"
            + "applied_at) values (?,?,?,?::numeric,?::numeric,'退课时',cast(? as timestamptz))",
        UUID.randomUUID(),
        TENANT,
        enrollmentId,
        hours,
        amount,
        appliedAt);
  }

  private static HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL))
        .build();
  }

  private record Session(HttpClient client, String csrf) {}

  private Session login(String login) throws Exception {
    var client = client();
    var csrfResponse = client.send(get("/api/session/csrf"), HttpResponse.BodyHandlers.ofString());
    assertThat(csrfResponse.statusCode()).isEqualTo(200);
    var csrf = mapper.readTree(csrfResponse.body()).get("token").asText();
    var body =
        "username="
            + URLEncoder.encode(login, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
    var loginResponse =
        client.send(
            HttpRequest.newBuilder(uri("/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(loginResponse.statusCode()).isEqualTo(204);
    // 登录会轮换会话，CSRF 令牌必须重新获取后再提交。
    var rotated = client.send(get("/api/session/csrf"), HttpResponse.BodyHandlers.ofString());
    assertThat(rotated.statusCode()).isEqualTo(200);
    return new Session(client, mapper.readTree(rotated.body()).get("token").asText());
  }

  private HttpRequest get(String path) {
    return HttpRequest.newBuilder(uri(path)).GET().build();
  }

  private HttpRequest post(String path, String body, String csrf) {
    return HttpRequest.newBuilder(uri(path))
        .header("Content-Type", "application/json")
        .header("X-CSRF-TOKEN", csrf)
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
  }

  private URI uri(String path) {
    return URI.create("http://127.0.0.1:" + port + path);
  }
}
