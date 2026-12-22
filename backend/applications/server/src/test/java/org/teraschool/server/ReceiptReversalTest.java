package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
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
import org.teraschool.enrollment.api.*;
import org.teraschool.finance.api.PeriodConflict;
import org.teraschool.funds.api.*;
import tools.jackson.databind.json.JsonMapper;

/** E07-01 现金已付纠错：冲正 + 重录，原收款不变、余额净额归零、锁月拒绝。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReceiptReversalTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      APPLICANT = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String LOGIN_SUFFIX = UUID.randomUUID().toString().substring(0, 8);

  @LocalServerPort int port;
  @Autowired EnrollmentCommands enrollments;
  @Autowired FundsCommands funds;
  @Autowired FundsQueries fundsQueries;
  @Autowired org.jooq.DSLContext sql;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "冲正机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "冲正学校");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'冲正课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'冲正产品',1)",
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
                APPLICANT,
                "reversal-applicant-" + LOGIN_SUFFIX,
                OPS,
                "reversal-ops-" + LOGIN_SUFFIX,
                READER,
                "reversal-reader-" + LOGIN_SUFFIX)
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
          "RECEIPT_REVERSAL_APPROVE",
          "RECEIPT_REVERSE",
          "BANK_ACCOUNT_MAINTAIN"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'FUNDS_RECEIPT','ALLOW')",
        TENANT,
        APPLICANT,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'RECEIPT_REVERSE','ALLOW')",
        TENANT,
        APPLICANT,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'FUNDS_READ','ALLOW')",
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

  UUID freshStudent() {
    var id = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          id,
          TENANT,
          "R" + id.toString().replace("-", "").substring(0, 8),
          "冲正学员" + id.toString().substring(0, 4),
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

  Receipt receipt(UUID student, String amount, String method) {
    return asActor(
        OPS,
        () ->
            funds.createReceipt(
                new CreateReceipt(
                    UUID.randomUUID(), SCHOOL, student, amount, method, "2026-02-10")));
  }

  void apply(UUID id, String reason) {
    var request = new ReversalApplication(UUID.randomUUID(), reason, "凭证-001");
    assertThat(asActor(APPLICANT, () -> funds.reversalApplication(id, request))).isEqualTo(request);
    assertThat(asActor(OPS, () -> funds.reversalApplication(id, null))).isEqualTo(request);
  }

  @Test
  void requiresProofAndOtherReviewer() {
    var id = receipt(freshStudent(), "100", "CASH").id();
    assertThatThrownBy(() -> reverse(id, UUID.randomUUID(), "错收"))
        .hasMessage("REVERSAL_APPLICATION_REQUIRED");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.reversalApplication(
                            id, new ReversalApplication(UUID.randomUUID(), "错收", " "))))
        .isInstanceOf(IllegalArgumentException.class);
    asActor(
        OPS,
        () ->
            funds.reversalApplication(
                id, new ReversalApplication(UUID.randomUUID(), "错收", "凭证-2")));
    assertThatThrownBy(() -> reverse(id, UUID.randomUUID(), "错收"))
        .hasMessage("REVERSAL_SELF_APPROVAL");
  }

  ReceiptReversal reverse(UUID receiptId, UUID requestId, String reason) {
    return asActor(
        OPS, () -> funds.reverseReceipt(receiptId, new ReverseReceipt(requestId, reason)));
  }

  @Test
  void rejectsNonCashReceipt() {
    var student = freshStudent();
    var account =
        asActor(
            OPS,
            () ->
                funds.createBankAccount(
                    new CreateBankAccount(
                        UUID.randomUUID(),
                        SCHOOL,
                        "冲正测试学校",
                        "中国银行",
                        "测试支行",
                        UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        "CNY",
                        true)));
    var receipt =
        asActor(
            OPS,
            () ->
                funds.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(),
                        SCHOOL,
                        student,
                        "1000",
                        "BANK",
                        "2026-02-10",
                        null,
                        null,
                        account.id(),
                        null,
                        null)));
    assertThatThrownBy(() -> reverse(receipt.id(), UUID.randomUUID(), "非现金"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_NOT_CASH");
  }

  @Test
  void rejectsWhenAllocationExistsThenSucceedsAfterRelease() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000", "CASH");
    var allocation =
        asActor(
            OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    assertThatThrownBy(() -> reverse(receipt.id(), UUID.randomUUID(), "有分配"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_HAS_ALLOCATIONS");

    asActor(OPS, () -> funds.releaseAllocation(allocation.id()));
    apply(receipt.id(), "释放后冲正");
    var reversal = reverse(receipt.id(), UUID.randomUUID(), "释放后冲正");
    assertThat(reversal.amount()).isEqualTo("1000.00");
    assertThat(reversal.period()).isEqualTo("2026-02");
  }

  @Test
  void reversalKeepsReceiptAndZeroesBalance() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000", "CASH");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).total()).isEqualTo("1000.00");

    apply(receipt.id(), "收错金额，重录");
    var reversal = reverse(receipt.id(), UUID.randomUUID(), "收错金额，重录");
    assertThat(reversal.receiptId()).isEqualTo(receipt.id());
    assertThat(reversal.reason()).isEqualTo("收错金额，重录");
    assertThat(reversal.period()).isEqualTo("2026-02");

    // 原收款仍是 CONFIRMED，金额不变；冲正以负向流水抵掉可用额。
    var unchanged =
        asActor(OPS, () -> fundsQueries.receipts(student)).stream()
            .filter(item -> item.id().equals(receipt.id()))
            .findFirst()
            .orElseThrow();
    assertThat(unchanged.status()).isEqualTo("CONFIRMED");
    assertThat(unchanged.amount()).isEqualTo("1000.00");
    assertThat(unchanged.availableAmount()).isEqualTo("0.00");
    var balance = asActor(OPS, () -> fundsQueries.balance(student));
    assertThat(balance.total()).isEqualTo("0.00");
    assertThat(balance.available()).isEqualTo("0.00");
    assertThat(asActor(OPS, () -> fundsQueries.receiptReversals(receipt.id())))
        .singleElement()
        .satisfies(item -> assertThat(item.amount()).isEqualTo("1000.00"));

    // 已冲正收款不能再分配；重录一笔正确收款后照常分配。
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.allocate(
                            new AllocateReceipt(receipt.id(), enrollment.id(), "100.00"))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_REVERSED");
    var reEntered = receipt(student, "900", "CASH");
    var allocation =
        asActor(
            OPS, () -> funds.allocate(new AllocateReceipt(reEntered.id(), enrollment.id(), "900")));
    assertThat(allocation.amount()).isEqualTo("900.00");
    assertThat(asActor(OPS, () -> fundsQueries.balance(student)).total()).isEqualTo("0.00");
  }

  @Test
  void replayReturnsSameReversalAndRejectsChangedReason() throws Exception {
    var student = freshStudent();
    var receipt = receipt(student, "1000", "CASH");
    var requestId = UUID.randomUUID();
    apply(receipt.id(), "重放测试");
    var first = reverse(receipt.id(), requestId, "重放测试");
    var replay = reverse(receipt.id(), requestId, "重放测试");
    assertThat(replay.id()).isEqualTo(first.id());
    assertThat(
            count("select count(*) from funds.receipt_reversal where receipt_id=?", receipt.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from funds.account_entry where kind='RECEIPT_REVERSAL' and source_id=?",
                first.id()))
        .isEqualTo(1);

    assertThatThrownBy(() -> reverse(receipt.id(), requestId, "换了原因"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void lockedOriginalMonthRejectsUntilUnlocked() throws Exception {
    var student = freshStudent();
    var receipt = receipt(student, "1000", "CASH");
    update(
        "insert into finance.period(tenant_id,school_id,period,status) values (?,?,?,'LOCKED')",
        TENANT,
        SCHOOL,
        "2026-02");
    try {
      assertThatThrownBy(() -> reverse(receipt.id(), UUID.randomUUID(), "锁月冲正"))
          .isInstanceOf(PeriodConflict.class)
          .hasMessage("PERIOD_LOCKED");
      assertThat(
              count("select count(*) from funds.receipt_reversal where receipt_id=?", receipt.id()))
          .isZero();
    } finally {
      // 模拟按 DEC-036 先解锁原月；冲正仍记在原月，不会落到当前月。
      update(
          "delete from finance.period where tenant_id=? and school_id=? and period=?",
          TENANT,
          SCHOOL,
          "2026-02");
    }
    apply(receipt.id(), "解锁后冲正");
    var reversal = reverse(receipt.id(), UUID.randomUUID(), "解锁后冲正");
    assertThat(reversal.period()).isEqualTo("2026-02");
  }

  @Test
  void requiresReversePermission() {
    var student = freshStudent();
    var receipt = receipt(student, "1000", "CASH");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        funds.reverseReceipt(
                            receipt.id(), new ReverseReceipt(UUID.randomUUID(), "越权冲正"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void httpReversalEndpointReturnsRecord() throws Exception {
    var student = freshStudent();
    var receipt = receipt(student, "1000", "CASH");
    apply(receipt.id(), "HTTP 冲正");
    var mapper = JsonMapper.builder().build();
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var csrf = mapper.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var login =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-CSRF-TOKEN", csrf)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "username=reversal-ops-" + LOGIN_SUFFIX + "&password=" + PASSWORD))
            .build();
    assertThat(client.send(login, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(204);
    // 登录会轮换会话，CSRF 令牌必须重新获取后再提交。
    csrf = mapper.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body =
        mapper.writeValueAsString(
            Map.of("requestId", UUID.randomUUID().toString(), "reason", "HTTP 冲正"));
    var response =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + port
                            + "/api/funds/receipts/"
                            + receipt.id()
                            + "/reverse"))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(response.body()).get("period").asText()).isEqualTo("2026-02");
  }

  @Test
  void replacementOnlyOnce() throws Exception {
    var student = freshStudent();
    var original = receipt(student, "200", "CASH");
    apply(original.id(), "录错");
    reverse(original.id(), UUID.randomUUID(), "录错");
    Supplier<Receipt> redo =
        () ->
            funds.createReceipt(
                new CreateReceipt(
                    UUID.randomUUID(),
                    SCHOOL,
                    student,
                    "100",
                    "CASH",
                    "2026-02-10",
                    null,
                    null,
                    null,
                    null,
                    null,
                    original.id()));
    var next = asActor(OPS, redo);
    assertThat(
            count(
                "select count(*) from funds.receipt where id=? and replaces_receipt_id=?",
                next.id(),
                original.id()))
        .isOne();
    assertThatThrownBy(() -> asActor(OPS, redo)).hasMessage("INVALID_REPLACEMENT_RECEIPT");
  }

  static long count(String text, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(text)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
