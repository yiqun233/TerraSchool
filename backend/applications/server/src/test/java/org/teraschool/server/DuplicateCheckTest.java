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
import java.time.OffsetDateTime;
import java.util.List;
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
import org.teraschool.admissions.api.CustomerCommands;
import org.teraschool.admissions.api.CustomerDuplicateExceptions;
import org.teraschool.admissions.api.CustomerDuplicates;
import org.teraschool.admissions.api.CustomerImportCommands;
import org.teraschool.admissions.api.DuplicatePhoneNormalizer;
import org.teraschool.admissions.api.DuplicateScope;

/** 判重范围、跨校匿名、同校例外与重复例外审计查询。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DuplicateCheckTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      MANAGER = UUID.randomUUID(),
      LIMITED = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID();
  static final String MANAGER_PASSWORD = UUID.randomUUID().toString(),
      LIMITED_PASSWORD = UUID.randomUUID().toString(),
      OUTSIDER_PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired CustomerCommands customers;
  @Autowired CustomerDuplicates duplicates;
  @Autowired CustomerDuplicateExceptions exceptions;
  @Autowired CustomerImportCommands imports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'判重机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','判重学校')",
          school,
          TENANT,
          school);
    for (var account : List.of(MANAGER, LIMITED, OUTSIDER))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "dup-" + account,
          "unused");
    for (var account : List.of(MANAGER, LIMITED, OUTSIDER))
      update(
          "update identity.account set password_hash=? where id=?",
          PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(password(account)),
          account);
    for (var action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "CUSTOMER_IMPORT",
            "CUSTOMER_DUPLICATE_OVERRIDE")) grant(MANAGER, SCHOOL, action);
    grant(MANAGER, SCHOOL, "CUSTOMER_DUPLICATE_COLLABORATE");
    grant(MANAGER, OTHER_SCHOOL, "CUSTOMER_DUPLICATE_COLLABORATE");
    grant(LIMITED, OTHER_SCHOOL, "CUSTOMER_DUPLICATE_OVERRIDE");
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,'王小管',?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        MANAGER);
  }

  @Test
  void normalizesMainlandMobileAndKeepsLandlineAndInternationalNumbers() {
    var cases =
        new String[][] {
          {"13800138000", "13800138000"},
          {"138-0013-8000", "13800138000"},
          {"138 0013 8000", "13800138000"},
          {"(138)0013-8000", "13800138000"},
          {"+8613800138000", "13800138000"},
          {"008613800138000", "13800138000"},
          {"010-12345678", "010-12345678"},
          {"+14155552671", "+14155552671"}
        };
    for (var one : cases)
      assertThat(DuplicatePhoneNormalizer.normalize(one[0])).as(one[0]).isEqualTo(one[1]);
    assertThat(DuplicatePhoneNormalizer.isMobile("13800138000")).isTrue();
    assertThat(DuplicatePhoneNormalizer.isMobile("138-0013-8000")).isTrue();
    assertThat(DuplicatePhoneNormalizer.isMobile("+8613800138000")).isTrue();
    assertThat(DuplicatePhoneNormalizer.isMobile("010-12345678")).isFalse();
    assertThat(DuplicatePhoneNormalizer.isMobile("+14155552671")).isFalse();
    assertThat(DuplicatePhoneNormalizer.normalize(null)).isNull();
    assertThat(DuplicatePhoneNormalizer.normalize("  ")).isEmpty();
  }

  @Test
  void collaborationRequiresBothSchoolsAndRevocationIsImmediate() throws Exception {
    var phone = uniquePhone();
    otherSchoolCustomer("协同边界", phone);
    try {
      update(
          "delete from identity.account_permission where account_id=? and action='CUSTOMER_DUPLICATE_COLLABORATE' and school_id=?",
          MANAGER,
          OTHER_SCHOOL);
      assertThat(as(MANAGER, () -> duplicates.check(SCHOOL, phone)).scope())
          .isEqualTo(DuplicateScope.NONE);
    } finally {
      grant(MANAGER, OTHER_SCHOOL, "CUSTOMER_DUPLICATE_COLLABORATE");
    }
    assertThat(as(MANAGER, () -> duplicates.check(SCHOOL, phone)).scope())
        .isEqualTo(DuplicateScope.OTHER_SCHOOL);
  }

  @Test
  void duplicateCheckOnlyExposesScopeAndNeverOtherSchoolIdentity() throws Exception {
    var phone = uniquePhone();
    var other = otherSchoolCustomer("他校机密客户", phone);
    var checked = as(MANAGER, () -> duplicates.check(SCHOOL, phone));
    assertThat(checked.scope()).isEqualTo(DuplicateScope.OTHER_SCHOOL);

    var manager = login(MANAGER_PASSWORD);
    var response =
        get(
            manager,
            "/api/admissions/customers/duplicate-check?schoolId=" + SCHOOL + "&phone=" + phone);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo("{\"scope\":\"OTHER_SCHOOL\"}");
    assertThat(response.body()).doesNotContain("他校机密客户", other.toString(), OTHER_SCHOOL.toString());

    assertThat(as(MANAGER, () -> duplicates.check(SCHOOL, uniquePhone())).scope())
        .isEqualTo(DuplicateScope.NONE);
    assertThat(
            get(
                    manager,
                    "/api/admissions/customers/duplicate-check?schoolId=" + SCHOOL + "&phone=123")
                .statusCode())
        .isEqualTo(400);
  }

  @Test
  void creatingCustomerInOtherSchoolOnlyReturnsOtherSchoolScope() throws Exception {
    var phone = uniquePhone();
    otherSchoolCustomer("他校客户乙", phone);
    var created =
        as(
            MANAGER,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        UUID.randomUUID(), SCHOOL, "本校新客户", phone, null, null, null, null)));
    assertThat(created.status()).isEqualTo("CREATED");
    assertThat(created.duplicateScope()).isEqualTo(DuplicateScope.OTHER_SCHOOL);
    assertThat(created.customer().name()).isEqualTo("本校新客户");
  }

  @Test
  void duplicateRejectionAndWithdrawalAreFinal() throws Exception {
    var phone = uniquePhone();
    as(
        MANAGER,
        () ->
            customers.create(
                new CustomerCommands.CustomerCreate(
                    UUID.randomUUID(), SCHOOL, "原客户", phone, null, null, null, null)));
    var supervisor = CustomerTest.duplicateSupervisor(TENANT, SCHOOL, MANAGER);
    for (var action : List.of("REJECT", "WITHDRAW")) {
      var request = UUID.randomUUID();
      var token =
          as(
                  MANAGER,
                  () ->
                      customers.create(
                          new CustomerCommands.CustomerCreate(
                              request, SCHOOL, "新客户", phone, null, null, null, null)))
              .confirmationToken();
      var input =
          new CustomerCommands.CustomerCreate(
              request, SCHOOL, "新客户", phone, null, null, token, "共".repeat(300));
      assertThat(as(MANAGER, () -> customers.create(input)).status())
          .isEqualTo("DUPLICATE_PENDING");
      assertThat(as(MANAGER, () -> customers.create(input)).status())
          .isEqualTo("DUPLICATE_PENDING");
      assertThatThrownBy(
              () ->
                  as(
                      supervisor,
                      () ->
                          customers.handleDuplicateReview(
                              token, new CustomerCommands.DuplicateReviewDecision("REJECT", " "))))
          .isInstanceOf(IllegalArgumentException.class);
      var unrelated = CustomerTest.duplicateSupervisor(TENANT, SCHOOL, LIMITED);
      assertThat(as(unrelated, () -> customers.duplicateReviews(SCHOOL)))
          .noneMatch(item -> token.equals(item.id()));
      assertThatThrownBy(
              () ->
                  as(
                      unrelated,
                      () ->
                          customers.handleDuplicateReview(
                              token,
                              new CustomerCommands.DuplicateReviewDecision("APPROVE", "不同团队"))))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
      var closed =
          as(
              action.equals("REJECT") ? supervisor : MANAGER,
              () ->
                  customers.handleDuplicateReview(
                      token,
                      new CustomerCommands.DuplicateReviewDecision(action, "核".repeat(300))));
      assertThat(closed.status()).isEqualTo(action.equals("REJECT") ? "REJECTED" : "CANCELLED");
      assertThat(closed.maskedPhone()).doesNotContain(phone);
      assertThat(closed.customerId()).isNull();
      assertThatThrownBy(
              () ->
                  as(
                      MANAGER,
                      () ->
                          customers.handleDuplicateReview(
                              token,
                              new CustomerCommands.DuplicateReviewDecision("EXECUTE", null))))
          .hasMessageContaining("DUPLICATE_REVIEW_CLOSED");
    }
  }

  @Test
  void sameSchoolDuplicateStillRequiresOverrideReason() throws Exception {
    var phone = uniquePhone();
    var requestId = UUID.randomUUID();
    var first =
        as(
            MANAGER,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        requestId, SCHOOL, "同校原客户", phone, null, null, null, null)));
    assertThat(first.status()).isEqualTo("CREATED");
    assertThat(first.duplicateScope()).isEqualTo(DuplicateScope.NONE);

    var overrideRequest = UUID.randomUUID();
    var pending =
        as(
            MANAGER,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        overrideRequest, SCHOOL, "同校原客户", phone, null, null, null, null)));
    assertThat(pending.status()).isEqualTo("DUPLICATE_CONFIRMATION_REQUIRED");
    assertThat(pending.duplicateScope()).isEqualTo(DuplicateScope.SAME_SCHOOL);
    assertThat(pending.confirmationToken()).isNotNull();

    var created =
        as(
            MANAGER,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        overrideRequest,
                        SCHOOL,
                        "同校原客户",
                        phone,
                        null,
                        null,
                        pending.confirmationToken(),
                        "家长确认同一人，先分别建档")));
    assertThat(created.status()).isEqualTo("DUPLICATE_PENDING");
    var supervisor = CustomerTest.duplicateSupervisor(TENANT, SCHOOL, MANAGER);
    as(
        supervisor,
        () ->
            customers.handleDuplicateReview(
                pending.confirmationToken(),
                new CustomerCommands.DuplicateReviewDecision("APPROVE", "核对通过")));
    var executed =
        as(
            MANAGER,
            () ->
                customers.handleDuplicateReview(
                    pending.confirmationToken(),
                    new CustomerCommands.DuplicateReviewDecision("EXECUTE", null)));
    assertThat(executed.status()).isEqualTo("CREATED");
    assertThat(created.duplicateScope()).isEqualTo(DuplicateScope.SAME_SCHOOL);
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=?",
                SCHOOL,
                phone))
        .isEqualTo(2);
    assertThat(
            scalar(
                "select detail from audit.customer_event where customer_id=? and action='DUPLICATE_OVERRIDE'",
                executed.customerId()))
        .isEqualTo("家长确认同一人，先分别建档");
  }

  @Test
  void importPreviewMarksOtherSchoolAndKeepsSameSchoolSkipped() throws Exception {
    var otherPhone = uniquePhone();
    otherSchoolCustomer("他校客户丙", otherPhone);
    var samePhone = uniquePhone();
    as(
        MANAGER,
        () ->
            customers.create(
                new CustomerCommands.CustomerCreate(
                    UUID.randomUUID(), SCHOOL, "同校已有", samePhone, null, null, null, null)));
    var fresh = uniquePhone();
    var preview =
        as(
            MANAGER,
            () ->
                imports.preview(
                    new CustomerImportCommands.ImportPreviewRequest(
                        List.of(
                            row("他校导入", otherPhone), row("同校导入", samePhone), row("全新导入", fresh))),
                    SCHOOL));
    assertThat(preview.rows()).hasSize(3);
    assertThat(preview.rows().get(0).outcome()).isEqualTo("CREATABLE");
    assertThat(preview.rows().get(0).duplicateScope()).isEqualTo(DuplicateScope.OTHER_SCHOOL);
    assertThat(preview.rows().get(1).outcome()).isEqualTo("DUPLICATE");
    assertThat(preview.rows().get(1).duplicateScope()).isEqualTo(DuplicateScope.SAME_SCHOOL);
    assertThat(preview.rows().get(2).duplicateScope()).isEqualTo(DuplicateScope.NONE);
  }

  @Test
  void duplicateExceptionQueryFiltersByTimeOperatorAndSource() throws Exception {
    var manualPhone = uniquePhone();
    var manualRequest = UUID.randomUUID();
    as(
        MANAGER,
        () ->
            customers.create(
                new CustomerCommands.CustomerCreate(
                    manualRequest, SCHOOL, "手工原客户", manualPhone, null, null, null, null)));
    var overrideRequest = UUID.randomUUID();
    var pending =
        as(
            MANAGER,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        overrideRequest, SCHOOL, "手工原客户", manualPhone, null, null, null, null)));
    var manual =
        as(
            MANAGER,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        overrideRequest,
                        SCHOOL,
                        "手工原客户",
                        manualPhone,
                        null,
                        null,
                        pending.confirmationToken(),
                        "手工覆盖原因")));
    assertThat(manual.status()).isEqualTo("DUPLICATE_PENDING");
    var supervisor = CustomerTest.duplicateSupervisor(TENANT, SCHOOL, MANAGER);
    as(
        supervisor,
        () ->
            customers.handleDuplicateReview(
                pending.confirmationToken(),
                new CustomerCommands.DuplicateReviewDecision("APPROVE", "核对通过")));
    var executed =
        as(
            MANAGER,
            () ->
                customers.handleDuplicateReview(
                    pending.confirmationToken(),
                    new CustomerCommands.DuplicateReviewDecision("EXECUTE", null)));
    assertThat(executed.status()).isEqualTo("CREATED");
    update(
        "update audit.customer_event set happened_at=? where customer_id=? and action='DUPLICATE_OVERRIDE'",
        OffsetDateTime.parse("2026-11-01T09:00:00+08:00"),
        executed.customerId());

    var importPhone = uniquePhone();
    as(
        MANAGER,
        () ->
            customers.create(
                new CustomerCommands.CustomerCreate(
                    UUID.randomUUID(), SCHOOL, "导入原客户", importPhone, null, null, null, null)));
    as(
        MANAGER,
        () ->
            imports.commit(
                new CustomerImportCommands.Commit(
                    UUID.randomUUID(),
                    "例外导入.xlsx",
                    List.of(row("导入覆盖客户", importPhone)),
                    "按例外补录",
                    true,
                    "导入覆盖原因"),
                SCHOOL));

    var importedReview =
        as(supervisor, () -> customers.duplicateReviews(SCHOOL)).stream()
            .filter(x -> x.batchId() != null && x.canDecide())
            .findFirst()
            .orElseThrow();
    as(
        supervisor,
        () ->
            customers.handleDuplicateReview(
                importedReview.id(),
                new CustomerCommands.DuplicateReviewDecision("APPROVE", "核对通过")));
    as(
        MANAGER,
        () ->
            customers.handleDuplicateReview(
                importedReview.id(),
                new CustomerCommands.DuplicateReviewDecision("EXECUTE", null)));
    var manualPage =
        as(
            MANAGER,
            () -> exceptions.search(SCHOOL, "2026-11-01", "2026-11-01", MANAGER, "MANUAL", 0, 20));
    assertThat(manualPage.items()).hasSize(1);
    var event = manualPage.items().get(0);
    assertThat(event.customerId()).isEqualTo(executed.customerId());
    assertThat(event.customerName()).isEqualTo("手工原客户");
    assertThat(event.reason()).isEqualTo("手工覆盖原因");
    assertThat(event.source()).isEqualTo("MANUAL");
    assertThat(event.operatorId()).isEqualTo(MANAGER);
    assertThat(event.operatorName()).isEqualTo("王小管");
    assertThat(manualPage.operators())
        .extracting(CustomerDuplicateExceptions.DuplicateExceptionOperator::id)
        .contains(MANAGER);

    var importPage =
        as(MANAGER, () -> exceptions.search(SCHOOL, null, null, null, "IMPORT", 0, 20));
    assertThat(importPage.items()).anyMatch(item -> "导入覆盖原因".equals(item.reason()));
    assertThat(importPage.items()).allMatch(item -> "IMPORT".equals(item.source()));

    var otherOperator =
        as(
            MANAGER,
            () -> exceptions.search(SCHOOL, "2026-11-01", "2026-11-01", OUTSIDER, null, 0, 20));
    assertThat(otherOperator.items()).isEmpty();

    var csv =
        as(MANAGER, () -> exceptions.exportCsv(SCHOOL, "2026-11-01", "2026-11-01", null, "MANUAL"));
    assertThat(csv.fileName()).isEqualTo("重复客户例外-2026-11-01-2026-11-01.csv");
    assertThat(csv.csv()).startsWith("\uFEFF");
    assertThat(csv.csv()).contains("时间,客户编号,客户姓名,操作人,原因,来源");
  }

  @Test
  void duplicateExceptionHttpRequiresPermissionAndSchoolScope() throws Exception {
    var manager = login(MANAGER_PASSWORD);
    var ok =
        get(
            manager,
            "/api/admissions/customers/duplicate-exceptions?schoolId=" + SCHOOL + "&source=MANUAL");
    assertThat(ok.statusCode()).isEqualTo(200);
    var body = CustomerStatisticsTest.JsonMapperHolder.MAPPER.readTree(ok.body());
    assertThat(body.has("items")).isTrue();
    assertThat(body.has("operators")).isTrue();

    var outsider = login(OUTSIDER_PASSWORD);
    assertThat(
            get(outsider, "/api/admissions/customers/duplicate-exceptions?schoolId=" + SCHOOL)
                .statusCode())
        .isEqualTo(403);
    assertThat(
            get(
                    outsider,
                    "/api/admissions/customers/duplicate-check?schoolId="
                        + SCHOOL
                        + "&phone=13800138000")
                .statusCode())
        .isEqualTo(403);

    var limited = login(LIMITED_PASSWORD);
    assertThat(
            get(limited, "/api/admissions/customers/duplicate-exceptions?schoolId=" + SCHOOL)
                .statusCode())
        .isEqualTo(403);
    assertThat(
            get(
                    manager,
                    "/api/admissions/customers/duplicate-exceptions?schoolId="
                        + SCHOOL
                        + "&source=OTHER")
                .statusCode())
        .isEqualTo(400);
  }

  private static UUID otherSchoolCustomer(String name, String phone) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,normalized_phone)"
            + " values (?,?,?,?,?,?,?,?)",
        id,
        TENANT,
        OTHER_SCHOOL,
        MANAGER,
        MANAGER,
        name,
        phone,
        DuplicatePhoneNormalizer.normalize(phone));
    return id;
  }

  private static String uniquePhone() {
    return String.format(
        java.util.Locale.ROOT,
        "139%08d",
        Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
  }

  private static CustomerImportCommands.ImportRow row(String name, String phone) {
    return new CustomerImportCommands.ImportRow(name, phone, null, null, null, null);
  }

  private static String password(UUID account) {
    if (account.equals(MANAGER)) return MANAGER_PASSWORD;
    if (account.equals(LIMITED)) return LIMITED_PASSWORD;
    return OUTSIDER_PASSWORD;
  }

  private static void grant(UUID account, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        school,
        action);
  }

  private <T> T as(UUID user, Supplier<T> work) {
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

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpClient login(String password) throws Exception {
    var username =
        "dup-"
            + (password.equals(MANAGER_PASSWORD)
                ? MANAGER
                : password.equals(LIMITED_PASSWORD) ? LIMITED : OUTSIDER);
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var csrf = get(client, "/api/session/csrf");
    assertThat(csrf.statusCode()).isEqualTo(200);
    var token =
        CustomerStatisticsTest.JsonMapperHolder.MAPPER.readTree(csrf.body()).get("token").asText();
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

  private static long count(String query, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  private static String scalar(String query, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        return r.next() ? r.getString(1) : null;
      }
    }
  }
}
