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
import org.teraschool.funds.api.*;

/** 收款审核台：汇总、明细、批量审核、审核日期更正与导出。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReceiptReviewTest {
  static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Shanghai")),
      DAY_1 = TODAY.minusDays(2),
      DAY_2 = TODAY.minusDays(1);
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CAMPUS_A = UUID.randomUUID(),
      CAMPUS_B = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      ENROLLMENT_A = UUID.randomUUID(),
      ENROLLMENT_B = UUID.randomUUID(),
      RECEIPT_A = UUID.randomUUID(),
      RECEIPT_B = UUID.randomUUID(),
      RECEIPT_C = UUID.randomUUID(),
      REVIEWER = UUID.randomUUID(),
      CORRECTOR = UUID.randomUUID(),
      VIEWER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;
  @Autowired ReceiptReviewQueries queries;
  @Autowired ReceiptReviewCommands commands;
  @Autowired FormalReceipts formal;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "审核台机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','审核台学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','东校区')",
        CAMPUS_A,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','西校区')",
        CAMPUS_B,
        TENANT,
        SCHOOL);
    for (var pair :
        List.of(
            new Object[] {STUDENT_A, "R001", CAMPUS_A}, new Object[] {STUDENT_B, "R002", CAMPUS_B}))
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id) values (?,?,?,?,'FEMALE',?,?)",
          pair[0],
          TENANT,
          pair[1],
          "审核学员" + pair[1],
          SCHOOL,
          pair[2]);
    for (var pair :
        List.of(
            new Object[] {ENROLLMENT_A, STUDENT_A, CAMPUS_A, "审核课程A"},
            new Object[] {ENROLLMENT_B, STUDENT_B, CAMPUS_B, "审核课程B"}))
      update(
          "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,enrollment_no,product_id,"
              + "price_version_id,curriculum_name,product_name,price,hours,settlement_mode,status,campus_id) values"
              + " (?,?,?,?,?,?,?,?,?,'1000.00','10',0,'ACTIVE',?)",
          pair[0],
          TENANT,
          SCHOOL,
          pair[1],
          "E-" + pair[1],
          UUID.randomUUID(),
          UUID.randomUUID(),
          pair[3],
          pair[3],
          pair[2]);
    for (var row :
        List.of(
            new Object[] {RECEIPT_A, STUDENT_A, ENROLLMENT_A, "300.00", "CASH", DAY_1, "R-A"},
            new Object[] {RECEIPT_B, STUDENT_A, ENROLLMENT_A, "200.00", "BANK", DAY_1, "R-B"},
            new Object[] {RECEIPT_C, STUDENT_B, ENROLLMENT_B, "500.00", "CASH", DAY_2, "R-C"}))
      update(
          "insert into funds.receipt(id,tenant_id,school_id,student_id,intended_enrollment_id,amount,"
              + "method,occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot)"
              + " values (?,?,?,?,?,?,?,?,'CONFIRMED','UNSPECIFIED',?,'预收或历史收款')",
          row[0],
          TENANT,
          SCHOOL,
          row[1],
          row[2],
          new BigDecimal((String) row[3]),
          row[4],
          row[5],
          "CASH".equals(row[4]) ? "现金" : "银行转账");
    update(
        "insert into audit.funds_event(tenant_id,school_id,resource_id,actor_id,action,trace_id) select tenant_id,school_id,id,case when id=? then ?::uuid else ?::uuid end,'RECEIPT_CONFIRMED',uuidv7() from funds.receipt where tenant_id=?",
        RECEIPT_B,
        CORRECTOR,
        VIEWER,
        TENANT);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                REVIEWER, loginName("review-checker"),
                CORRECTOR, loginName("review-corrector"),
                VIEWER, loginName("review-viewer"))
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action : new String[] {"FUNDS_READ", "RECEIPT_REVIEW"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          REVIEWER,
          SCHOOL,
          action);
    for (var action : new String[] {"FUNDS_READ", "RECEIPT_REVIEW", "RECEIPT_REVIEW_DATE_CORRECT"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          CORRECTOR,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'FUNDS_READ','ALLOW')",
        TENANT,
        VIEWER,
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
  void summariesGroupByDayMethodAndCampus() {
    var rows =
        asActor(REVIEWER, () -> queries.summaries(SCHOOL, DAY_1.toString(), DAY_2.toString()));
    assertThat(rows).hasSize(3);
    assertThat(rows)
        .anySatisfy(
            row -> {
              assertThat(row.day()).isEqualTo(DAY_1.toString());
              assertThat(row.method()).isEqualTo("CASH");
              assertThat(row.campusName()).isEqualTo("东校区");
              assertThat(row.receiptCount()).isEqualTo(1L);
              assertThat(row.amount()).isEqualTo("300.00");
            });
    assertThat(rows)
        .anySatisfy(
            row -> {
              assertThat(row.method()).isEqualTo("BANK");
              assertThat(row.campusName()).isEqualTo("东校区");
              assertThat(row.amount()).isEqualTo("200.00");
            });
    assertThat(rows)
        .anySatisfy(
            row -> {
              assertThat(row.day()).isEqualTo(DAY_2.toString());
              assertThat(row.method()).isEqualTo("CASH");
              assertThat(row.campusName()).isEqualTo("西校区");
              assertThat(row.receiptCount()).isEqualTo(1L);
              assertThat(row.amount()).isEqualTo("500.00");
            });
    // 只查一天不应带上其他日期。
    assertThat(
            asActor(REVIEWER, () -> queries.summaries(SCHOOL, DAY_2.toString(), DAY_2.toString())))
        .hasSize(1);
    assertThatThrownBy(
            () ->
                asActor(
                    REVIEWER, () -> queries.summaries(SCHOOL, DAY_2.toString(), DAY_1.toString())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结束日期不得早于开始日期");
  }

  @Test
  @Order(2)
  void detailsCarryStudentEnrollmentAndReviewState() {
    var rows = asActor(REVIEWER, () -> queries.details(SCHOOL, DAY_1.toString(), DAY_2.toString()));
    assertThat(rows).hasSize(3);
    assertThat(rows)
        .anySatisfy(
            row -> {
              assertThat(row.receiptId()).isEqualTo(RECEIPT_A);
              assertThat(row.studentNo()).isEqualTo("R001");
              assertThat(row.enrollmentNo()).isNotBlank();
              assertThat(row.productName()).isEqualTo("审核课程A");
              assertThat(row.campusName()).isEqualTo("东校区");
              assertThat(row.amount()).isEqualTo("300.00");
              assertThat(row.method()).isEqualTo("CASH");
              assertThat(row.occurredOn()).isEqualTo(DAY_1.toString());
              assertThat(row.status()).isEqualTo("CONFIRMED");
              assertThat(row.reviewed()).isFalse();
              assertThat(row.reviewedOn()).isNull();
            });
    assertThat(rows)
        .anySatisfy(
            row -> {
              assertThat(row.receiptId()).isEqualTo(RECEIPT_C);
              assertThat(row.campusName()).isEqualTo("西校区");
              assertThat(row.studentName()).isEqualTo("审核学员R002");
            });
  }

  @Test
  @Order(3)
  void batchReviewConfirmsAndIsIdempotent() throws Exception {
    assertThatThrownBy(() -> asActor(CORRECTOR, () -> formal.review(RECEIPT_B)))
        .hasMessage("RECEIPT_SELF_REVIEW");
    assertThatThrownBy(
            () ->
                asActor(
                    CORRECTOR,
                    () ->
                        commands.confirmBatch(
                            new ConfirmReceiptReviews(
                                UUID.randomUUID(), List.of(RECEIPT_A, RECEIPT_B)))))
        .hasMessage("RECEIPT_SELF_REVIEW");
    assertThat(scalar("select count(*) from funds.receipt_review where tenant_id=?", TENANT))
        .isZero();
    var result =
        asActor(
            REVIEWER,
            () ->
                commands.confirmBatch(
                    new ConfirmReceiptReviews(UUID.randomUUID(), List.of(RECEIPT_A, RECEIPT_B))));
    assertThat(result.reviewedReceiptIds()).containsExactlyInAnyOrder(RECEIPT_A, RECEIPT_B);
    assertThat(result.alreadyReviewedReceiptIds()).isEmpty();
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and action='RECEIPT_REVIEWED' and resource_id in (?,?)",
                TENANT,
                RECEIPT_A,
                RECEIPT_B))
        .isEqualTo(2);
    var again =
        asActor(
            REVIEWER,
            () ->
                commands.confirmBatch(
                    new ConfirmReceiptReviews(UUID.randomUUID(), List.of(RECEIPT_A, RECEIPT_B))));
    assertThat(again.reviewedReceiptIds()).isEmpty();
    assertThat(again.alreadyReviewedReceiptIds()).containsExactlyInAnyOrder(RECEIPT_A, RECEIPT_B);
    // 同一请求号重放不重复写审计。
    var requestId = UUID.randomUUID();
    asActor(
        REVIEWER,
        () -> commands.confirmBatch(new ConfirmReceiptReviews(requestId, List.of(RECEIPT_C))));
    asActor(
        REVIEWER,
        () -> commands.confirmBatch(new ConfirmReceiptReviews(requestId, List.of(RECEIPT_C))));
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and action='RECEIPT_REVIEWED' and resource_id=?",
                TENANT,
                RECEIPT_C))
        .isEqualTo(1);
    assertThat(
            scalar(
                "select count(*) from funds.receipt_review where tenant_id=? and receipt_id=?",
                TENANT,
                RECEIPT_C))
        .isEqualTo(1);
    var details =
        asActor(REVIEWER, () -> queries.details(SCHOOL, DAY_1.toString(), DAY_2.toString()));
    assertThat(details).allSatisfy(row -> assertThat(row.reviewed()).isTrue());
    assertThat(details)
        .anySatisfy(row -> assertThat(row.reviewedBy()).isEqualTo(loginName("review-checker")));
  }

  @Test
  @Order(4)
  void reviewDateCorrectionRequiresPermissionAndAudits() throws Exception {
    var correction =
        new CorrectReceiptReviewDate(UUID.randomUUID(), RECEIPT_A, DAY_1.toString(), "录入时看错");
    assertThatThrownBy(() -> asActor(REVIEWER, () -> commands.correctReviewDate(correction)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    CORRECTOR,
                    () ->
                        commands.correctReviewDate(
                            new CorrectReceiptReviewDate(
                                UUID.randomUUID(), RECEIPT_A, DAY_1.toString(), "  "))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("更正原因不能为空");
    var detail = asActor(CORRECTOR, () -> commands.correctReviewDate(correction));
    assertThat(detail.reviewedOn()).isEqualTo(DAY_1.toString());
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and action='RECEIPT_REVIEW_DATE_CORRECTED' and resource_id=? and changed_fields like 'reviewed_on:%->"
                    + DAY_1
                    + ";reason=录入时看错'",
                TENANT,
                RECEIPT_A))
        .isEqualTo(1);
    // 同请求号重放不再重复写审计。
    var replay = asActor(CORRECTOR, () -> commands.correctReviewDate(correction));
    assertThat(replay.reviewedOn()).isEqualTo(DAY_1.toString());
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and action='RECEIPT_REVIEW_DATE_CORRECTED'",
                TENANT))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    CORRECTOR,
                    () ->
                        commands.correctReviewDate(
                            new CorrectReceiptReviewDate(
                                UUID.randomUUID(), UUID.randomUUID(), DAY_1.toString(), "不存在"))))
        .isInstanceOf(FundsConflict.class)
        .hasMessageContaining("RECEIPT_NOT_REVIEWED");
  }

  @Test
  @Order(5)
  void exportCsvHasBomAndAudits() throws Exception {
    var summary =
        asActor(
            REVIEWER,
            () -> queries.exportCsv(SCHOOL, DAY_1.toString(), DAY_2.toString(), "SUMMARY"));
    assertThat(summary).startsWith("\ufeff");
    assertThat(summary).contains("收款日期,收款方式,学校,校区,笔数,金额");
    assertThat(summary).contains("东校区");
    assertThat(summary).contains("500.00");
    var detail =
        asActor(
            REVIEWER,
            () -> queries.exportCsv(SCHOOL, DAY_1.toString(), DAY_2.toString(), "DETAIL"));
    assertThat(detail).startsWith("\ufeff");
    assertThat(detail).contains("收款编号,学员号,学员姓名,报名号,商品,学校,校区,金额,方式,到账日,状态,审核状态,审核日期,审核人,审核时间");
    assertThat(detail).contains(loginName("review-checker"));
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where tenant_id=? and action='RECEIPT_REVIEWS_EXPORTED'",
                TENANT))
        .isEqualTo(2);
    assertThatThrownBy(
            () ->
                asActor(
                    REVIEWER,
                    () -> queries.exportCsv(SCHOOL, DAY_1.toString(), DAY_2.toString(), "ALL")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("导出模式须为 SUMMARY 或 DETAIL");
  }

  @Test
  @Order(8)
  void independentDelegationRechecksAuthorityAndOnlyWithdrawsOnce() throws Exception {
    var decider = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) select ?,tenant_id,?,password_hash from identity.account where id=?",
        decider,
        loginName("delegate-check"),
        REVIEWER);
    var grant =
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')";
    var original =
        asActor(CORRECTOR, () -> queries.details(SCHOOL, DAY_2.toString(), DAY_2.toString()))
            .getFirst();
    java.util.function.BiFunction<String, UUID, DelegateReview> cmd =
        (op, key) ->
            new DelegateReview(
                UUID.randomUUID(),
                RECEIPT_C,
                original.reviewedAt(),
                op,
                key,
                "LEAVE",
                "休假凭证 QA-423");
    var apply = cmd.apply("APPLY", null);
    assertThatThrownBy(() -> asActor(CORRECTOR, () -> commands.delegate(apply)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    update(grant, TENANT, CORRECTOR, SCHOOL, "REVIEW_DELEGATE");
    update(grant, TENANT, CORRECTOR, SCHOOL, "REVIEW_DELEGATE_DECIDE");
    for (var action : List.of("FUNDS_READ", "RECEIPT_REVIEW", "REVIEW_DELEGATE_DECIDE"))
      update(grant, TENANT, decider, SCHOOL, action);
    var disabled =
        new DelegateReview(
            UUID.randomUUID(),
            RECEIPT_C,
            original.reviewedAt(),
            "APPLY",
            null,
            "DISABLED",
            "停用凭证 QA");
    assertThatThrownBy(() -> asActor(CORRECTOR, () -> commands.delegate(disabled)))
        .hasMessage("REVIEWER_ACTIVE");
    var temporary = asActor(CORRECTOR, () -> commands.delegate(cmd.apply("APPLY", null)));
    assertThat(
            asActor(
                    CORRECTOR,
                    () -> commands.delegate(cmd.apply("CANCEL", temporary.delegationId())))
                .reviewed())
        .isTrue();
    var first = asActor(CORRECTOR, () -> commands.delegate(apply));
    assertThat(first.reviewed()).isTrue();
    assertThat(first.delegationId()).isNotNull();
    assertThat(asActor(CORRECTOR, () -> commands.delegate(apply)).delegationId())
        .isEqualTo(first.delegationId());
    assertThatThrownBy(
            () ->
                asActor(
                    CORRECTOR, () -> commands.delegate(cmd.apply("APPROVE", first.delegationId()))))
        .hasMessage("DELEGATION_CONFLICT");
    assertThat(
            asActor(decider, () -> commands.delegate(cmd.apply("REJECT", first.delegationId())))
                .reviewed())
        .isTrue();
    var second = asActor(CORRECTOR, () -> commands.delegate(cmd.apply("APPLY", null)));
    var approve = cmd.apply("APPROVE", second.delegationId());
    update(
        "delete from identity.account_permission where account_id=? and action='REVIEW_DELEGATE'",
        CORRECTOR);
    assertThatThrownBy(() -> asActor(decider, () -> commands.delegate(approve)))
        .hasMessage("DELEGATION_CHANGED");
    update(grant, TENANT, CORRECTOR, SCHOOL, "REVIEW_DELEGATE");
    assertThat(asActor(decider, () -> commands.delegate(approve)).reviewed()).isFalse();
    assertThat(asActor(decider, () -> commands.delegate(approve)).reviewed()).isFalse();
    assertThat(
            scalar(
                "select count(*) from funds.review_delegation where receipt_id=? and status='APPROVED'",
                RECEIPT_C))
        .isOne();
  }

  @Test
  @Order(7)
  void withdrawNeedsIndependentPermissionSameMonthOwnerAndCurrentRevision() throws Exception {
    var reviewed =
        asActor(REVIEWER, () -> queries.details(SCHOOL, DAY_2.toString(), DAY_2.toString()))
            .getFirst();
    var cmd =
        new WithdrawReceiptReview(UUID.randomUUID(), RECEIPT_C, reviewed.reviewedAt(), "复核依据需补正");
    assertThatThrownBy(() -> asActor(REVIEWER, () -> commands.withdraw(cmd)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    for (var account : List.of(REVIEWER, CORRECTOR))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'RECEIPT_REVIEW_WITHDRAW','ALLOW')",
          TENANT,
          account,
          SCHOOL);
    assertThatThrownBy(() -> asActor(CORRECTOR, () -> commands.withdraw(cmd)))
        .hasMessage("RECEIPT_REVIEW_OWNER_ONLY");
    update(
        "update funds.receipt_review set reviewed_on=reviewed_on-40 where receipt_id=?", RECEIPT_C);
    assertThatThrownBy(() -> asActor(REVIEWER, () -> commands.withdraw(cmd)))
        .hasMessage("RECEIPT_REVIEW_CROSS_MONTH");
    update(
        "update funds.receipt_review set reviewed_on=(reviewed_at at time zone 'Asia/Shanghai')::date where receipt_id=?",
        RECEIPT_C);
    assertThat(asActor(REVIEWER, () -> commands.withdraw(cmd)).reviewed()).isFalse();
    assertThat(asActor(REVIEWER, () -> commands.withdraw(cmd)).reviewed()).isFalse();
    assertThat(
            scalar(
                "select count(*) from audit.funds_event where resource_id=? and action='RECEIPT_REVIEW_WITHDRAWN'",
                RECEIPT_C))
        .isOne();
    asActor(
        REVIEWER,
        () ->
            commands.confirmBatch(
                new ConfirmReceiptReviews(UUID.randomUUID(), List.of(RECEIPT_C))));
    assertThatThrownBy(
            () ->
                asActor(
                    REVIEWER,
                    () ->
                        commands.withdraw(
                            new WithdrawReceiptReview(
                                UUID.randomUUID(), RECEIPT_C, cmd.reviewedAt(), cmd.reason()))))
        .hasMessage("RECEIPT_REVIEW_CHANGED");
    assertThat(asActor(REVIEWER, () -> commands.withdraw(cmd)).reviewed()).isTrue();
  }

  @Test
  @Order(6)
  void permissionSplitAndHttpWiring() throws Exception {
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER, () -> queries.summaries(SCHOOL, DAY_1.toString(), DAY_2.toString())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        commands.confirmBatch(
                            new ConfirmReceiptReviews(UUID.randomUUID(), List.of(RECEIPT_A)))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var anonymous = client();
    var path = "/api/funds/receipt-reviews?schoolId=" + SCHOOL + "&from=" + DAY_1 + "&to=" + DAY_2;
    assertThat(get(anonymous, path).statusCode()).isEqualTo(401);
    var reviewer = loggedIn("review-checker");
    var summary = get(reviewer, path + "&mode=SUMMARY");
    assertThat(summary.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(summary.body()).isArray()).isTrue();
    var detail = get(reviewer, path + "&mode=DETAIL");
    assertThat(detail.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(detail.body()).size()).isEqualTo(3);

    var exported =
        get(
            reviewer,
            "/api/funds/receipt-reviews/export?schoolId="
                + SCHOOL
                + "&from="
                + DAY_1
                + "&to="
                + DAY_2
                + "&mode=SUMMARY");
    assertThat(exported.statusCode()).isEqualTo(200);
    assertThat(exported.body()).startsWith("\ufeff");
    var viewer = loggedIn("review-viewer");
    assertThat(get(viewer, path + "&mode=SUMMARY").statusCode()).isEqualTo(403);
    var validBody =
        "{\"requestId\":\"" + UUID.randomUUID() + "\",\"receiptIds\":[\"" + RECEIPT_A + "\"]}";
    assertThat(postJson(viewer, "/api/funds/receipt-reviews/batch", validBody).statusCode())
        .isEqualTo(403);
    var bad = postJson(reviewer, "/api/funds/receipt-reviews/batch", "{}");
    assertThat(bad.statusCode()).isEqualTo(400);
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
    var token = JSON.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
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
    var token = JSON.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body = "username=" + loginName(login) + "&password=" + PASSWORD;
    assertThat(postForm(client, "/api/session/login", body, token).statusCode()).isEqualTo(204);
    return client;
  }
}
