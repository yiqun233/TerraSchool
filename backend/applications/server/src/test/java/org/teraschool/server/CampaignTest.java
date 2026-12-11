package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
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
import org.teraschool.admissions.api.Campaign;
import org.teraschool.admissions.api.CampaignCommands;
import org.teraschool.admissions.api.CampaignConflict;
import org.teraschool.admissions.api.CampaignQueries;
import org.teraschool.admissions.api.CustomerCommands;
import org.teraschool.admissions.api.CustomerConflict;

/**
 * 市场活动与成本核算：创建、成本更新、活动汇总、幂等与权限，以及客户关联活动的校验。
 *
 * <p>活动金额与客户登记都直接写库构造，避免活动测试依赖客户录入流程；客户关联活动另有一组命令级用例。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CampaignTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CHANNEL = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID();
  static final String ADMIN_PASSWORD = UUID.randomUUID().toString(),
      READER_PASSWORD = UUID.randomUUID().toString(),
      NOBODY_PASSWORD = UUID.randomUUID().toString();
  static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");

  @LocalServerPort int port;
  @Autowired CampaignQueries queries;
  @Autowired CampaignCommands commands;
  @Autowired CustomerCommands customers;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'市场机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','市场学校')",
          school,
          TENANT,
          school);
    update(
        "insert into admissions.channel(id,tenant_id,school_id,name) values (?,?,?,'地推')",
        CHANNEL,
        TENANT,
        SCHOOL);
    for (var account : List.of(ADMIN, READER, NOBODY, OUTSIDER))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "campaign-" + account,
          "unused");
    for (var account : List.of(ADMIN, READER, NOBODY))
      update(
          "update identity.account set password_hash=? where id=?",
          PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(password(account)),
          account);
    for (var action : List.of("CAMPAIGN_READ", "CAMPAIGN_MAINTAIN")) grant(ADMIN, SCHOOL, action);
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_PHONE_READ"))
      grant(ADMIN, SCHOOL, action);
    grant(READER, SCHOOL, "CAMPAIGN_READ");
    grant(OUTSIDER, OTHER_SCHOOL, "CAMPAIGN_READ");
    employee(ADMIN, SCHOOL, "市场管理员");
    employee(OUTSIDER, OTHER_SCHOOL, "外校市场");
  }

  @Test
  void createRecordsBudgetWithPlannedStatusAndAudit() throws Exception {
    var command = createCommand("秋季地推", CHANNEL, new BigDecimal("12000.00"));
    var campaign = as(ADMIN, () -> commands.create(command));
    assertThat(campaign.schoolId()).isEqualTo(SCHOOL);
    assertThat(campaign.name()).isEqualTo("秋季地推");
    assertThat(campaign.status()).isEqualTo("PLANNED");
    assertThat(campaign.budgetAmount()).isEqualByComparingTo("12000.00");
    assertThat(campaign.actualAmount()).isEqualByComparingTo("0");
    assertThat(campaign.participantCount()).isZero();
    assertThat(campaign.version()).isZero();
    assertThat(campaign.channelName()).isEqualTo("地推");
    assertThat(campaign.ownerId()).isEqualTo(ADMIN);
    assertThat(campaign.ownerName()).isEqualTo("市场管理员");
    assertThat(campaign.startDate()).isEqualTo(LocalDate.of(2026, 9, 1));
    assertThat(campaign.endDate()).isEqualTo(LocalDate.of(2026, 9, 30));

    var listed = as(ADMIN, () -> queries.list(SCHOOL, null));
    assertThat(listed).extracting(Campaign::id).contains(campaign.id());
    assertThat(as(ADMIN, () -> queries.list(SCHOOL, "PLANNED")))
        .extracting(Campaign::id)
        .contains(campaign.id());
    assertThat(as(ADMIN, () -> queries.list(SCHOOL, "CLOSED")))
        .extracting(Campaign::id)
        .doesNotContain(campaign.id());
    assertThat(auditCount("CAMPAIGN_CREATED", command.requestId())).isEqualTo(1);
  }

  @Test
  void createReplayReturnsSameCampaignAndChangedFingerprintConflicts() throws Exception {
    var request = UUID.randomUUID();
    var first =
        as(
            ADMIN,
            () ->
                commands.create(
                    new CampaignCommands.CampaignCreate(
                        request,
                        SCHOOL,
                        "冬季地推",
                        null,
                        LocalDate.of(2026, 12, 1),
                        LocalDate.of(2026, 12, 20),
                        new BigDecimal("5000"),
                        null,
                        null)));
    var replay =
        as(
            ADMIN,
            () ->
                commands.create(
                    new CampaignCommands.CampaignCreate(
                        request,
                        SCHOOL,
                        "冬季地推",
                        null,
                        LocalDate.of(2026, 12, 1),
                        LocalDate.of(2026, 12, 20),
                        new BigDecimal("5000"),
                        null,
                        null)));
    assertThat(replay.id()).isEqualTo(first.id());
    assertThat(auditCount("CAMPAIGN_CREATED", request)).isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        commands.create(
                            new CampaignCommands.CampaignCreate(
                                request,
                                SCHOOL,
                                "冬季地推改",
                                null,
                                LocalDate.of(2026, 12, 1),
                                LocalDate.of(2026, 12, 20),
                                new BigDecimal("5000"),
                                null,
                                null))))
        .isInstanceOfSatisfying(
            CampaignConflict.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));
  }

  @Test
  void updateTracksActualCostAndRejectsStaleVersion() {
    var campaign =
        as(ADMIN, () -> commands.create(createCommand("暑期投放", CHANNEL, new BigDecimal("800"))));
    var updated =
        as(
            ADMIN,
            () ->
                commands.update(
                    campaign.id(),
                    new CampaignCommands.CampaignUpdate(
                        UUID.randomUUID(),
                        0,
                        new BigDecimal("300.00"),
                        "ACTIVE",
                        25,
                        "首月投放",
                        null)));
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.status()).isEqualTo("ACTIVE");
    assertThat(updated.actualAmount()).isEqualByComparingTo("300.00");
    assertThat(updated.participantCount()).isEqualTo(25);
    assertThat(updated.note()).isEqualTo("首月投放");

    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        commands.update(
                            campaign.id(),
                            new CampaignCommands.CampaignUpdate(
                                UUID.randomUUID(),
                                0,
                                new BigDecimal("1"),
                                null,
                                null,
                                null,
                                null))))
        .isInstanceOfSatisfying(
            CampaignConflict.class,
            error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));

    var untouched =
        as(
            ADMIN,
            () ->
                commands.update(
                    campaign.id(),
                    new CampaignCommands.CampaignUpdate(
                        UUID.randomUUID(), 1, null, null, null, null, null)));
    assertThat(untouched.version()).isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        commands.update(
                            campaign.id(),
                            new CampaignCommands.CampaignUpdate(
                                UUID.randomUUID(), 1, null, "DONE", null, null, null))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void summaryCountsCustomersAndDerivesConversionAndCostPerCustomer() throws Exception {
    var campaign =
        as(ADMIN, () -> commands.create(createCommand("单客成本", null, new BigDecimal("1000"))));
    as(
        ADMIN,
        () ->
            commands.update(
                campaign.id(),
                new CampaignCommands.CampaignUpdate(
                    UUID.randomUUID(), 0, new BigDecimal("300"), "ACTIVE", null, null, null)));
    var consulted = customer("汇总甲", ADMIN, at(10, 3), at(10, 4), campaign.id(), null);
    customer("汇总乙", ADMIN, at(10, 5), null, campaign.id(), null);
    var converted = customer("汇总丙", ADMIN, at(10, 6), null, campaign.id(), null);
    var merged = customer("汇总丁", ADMIN, at(10, 7), null, campaign.id(), null);
    customer("汇总戊", ADMIN, at(10, 8), null, null, null);
    link(converted, ADMIN, at(10, 9));
    update(
        "update admissions.customer set merged_into_id=?,merged_at=? where id=?",
        consulted,
        at(10, 8),
        merged);

    var summary = as(ADMIN, () -> queries.summary(campaign.id()));
    assertThat(summary.campaignId()).isEqualTo(campaign.id());
    assertThat(summary.registeredCustomers()).isEqualTo(3);
    assertThat(summary.effectiveConsultCustomers()).isEqualTo(1);
    assertThat(summary.convertedCustomers()).isEqualTo(1);
    assertThat(summary.conversionRate().toPlainString()).isEqualTo("0.3333");
    assertThat(summary.budgetAmount()).isEqualByComparingTo("1000");
    assertThat(summary.actualAmount()).isEqualByComparingTo("300");
    assertThat(summary.costPerCustomer().toPlainString()).isEqualTo("100.0000");

    var empty = as(ADMIN, () -> commands.create(createCommand("空活动", null, new BigDecimal("10"))));
    var emptySummary = as(ADMIN, () -> queries.summary(empty.id()));
    assertThat(emptySummary.registeredCustomers()).isZero();
    assertThat(emptySummary.conversionRate().toPlainString()).isEqualTo("0.0000");
    assertThat(emptySummary.costPerCustomer()).isNull();
  }

  @Test
  void permissionsAndCrossSchoolAccessAreEnforced() throws Exception {
    var campaign =
        as(ADMIN, () -> commands.create(createCommand("权限活动", null, new BigDecimal("100"))));
    assertThat(as(READER, () -> queries.list(SCHOOL, null)))
        .extracting(Campaign::id)
        .contains(campaign.id());
    assertThatThrownBy(
            () -> as(READER, () -> commands.create(createCommand("只读越权", null, BigDecimal.ONE))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> as(NOBODY, () -> queries.list(SCHOOL, null)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> as(OUTSIDER, () -> queries.summary(campaign.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(as(OUTSIDER, () -> queries.list(OTHER_SCHOOL, null))).isEmpty();
  }

  @Test
  void customerCampaignLinkNeedsOpenCampaignOfTheSameSchool() throws Exception {
    var campaign =
        as(ADMIN, () -> commands.create(createCommand("关联活动", null, new BigDecimal("200"))));
    var customer =
        as(ADMIN, () -> customers.create(customerInput(SCHOOL, uniquePhone(), campaign.id())));
    assertThat(customer.customer().campaignId()).isEqualTo(campaign.id());
    assertThat(customer.customer().campaignName()).isEqualTo("关联活动");

    var closed =
        as(ADMIN, () -> commands.create(createCommand("已结束活动", null, new BigDecimal("50"))));
    as(
        ADMIN,
        () ->
            commands.update(
                closed.id(),
                new CampaignCommands.CampaignUpdate(
                    UUID.randomUUID(), 0, null, "CLOSED", null, null, null)));
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () -> customers.create(customerInput(SCHOOL, uniquePhone(), closed.id()))))
        .isInstanceOfSatisfying(
            CustomerConflict.class,
            error -> assertThat(error.code()).isEqualTo("CAMPAIGN_UNAVAILABLE"));

    var foreign = campaignRow(OTHER_SCHOOL, "外校活动");
    assertThatThrownBy(
            () -> as(ADMIN, () -> customers.create(customerInput(SCHOOL, uniquePhone(), foreign))))
        .isInstanceOfSatisfying(
            CustomerConflict.class,
            error -> assertThat(error.code()).isEqualTo("CAMPAIGN_UNAVAILABLE"));

    var request = UUID.randomUUID();
    var linkCommand =
        new CustomerCommands.CustomerCampaignUpdate(
            request, customer.customer().version(), campaign.id());
    var linked = as(ADMIN, () -> customers.updateCampaign(customer.customer().id(), linkCommand));
    assertThat(linked.campaignId()).isEqualTo(campaign.id());
    assertThat(
            as(ADMIN, () -> customers.updateCampaign(customer.customer().id(), linkCommand))
                .version())
        .isEqualTo(linked.version());
    var cleared =
        as(
            ADMIN,
            () ->
                customers.updateCampaign(
                    customer.customer().id(),
                    new CustomerCommands.CustomerCampaignUpdate(
                        UUID.randomUUID(), linked.version(), null)));
    assertThat(cleared.campaignId()).isNull();
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        customers.updateCampaign(
                            customer.customer().id(),
                            new CustomerCommands.CustomerCampaignUpdate(
                                request, cleared.version(), null))))
        .isInstanceOfSatisfying(
            CustomerConflict.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));
  }

  @Test
  void httpEndpointChecksPermissionAndInput() throws Exception {
    var anonymous =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    assertThat(get(anonymous, "/api/admissions/campaigns?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(401);

    var admin = login("campaign-" + ADMIN, ADMIN_PASSWORD);
    assertThat(get(admin, "/api/admissions/campaigns?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(200);
    var body =
        MAPPER.writeValueAsString(
            Map.of(
                "requestId",
                UUID.randomUUID().toString(),
                "schoolId",
                SCHOOL.toString(),
                "name",
                "接口活动",
                "startDate",
                "2026-09-01",
                "endDate",
                "2026-09-30",
                "budgetAmount",
                3000));
    var created = post(admin, "/api/admissions/campaigns", body);
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(MAPPER.readTree(created.body()).get("name").asText()).isEqualTo("接口活动");
    var invalid =
        MAPPER.writeValueAsString(
            Map.of(
                "requestId",
                UUID.randomUUID().toString(),
                "schoolId",
                SCHOOL.toString(),
                "name",
                "日期错乱",
                "startDate",
                "2026-09-30",
                "endDate",
                "2026-09-01",
                "budgetAmount",
                1));
    assertThat(post(admin, "/api/admissions/campaigns", invalid).statusCode()).isEqualTo(400);

    var reader = login("campaign-" + READER, READER_PASSWORD);
    assertThat(get(reader, "/api/admissions/campaigns?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(200);
    assertThat(post(reader, "/api/admissions/campaigns", body).statusCode()).isEqualTo(403);
    var nobody = login("campaign-" + NOBODY, NOBODY_PASSWORD);
    assertThat(get(nobody, "/api/admissions/campaigns?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(403);
  }

  private CampaignCommands.CampaignCreate createCommand(
      String name, UUID channel, BigDecimal budget) {
    return new CampaignCommands.CampaignCreate(
        UUID.randomUUID(),
        SCHOOL,
        name,
        channel,
        LocalDate.of(2026, 9, 1),
        LocalDate.of(2026, 9, 30),
        budget,
        null,
        null);
  }

  private static CustomerCommands.CustomerCreate customerInput(
      UUID schoolId, String phone, UUID campaignId) {
    return new CustomerCommands.CustomerCreate(
        UUID.randomUUID(), schoolId, "活动客户", phone, null, null, null, null, campaignId);
  }

  private static String uniquePhone() {
    return String.format(
        java.util.Locale.ROOT,
        "137%08d",
        Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
  }

  private long auditCount(String action, UUID requestId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.customer_event where tenant_id=? and action=? and request_id=?")) {
      s.setObject(1, TENANT);
      s.setString(2, action);
      s.setObject(3, requestId);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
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

  private HttpClient login(String username, String password) throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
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

  private static OffsetDateTime at(int month, int day) {
    return LocalDate.of(2026, month, day).atTime(10, 0).atZone(LOCAL_ZONE).toOffsetDateTime();
  }

  private static UUID customer(
      String name,
      UUID owner,
      OffsetDateTime createdAt,
      OffsetDateTime consultAt,
      UUID campaignId,
      UUID mergedInto)
      throws Exception {
    var id = UUID.randomUUID();
    var phone = uniquePhone();
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + "normalized_phone,created_at,effective_consult_at,campaign_id) values (?,?,?,?,?,?,?,?,?,?,?)",
        id,
        TENANT,
        SCHOOL,
        owner,
        owner,
        name,
        phone,
        phone,
        createdAt,
        consultAt,
        campaignId);
    return id;
  }

  private static UUID campaignRow(UUID schoolId, String name) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into admissions.marketing_campaign(id,tenant_id,school_id,name,start_date,end_date,"
            + "status,budget_amount,actual_amount,participant_count,owner_id) values (?,?,?,?,?,?,'PLANNED',0,0,0,?)",
        id,
        TENANT,
        schoolId,
        name,
        LocalDate.of(2026, 9, 1),
        LocalDate.of(2026, 9, 30),
        ADMIN);
    return id;
  }

  private static void link(UUID customerId, UUID owner, OffsetDateTime createdAt) throws Exception {
    var studentId = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,'UNKNOWN',?)",
        studentId,
        TENANT,
        "CMP-" + studentId.toString().substring(0, 8),
        "学员" + studentId.toString().substring(0, 8),
        SCHOOL);
    update(
        "insert into admissions.customer_student_link(tenant_id,customer_id,student_id,school_id,"
            + "owner_id,request_id,fingerprint,created_at) values (?,?,?,?,?,?,?,?)",
        TENANT,
        customerId,
        studentId,
        SCHOOL,
        owner,
        UUID.randomUUID(),
        "0".repeat(64),
        createdAt);
  }

  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
}
