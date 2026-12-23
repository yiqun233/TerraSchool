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
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.admissions.api.CustomerTeamSummary;

/** 主管团队工作跟踪看板：范围口径与客户统计一致（顾问只见自己、主管见团队、租户管理员只见本人与岗位范围）， 以及跟进次数、最后跟进时间与导出审计。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TeamSummaryTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CONSULTANT = UUID.randomUUID(),
      CONSULTANT2 = UUID.randomUUID(),
      LEAD = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      LEAD_ROLE = UUID.randomUUID();
  static final String CONSULTANT_PASSWORD = UUID.randomUUID().toString(),
      CONSULTANT2_PASSWORD = UUID.randomUUID().toString(),
      LEAD_PASSWORD = UUID.randomUUID().toString(),
      ADMIN_PASSWORD = UUID.randomUUID().toString();
  static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");
  static final String FROM = "2026-10-01", TO = "2026-10-31";

  @LocalServerPort int port;
  @Autowired CustomerTeamSummary.Queries queries;
  @Autowired CustomerTeamSummary.Exports exports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'看板机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','看板学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    account(CONSULTANT, CONSULTANT_PASSWORD, false);
    account(CONSULTANT2, CONSULTANT2_PASSWORD, false);
    account(LEAD, LEAD_PASSWORD, false);
    account(ADMIN, ADMIN_PASSWORD, true);
    grant(ADMIN, "TEAM_SUMMARY_READ");
    grant(ADMIN, "CUSTOMER_READ");
    grant(ADMIN, "CUSTOMER_POOL_READ");
    employee(CONSULTANT, "顾问甲");
    employee(CONSULTANT2, "顾问乙");
    employee(LEAD, "招生主管");
    employee(ADMIN, "机构管理员");
    for (var action : List.of("TEAM_SUMMARY_READ", "CUSTOMER_READ", "CUSTOMER_PHONE_READ"))
      grant(CONSULTANT, action);
    grant(CONSULTANT2, "CUSTOMER_READ");

    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,'LEAD','招生主管')",
        LEAD_ROLE,
        TENANT);
    for (var action : List.of("TEAM_SUMMARY_READ", "CUSTOMER_READ"))
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,'ALLOW')",
          TENANT,
          LEAD_ROLE,
          action);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        LEAD,
        LEAD_ROLE,
        SCHOOL);
    for (var member : List.of(CONSULTANT, CONSULTANT2))
      update(
          "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,"
              + "access_level,member_account_id) values (?,?,?,'CUSTOMER','READ',?)",
          TENANT,
          LEAD_ROLE,
          SCHOOL,
          member);

    var handled = customer("顾问甲客户", CONSULTANT, at(10, 2), at(10, 3), false);
    var converted = customer("顾问甲转学员", CONSULTANT, at(10, 4), null, false);
    customer("顾问乙客户", CONSULTANT2, at(10, 5), null, false);
    customer("主管客户", LEAD, at(10, 6), null, false);
    customer("公海客户", null, at(10, 7), null, true);
    customer("管理员客户", ADMIN, at(10, 9), null, false);
    customer(
        "去年客户",
        CONSULTANT,
        LocalDate.of(2025, 12, 1).atTime(10, 0).atZone(LOCAL_ZONE).toOffsetDateTime(),
        null,
        false);
    followup(handled, CONSULTANT, at(10, 3));
    followup(handled, CONSULTANT, at(10, 8));
    link(converted, CONSULTANT, at(10, 5));
  }

  @Test
  void consultantSeesOnlyOwnCustomers() {
    var summary = as(CONSULTANT, () -> queries.teamSummary(SCHOOL, FROM, TO));
    assertThat(summary.from()).isEqualTo(FROM);
    assertThat(summary.to()).isEqualTo(TO);
    assertThat(summary.rows()).hasSize(1);
    var row = summary.rows().get(0);
    assertThat(row.ownerId()).isEqualTo(CONSULTANT);
    assertThat(row.ownerName()).isEqualTo("顾问甲");
    assertThat(row.registered()).isEqualTo(2);
    assertThat(row.effectiveConsult()).isEqualTo(1);
    assertThat(row.converted()).isEqualTo(1);
    assertThat(row.conversionRate().toPlainString()).isEqualTo("0.5000");
    assertThat(row.followupCount()).isEqualTo(2);
    assertThat(row.lastFollowupAt()).isEqualTo("2026-10-08 10:00");
    assertThat(summary.total().ownerName()).isEqualTo("合计");
    assertThat(summary.total().registered()).isEqualTo(2);
    assertThat(summary.total().followupCount()).isEqualTo(2);

    var empty = as(CONSULTANT, () -> queries.teamSummary(SCHOOL, "2025-01-01", "2025-01-31"));
    assertThat(empty.rows()).isEmpty();
    assertThat(empty.total().registered()).isZero();
    assertThat(empty.total().conversionRate().toPlainString()).isEqualTo("0.0000");
  }

  @Test
  void leadSeesEveryTeamMember() {
    var summary = as(LEAD, () -> queries.teamSummary(SCHOOL, FROM, TO));
    assertThat(summary.rows())
        .extracting(CustomerTeamSummary.TeamSummaryRow::ownerId)
        .containsExactlyInAnyOrder(CONSULTANT, CONSULTANT2, LEAD);
    assertThat(summary.rows()).allSatisfy(row -> assertThat(row.ownerId()).isNotNull());
    var consultantRow =
        summary.rows().stream()
            .filter(row -> row.ownerId().equals(CONSULTANT))
            .findFirst()
            .orElseThrow();
    assertThat(consultantRow.registered()).isEqualTo(2);
    assertThat(summary.total().registered()).isEqualTo(4);
    assertThat(summary.total().converted()).isEqualTo(1);
    assertThat(summary.total().conversionRate().toPlainString()).isEqualTo("0.2500");
    assertThat(summary.total().followupCount()).isEqualTo(2);
  }

  @Test
  void teamFeatureAndDateRangeAreEnforced() {
    assertThatThrownBy(() -> as(CONSULTANT2, () -> queries.teamSummary(SCHOOL, FROM, TO)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> as(CONSULTANT, () -> queries.teamSummary(SCHOOL, "2026-11-01", FROM)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> as(CONSULTANT, () -> queries.teamSummary(SCHOOL, "2026/10/01", TO)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("YYYY-MM-DD");
  }

  @Test
  void tenantAdminSeesOnlyOwnScopeAndPool() {
    var summary = as(ADMIN, () -> queries.teamSummary(SCHOOL, FROM, TO));
    assertThat(summary.rows())
        .extracting(CustomerTeamSummary.TeamSummaryRow::ownerId)
        .doesNotContain(CONSULTANT, CONSULTANT2);
    var own =
        summary.rows().stream()
            .filter(row -> ADMIN.equals(row.ownerId()))
            .findFirst()
            .orElseThrow();
    assertThat(own.registered()).isEqualTo(1);
    var pool =
        summary.rows().stream().filter(row -> row.ownerId() == null).findFirst().orElseThrow();
    assertThat(pool.ownerName()).isEqualTo("未分配");
    assertThat(pool.registered()).isEqualTo(1);
  }

  @Test
  void exportWritesBomCsvAndAudit() throws Exception {
    var export = as(LEAD, () -> exports.exportCsv(SCHOOL, FROM, TO));
    assertThat(export.fileName()).isEqualTo("团队工作跟踪-" + FROM + "-" + TO + ".csv");
    assertThat(export.csv()).startsWith("\uFEFF顾问,登记数,有效咨询数,转学员数,转化率,跟进次数,最后跟进时间\n");
    assertThat(export.csv()).contains("顾问甲,2,1,1,0.5000,2,2026-10-08 10:00");
    assertThat(export.csv()).contains("合计,4,1,1,0.2500,2,2026-10-08 10:00");
    assertThat(auditExportCount()).isGreaterThanOrEqualTo(1);
  }

  @Test
  void httpEndpointReturnsRowsAndCsv() throws Exception {
    var anonymous =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    assertThat(
            get(
                    anonymous,
                    "/api/admissions/customers/team-summary?schoolId="
                        + SCHOOL
                        + "&from="
                        + FROM
                        + "&to="
                        + TO)
                .statusCode())
        .isEqualTo(401);

    var consultant = login("team-" + CONSULTANT, CONSULTANT_PASSWORD);
    var json =
        get(
            consultant,
            "/api/admissions/customers/team-summary?schoolId="
                + SCHOOL
                + "&from="
                + FROM
                + "&to="
                + TO);
    assertThat(json.statusCode()).isEqualTo(200);
    var body = MAPPER.readTree(json.body());
    assertThat(body.get("total").get("registered").asLong()).isEqualTo(2);
    assertThat(body.get("rows")).hasSize(1);

    var csv =
        get(
            consultant,
            "/api/admissions/customers/team-summary/export?schoolId="
                + SCHOOL
                + "&from="
                + FROM
                + "&to="
                + TO);
    assertThat(csv.statusCode()).isEqualTo(200);
    assertThat(csv.headers().firstValue("Content-Type").orElse("")).startsWith("text/csv");
    assertThat(csv.body()).startsWith("\uFEFF顾问");

    var denied = login("team-" + CONSULTANT2, CONSULTANT2_PASSWORD);
    assertThat(
            get(denied, "/api/admissions/customers/team-summary?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(403);
  }

  private long auditExportCount() throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.customer_event where tenant_id=? and action='TEAM_SUMMARY_EXPORTED'")) {
      s.setObject(1, TENANT);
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

  private static void account(UUID id, String password, boolean tenantAdmin) throws Exception {
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,?,?)",
        id,
        TENANT,
        "team-" + id,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(password),
        tenantAdmin);
  }

  private static void employee(UUID accountId, String name) throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        name,
        accountId);
  }

  private static void grant(UUID accountId, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        TENANT,
        accountId,
        SCHOOL,
        action);
  }

  private static OffsetDateTime at(int month, int day) {
    return LocalDate.of(2026, month, day).atTime(10, 0).atZone(LOCAL_ZONE).toOffsetDateTime();
  }

  private static UUID customer(
      String name, UUID owner, OffsetDateTime createdAt, OffsetDateTime consultAt, boolean pool)
      throws Exception {
    var id = UUID.randomUUID();
    var phone = uniquePhone();
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + "normalized_phone,created_at,effective_consult_at,in_pool) values (?,?,?,?,?,?,?,?,?,?,?)",
        id,
        TENANT,
        SCHOOL,
        owner == null ? CONSULTANT : owner,
        owner,
        name,
        phone,
        phone,
        createdAt,
        consultAt,
        pool);
    return id;
  }

  private static void followup(UUID customerId, UUID author, OffsetDateTime createdAt)
      throws Exception {
    update(
        "insert into admissions.customer_followup(id,tenant_id,school_id,customer_id,author_id,"
            + "content,occurred_on,created_at) values (?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        customerId,
        author,
        "电话跟进",
        createdAt.toLocalDate(),
        createdAt);
  }

  private static void link(UUID customerId, UUID owner, OffsetDateTime createdAt) throws Exception {
    var studentId = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,'UNKNOWN',?)",
        studentId,
        TENANT,
        "TSM-" + studentId.toString().substring(0, 8),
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
        "1".repeat(64),
        createdAt);
  }

  private static String uniquePhone() {
    return String.format(
        java.util.Locale.ROOT,
        "138%08d",
        Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
  }

  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
}
