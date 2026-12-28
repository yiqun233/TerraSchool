package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.admissions.api.*;

/** 跟进计划与到期提醒：计划时间的保存、分组过滤、可见范围与分页。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FollowupPlanTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER = UUID.randomUUID(),
      PAGER = UUID.randomUUID(),
      A = UUID.randomUUID(),
      B = UUID.randomUUID(),
      LIMITED = UUID.randomUUID();
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  static final ZoneOffset OFFSET = ZoneOffset.ofHours(8);
  @Autowired CustomerCommands commands;
  @Autowired CustomerQueries queries;
  @Autowired CustomerFollowupCommands followupCommands;
  @Autowired CustomerFollowupQueries followupQueries;
  @Autowired CustomerConversionService conversions;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;
  @Autowired org.jooq.DSLContext sql;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'跟进计划机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER, PAGER))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','跟进学校')",
          school,
          TENANT,
          school);
    for (var user : List.of(A, B, LIMITED)) {
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          user,
          TENANT,
          "followup-plan-" + user,
          "unused");
      for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN")) grant(user, SCHOOL, action);
    }
    for (var school : List.of(SCHOOL, OTHER, PAGER))
      for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_PHONE_READ"))
        grant(A, school, action);
    grant(B, SCHOOL, "CUSTOMER_PHONE_READ");
  }

  static void grant(UUID user, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW') on conflict do nothing",
        TENANT,
        user,
        school,
        action);
  }

  <T> T as(UUID user, Supplier<T> work) {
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

  CustomerCommands.CustomerCreate input(UUID schoolId, String name, String phone) {
    return new CustomerCommands.CustomerCreate(
        UUID.randomUUID(), schoolId, name, phone, null, null);
  }

  String uniquePhone() {
    return String.format(
        Locale.ROOT,
        "137%08d",
        Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
  }

  Customer created(UUID user, CustomerCommands.CustomerCreate command) {
    var result = as(user, () -> commands.create(command));
    assertThat(result.status()).isEqualTo("CREATED");
    return result.customer();
  }

  static String at(LocalDate day, int hour) {
    return day.atTime(hour, 0).atOffset(OFFSET).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
  }

  /** 建档并写下一次跟进计划，返回客户。 */
  Customer planned(UUID user, String name, LocalDate day, int hour, UUID schoolId) {
    var customer = created(user, input(schoolId, name, uniquePhone()));
    as(
        user,
        () ->
            followupCommands.create(
                customer.id(),
                new CustomerFollowupCommands.FollowupCreate(
                    UUID.randomUUID(),
                    "约定下次跟进",
                    LocalDate.now(ZONE).toString(),
                    null,
                    "NOTE_ONLY",
                    null,
                    at(day, hour))));
    return customer;
  }

  @Test
  void followupPlansSaveFilterClearAndRestrictToCurrentScope() {
    var today = LocalDate.now(ZONE);
    var previous = today.minusDays(1);
    var later = today.plusDays(3);
    var overdue = planned(A, "逾期客户", previous, 9, SCHOOL);
    var dueToday = planned(A, "今日客户", today, 10, SCHOOL);
    var upcoming = planned(A, "未来客户", later, 9, SCHOOL);
    var otherSchool = planned(A, "他校客户", later, 9, OTHER);
    var otherOwner = planned(B, "他人客户", later, 9, SCHOOL);

    // 跟进写入同事务保存计划时间，单客户查询供表单预填。
    var saved = as(A, () -> followupQueries.plan(dueToday.id()));
    assertThat(saved.nextFollowupAt()).isEqualTo(offsetInstant(today, 10));
    assertThat(saved.overdue()).isFalse();
    assertThat(as(A, () -> followupQueries.plan(overdue.id())).overdue()).isTrue();

    // 角标统计范围内全部计划的逾期与今日数；列表按计划时间升序。
    var all = as(A, () -> followupQueries.plans(SCHOOL, null, true, 0, 100));
    assertThat(all.total()).isEqualTo(3L);
    assertThat(all.overdue()).isEqualTo(1L);
    assertThat(all.dueToday()).isEqualTo(1L);
    assertThat(all.items())
        .extracting(CustomerFollowupQueries.FollowupPlanItem::customerId)
        .containsExactly(overdue.id(), dueToday.id(), upcoming.id());
    assertThat(all.items()).allSatisfy(item -> assertThat(item.phone()).matches("[*]{4}[0-9]{4}"));
    assertThat(all.items().get(0).overdue()).isTrue();
    assertThat(all.items().get(0).nextFollowupAt()).isEqualTo(offsetInstant(previous, 9));

    // dueBefore 含当日；不传 dueBefore 表示全部计划。
    var untilToday = as(A, () -> followupQueries.plans(SCHOOL, today.toString(), true, 0, 100));
    assertThat(untilToday.total()).isEqualTo(2L);
    assertThat(untilToday.items())
        .extracting(CustomerFollowupQueries.FollowupPlanItem::customerId)
        .containsExactly(overdue.id(), dueToday.id());

    // 不包含逾期但保留今日待跟进；角标仍显示全部范围计数。
    var noOverdue = as(A, () -> followupQueries.plans(SCHOOL, null, false, 0, 100));
    assertThat(noOverdue.items())
        .extracting(CustomerFollowupQueries.FollowupPlanItem::customerId)
        .containsExactly(dueToday.id(), upcoming.id());
    assertThat(noOverdue.overdue()).isEqualTo(1L);
    assertThat(noOverdue.dueToday()).isEqualTo(1L);

    // 范围：他校计划只在对应学校可见；同校他人的计划不可见。
    assertThat(as(A, () -> followupQueries.plans(OTHER, null, true, 0, 100)).items())
        .extracting(CustomerFollowupQueries.FollowupPlanItem::customerId)
        .containsExactly(otherSchool.id());
    assertThat(all.items())
        .extracting(CustomerFollowupQueries.FollowupPlanItem::customerId)
        .doesNotContain(otherSchool.id(), otherOwner.id());
    var onlyOther = as(B, () -> followupQueries.plans(SCHOOL, null, true, 0, 100));
    assertThat(onlyOther.items())
        .extracting(CustomerFollowupQueries.FollowupPlanItem::customerId)
        .containsExactly(otherOwner.id());
    assertThatThrownBy(() -> as(A, () -> followupQueries.plan(otherOwner.id())))
        .isInstanceOf(AccessDeniedException.class);
    // 没有客户电话查看权限的岗位不能读计划。
    assertThatThrownBy(() -> as(LIMITED, () -> followupQueries.plans(SCHOOL, null, true, 0, 100)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        tx.execute(
                            TENANT, () -> followupQueries.plans(SCHOOL, null, true, 0, 100))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CUSTOMER_FOLLOWUP_PLANS_REQUIRE_INDEPENDENT_TRANSACTION");

    // 清除计划：不带下次跟进时间的新跟进表示无需再约。
    as(
        A,
        () ->
            followupCommands.create(
                dueToday.id(),
                new CustomerFollowupCommands.FollowupCreate(
                    UUID.randomUUID(), "客户已到访，无需再约", today.toString(), null)));
    assertThat(as(A, () -> followupQueries.plan(dueToday.id())).nextFollowupAt()).isNull();
    assertThat(as(A, () -> followupQueries.plan(dueToday.id())).overdue()).isFalse();
    assertThat(
            as(A, () -> followupQueries.plans(SCHOOL, null, true, 0, 100)).items().stream()
                .filter(item -> item.customerId().equals(dueToday.id()))
                .count())
        .isZero();

    // 幂等：同 requestId 重放返回同一结果，计划时间不同则指纹不符。
    var request = UUID.randomUUID();
    var replay =
        new CustomerFollowupCommands.FollowupCreate(
            request, "重放计划", today.toString(), null, "NOTE_ONLY", null, at(later, 9));
    var first = as(A, () -> followupCommands.create(upcoming.id(), replay));
    assertThat(as(A, () -> followupCommands.create(upcoming.id(), replay))).isEqualTo(first);
    assertThat(as(A, () -> followupQueries.plan(upcoming.id())).nextFollowupAt())
        .isEqualTo(offsetInstant(later, 9));
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        followupCommands.create(
                            upcoming.id(),
                            new CustomerFollowupCommands.FollowupCreate(
                                request,
                                "重放计划",
                                today.toString(),
                                null,
                                "NOTE_ONLY",
                                null,
                                at(later, 10)))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        followupCommands.create(
                            upcoming.id(),
                            new CustomerFollowupCommands.FollowupCreate(
                                UUID.randomUUID(),
                                "时间格式错误",
                                today.toString(),
                                null,
                                "NOTE_ONLY",
                                null,
                                "2026-13-01T09:00"))))
        .isInstanceOf(IllegalArgumentException.class);

    // 分页：独立学校隔离计数。
    for (var index = 1; index <= 3; index++) planned(A, "分页客户" + index, later, index, PAGER);
    var firstPage = as(A, () -> followupQueries.plans(PAGER, null, true, 0, 2));
    assertThat(firstPage.total()).isEqualTo(3L);
    assertThat(firstPage.items()).hasSize(2);
    assertThat(firstPage.hasMore()).isTrue();
    var secondPage = as(A, () -> followupQueries.plans(PAGER, null, true, 1, 2));
    assertThat(secondPage.items()).hasSize(1);
    assertThat(secondPage.hasMore()).isFalse();

    // 新查询端点与列表一致：禁止缓存，dueBefore 可省略。
    var http = new CustomerHttp(queries, commands, followupQueries, followupCommands, conversions);
    as(
        A,
        () -> {
          assertThat(http.followupPlan(overdue.id()).getHeaders().getCacheControl())
              .contains("no-store");
          assertThat(http.followupPlans(SCHOOL, null, true, 0, 10).getHeaders().getCacheControl())
              .contains("no-store");
          return null;
        });
  }

  private static String offsetInstant(LocalDate day, int hour) {
    return day.atTime(hour, 0).atOffset(OFFSET).toInstant().toString();
  }
}
