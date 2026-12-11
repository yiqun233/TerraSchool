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
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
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
import org.teraschool.admissions.api.CustomerStatistics;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomerStatisticsTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CHANNEL_ONE = UUID.randomUUID(),
      CHANNEL_TWO = UUID.randomUUID(),
      CHANNEL_THREE = UUID.randomUUID(),
      MANAGER = UUID.randomUUID(),
      OWNER_A = UUID.randomUUID(),
      OWNER_B = UUID.randomUUID(),
      LIMITED = UUID.randomUUID(),
      STRANGER = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID();
  static final String MANAGER_PASSWORD = UUID.randomUUID().toString(),
      STRANGER_PASSWORD = UUID.randomUUID().toString(),
      OUTSIDER_PASSWORD = UUID.randomUUID().toString();
  static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");
  static final LocalDate FROM = LocalDate.of(2026, 11, 1), TO = LocalDate.of(2026, 11, 30);

  @LocalServerPort int port;
  @Autowired CustomerStatistics.Queries queries;
  @Autowired CustomerStatistics.Exports exports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'统计机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','统计学校')",
          school,
          TENANT,
          school);
    for (var channel : List.of(CHANNEL_ONE, CHANNEL_TWO, CHANNEL_THREE))
      update(
          "insert into admissions.channel(id,tenant_id,school_id,name) values (?,?,?,?)",
          channel,
          TENANT,
          SCHOOL,
          channelName(channel));
    for (var account : List.of(MANAGER, OWNER_A, OWNER_B, LIMITED, STRANGER, OUTSIDER))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "statistics-" + account,
          "unused");
    for (var account : List.of(MANAGER, STRANGER, OUTSIDER))
      update(
          "update identity.account set password_hash=? where id=?",
          PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(password(account)),
          account);
    for (var account : List.of(OWNER_A, OWNER_B, LIMITED)) grant(account, SCHOOL, "CUSTOMER_READ");
    grant(OUTSIDER, OTHER_SCHOOL, "CUSTOMER_READ");
    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "STATISTICS_TEAM_" + role,
        "招生统计团队");
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_POOL_READ"))
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,'ALLOW')",
          TENANT,
          role,
          action);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        MANAGER,
        role,
        SCHOOL);
    for (var member : List.of(OWNER_A, OWNER_B))
      update(
          "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id) values (?,?,?,'CUSTOMER','READ',?)",
          TENANT,
          role,
          SCHOOL,
          member);
    employee(OWNER_A, "员工甲");
    employee(OWNER_B, "员工乙");

    // 渠道一：a1/a2 区间内登记，b2 区间内登记；m1 已合并应被排除。
    customer("甲一", CHANNEL_ONE, OWNER_A, at(11, 5), at(11, 6), null);
    customer("甲二", CHANNEL_ONE, OWNER_A, at(11, 10), null, null);
    // a3 登记在区间外，但有效咨询与转学员落在区间内。
    var a3 = customer("甲三", CHANNEL_TWO, OWNER_A, at(10, 20), at(11, 2), null);
    customer("乙一", CHANNEL_TWO, OWNER_B, at(11, 12), at(11, 13), null);
    customer("乙二", CHANNEL_ONE, OWNER_B, at(11, 15), at(11, 16), null);
    // b3 登记在区间外且未登记渠道。
    customer("乙三", null, OWNER_B, at(12, 1), null, null);
    // 公海（未分配）客户：p1 区间内登记，p2 登记与咨询均在区间外。
    var p1 = customer("公一", CHANNEL_THREE, null, at(11, 8), at(11, 9), null);
    customer("公二", null, null, at(10, 1), at(10, 2), null);
    // 合并到甲一的客户不应计入统计。
    var a1 = customerId("甲一");
    customer("合并", CHANNEL_ONE, OWNER_A, at(11, 7), null, a1);
    // 仅本人可见的账号自有客户。
    customer("限一", CHANNEL_ONE, LIMITED, at(11, 20), null, null);

    link(a1, OWNER_A, at(11, 10));
    link(a3, OWNER_A, at(11, 3));
    link(customerId("乙一"), OWNER_B, at(11, 20));
    link(p1, MANAGER, at(11, 11));
  }

  @Test
  void channelGroupingCountsRegisteredConsultedAndConvertedCustomers() {
    var result = statistics(MANAGER, FROM.toString(), TO.toString(), "CHANNEL");
    assertThat(result.groupBy()).isEqualTo("CHANNEL");
    assertThat(result.from()).isEqualTo("2026-11-01");
    assertThat(result.to()).isEqualTo("2026-11-30");
    var groups = byLabel(result);
    assertGroup(groups.get("渠道一"), CHANNEL_ONE, 3, 2, 1, "0.3333");
    assertGroup(groups.get("渠道二"), CHANNEL_TWO, 1, 2, 2, "2.0000");
    assertGroup(groups.get("渠道三"), CHANNEL_THREE, 1, 1, 1, "1.0000");
    assertGroup(groups.get("未登记渠道"), null, 0, 0, 0, "0.0000");
    assertGroup(result.total(), null, 5, 5, 4, "0.8000");
    assertThat(result.total().label()).isEqualTo("合计");
  }

  @Test
  void ownerGroupingIncludesEmployeesAndUnassignedPoolCustomers() {
    var result = statistics(MANAGER, FROM.toString(), TO.toString(), "OWNER");
    assertThat(result.groupBy()).isEqualTo("OWNER");
    var groups = byLabel(result);
    assertGroup(groups.get("员工甲"), OWNER_A, 2, 2, 2, "1.0000");
    assertGroup(groups.get("员工乙"), OWNER_B, 2, 2, 1, "0.5000");
    assertGroup(groups.get("未分配"), null, 1, 1, 1, "1.0000");
    assertGroup(result.total(), null, 5, 5, 4, "0.8000");
  }

  @Test
  void mergedAndOutOfRangeCustomersAreNotCounted() {
    var result = statistics(MANAGER, FROM.toString(), TO.toString(), "CHANNEL");
    var groups = byLabel(result);
    // 渠道一有 a1、a2、b2 三张登记，合并客户与区间外登记都不计入。
    assertThat(groups.get("渠道一").registered()).isEqualTo(3);
    // 未登记渠道的两张客户都登记在区间外。
    assertThat(groups.get("未登记渠道").registered()).isZero();
    assertThat(result.total().registered()).isEqualTo(5);
  }

  @Test
  void defaultRangeCoversCurrentMonthAndEchoesTheSameRange() {
    var today = LocalDate.now(LOCAL_ZONE);
    var result = statistics(MANAGER, null, null, "CHANNEL");
    assertThat(result.from()).isEqualTo(today.withDayOfMonth(1).toString());
    assertThat(result.to()).isEqualTo(today.toString());
    var explicit = statistics(MANAGER, result.from(), result.to(), "CHANNEL");
    assertThat(explicit.groups()).isEqualTo(result.groups());
    assertThat(explicit.total()).isEqualTo(result.total());
  }

  @Test
  void conversionRateKeepsFourDecimalsAndStaysZeroWithoutRegistrations() {
    var groups = byLabel(statistics(MANAGER, FROM.toString(), TO.toString(), "CHANNEL"));
    assertThat(groups.get("渠道一").conversionRate().toPlainString()).isEqualTo("0.3333");
    assertThat(groups.get("未登记渠道").conversionRate().toPlainString()).isEqualTo("0.0000");
    var ownerGroups = byLabel(statistics(OWNER_A, FROM.toString(), TO.toString(), "CHANNEL"));
    // 甲三登记在区间外但已转学员，登记数为 0 时转化率固定 0.0000。
    assertGroup(ownerGroups.get("渠道二"), CHANNEL_TWO, 0, 1, 1, "0.0000");
  }

  @Test
  void invalidRangeAndGroupingAreRejected() {
    assertThatThrownBy(() -> statistics(MANAGER, "2026-11-30", "2026-11-01", "CHANNEL"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("不能晚于");
    assertThatThrownBy(() -> statistics(MANAGER, "2025-11-30", "2026-12-01", "CHANNEL"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("366");
    assertThatThrownBy(() -> statistics(MANAGER, "2026-13-01", "2026-12-01", "CHANNEL"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("YYYY-MM-DD");
    assertThatThrownBy(() -> statistics(MANAGER, FROM.toString(), TO.toString(), "SOURCE"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("CHANNEL");
    // 含首尾正好 366 天允许。
    var result = statistics(MANAGER, "2025-12-01", "2026-12-01", "CHANNEL");
    assertThat(result.from()).isEqualTo("2025-12-01");
    assertThat(result.to()).isEqualTo("2026-12-01");
  }

  @Test
  void statisticsStaysWithinTheVisibleCustomerScope() {
    var limited = byLabel(statistics(LIMITED, FROM.toString(), TO.toString(), "CHANNEL"));
    assertThat(limited.keySet()).containsExactly("渠道一");
    assertGroup(limited.get("渠道一"), CHANNEL_ONE, 1, 0, 0, "0.0000");
    var owner = byLabel(statistics(OWNER_A, FROM.toString(), TO.toString(), "CHANNEL"));
    assertGroup(owner.get("渠道一"), CHANNEL_ONE, 2, 1, 1, "0.5000");
    assertThat(owner.containsKey("未登记渠道")).isFalse();
  }

  @Test
  void httpEndpointChecksPermissionAndRange() throws Exception {
    var anonymous =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    assertThat(get(anonymous, statisticsPath()).statusCode()).isEqualTo(401);

    var manager = login("statistics-" + MANAGER, MANAGER_PASSWORD);
    var response = get(manager, statisticsPath());
    assertThat(response.statusCode()).isEqualTo(200);
    var body = JsonMapperHolder.MAPPER.readTree(response.body());
    assertThat(body.get("groupBy").asText()).isEqualTo("CHANNEL");
    assertThat(body.get("groups")).hasSize(4);
    assertThat(get(manager, statisticsPath() + "&from=2026-11-30&to=2026-11-01").statusCode())
        .isEqualTo(400);
    assertThat(get(manager, statisticsPath() + "&groupBy=SOURCE").statusCode()).isEqualTo(400);

    var stranger = login("statistics-" + STRANGER, STRANGER_PASSWORD);
    assertThat(get(stranger, statisticsPath()).statusCode()).isEqualTo(403);
    var outsider = login("statistics-" + OUTSIDER, OUTSIDER_PASSWORD);
    assertThat(get(outsider, statisticsPath()).statusCode()).isEqualTo(403);
  }

  @Test
  void exportWritesBomHeaderGroupsAndTotalRowWithAudit() throws Exception {
    CustomerStatistics.Export csv;
    try (var trace =
        org.teraschool.platform.api.RequestTrace.open(
            org.teraschool.platform.api.RequestTrace.Source.APPLICATION)) {
      csv =
          asActor(
              MANAGER, () -> exports.exportCsv(SCHOOL, FROM.toString(), TO.toString(), "CHANNEL"));
    }
    assertThat(csv.fileName()).isEqualTo("客户转化统计-2026-11-01-2026-11-30.csv");
    assertThat(csv.csv()).startsWith("\uFEFF");
    var lines = csv.csv().replace("\uFEFF", "").split("\n");
    assertThat(lines[0]).isEqualTo("分组,登记数,有效咨询数,转学员数,转化率");
    assertThat(lines).contains("渠道一,3,2,1,0.3333", "渠道二,1,2,2,2.0000");
    assertThat(lines[lines.length - 1]).isEqualTo("合计,5,5,4,0.8000");
    assertThat(auditCount()).isEqualTo(1);
  }

  @Test
  void exportWithoutSchoolPermissionIsRejectedAndNotAudited() throws Exception {
    var before = auditCount();
    assertThatThrownBy(
            () ->
                asActor(
                    STRANGER,
                    () -> exports.exportCsv(SCHOOL, FROM.toString(), TO.toString(), "CHANNEL")))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(auditCount()).isEqualTo(before);
    assertThatThrownBy(
            () ->
                asActor(
                    OUTSIDER,
                    () -> exports.exportCsv(SCHOOL, FROM.toString(), TO.toString(), "CHANNEL")))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  private long auditCount() throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.customer_event where tenant_id=? and action='STATISTICS_EXPORTED'")) {
      s.setObject(1, TENANT);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  private static String statisticsPath() {
    return "/api/admissions/customers/statistics?schoolId="
        + SCHOOL
        + "&from=2026-11-01&to=2026-11-30";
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
    var token = JsonMapperHolder.MAPPER.readTree(csrf.body()).get("token").asText();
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

  private CustomerStatistics statistics(UUID actor, String from, String to, String groupBy) {
    return asActor(actor, () -> queries.statistics(SCHOOL, from, to, groupBy));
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

  private static void assertGroup(
      CustomerStatistics.Group actual,
      UUID key,
      long registered,
      long consult,
      long converted,
      String rate) {
    assertThat(actual).isNotNull();
    assertThat(actual.key()).isEqualTo(key);
    assertThat(actual.registered()).isEqualTo(registered);
    assertThat(actual.effectiveConsult()).isEqualTo(consult);
    assertThat(actual.converted()).isEqualTo(converted);
    assertThat(actual.conversionRate()).isEqualByComparingTo(rate);
    assertThat(actual.conversionRate().toPlainString()).isEqualTo(rate);
  }

  private static Map<String, CustomerStatistics.Group> byLabel(CustomerStatistics statistics) {
    return statistics.groups().stream()
        .collect(Collectors.toMap(CustomerStatistics.Group::label, group -> group));
  }

  private static void grant(UUID account, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        school,
        action);
  }

  private static void employee(UUID account, String name) throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        name,
        account);
  }

  private static String channelName(UUID channel) {
    if (channel.equals(CHANNEL_ONE)) return "渠道一";
    if (channel.equals(CHANNEL_TWO)) return "渠道二";
    return "渠道三";
  }

  private static String password(UUID account) {
    if (account.equals(MANAGER)) return MANAGER_PASSWORD;
    if (account.equals(STRANGER)) return STRANGER_PASSWORD;
    return OUTSIDER_PASSWORD;
  }

  private static OffsetDateTime at(int month, int day) {
    return LocalDate.of(2026, month, day).atTime(10, 0).atZone(LOCAL_ZONE).toOffsetDateTime();
  }

  private static UUID customerId(String suffix) {
    return CUSTOMER_IDS.get(suffix);
  }

  private static final Map<String, UUID> CUSTOMER_IDS = new java.util.LinkedHashMap<>();

  private static UUID customer(
      String suffix,
      UUID channel,
      UUID owner,
      OffsetDateTime createdAt,
      OffsetDateTime consultAt,
      UUID mergedInto)
      throws Exception {
    var id = UUID.randomUUID();
    CUSTOMER_IDS.put(suffix, id);
    // 合并标记与合并时间必须成对写入（customer_merge_state_check）。
    var mergedAt = mergedInto == null ? null : createdAt;
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,name,phone,"
            + "normalized_phone,channel_id,created_at,owner_id,in_pool,effective_consult_at,"
            + "merged_into_id,merged_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        id,
        TENANT,
        SCHOOL,
        owner == null ? MANAGER : owner,
        "客户" + suffix,
        "1390000" + CUSTOMER_IDS.size(),
        "1390000" + CUSTOMER_IDS.size(),
        channel,
        createdAt,
        owner,
        owner == null,
        consultAt,
        mergedInto,
        mergedAt);
    return id;
  }

  private static void link(UUID customerId, UUID owner, OffsetDateTime createdAt) throws Exception {
    var studentId = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,'UNKNOWN',?)",
        studentId,
        TENANT,
        "STAT-" + studentId.toString().substring(0, 8),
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

  /** 测试共用一个 JSON 映射器，避免每条用例重复构建。 */
  static final class JsonMapperHolder {
    static final tools.jackson.databind.json.JsonMapper MAPPER =
        tools.jackson.databind.json.JsonMapper.builder().build();
  }
}
