package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.principal;
import static org.teraschool.server.EngineeringTest.update;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.funds.api.*;

/** 发票登记：抬头与税号、号码唯一、多收款关联、作废、红冲、幂等与权限。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class InvoiceTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      LIMITED = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;
  @Autowired InvoiceCommands commands;
  @Autowired InvoiceQueries queries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "发票机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','发票学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','发票校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    for (var pair :
        List.of(new Object[] {STUDENT_A, "S001", CAMPUS}, new Object[] {STUDENT_B, "S002", null}))
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id) values (?,?,?,?,'FEMALE',?,?)",
          pair[0],
          TENANT,
          pair[1],
          "发票学员" + pair[1],
          SCHOOL,
          pair[2]);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS, loginName("invoice-ops"),
                READER, loginName("invoice-reader"),
                LIMITED, loginName("invoice-limited"))
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action : new String[] {"FUNDS_READ", "INVOICE_READ", "INVOICE_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    for (var action : new String[] {"FUNDS_READ", "INVOICE_READ"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          READER,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'FUNDS_READ','ALLOW')",
        TENANT,
        LIMITED,
        SCHOOL);
  }

  static UUID newReceipt(UUID student, String amount) {
    var id = UUID.randomUUID();
    try {
      update(
          "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,status,purpose,"
              + "method_label_snapshot,purpose_label_snapshot) values"
              + " (?,?,?,?,?,'CASH',current_date,'CONFIRMED','UNSPECIFIED','现金','预收或历史收款')",
          id,
          TENANT,
          SCHOOL,
          student,
          new BigDecimal(amount));
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  Invoice create(
      String titleType,
      String title,
      String taxNumber,
      String invoiceNumber,
      String issuedOn,
      String amount,
      UUID... receipts) {
    return create(
        UUID.randomUUID(),
        titleType,
        title,
        taxNumber,
        invoiceNumber,
        issuedOn,
        amount,
        inputs(receipts));
  }

  static List<InvoiceReceiptInput> inputs(UUID... receipts) {
    var inputs = new ArrayList<InvoiceReceiptInput>();
    for (var receipt : receipts) inputs.add(new InvoiceReceiptInput(receipt, null));
    return inputs;
  }

  Invoice create(
      UUID requestId,
      String titleType,
      String title,
      String taxNumber,
      String invoiceNumber,
      String issuedOn,
      String amount,
      List<InvoiceReceiptInput> receipts) {
    return asActor(
        OPS,
        () ->
            commands.create(
                new CreateInvoice(
                    requestId,
                    SCHOOL,
                    titleType,
                    title,
                    taxNumber,
                    null,
                    null,
                    null,
                    invoiceNumber,
                    issuedOn,
                    amount,
                    receipts)));
  }

  UpdateInvoice updateOf(
      Invoice invoice,
      String titleType,
      String title,
      String taxNumber,
      String invoiceNumber,
      String issuedOn,
      String amount,
      List<InvoiceReceiptInput> receipts) {
    return new UpdateInvoice(
        UUID.randomUUID(),
        invoice.id(),
        invoice.version(),
        titleType,
        title,
        taxNumber,
        null,
        null,
        null,
        invoiceNumber,
        issuedOn,
        amount,
        receipts);
  }

  static long scalar(String sql, Object... args) {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      var r = s.executeQuery();
      if (!r.next()) throw new IllegalStateException("没有结果");
      return r.getLong(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  @Test
  @Order(1)
  void companyTitleAndIssuedFieldsValidated() {
    var receipt = newReceipt(STUDENT_A, "1000.00");
    assertThatThrownBy(() -> create("COMPANY", "甲公司", null, null, null, "1000.00", receipt))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("单位抬头必须填写税号");
    assertThatThrownBy(() -> create("PERSON", "张三", null, null, "2026-03-01", "1000.00", receipt))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("同时填写或同时留空");
    assertThatThrownBy(() -> create("PERSON", "张三", null, "INV-PAIR", null, "1000.00", receipt))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("同时填写或同时留空");
    assertThatThrownBy(() -> create("NONE", "张三", null, null, null, "1000.00", receipt))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("抬头类型无效");
    // 收款关联金额合计必须等于票面金额。
    assertThatThrownBy(() -> create("PERSON", "张三", null, null, null, "900.00", receipt))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("INVOICE_AMOUNT_MISMATCH");
    // 未关联任何收款不允许登记。
    assertThatThrownBy(() -> create("PERSON", "张三", null, null, null, "1000.00"))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("INVOICE_RECEIPTS_REQUIRED");
  }

  @Test
  @Order(2)
  void invoiceNumberUniqueAcrossCreateAndUpdate() {
    var invoice =
        create(
            "COMPANY",
            "乙公司",
            "91310000X",
            "INV-001",
            "2026-03-01",
            "1000.00",
            newReceipt(STUDENT_A, "1000.00"));
    assertThat(invoice.status()).isEqualTo("ISSUED");
    assertThat(invoice.taxNumber()).isEqualTo("91310000X");
    assertThatThrownBy(
            () ->
                create(
                    "COMPANY",
                    "丙公司",
                    "91310000Y",
                    "INV-001",
                    "2026-03-02",
                    "500.00",
                    newReceipt(STUDENT_B, "500.00")))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("INVOICE_NUMBER_TAKEN");
    // 改回自身号码不算占用。
    var linked = invoice.receipts().getFirst().receiptId();
    var updated =
        asActor(
            OPS,
            () ->
                commands.update(
                    updateOf(
                        invoice,
                        "PERSON",
                        "张三",
                        null,
                        "INV-001",
                        "2026-03-05",
                        "1000.00",
                        List.of(new InvoiceReceiptInput(linked, null)))));
    assertThat(updated.version()).isEqualTo(invoice.version() + 1);
    assertThat(updated.titleType()).isEqualTo("PERSON");
  }

  @Test
  @Order(3)
  void multipleReceiptsLinkAndVerifyAvailability() {
    var receiptA = newReceipt(STUDENT_A, "1000.00");
    var receiptB = newReceipt(STUDENT_B, "500.00");
    var first = create("PERSON", "李四", null, "INV-MULTI", "2026-03-03", "1000.00", receiptA);
    assertThat(first.receipts()).hasSize(1);
    // 同一收款再开票：拒绝重复关联。
    assertThatThrownBy(() -> create("PERSON", "王五", null, null, null, "1000.00", receiptA))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("RECEIPT_ALREADY_INVOICED");
    // 作废后收款重新可开票；两笔收款合计开一张发票。
    var voided =
        asActor(
            OPS,
            () ->
                commands.voidInvoice(
                    new VoidInvoice(UUID.randomUUID(), first.id(), first.version(), "登记错误")));
    assertThat(voided.status()).isEqualTo("VOIDED");
    var merged =
        create("PERSON", "合并抬头", null, "INV-MULTI2", "2026-03-04", "1500.00", receiptA, receiptB);
    assertThat(merged.receipts()).hasSize(2);
    assertThat(merged.amount()).isEqualTo("1500.00");
    // 部分关联金额不得超过收款金额，且关联合计仍须等于票面金额。
    var partial =
        asActor(
            OPS,
            () ->
                commands.update(
                    updateOf(
                        merged,
                        "PERSON",
                        "合并抬头",
                        null,
                        "INV-MULTI2",
                        "2026-03-04",
                        "1200.00",
                        List.of(
                            new InvoiceReceiptInput(receiptA, "700.00"),
                            new InvoiceReceiptInput(receiptB, "500.00")))));
    assertThat(partial.receipts()).hasSize(2);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.update(
                            updateOf(
                                partial,
                                "PERSON",
                                "合并抬头",
                                null,
                                "INV-MULTI2",
                                "2026-03-04",
                                "1300.00",
                                List.of(new InvoiceReceiptInput(receiptB, "600.00"))))))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("RECEIPT_INVOICE_EXCEEDS");
    // 号码清空回到未开票状态。
    var notIssued =
        asActor(
            OPS,
            () ->
                commands.update(
                    updateOf(
                        partial,
                        "PERSON",
                        "合并抬头",
                        null,
                        null,
                        null,
                        "1200.00",
                        List.of(
                            new InvoiceReceiptInput(receiptA, "700.00"),
                            new InvoiceReceiptInput(receiptB, "500.00")))));
    assertThat(notIssued.status()).isEqualTo("NOT_ISSUED");
    assertThat(notIssued.invoiceNumber()).isNull();
  }

  @Test
  @Order(4)
  void voidRequiresReasonAndWritesAudit() {
    var invoice =
        create(
            "PERSON",
            "赵六",
            null,
            "INV-VOID",
            "2026-03-06",
            "1500.00",
            newReceipt(STUDENT_A, "1000.00"),
            newReceipt(STUDENT_B, "500.00"));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.voidInvoice(
                            new VoidInvoice(
                                UUID.randomUUID(), invoice.id(), invoice.version(), "  "))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("作废原因");
    var voided =
        asActor(
            OPS,
            () ->
                commands.voidInvoice(
                    new VoidInvoice(UUID.randomUUID(), invoice.id(), invoice.version(), "抬头错误")));
    assertThat(voided.status()).isEqualTo("VOIDED");
    assertThat(voided.voidReason()).isEqualTo("抬头错误");
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and resource_id=? and action='INVOICE_VOIDED' and changed_fields like 'status:ISSUED->VOIDED;reason=%'",
                TENANT, invoice.id()))
        .isEqualTo(1);
    // 已作废不能再作废。
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.voidInvoice(
                            new VoidInvoice(
                                UUID.randomUUID(), invoice.id(), voided.version(), "重复"))))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("INVOICE_NOT_VOIDABLE");
  }

  @Test
  @Order(5)
  void redFlushCreatesNegativeInvoice() {
    var invoice =
        create(
            "COMPANY",
            "丁公司",
            "91310000Z",
            "INV-RED",
            "2026-03-07",
            "1000.00",
            newReceipt(STUDENT_A, "1000.00"));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.redFlush(
                            new RedFlushInvoice(
                                UUID.randomUUID(),
                                invoice.id(),
                                invoice.version(),
                                " ",
                                "INV-RED-1",
                                "2026-03-07"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("红冲原因");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.redFlush(
                            new RedFlushInvoice(
                                UUID.randomUUID(),
                                invoice.id(),
                                invoice.version(),
                                "金额开错",
                                "INV-RED",
                                "2026-03-07"))))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("INVOICE_NUMBER_TAKEN");
    var red =
        asActor(
            OPS,
            () ->
                commands.redFlush(
                    new RedFlushInvoice(
                        UUID.randomUUID(),
                        invoice.id(),
                        invoice.version(),
                        "金额开错",
                        "INV-RED-1",
                        "2026-03-07")));
    assertThat(red.amount()).isEqualTo("-1000.00");
    assertThat(red.status()).isEqualTo("ISSUED");
    assertThat(red.redFlushOf()).isEqualTo(invoice.id());
    assertThat(red.voidReason()).isEqualTo("金额开错");
    assertThat(red.receipts()).hasSize(1);
    var original =
        asActor(READER, () -> queries.invoices(SCHOOL, null, null, "RED_FLUSHED", "INV-RED"));
    assertThat(original)
        .anyMatch(i -> i.id().equals(invoice.id()) && i.status().equals("RED_FLUSHED"));
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and action in ('INVOICE_RED_FLUSHED','INVOICE_UPDATED') and resource_id in (?,?)",
                TENANT,
                red.id(),
                invoice.id()))
        .isEqualTo(2);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.redFlush(
                            new RedFlushInvoice(
                                UUID.randomUUID(),
                                invoice.id(),
                                2,
                                "再次红冲",
                                "INV-RED-2",
                                "2026-03-08"))))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("INVOICE_NOT_RED_FLUSHABLE");
  }

  @Test
  @Order(6)
  void retriesReplayAndMismatchConflicts() {
    var requestId = UUID.randomUUID();
    var receipt = newReceipt(STUDENT_A, "1000.00");
    var first =
        create(
            requestId, "PERSON", "钱七", null, "INV-IDEM", "2026-03-09", "1000.00", inputs(receipt));
    var replay =
        create(
            requestId, "PERSON", "钱七", null, "INV-IDEM", "2026-03-09", "1000.00", inputs(receipt));
    assertThat(replay.id()).isEqualTo(first.id());
    assertThatThrownBy(
            () ->
                create(
                    requestId,
                    "PERSON",
                    "钱七",
                    null,
                    "INV-IDEM",
                    "2026-03-09",
                    "1200.00",
                    inputs(receipt)))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("IDEMPOTENCY_MISMATCH");
  }

  @Test
  @Order(7)
  void permissionSplitAndHttpWiring() throws Exception {
    assertThat(asActor(READER, () -> queries.invoices(SCHOOL, null, null, null, null)))
        .isNotEmpty();
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.create(
                            new CreateInvoice(
                                UUID.randomUUID(),
                                SCHOOL,
                                "PERSON",
                                "孙八",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                "1000.00",
                                List.of(
                                    new InvoiceReceiptInput(
                                        newReceipt(STUDENT_A, "1000.00"), null))))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(LIMITED, () -> queries.invoices(SCHOOL, null, null, null, null)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var anonymous = client();
    assertThat(get(anonymous, "/api/funds/invoices?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(401);
    var reader = loggedIn("invoice-reader");
    var listed = get(reader, "/api/funds/invoices?schoolId=" + SCHOOL);
    assertThat(listed.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(listed.body()).isArray()).isTrue();
    var validCreate =
        "{\"requestId\":\""
            + UUID.randomUUID()
            + "\",\"schoolId\":\""
            + SCHOOL
            + "\",\"titleType\":\"PERSON\",\"title\":\"孙八\",\"amount\":\"100.00\",\"receipts\":[]}";
    assertThat(postJson(reader, "/api/funds/invoices", validCreate).statusCode()).isEqualTo(403);
    var ops = loggedIn("invoice-ops");
    var options = get(ops, "/api/funds/invoices/receipt-options?schoolId=" + SCHOOL);
    assertThat(options.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(options.body()).isArray()).isTrue();
  }

  HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> postForm(HttpClient client, String path, String data, String token)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(data)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> postJson(HttpClient client, String path, String body) throws Exception {
    var csrf = JSON.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", csrf)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  /** 登录名带随机租户后缀，避免同一临时库重跑时撞全局唯一登录名。 */
  static String loginName(String base) {
    return base + "-" + TENANT.toString().substring(0, 8);
  }

  HttpClient loggedIn(String login) throws Exception {
    var client = client();
    var csrf = JSON.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body = "username=" + loginName(login) + "&password=" + PASSWORD;
    assertThat(postForm(client, "/api/session/login", body, csrf).statusCode()).isEqualTo(204);
    return client;
  }
}
