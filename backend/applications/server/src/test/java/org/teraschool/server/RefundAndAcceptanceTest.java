package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.util.*;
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
import org.teraschool.teaching.api.*;
import tools.jackson.databind.json.JsonMapper;

/** 退款与首个闭环验收：退课时 → 退到账户 → 现金退出两步，以及 SC01 S0–S7 逐阶段对账。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RefundAndAcceptanceTest {
  @Autowired ApprovalWorkbenchQueries workbench;

  private void assertPayment(CashRefundView task, String expected) {
    var reader = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_AUDIT");
    var row = asActor(reader, () -> workbench.timeline(task.approvalId()).request());
    assertThat(row.paymentStatus()).isEqualTo(expected);
    assertThat(row.payments().getFirst().refundId()).isEqualTo(task.id());
  }

  @org.springframework.beans.factory.annotation.Autowired
  org.teraschool.approval.api.ApprovalCommands cashApprovals;

  static final UUID TENANT = UUID.randomUUID(),
      OTHER_TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      APPLIER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;
  @Autowired FundsCommands funds;
  @Autowired FundsQueries fundsQueries;
  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries teachingQueries;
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
        "退款机构甲",
        OTHER_TENANT,
        "退款机构乙");
    for (var id : new UUID[] {SCHOOL, OTHER_SCHOOL})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          id,
          TENANT,
          id,
          id.equals(SCHOOL) ? "退款学校甲" : "退款学校乙");
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'退款课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'退款产品',1)",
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
    for (var entry : Map.of(OPS, "refund-ops", APPLIER, "refund-applier").entrySet())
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
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD",
          "LESSON_CLOSE",
          "REFUND_READ",
          "REFUND_APPLY",
          "REFUND_RECONCILE",
          "REFUND_EXECUTE",
          "REFUND_CANCEL",
          "REFUND_PAY"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    for (var action : new String[] {"REFUND_READ", "REFUND_APPLY"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          APPLIER,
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
          "S7" + id.toString().replace("-", "").substring(0, 6),
          "退款学员" + id.toString().substring(0, 4),
          "FEMALE",
          SCHOOL);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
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

  Receipt receipt(UUID student, String amount) {
    return asActor(
        OPS,
        () ->
            funds.createReceipt(
                new CreateReceipt(
                    UUID.randomUUID(), SCHOOL, student, amount, "CASH", "2026-02-10")));
  }

  void consumedLesson(EnrollmentView enrollment) {
    var classView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "退款班" + UUID.randomUUID())));
    activateTestClass(classView.id());
    asActor(OPS, () -> teaching.addMember(classView.id(), new AddClassMember(enrollment.id())));
    var draft =
        asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classView.id(),
                        "2026-03-02",
                        "09:00",
                        "10:00",
                        "教师" + UUID.randomUUID(),
                        "教室" + UUID.randomUUID(),
                        "第一课",
                        "1.00")));
    var published =
        asActor(OPS, () -> teaching.publishLesson(draft.id(), new LessonVersion(draft.version())));
    var confirmed =
        asActor(
            OPS,
            () ->
                teaching.confirmAttendance(
                    published.id(),
                    new ConfirmAttendance(
                        published.version(),
                        List.of(new AttendanceInput(enrollment.id(), "PRESENT")))));
    asActor(
        OPS, () -> teaching.closeLesson(confirmed.id(), new LessonVersion(confirmed.version())));
  }

  RefundResult cancelHours(EnrollmentView enrollment, String hours, UUID actor) {
    return asActor(
        actor,
        () ->
            funds.cancelHoursAndReturnToAccount(
                enrollment.id(),
                new CancelHoursAndReturnCommand(UUID.randomUUID(), hours, "部分退课", null)));
  }

  CashRefundView prepare(EnrollmentView enrollment, String amount) {
    return asActor(
        OPS,
        () ->
            funds.prepareCashRefund(
                new PrepareCashRefund(
                    UUID.randomUUID(),
                    enrollment.id(),
                    amount,
                    RefundFixture.approved(
                        cashApprovals, TENANT, SCHOOL, enrollment.id(), amount))));
  }

  CashRefundView pay(CashRefundView refund, String reference) {
    var executing =
        "PREPARED".equals(refund.status())
            ? executePayment(refund, RefundFixture.user(TENANT, SCHOOL, "REFUND_EXECUTE"))
            : refund;
    return asActor(
        OPS,
        () ->
            funds.confirmCashRefundPaid(
                executing.id(),
                new ConfirmCashRefund(
                    executing.version(), reference, null, java.time.OffsetDateTime.now())));
  }

  CashRefundView executePayment(CashRefundView refund, UUID actor) {
    return asActor(
        actor,
        () ->
            funds.confirmCashRefundPaid(
                refund.id(), new ConfirmCashRefund(refund.version(), "付款任务1", "EXECUTE")));
  }

  @Test
  void executorCannotConfirmEvenWithBothActions() {
    var student = freshStudent();
    var e = activeEnrollment(student);
    var r = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(r.id(), e.id(), "1000")));
    cancelHours(e, "2", OPS);
    var task = prepare(e, "200");
    var executing = executePayment(task, OPS);
    assertThatThrownBy(() -> pay(executing, "本人确认")).hasMessage("REFUND_ROLE_CONFLICT");
    assertThatThrownBy(() -> executePayment(task, OPS)).hasMessage("VERSION_CONFLICT");
    var confirmer = RefundFixture.user(TENANT, SCHOOL, "REFUND_PAY");
    assertThatThrownBy(
            () ->
                asActor(
                    confirmer,
                    () ->
                        funds.cancelCashRefund(
                            executing.id(), new FundsVersion(executing.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> executePayment(executing, confirmer))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var failed =
        asActor(
            confirmer,
            () ->
                funds.confirmCashRefundPaid(
                    task.id(), new ConfirmCashRefund(executing.version(), "被拒", "FAILED")));
    assertThat(failed.status()).isEqualTo("FAILED");
    assertPayment(task, "FAILED");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).reserved()).isEqualTo("200.00");
    var retry = executePayment(failed, OPS);
    assertPayment(task, "EXECUTING");
    assertThat(
            asActor(
                    confirmer,
                    () ->
                        funds.confirmCashRefundPaid(
                            task.id(),
                            new ConfirmCashRefund(
                                retry.version(), "支付成功", null, java.time.OffsetDateTime.now())))
                .status())
        .isEqualTo("PAID");
    assertPayment(task, "PAID");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).total()).isEqualTo("0.00");
  }

  @Test
  void fullAcceptanceS0ToS7() {
    // S0：报名登记，冻结 1000.00 / 10.00 课时，原始应收 1000.00。
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    assertThat(enrollment.price()).isEqualTo("1000.00");
    assertThat(enrollment.hours()).isEqualTo("10.00");
    assertThat(enrollment.netAmount()).isEqualTo("1000.00");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).total()).isEqualTo("0.00");
    assertThat(asActor(OPS, () -> fundsQueries.outstanding(enrollment.id()))).isEqualTo("1000.00");

    // S1：确认收款 1000.00，全部成为可用余额。
    var receipt = receipt(student, "1000");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).total()).isEqualTo("1000.00");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("1000.00");

    // S2：全额分配给报名，账户清零、未收为 0。
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).total()).isEqualTo("0.00");
    assertThat(asActor(OPS, () -> fundsQueries.outstanding(enrollment.id()))).isEqualTo("0.00");

    // S3–S4：一节课关闭，固化 1.00 课时 / 100.00 元。
    consumedLesson(enrollment);
    var afterConsumption = asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id()));
    assertThat(afterConsumption.consumedHours()).isEqualTo("1.00");
    assertThat(afterConsumption.consumedAmount()).isEqualTo("100.00");
    assertThat(afterConsumption.remainingHours()).isEqualTo("9.00");

    // S5：退 2 课时 200.00 元，先回学员账户；净应收 800.00，分配调整到 800.00。
    var refund = cancelHours(enrollment, "2.00", OPS);
    assertThat(refund.hours()).isEqualTo("2.00");
    assertThat(refund.amount()).isEqualTo("200.00");
    assertThat(refund.netAmount()).isEqualTo("800.00");
    assertThat(refund.allocated()).isEqualTo("800.00");
    assertThat(refund.balanceTotal()).isEqualTo("200.00");
    assertThat(refund.balanceAvailable()).isEqualTo("200.00");
    assertThat(asActor(OPS, () -> fundsQueries.outstanding(enrollment.id()))).isEqualTo("0.00");
    var afterRefund = asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id()));
    assertThat(afterRefund.cancelledHours()).isEqualTo("2.00");
    assertThat(afterRefund.remainingHours()).isEqualTo("7.00");
    // 购买 10 = 已消耗 1 + 已退 2 + 剩余 7
    assertThat(afterRefund.consumedHours()).isEqualTo("1.00");

    // S6：准备现金退款 200.00，冻结后可用为 0，账户总额不变。
    var prepared = prepare(enrollment, "200.00");
    assertThat(prepared.status()).isEqualTo("PREPARED");
    var frozen = asActor(OPS, () -> fundsQueries.balance(student));
    assertThat(frozen.total()).isEqualTo("200.00");
    assertThat(frozen.reserved()).isEqualTo("200.00");
    assertThat(frozen.available()).isEqualTo("0.00");

    // S7：确认已实际支付，核销冻结、账户清零、记现金退出。
    var paid = pay(prepared, "CASH-2026-0001");
    assertThat(paid.status()).isEqualTo("PAID");
    assertThat(paid.reference()).isEqualTo("CASH-2026-0001");
    var settled = asActor(OPS, () -> fundsQueries.balance(student));
    assertThat(settled.total()).isEqualTo("0.00");
    assertThat(settled.reserved()).isEqualTo("0.00");
    assertThat(settled.available()).isEqualTo("0.00");
    assertThat(asActor(OPS, () -> fundsQueries.cashRefunds(enrollment.id()))).hasSize(1);
  }

  @Test
  void cancellationRejectsMoreThanRefundable() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    assertThatThrownBy(() -> cancelHours(enrollment, "11.00", OPS))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("HOURS_EXCEED_REFUNDABLE");
    // 消耗 1 课时后可退 9；再退 9.5 会被拒。
    consumedLesson(enrollment);
    assertThatThrownBy(() -> cancelHours(enrollment, "9.50", OPS))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("HOURS_EXCEED_REFUNDABLE");
    assertThatThrownBy(() -> cancelHours(enrollment, "9.00", OPS)).hasMessage("APPROVAL_REQUIRED");
    var approval =
        RefundFixture.approved(
            cashApprovals, TENANT, SCHOOL, enrollment.id(), "900", "REFUND_HOURS", null, "9");
    assertThat(
            asActor(
                    OPS,
                    () ->
                        funds.cancelHoursAndReturnToAccount(
                            enrollment.id(),
                            new CancelHoursAndReturnCommand(
                                UUID.randomUUID(), "9", "尾款结清", approval)))
                .netAmount())
        .isEqualTo("100.00");
  }

  @Test
  void partialPaymentOnlyReducesReceivable() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "500");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "500")));
    var refund = cancelHours(enrollment, "2.00", OPS);
    // 只收了 500：退课时只减少应收，不产生账户余额。
    assertThat(refund.netAmount()).isEqualTo("800.00");
    assertThat(refund.allocated()).isEqualTo("500.00");
    assertThat(refund.balanceTotal()).isEqualTo("0.00");
    assertThat(asActor(OPS, () -> fundsQueries.outstanding(enrollment.id()))).isEqualTo("300.00");
  }

  @Test
  void prepareRequiresAvailableBalance() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    // 账户已全部用于报名，没有可用余额。
    assertThatThrownBy(() -> prepare(enrollment, "200.00"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("INSUFFICIENT_AVAILABLE");
    cancelHours(enrollment, "2.00", OPS);
    var prepared = prepare(enrollment, "200.00");
    assertThat(prepared.amount()).isEqualTo("200.00");
    var original = asActor(OPS, () -> funds.hoursReversals(enrollment.id())).getFirst().id();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.advanceHours(
                            enrollment.id(),
                            original,
                            new HoursReversal.ReversalStep("SUBMIT", "冻结期间冲正"))))
        .hasMessage("REVERSAL_PAYMENT_BLOCKED");
    // 冻结已占满可用余额，再准备一笔会被拒。
    assertThatThrownBy(() -> prepare(enrollment, "100.00"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("INSUFFICIENT_AVAILABLE");
  }

  @Test
  void cancellingRefundReleasesReservation() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    cancelHours(enrollment, "2.00", OPS);
    var prepared = prepare(enrollment, "200.00");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("0.00");
    var cancelled =
        asActor(
            OPS, () -> funds.cancelCashRefund(prepared.id(), new FundsVersion(prepared.version())));
    assertThat(cancelled.status()).isEqualTo("CANCELLED");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("200.00");
    assertThatThrownBy(() -> pay(cancelled, "CASH-X"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("CASH_REFUND_NOT_PREPARED");
  }

  @Test
  void payingNeedsSeparatePermission() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    cancelHours(enrollment, "2.00", OPS);
    var prepared = prepare(enrollment, "200.00");
    assertThatThrownBy(
            () ->
                asActor(
                    APPLIER,
                    () ->
                        funds.confirmCashRefundPaid(
                            prepared.id(),
                            new ConfirmCashRefund(
                                prepared.version(),
                                "CASH-Y",
                                null,
                                java.time.OffsetDateTime.now()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void cancellationRetryIsIdempotent() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var requestId = UUID.randomUUID();
    var command = new CancelHoursAndReturnCommand(requestId, "2.00", "重试", null);
    var first = asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), command));
    var second = asActor(OPS, () -> funds.cancelHoursAndReturnToAccount(enrollment.id(), command));
    assertThat(second.balanceTotal()).isEqualTo(first.balanceTotal());
    var reconciliation = asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id()));
    assertThat(reconciliation.cancelledHours()).isEqualTo("2.00");
    // 同请求号换参数被拒。
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.cancelHoursAndReturnToAccount(
                            enrollment.id(),
                            new CancelHoursAndReturnCommand(requestId, "1.00", "重试", null))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void crossTenantWriteRejectedByRls() {
    assertThatThrownBy(
            () ->
                tx.execute(
                    OTHER_TENANT,
                    () ->
                        sql.execute(
                            "insert into funds.cash_refund(tenant_id,school_id,student_id,enrollment_id,"
                                + "reservation_id,amount) values (?,?,?,?,?,10.00)",
                            TENANT,
                            SCHOOL,
                            UUID.randomUUID(),
                            UUID.randomUUID(),
                            UUID.randomUUID())))
        .satisfies(
            error -> {
              Throwable cause = error;
              while (cause.getCause() != null) cause = cause.getCause();
              assertThat(cause).isInstanceOf(java.sql.SQLException.class);
              assertThat(((java.sql.SQLException) cause).getSQLState()).isEqualTo("42501");
            });
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> post(HttpClient client, String path, String body, String token)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header(
                "Content-Type",
                path.endsWith("login") ? "application/x-www-form-urlencoded" : "application/json");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void httpSecondEntryRunsTheRefundSteps() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    var csrf = json.readTree(get(client, "/api/session/csrf").body());
    assertThat(
            post(
                    client,
                    "/api/session/login",
                    "username=refund-ops&password=" + PASSWORD,
                    csrf.get("token").asText())
                .statusCode())
        .isEqualTo(204);
    var token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var cancelBody =
        json.writeValueAsString(
            new CancelHoursAndReturnCommand(UUID.randomUUID(), "2.00", "接口退课时", null));
    var cancelled =
        post(
            client,
            "/api/funds/enrollments/" + enrollment.id() + "/cancel-hours",
            cancelBody,
            token);
    assertThat(cancelled.statusCode()).isEqualTo(200);
    var refundResult = json.readTree(cancelled.body());
    assertThat(refundResult.get("amount").asText()).isEqualTo("200.00");
    assertThat(refundResult.get("balanceAvailable").asText()).isEqualTo("200.00");
    var prepareBody =
        json.writeValueAsString(
            new PrepareCashRefund(
                UUID.randomUUID(),
                enrollment.id(),
                "200.00",
                RefundFixture.approved(cashApprovals, TENANT, SCHOOL, enrollment.id(), "200.00")));
    var prepared = post(client, "/api/funds/refunds", prepareBody, token);
    assertThat(prepared.statusCode()).isEqualTo(201);
    var refundId = json.readTree(prepared.body()).get("id").asText();
    var oldBody =
        json.writeValueAsString(
            new ConfirmCashRefund(
                json.readTree(prepared.body()).get("version").asLong(),
                "旧入口",
                null,
                java.time.OffsetDateTime.now()));
    assertThat(
            post(client, "/api/funds/refunds/" + refundId + "/confirm", oldBody, token)
                .statusCode())
        .isEqualTo(409);
    var execution =
        executePayment(
            json.readValue(prepared.body(), CashRefundView.class),
            RefundFixture.user(TENANT, SCHOOL, "REFUND_EXECUTE"));
    var confirmBody =
        json.writeValueAsString(
            new ConfirmCashRefund(
                execution.version(), "CASH-2026-0002", null, java.time.OffsetDateTime.now()));
    var paid = post(client, "/api/funds/refunds/" + refundId + "/confirm", confirmBody, token);
    assertThat(paid.statusCode()).isEqualTo(200);
    assertThat(json.readTree(paid.body()).get("status").asText()).isEqualTo("PAID");
    var balance = json.readTree(get(client, "/api/funds/balance?studentId=" + student).body());
    assertThat(balance.get("total").asText()).isEqualTo("0.00");
    assertThat(balance.get("reserved").asText()).isEqualTo("0.00");
  }

  @Test
  void paymentChecksPaymentMonthAndPreservesOriginalReceipt() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var original = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(original.id(), enrollment.id(), "1000")));
    var current = java.time.YearMonth.now().toString();
    var lock =
        "insert into finance.period(tenant_id,school_id,period,status) values (?,?,?,'LOCKED')";
    var remove = "delete from finance.period where tenant_id=? and school_id=? and period=?";
    update(lock, TENANT, SCHOOL, "2026-02");
    try {
      cancelHours(enrollment, "2.00", OPS);
      var prepared = prepare(enrollment, "200");
      update(lock, TENANT, SCHOOL, current);
      try {
        assertThatThrownBy(() -> pay(prepared, "cash-001")).hasMessage("PERIOD_LOCKED");
      } finally {
        update(remove, TENANT, SCHOOL, current);
      }
      assertThat(pay(prepared, "cash-001").status()).isEqualTo("PAID");
    } finally {
      update(remove, TENANT, SCHOOL, "2026-02");
    }
  }

  @Test
  void uncertainResultRetainsHoldUntilReconciliation() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    cancelHours(enrollment, "2", OPS);
    var prepared = prepare(enrollment, "200");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.confirmCashRefundPaid(
                            prepared.id(),
                            new ConfirmCashRefund(
                                prepared.version(), "绕过执行", null, java.time.OffsetDateTime.now()))))
        .hasMessage("REFUND_RESULT_INVALID");
    var executing = executePayment(prepared, RefundFixture.user(TENANT, SCHOOL, "REFUND_EXECUTE"));
    assertThat(executing.status()).isEqualTo("EXECUTING");
    assertThatThrownBy(() -> executePayment(executing, OPS)).hasMessage("REFUND_RESULT_INVALID");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.cancelCashRefund(
                            executing.id(), new FundsVersion(executing.version()))))
        .hasMessage("REFUND_CANCEL_BLOCKED");
    var unknown =
        asActor(
            OPS,
            () ->
                funds.confirmCashRefundPaid(
                    executing.id(),
                    new ConfirmCashRefund(executing.version(), "回单待确认", "UNKNOWN")));
    assertThat(unknown.status()).isEqualTo("UNKNOWN");
    assertPayment(prepared, "UNKNOWN");
    assertThatThrownBy(() -> pay(unknown, "重复")).hasMessage("REFUND_RESULT_UNKNOWN");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.cancelCashRefund(unknown.id(), new FundsVersion(unknown.version()))))
        .hasMessage("REFUND_CANCEL_BLOCKED");
    var actual =
        java.time.YearMonth.now(java.time.ZoneId.of("Asia/Shanghai"))
            .atDay(1)
            .atStartOfDay(java.time.ZoneId.of("Asia/Shanghai"))
            .minusSeconds(1)
            .toOffsetDateTime();
    var month = java.time.YearMonth.from(actual).toString();
    java.util.function.Function<java.time.OffsetDateTime, CashRefundView> confirm =
        when ->
            asActor(
                OPS,
                () ->
                    funds.confirmCashRefundPaid(
                        unknown.id(),
                        new ConfirmCashRefund(unknown.version(), "回单001", "VERIFIED_PAID", when)));
    assertThatThrownBy(() -> confirm.apply(null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> confirm.apply(java.time.OffsetDateTime.now().plusDays(1)))
        .hasMessage("REFUND_PAYMENT_TIME_INVALID");
    assertThatThrownBy(() -> confirm.apply(actual)).hasMessage("REFUND_PAYMENT_TIME_INVALID");
    update(
        "update funds.cash_refund set prepared_at=?::timestamptz where id=?",
        actual.minusHours(1).toString(),
        unknown.id());
    update(
        "update funds.refund_result_event set created_at=?::timestamptz where refund_id=? and result='EXECUTE'",
        actual.minusMinutes(1).toString(),
        unknown.id());
    update(
        "insert into finance.period(tenant_id,school_id,period,status) values (?,?,?,'LOCKED')",
        TENANT,
        SCHOOL,
        month);
    try {
      assertThatThrownBy(() -> confirm.apply(actual)).hasMessage("PERIOD_LOCKED");
    } finally {
      update(
          "delete from finance.period where tenant_id=? and school_id=? and period=?",
          TENANT,
          SCHOOL,
          month);
    }
    var paid = confirm.apply(actual);
    assertThat(java.time.Instant.parse(paid.paidAt())).isEqualTo(actual.toInstant());
    assertThat(java.time.Instant.parse(paid.confirmedAt())).isAfter(actual.toInstant());
    assertThat(paid.status()).isEqualTo("PAID");
    assertThatThrownBy(() -> pay(paid, "重复")).hasMessage("CASH_REFUND_NOT_PREPARED");
  }

  @Test
  void multiSourceSubmissionAndWithdrawalAreAtomic() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var a = receipt(student, "500");
    var b = receipt(student, "500");
    for (var r : List.of(a, b))
      asActor(OPS, () -> funds.allocate(new AllocateReceipt(r.id(), enrollment.id(), "500")));
    cancelHours(enrollment, "6", OPS);
    var applicant = RefundFixture.user(TENANT, SCHOOL, "REFUND_APPLY");
    var bad =
        new CreateApprovalRequest(
            UUID.randomUUID(),
            enrollment.id(),
            "CASH_REFUND",
            "200",
            "核验",
            null,
            null,
            null,
            null,
            null,
            List.of(
                new CreateApprovalRequest.RefundSource(a.id(), "50"),
                new CreateApprovalRequest.RefundSource(b.id(), "50")),
            "家长");
    assertThatThrownBy(() -> asActor(applicant, () -> cashApprovals.request(bad)))
        .hasMessage("REFUND_SOURCE_TOTAL_MISMATCH");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("600.00");
    for (boolean reject : List.of(true, false)) {
      var cmd =
          new CreateApprovalRequest(
              UUID.randomUUID(),
              enrollment.id(),
              "CASH_REFUND",
              "100",
              "核验",
              null,
              null,
              null,
              null,
              null,
              bad.refundSources(),
              "家长");
      var request = asActor(applicant, () -> cashApprovals.request(cmd));
      assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("500.00");
      if (reject)
        asActor(
            RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE"),
            () ->
                cashApprovals.decide(
                    request.id(), new DecideApproval(request.version(), "REJECTED", "不符")));
      else asActor(applicant, () -> cashApprovals.withdraw(request.id(), request.version()));
      assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("600.00");
    }
  }

  @Test
  void changedDestinationRequiresSeparateFinanceReview() throws Exception {
    var student = freshStudent();
    var e = activeEnrollment(student);
    var r = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(r.id(), e.id(), "1000")));
    cancelHours(e, "6", OPS);
    var applicant = RefundFixture.user(TENANT, SCHOOL, "REFUND_APPLY");
    java.util.function.Function<String, CreateApprovalRequest> change =
        tail ->
            new CreateApprovalRequest(
                UUID.randomUUID(),
                e.id(),
                "CASH_REFUND",
                "100",
                "退费",
                null,
                null,
                null,
                null,
                null,
                List.of(new CreateApprovalRequest.RefundSource(r.id(), "100")),
                "原单位",
                null,
                null,
                null,
                new CreateApprovalRequest.RefundDestination("授权方", "BANK", tail, "原账户注销", "授权书01"));
    assertThatThrownBy(
            () -> asActor(applicant, () -> cashApprovals.request(change.apply("123456"))))
        .isInstanceOf(IllegalArgumentException.class);
    var first = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    var second = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    EngineeringTest.update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'REFUND_RECONCILE','ALLOW')",
        TENANT,
        second,
        SCHOOL);
    var request = asActor(applicant, () -> cashApprovals.request(change.apply("1234")));
    assertThatThrownBy(() -> asActor(applicant, () -> cashApprovals.request(change.apply("4567"))))
        .hasMessage("REFUND_DESTINATION_PENDING");
    var pending =
        asActor(
            first,
            () ->
                cashApprovals.decide(
                    request.id(), new DecideApproval(request.version(), "APPROVED", "已核实")));
    assertThat(pending.status()).isEqualTo("PENDING");
    EngineeringTest.update(
        "delete from identity.account_permission where account_id=? and school_id=? and action='REFUND_RECONCILE'",
        second,
        SCHOOL);
    var decision = new DecideApproval(pending.version(), "APPROVED", "特批");
    assertThatThrownBy(() -> asActor(second, () -> cashApprovals.decide(request.id(), decision)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    EngineeringTest.update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'REFUND_RECONCILE','ALLOW')",
        TENANT,
        second,
        SCHOOL);
    assertThat(asActor(second, () -> cashApprovals.decide(request.id(), decision)).status())
        .isEqualTo("APPROVED");
    var refund = asActor(OPS, () -> fundsQueries.cashRefunds(e.id())).getFirst();
    assertThat(refund.originalPayer()).isEqualTo("原单位");
    assertThat(refund.payee()).isEqualTo("授权方");
    assertThat(refund.channel()).isEqualTo("BANK");
    assertThat(refund.bankTail()).isEqualTo("1234");
  }

  @Test
  void pendingHoldAndRoleSeparation() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var r = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(r.id(), enrollment.id(), "1000")));
    cancelHours(enrollment, "2", OPS);
    var cmd =
        new CreateApprovalRequest(
            UUID.randomUUID(),
            enrollment.id(),
            "CASH_REFUND",
            "200",
            "核对原付款人",
            null,
            null,
            null,
            null,
            null,
            List.of(new CreateApprovalRequest.RefundSource(r.id(), "200")),
            "测试家长");
    var decider = RefundFixture.user(TENANT, SCHOOL, "APPROVAL_DECIDE");
    var apply = asActor(OPS, () -> cashApprovals.request(cmd));
    assertThat(asActor(OPS, () -> cashApprovals.request(cmd)).id()).isEqualTo(apply.id());
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("0.00");

    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'REFUND_PAY','ALLOW')",
        TENANT,
        decider,
        SCHOOL);
    asActor(
        decider,
        () ->
            cashApprovals.decide(
                apply.id(), new DecideApproval(apply.version(), "APPROVED", "核准")));
    var refund = asActor(OPS, () -> fundsQueries.cashRefunds(enrollment.id())).getFirst();
    assertThatThrownBy(() -> executePayment(refund, OPS)).hasMessage("REFUND_ROLE_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    decider,
                    () ->
                        funds.confirmCashRefundPaid(
                            refund.id(),
                            new ConfirmCashRefund(
                                refund.version(), "自付", null, java.time.OffsetDateTime.now()))))
        .hasMessage("REFUND_ROLE_CONFLICT");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'REFUND_COMBINED_PAY','ALLOW')",
        TENANT,
        OPS,
        SCHOOL);
    try {
      assertThat(pay(executePayment(refund, OPS), "兼岗凭据").status()).isEqualTo("PAID");
    } finally {
      update(
          "delete from identity.account_permission where account_id=? and action='REFUND_COMBINED_PAY'",
          OPS);
    }
  }

  @Test
  void reverseOnlyOriginalReleasedFunds() throws Exception {
    var student = freshStudent();
    var e = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), e.id(), "1000")));
    cancelHours(e, "2.00", OPS);
    var original = asActor(OPS, () -> funds.hoursReversals(e.id())).getFirst().id();
    java.util.function.Function<String, HoursReversal> advance =
        action ->
            funds.advanceHours(
                e.id(), original, new HoursReversal.ReversalStep(action, "原单复核凭证001"));
    asActor(OPS, () -> advance.apply("SUBMIT"));
    assertThatThrownBy(() -> asActor(OPS, () -> advance.apply("SUBMIT")))
        .hasMessage("REVERSAL_STAGE_CHANGED");
    for (var action : java.util.List.of("VERIFY", "APPROVE", "EXECUTE")) {
      var reviewer = RefundFixture.user(TENANT, SCHOOL, "HOURS_REVERSAL_" + action);
      RefundFixture.as(reviewer, () -> advance.apply(action));
      if (action.equals("VERIFY")) {
        EngineeringTest.update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'HOURS_REVERSAL_APPROVE','ALLOW')",
            TENANT,
            reviewer,
            SCHOOL);
        assertThatThrownBy(() -> RefundFixture.as(reviewer, () -> advance.apply("APPROVE")))
            .hasMessage("REVERSAL_INDEPENDENCE_REQUIRED");
      }
      if (action.equals("EXECUTE"))
        assertThatThrownBy(() -> RefundFixture.as(reviewer, () -> advance.apply(action)))
            .hasMessage("REVERSAL_STAGE_CHANGED");
    }
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("0.00");
    assertThat(asActor(OPS, () -> fundsQueries.outstanding(e.id()))).isEqualTo("0.00");
    assertThat(asActor(OPS, () -> funds.hoursReversals(e.id())).getFirst().stage()).isEqualTo(4);
  }

  @Test
  void paidCorrectionRequiresRealRecoveryAndIndependentSteps() {
    var student = freshStudent();
    var e = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), e.id(), "1000")));
    cancelHours(e, "2.00", OPS);
    var original = asActor(OPS, () -> funds.hoursReversals(e.id())).getFirst().id();
    var paid = pay(prepare(e, "200.00"), "支付凭据");
    var reviewer = RefundFixture.user(TENANT, SCHOOL, "REFUND_RECONCILE");
    java.util.function.BiFunction<String, Integer, HoursReversal> act =
        (action, n) ->
            funds.advanceHours(e.id(), original, new HoursReversal.ReversalStep(action, "核实原单", n));
    assertThatThrownBy(() -> asActor(OPS, () -> act.apply("SUBMIT", 1)))
        .hasMessage("REVERSAL_PAYMENT_BLOCKED");
    java.util.function.Function<String, org.teraschool.funds.api.Receipt> recover =
        amount ->
            asActor(
                OPS,
                () ->
                    funds.createReceipt(
                        new CreateReceipt(
                            UUID.randomUUID(),
                            SCHOOL,
                            student,
                            amount,
                            "CASH",
                            java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
                                .toString())));
    var returned = recover.apply("80");
    java.util.function.Supplier<Boolean> confirm =
        () -> {
          funds.recordRecovery(paid.id(), new HoursReversal.Recovery(returned.id(), "现金收回001"));
          return true;
        };
    RefundFixture.as(reviewer, confirm);
    assertThatThrownBy(() -> RefundFixture.as(reviewer, confirm))
        .hasMessage("RECOVERY_ALREADY_RECORDED");
    assertThatThrownBy(() -> asActor(OPS, () -> act.apply("SUBMIT", 1)))
        .hasMessage("REVERSAL_PAYMENT_BLOCKED");
    var excess = recover.apply("121");
    assertThatThrownBy(
            () ->
                RefundFixture.as(
                    reviewer,
                    () -> {
                      funds.recordRecovery(
                          paid.id(), new HoursReversal.Recovery(excess.id(), "超额"));
                      return true;
                    }))
        .hasMessage("RECOVERY_AMOUNT_EXCEEDED");
    var rest = recover.apply("120");
    RefundFixture.as(
        reviewer,
        () -> {
          funds.recordRecovery(paid.id(), new HoursReversal.Recovery(rest.id(), "现金收回002"));
          return true;
        });
    asActor(OPS, () -> act.apply("SUBMIT", 1));
    assertThat(asActor(OPS, () -> act.apply("WITHDRAW", 1)).attempt()).isEqualTo(2);
    assertThatThrownBy(() -> asActor(OPS, () -> act.apply("SUBMIT", 1)))
        .hasMessage("REVERSAL_STAGE_CHANGED");
    asActor(OPS, () -> act.apply("SUBMIT", 2));
    var verifier = RefundFixture.user(TENANT, SCHOOL, "HOURS_REVERSAL_VERIFY");
    assertThat(RefundFixture.as(verifier, () -> act.apply("REJECT_VERIFY", 2)).lastOutcome())
        .isEqualTo("REJECT");
    asActor(OPS, () -> act.apply("SUBMIT", 3));
    for (var action : java.util.List.of("VERIFY", "APPROVE", "EXECUTE")) {
      var who = RefundFixture.user(TENANT, SCHOOL, "HOURS_REVERSAL_" + action);
      RefundFixture.as(who, () -> act.apply(action, 3));
    }
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).available()).isEqualTo("121.00");
    var detail = asActor(OPS, () -> fundsQueries.cashRefunds(e.id())).getFirst();
    assertThat(detail.recoveredAmount()).isEqualTo("200.00");
    assertThat(detail.recoveryReceiptIds()).containsExactlyInAnyOrder(returned.id(), rest.id());
    assertThat(asActor(OPS, () -> fundsQueries.cashRefunds(e.id())).getFirst().status())
        .isEqualTo("PAID");
  }
}
