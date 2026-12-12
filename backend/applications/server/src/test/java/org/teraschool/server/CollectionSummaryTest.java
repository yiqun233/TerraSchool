package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.principal;
import static org.teraschool.server.EngineeringTest.update;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.ZoneId;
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
import org.teraschool.finance.api.FinancialReportQueries;

/** 收款汇总：校区分组、净额（实收−退款）、按日/方式分组与导出。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CollectionSummaryTest {
  static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Shanghai")),
      DAY_1 = TODAY.minusDays(3),
      DAY_2 = TODAY.minusDays(2);
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CAMPUS_A = UUID.randomUUID(),
      CAMPUS_B = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      ENROLLMENT_A = UUID.randomUUID(),
      ENROLLMENT_B = UUID.randomUUID(),
      REFUND = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;
  @Autowired FinancialReportQueries reports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "汇总机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','汇总学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','汇总东校区')",
        CAMPUS_A,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','汇总西校区')",
        CAMPUS_B,
        TENANT,
        SCHOOL);
    for (var pair :
        List.of(
            new Object[] {STUDENT_A, "C001", CAMPUS_A}, new Object[] {STUDENT_B, "C002", CAMPUS_B}))
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id) values (?,?,?,?,'MALE',?,?)",
          pair[0],
          TENANT,
          pair[1],
          "汇总学员" + pair[1],
          SCHOOL,
          pair[2]);
    for (var pair :
        List.of(
            new Object[] {ENROLLMENT_A, STUDENT_A, CAMPUS_A, "汇总课程A"},
            new Object[] {ENROLLMENT_B, STUDENT_B, CAMPUS_B, "汇总课程B"}))
      update(
          "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
              + "curriculum_name,product_name,price,hours,settlement_mode,status,campus_id) values"
              + " (?,?,?,?,?,?,?,?,'1000.00','10',0,'ACTIVE',?)",
          pair[0],
          TENANT,
          SCHOOL,
          pair[1],
          UUID.randomUUID(),
          UUID.randomUUID(),
          pair[3],
          pair[3],
          pair[2]);
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,intended_enrollment_id,amount,method,"
            + "occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot) values"
            + " (?,?,?,?,?,'300.00','CASH',?,'CONFIRMED','UNSPECIFIED','现金','预收或历史收款')",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        STUDENT_A,
        ENROLLMENT_A,
        DAY_1);
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,intended_enrollment_id,amount,method,"
            + "occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot) values"
            + " (?,?,?,?,?,'200.00','BANK',?,'CONFIRMED','UNSPECIFIED','银行转账','预收或历史收款')",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        STUDENT_B,
        ENROLLMENT_B,
        DAY_2);
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id) values (?,?,?,'100.00','SETTLED',?)",
        UUID.randomUUID(),
        TENANT,
        STUDENT_A,
        REFUND);
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,reservation_id,amount,"
            + "status,paid_at) values (?,?,?,?,?,(select id from funds.reservation where tenant_id=? and refund_id=?),"
            + "'100.00','PAID',?)",
        REFUND,
        TENANT,
        SCHOOL,
        STUDENT_A,
        ENROLLMENT_A,
        TENANT,
        REFUND,
        DAY_1.atTime(10, 0).atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime());
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(OPS, loginName("summary-ops"), VIEWER, loginName("summary-viewer")).entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'FUNDS_READ','ALLOW')",
        TENANT,
        OPS,
        SCHOOL);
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

  static long scalar(String sql, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      var r = s.executeQuery();
      if (!r.next()) throw new IllegalStateException("没有结果");
      return r.getLong(1);
    }
  }

  @Test
  @Order(1)
  void campusGroupingShowsNetAmount() {
    var summary =
        asActor(
            OPS,
            () -> reports.collectionSummary(SCHOOL, DAY_1.toString(), DAY_2.toString(), "CAMPUS"));
    assertThat(summary.rows()).hasSize(2);
    assertThat(summary.rows())
        .anySatisfy(
            row -> {
              assertThat(row.campusId()).isEqualTo(CAMPUS_A);
              assertThat(row.campusName()).isEqualTo("汇总东校区");
              assertThat(row.receiptCount()).isEqualTo(1L);
              assertThat(row.receiptAmount()).isEqualTo("300.00");
              assertThat(row.refundCount()).isEqualTo(1L);
              assertThat(row.refundAmount()).isEqualTo("100.00");
              assertThat(row.netAmount()).isEqualTo("200.00");
            });
    assertThat(summary.rows())
        .anySatisfy(
            row -> {
              assertThat(row.campusId()).isEqualTo(CAMPUS_B);
              assertThat(row.receiptAmount()).isEqualTo("200.00");
              assertThat(row.refundCount()).isZero();
              assertThat(row.netAmount()).isEqualTo("200.00");
            });
    assertThat(summary.receiptTotal()).isEqualTo("500.00");
    assertThat(summary.refundTotal()).isEqualTo("100.00");
    assertThat(summary.netTotal()).isEqualTo("400.00");
  }

  @Test
  @Order(2)
  void dayAndMethodGroupingAlsoSubtractRefunds() {
    var byDay =
        asActor(
            OPS,
            () -> reports.collectionSummary(SCHOOL, DAY_1.toString(), DAY_2.toString(), "DAY"));
    assertThat(byDay.rows()).hasSize(2);
    assertThat(byDay.rows())
        .anySatisfy(
            row -> {
              assertThat(row.day()).isEqualTo(DAY_1.toString());
              assertThat(row.receiptAmount()).isEqualTo("300.00");
              assertThat(row.refundAmount()).isEqualTo("100.00");
              assertThat(row.netAmount()).isEqualTo("200.00");
            });
    assertThat(byDay.rows())
        .anySatisfy(
            row -> {
              assertThat(row.day()).isEqualTo(DAY_2.toString());
              assertThat(row.receiptAmount()).isEqualTo("200.00");
              assertThat(row.netAmount()).isEqualTo("200.00");
            });
    var byMethod =
        asActor(
            OPS,
            () -> reports.collectionSummary(SCHOOL, DAY_1.toString(), DAY_2.toString(), "METHOD"));
    assertThat(byMethod.rows()).hasSize(2);
    assertThat(byMethod.rows())
        .anySatisfy(
            row -> {
              assertThat(row.method()).isEqualTo("CASH");
              assertThat(row.receiptAmount()).isEqualTo("300.00");
              assertThat(row.refundAmount()).isEqualTo("100.00");
              assertThat(row.netAmount()).isEqualTo("200.00");
            });
    assertThat(byMethod.rows())
        .anySatisfy(
            row -> {
              assertThat(row.method()).isEqualTo("BANK");
              assertThat(row.refundAmount()).isEqualTo("0.00");
            });
    // 默认按校区分组。
    var byDefault =
        asActor(
            OPS, () -> reports.collectionSummary(SCHOOL, DAY_1.toString(), DAY_2.toString(), null));
    assertThat(byDefault.rows()).allSatisfy(row -> assertThat(row.campusId()).isNotNull());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.collectionSummary(
                            SCHOOL, DAY_1.toString(), DAY_2.toString(), "WEEK")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("分组维度须为 DAY、METHOD 或 CAMPUS");
  }

  @Test
  @Order(3)
  void exportHasBomTotalsRowAndAudit() throws Exception {
    var csv =
        asActor(
            OPS,
            () ->
                reports.exportCollectionSummaryCsv(
                    SCHOOL, DAY_1.toString(), DAY_2.toString(), "CAMPUS"));
    assertThat(csv).startsWith("\ufeff");
    assertThat(csv).contains("日期,方式,校区,实收笔数,实收金额,退款笔数,退款金额,净额");
    assertThat(csv).contains("汇总东校区");
    assertThat(csv).contains("合计,,2,500.00,1,100.00,400.00");
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and action='COLLECTION_SUMMARY_EXPORTED'",
                TENANT))
        .isEqualTo(1);
    var line =
        Arrays.stream(csv.split("\r\n")).filter(l -> l.startsWith("合计")).findFirst().orElseThrow();
    assertThat(line).isEqualTo("合计,,2,500.00,1,100.00,400.00");
  }

  @Test
  @Order(4)
  void permissionAndHttpWiring() throws Exception {
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        reports.collectionSummary(
                            SCHOOL, DAY_1.toString(), DAY_2.toString(), "CAMPUS")))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var anonymous = client();
    var path =
        "/api/finance/reports/collection-summary?schoolId="
            + SCHOOL
            + "&from="
            + DAY_1
            + "&to="
            + DAY_2
            + "&groupBy=CAMPUS";
    assertThat(get(anonymous, path).statusCode()).isEqualTo(401);
    var ops = loggedIn("summary-ops");
    var summary = get(ops, path);
    assertThat(summary.statusCode()).isEqualTo(200);
    var body = JSON.readTree(summary.body());
    assertThat(body.get("rows").size()).isEqualTo(2);
    assertThat(body.get("netTotal").asText()).isEqualTo("400.00");
    var viewer = loggedIn("summary-viewer");
    assertThat(get(viewer, path).statusCode()).isEqualTo(403);
    var exported =
        get(
            ops,
            "/api/finance/reports/collection-summary/export?schoolId="
                + SCHOOL
                + "&from="
                + DAY_1
                + "&to="
                + DAY_2
                + "&groupBy=CAMPUS");
    assertThat(exported.statusCode()).isEqualTo(200);
    assertThat(exported.body()).startsWith("\ufeff");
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

  /** 登录名带随机租户后缀，避免同一临时库重跑时撞全局唯一登录名。 */
  static String loginName(String base) {
    return base + "-" + TENANT.toString().substring(0, 8);
  }

  HttpClient loggedIn(String login) throws Exception {
    var client = client();
    var token = JSON.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body = "username=" + loginName(login) + "&password=" + PASSWORD;
    assertThat(postForm(client, "/api/session/login", body, token).statusCode()).isEqualTo(204);
    return client;
  }
}
