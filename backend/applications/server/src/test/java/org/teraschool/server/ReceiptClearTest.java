package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.funds.api.ClearReceipt;
import org.teraschool.funds.api.CreateReceipt;
import org.teraschool.funds.api.FundsCommands;
import org.teraschool.funds.api.FundsConflict;
import org.teraschool.funds.api.FundsVersion;
import org.teraschool.funds.api.Receipt;
import tools.jackson.databind.json.JsonMapper;

/** 银行收款清账：BANK 必选本校账号、重复清账拒绝、作废收款不可清账与审计留痕。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReceiptClearTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CLERK = UUID.randomUUID(),
      NOBODY = UUID.randomUUID(),
      SCHOOL_ACCOUNT = UUID.randomUUID(),
      OTHER_ACCOUNT = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String LOGIN = "receipt-clear-" + UUID.randomUUID().toString().substring(0, 8);

  @LocalServerPort int port;

  @Autowired FundsCommands fundsCommands;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "清账机构");
    for (var id : new UUID[] {SCHOOL, OTHER_SCHOOL})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          id,
          TENANT,
          id,
          id.equals(SCHOOL) ? "清账学校" : "清账他校");
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry : java.util.Map.of(CLERK, LOGIN, NOBODY, LOGIN + "-none").entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action : new String[] {"FUNDS_READ", "FUNDS_RECEIPT", "BANK_ACCOUNT_READ"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          CLERK,
          SCHOOL,
          action);
    update(
        "insert into funds.school_bank_account(id,tenant_id,school_id,account_name,bank_name,"
            + "branch_name,account_number,currency,is_default,status)"
            + " values (?,?,?,'清账学校','中国银行','清账支行','6222000000000101','CNY',true,'ACTIVE')",
        SCHOOL_ACCOUNT,
        TENANT,
        SCHOOL);
    update(
        "insert into funds.school_bank_account(id,tenant_id,school_id,account_name,bank_name,"
            + "branch_name,account_number,currency,is_default,status)"
            + " values (?,?,?,'清账他校','中国银行','清账支行','6222000000000102','CNY',true,'ACTIVE')",
        OTHER_ACCOUNT,
        TENANT,
        OTHER_SCHOOL);
  }

  <T> T asActor(UUID account, java.util.function.Supplier<T> work) {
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
        "C" + id.toString().replace("-", "").substring(0, 8),
        "清账学员",
        "FEMALE",
        SCHOOL);
    return id;
  }

  Receipt receipt(UUID student, String method, UUID account) {
    return asActor(
        CLERK,
        () ->
            fundsCommands.createReceipt(
                new CreateReceipt(
                    UUID.randomUUID(),
                    SCHOOL,
                    student,
                    "300",
                    method,
                    "2026-02-10",
                    "TUITION",
                    null,
                    account,
                    null,
                    null)));
  }

  Receipt bankReceipt(UUID student) throws Exception {
    return receipt(student, "BANK", SCHOOL_ACCOUNT);
  }

  Receipt clear(
      UUID receiptId, UUID requestId, String reference, String valueDate, String clearedOn) {
    return asActor(
        CLERK,
        () ->
            fundsCommands.clearReceipt(
                receiptId, new ClearReceipt(requestId, reference, valueDate, clearedOn)));
  }

  long countAudit(String action, UUID resource) throws Exception {
    try (Connection c = EngineeringTest.admin();
        PreparedStatement s =
            c.prepareStatement(
                "select count(*) from audit.funds_event where action=? and resource_id=?")) {
      s.setString(1, action);
      s.setObject(2, resource);
      try (ResultSet r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  String auditFields(String action, UUID resource) throws Exception {
    try (Connection c = EngineeringTest.admin();
        PreparedStatement s =
            c.prepareStatement(
                "select changed_fields from audit.funds_event where action=? and resource_id=?"
                    + " order by happened_at desc limit 1")) {
      s.setString(1, action);
      s.setObject(2, resource);
      try (ResultSet r = s.executeQuery()) {
        r.next();
        return r.getString(1);
      }
    }
  }

  @Test
  void bankReceiptRequiresSchoolAccount() throws Exception {
    var student = freshStudent();
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(),
                                SCHOOL,
                                student,
                                "10",
                                "BANK",
                                "2026-02-10",
                                null,
                                null,
                                null,
                                null,
                                null))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("BANK_ACCOUNT_REQUIRED");
    assertThatThrownBy(() -> receipt(student, "BANK", OTHER_ACCOUNT))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("BANK_ACCOUNT_SCHOOL_MISMATCH");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(),
                                SCHOOL,
                                student,
                                "10",
                                "CASH",
                                "2026-02-10",
                                null,
                                null,
                                SCHOOL_ACCOUNT,
                                "FLOW-X",
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("仅银行转账收款");
  }

  @Test
  void clearsOnceWithReferenceValueDateAndAudit() throws Exception {
    var student = freshStudent();
    var created = bankReceipt(student);
    assertThat(created.clearedOn()).isNull();
    assertThat(created.bankAccountId()).isEqualTo(SCHOOL_ACCOUNT);
    assertThat(created.bankAccountLabel()).contains("中国银行");

    var requestId = UUID.randomUUID();
    var cleared = clear(created.id(), requestId, "FLOW-1", "2026-02-09", "2026-02-11");
    assertThat(cleared.bankReference()).isEqualTo("FLOW-1");
    assertThat(cleared.valueDate()).isEqualTo("2026-02-09");
    assertThat(cleared.clearedOn()).isEqualTo("2026-02-11");
    assertThat(cleared.version()).isEqualTo(created.version() + 1);

    assertThat(countAudit("RECEIPT_CLEARED", created.id())).isEqualTo(1L);
    var fields = auditFields("RECEIPT_CLEARED", created.id());
    assertThat(fields).contains("bankReference=null->FLOW-1", "clearedOn=null->2026-02-11");
    assertThat(fields).contains("operator=" + CLERK);

    var replay = clear(created.id(), requestId, "FLOW-1", "2026-02-09", "2026-02-11");
    assertThat(replay.id()).isEqualTo(created.id());
    assertThat(countAudit("RECEIPT_CLEARED", created.id())).isEqualTo(1L);

    assertThatThrownBy(
            () -> clear(created.id(), UUID.randomUUID(), "FLOW-2", "2026-02-09", "2026-02-12"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_ALREADY_CLEARED");
  }

  @Test
  void cashAndVoidedReceiptsCannotBeCleared() throws Exception {
    var student = freshStudent();
    var cash = receipt(student, "CASH", null);
    assertThatThrownBy(
            () -> clear(cash.id(), UUID.randomUUID(), "FLOW-C", "2026-02-09", "2026-02-11"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_NOT_BANK");

    var bank = bankReceipt(student);
    var voided =
        asActor(
            CLERK, () -> fundsCommands.voidReceipt(bank.id(), new FundsVersion(bank.version())));
    assertThat(voided.status()).isEqualTo("VOIDED");
    assertThatThrownBy(
            () -> clear(bank.id(), UUID.randomUUID(), "FLOW-V", "2026-02-09", "2026-02-11"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_NOT_CONFIRMED");
  }

  @Test
  void clearRequiresReferenceAndRequestIdentity() throws Exception {
    var created = bankReceipt(freshStudent());
    assertThatThrownBy(
            () -> clear(created.id(), UUID.randomUUID(), " ", "2026-02-09", "2026-02-11"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("银行流水号");
    assertThatThrownBy(() -> clear(created.id(), null, "FLOW-N", "2026-02-09", "2026-02-11"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void duplicateClearOverHttpReturnsConflictCode() throws Exception {
    var created = bankReceipt(freshStudent());
    clear(created.id(), UUID.randomUUID(), "FLOW-H1", "2026-02-09", "2026-02-11");

    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    var csrfResponse = get(client, "/api/session/csrf");
    var csrf = json.readTree(csrfResponse.body()).get("token").asText();
    var login =
        post(client, "/api/session/login", "username=" + LOGIN + "&password=" + PASSWORD, csrf);
    assertThat(login.statusCode()).isEqualTo(204);
    var token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body =
        "{\"requestId\":\""
            + UUID.randomUUID()
            + "\",\"bankReference\":\"FLOW-H2\",\"valueDate\":\"2026-02-09\","
            + "\"clearedOn\":\"2026-02-12\"}";
    var response = post(client, "/api/funds/receipts/" + created.id() + "/clear", body, token);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(409);
    assertThat(json.readTree(response.body()).get("code").asText())
        .isEqualTo("RECEIPT_ALREADY_CLEARED");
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
}
