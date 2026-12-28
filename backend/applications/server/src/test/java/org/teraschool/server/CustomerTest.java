package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.admissions.api.*;
import org.teraschool.archive.api.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomerTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER = UUID.randomUUID(),
      CONSULT = UUID.randomUUID(),
      A = UUID.randomUUID(),
      B = UUID.randomUUID(),
      LIMITED = UUID.randomUUID();
  @Autowired CustomerCommands commands;
  @Autowired CustomerQueries queries;
  @Autowired CustomerFollowupCommands followupCommands;
  @Autowired CustomerFollowupQueries followupQueries;
  @Autowired CustomerConversionService conversions;
  @Autowired StudentCommands studentCommands;
  @Autowired ChannelCommands channels;
  @Autowired AdmissionSourceCommands sourceCommands;
  @Autowired AdmissionSourceQueries sourceQueries;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;
  @Autowired org.jooq.DSLContext sql;
  @Autowired CustomerAutoRecycleJob autoRecycle;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'客户机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER, CONSULT))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','客户学校')",
          school,
          TENANT,
          school);
    for (var user : List.of(A, B, LIMITED)) {
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          user,
          TENANT,
          "customer-" + user,
          "unused");
      for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN")) grant(user, SCHOOL, action);
    }
    for (var action : List.of("STUDENT_READ", "STUDENT_MAINTAIN")) grant(A, SCHOOL, action);
    for (var action : List.of("CUSTOMER_PHONE_READ", "CHANNEL_READ", "CHANNEL_MAINTAIN"))
      grant(A, SCHOOL, action);
    grant(A, OTHER, "CHANNEL_READ");
    grant(A, OTHER, "CHANNEL_MAINTAIN");
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_PHONE_READ"))
      grant(A, OTHER, action);
    grant(B, SCHOOL, "CUSTOMER_PHONE_READ");
    grant(A, CONSULT, "CHANNEL_READ");
    grant(A, CONSULT, "CHANNEL_MAINTAIN");
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_PHONE_READ"))
      grant(A, CONSULT, action);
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

  CustomerCommands.CustomerCreate input(String name, String phone) {
    return input(SCHOOL, name, phone);
  }

  CustomerCommands.CustomerCreate input(UUID schoolId, String name, String phone) {
    return new CustomerCommands.CustomerCreate(
        UUID.randomUUID(), schoolId, name, phone, null, null);
  }

  String uniquePhone() {
    return String.format(
        Locale.ROOT,
        "139%08d",
        Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
  }

  CustomerCommands.CustomerCreate withToken(CustomerCommands.CustomerCreate input, UUID token) {
    return new CustomerCommands.CustomerCreate(
        input.requestId(),
        input.schoolId(),
        input.name(),
        input.phone(),
        input.channelId(),
        input.sourceCategoryId(),
        token,
        "已核验为不同家庭，允许重复建档");
  }

  @Test
  void customerCanUseSchoolSourceWithoutChannelAndSourceOptionsNeedOnlyCustomerScope() {
    var request = UUID.randomUUID();
    var category =
        as(
            A,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        request, null, "SRC-" + request, "家长转介绍", 0)));
    long configurationVersion =
        tx.execute(
            TENANT,
            () -> {
              var row =
                  sql.fetchOne(
                      "select version from admissions.school_source_configuration where school_id=?",
                      SCHOOL);
              return row == null ? 0L : row.get("version", Long.class);
            });
    assertThat(
            as(
                A,
                () ->
                    sourceCommands.replaceSchoolOptions(
                        new AdmissionSourceCommands.AdmissionSourceOptionsReplace(
                            SCHOOL, configurationVersion, List.of(category.id())))))
        .isEqualTo(configurationVersion + 1L);
    assertThat(as(LIMITED, () -> sourceQueries.customerOptions(SCHOOL)))
        .extracting(AdmissionSourceQueries.CustomerSourceOption::id)
        .contains(category.id());

    var command =
        new CustomerCommands.CustomerCreate(
            UUID.randomUUID(), SCHOOL, "来源客户", "13800008123", null, category.id(), null);
    var created = created(A, command);
    assertThat(created.channelId()).isNull();
    assertThat(created.sourceCategoryId()).isEqualTo(category.id());
    assertThat(created.sourceCategoryName()).isEqualTo("家长转介绍");
    assertThat(
            as(A, () -> queries.list(SCHOOL, 0, 100).items()).stream()
                .filter(row -> row.id().equals(created.id()))
                .findFirst()
                .orElseThrow()
                .sourceCategoryName())
        .isEqualTo("家长转介绍");
    var channel =
        as(
            A,
            () ->
                channels.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "来源组合筛选渠道")));
    var matching =
        created(
            A,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(),
                SCHOOL,
                "渠道来源匹配",
                "13800008125",
                channel.id(),
                category.id(),
                null));
    var channelOnly =
        created(
            A,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(), SCHOOL, "仅渠道匹配", "13800008126", channel.id(), null, null));
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 100, channel.id(), category.id()).items()))
        .extracting(Customer::id)
        .containsExactly(matching.id());
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 100, null, category.id()).items()))
        .extracting(Customer::id)
        .containsExactlyInAnyOrder(created.id(), matching.id());
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 100, channel.id(), null).items()))
        .extracting(Customer::id)
        .containsExactlyInAnyOrder(matching.id(), channelOnly.id());
    assertThatThrownBy(
            () -> as(LIMITED, () -> queries.list(SCHOOL, 0, 20, channel.id(), category.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.create(
                            new CustomerCommands.CustomerCreate(
                                UUID.randomUUID(),
                                OTHER,
                                "未配置来源",
                                "13800008124",
                                null,
                                category.id(),
                                null))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("SOURCE_UNAVAILABLE");
  }

  @Test
  void customerSourceRoleScopeFiltersOptionsRowsAndWrites() throws Exception {
    var scoped = UUID.randomUUID();
    var role = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        scoped,
        TENANT,
        "customer-source-scoped-" + scoped,
        "unused");
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "CUSTOMER_SOURCE_" + role.toString().replace("-", "").substring(0, 12),
        "客户来源范围");
    for (var action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "CUSTOMER_POOL_READ",
            "CUSTOMER_POOL_MANAGE",
            "CUSTOMER_ASSIGN",
            "CUSTOMER_RECYCLE_POLICY_MANAGE"))
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,'ALLOW')",
          TENANT,
          role,
          action);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        scoped,
        role,
        SCHOOL);
    grant(A, SCHOOL, "CUSTOMER_POOL_MANAGE");

    var categoryA =
        as(
            A,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(),
                        null,
                        "SCA-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                        "范围来源甲",
                        0)));
    var categoryB =
        as(
            A,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(),
                        null,
                        "SCB-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                        "范围来源乙",
                        1)));
    long configurationVersion =
        tx.execute(
            TENANT,
            () -> {
              var row =
                  sql.fetchOne(
                      "select version from admissions.school_source_configuration where school_id=?",
                      SCHOOL);
              return row == null ? 0L : row.get("version", Long.class);
            });
    as(
        A,
        () ->
            sourceCommands.replaceSchoolOptions(
                new AdmissionSourceCommands.AdmissionSourceOptionsReplace(
                    SCHOOL, configurationVersion, List.of(categoryA.id(), categoryB.id()))));

    var roleManager = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        roleManager,
        TENANT,
        "customer-role-manager-" + roleManager,
        "unused");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'AUTHORIZATION_MANAGE','ALLOW')",
        TENANT,
        roleManager,
        SCHOOL);
    assertThat(as(roleManager, () -> sourceQueries.roleCustomerOptions(SCHOOL)))
        .extracting(AdmissionSourceQueries.CustomerSourceOption::id)
        .containsExactlyInAnyOrder(categoryA.id(), categoryB.id());
    assertThatThrownBy(() -> as(scoped, () -> sourceQueries.roleCustomerOptions(SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var beforeScope =
        created(
            scoped,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(), SCHOOL, "来源范围外存量", uniquePhone(), null, categoryB.id(), null));
    var beforeScopeUncategorized =
        created(
            scoped,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(), SCHOOL, "未归类存量", uniquePhone(), null, null, null));
    as(
        scoped,
        () ->
            followupCommands.create(
                beforeScope.id(),
                new CustomerFollowupCommands.FollowupCreate(
                    UUID.randomUUID(), "范围外回访提醒", "2026-11-01", "2026-11-02")));
    update(
        "update admissions.customer set owner_assigned_at=clock_timestamp()-interval '30 days' where id=?",
        beforeScope.id());
    var mergeSource =
        created(
            scoped,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(),
                SCHOOL,
                "来源范围外合并子记录",
                uniquePhone(),
                null,
                categoryB.id(),
                null));
    var mergePrimary =
        created(
            scoped,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(),
                SCHOOL,
                "来源范围内合并主记录",
                uniquePhone(),
                null,
                categoryA.id(),
                null));
    var merged =
        as(
            scoped,
            () ->
                commands.merge(
                    mergeSource.id(),
                    mergePrimary.id(),
                    mergeSource.version(),
                    mergePrimary.version()));
    var poolCategoryA =
        created(
            A,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(), SCHOOL, "公海来源范围内", uniquePhone(), null, categoryA.id(), null));
    var poolCategoryB =
        created(
            A,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(), SCHOOL, "公海来源范围外", uniquePhone(), null, categoryB.id(), null));
    var poolUncategorized =
        created(
            A,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(), SCHOOL, "公海未归类", uniquePhone(), null, null, null));
    var poolCategoryAReleased =
        as(A, () -> commands.releaseToPool(poolCategoryA.id(), poolCategoryA.version()));
    var poolCategoryBReleased =
        as(A, () -> commands.releaseToPool(poolCategoryB.id(), poolCategoryB.version()));
    var poolUncategorizedReleased =
        as(A, () -> commands.releaseToPool(poolUncategorized.id(), poolUncategorized.version()));

    for (var access : List.of("READ", "MAINTAIN"))
      update(
          "insert into identity.role_customer_source_scope(tenant_id,role_id,school_id,access_level,scope_mode,include_uncategorized) values (?,?,?,?,'SELECTED',false)",
          TENANT,
          role,
          SCHOOL,
          access);
    for (var access : List.of("READ", "MAINTAIN"))
      update(
          "insert into identity.role_customer_source_member(tenant_id,role_id,school_id,access_level,category_id) values (?,?,?,?,?)",
          TENANT,
          role,
          SCHOOL,
          access,
          categoryA.id());

    var options = as(scoped, () -> sourceQueries.customerOptions(SCHOOL));
    assertThat(options)
        .extracting(AdmissionSourceQueries.CustomerSourceOption::id)
        .containsExactly(categoryA.id());
    var allowed =
        created(
            scoped,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(), SCHOOL, "来源范围内客户", uniquePhone(), null, categoryA.id(), null));
    assertThat(as(scoped, () -> queries.list(SCHOOL, 0, 100).items()))
        .extracting(Customer::id)
        .containsExactlyInAnyOrder(allowed.id(), mergePrimary.id());
    assertThatThrownBy(() -> as(scoped, () -> followupQueries.list(beforeScope.id(), 0, 20)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> as(scoped, () -> conversions.link(beforeScope.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("客户不存在或不可访问");
    assertThatThrownBy(
            () ->
                as(
                    scoped,
                    () ->
                        created(
                            scoped,
                            new CustomerCommands.CustomerCreate(
                                UUID.randomUUID(),
                                SCHOOL,
                                "越界来源新建",
                                uniquePhone(),
                                null,
                                categoryB.id(),
                                null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("当前角色不在该客户来源维护范围内");
    assertThatThrownBy(
            () -> as(scoped, () -> followupQueries.list(beforeScopeUncategorized.id(), 0, 20)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(as(scoped, () -> followupQueries.reminders(SCHOOL, "2026-12-31", 0, 100).items()))
        .noneMatch(reminder -> reminder.customerId().equals(beforeScope.id()));
    assertThatThrownBy(
            () -> as(scoped, () -> commands.releaseToPool(beforeScope.id(), beforeScope.version())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("当前账号不在该客户来源公海管理范围内");
    assertThatThrownBy(
            () ->
                as(
                    scoped,
                    () ->
                        commands.assignOwner(
                            beforeScope.id(),
                            new CustomerCommands.CustomerAssign(
                                UUID.randomUUID(), beforeScope.version(), A, "来源范围外转派"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("当前账号不在该客户来源转派范围内");
    assertThat(as(scoped, () -> queries.mergedInto(mergePrimary.id()))).isEmpty();
    assertThatThrownBy(
            () -> as(scoped, () -> commands.reverseMerge(mergeSource.id(), merged.sourceVersion())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("客户不存在或不可访问");
    assertThat(
            as(
                    scoped,
                    () ->
                        queries.previewRecyclePolicy(
                            SCHOOL,
                            new CustomerQueries.RecyclePolicyPreviewCommand(
                                true, 7, false, 15, false, "23:59")))
                .affectedCount())
        .isZero();
    assertThat(as(scoped, () -> queries.pool(SCHOOL, 0, 100).items()))
        .extracting(Customer::id)
        .containsExactly(poolCategoryA.id())
        .doesNotContain(poolCategoryB.id(), poolUncategorized.id());
    assertThatThrownBy(
            () ->
                as(
                    scoped,
                    () -> commands.claim(poolCategoryB.id(), poolCategoryBReleased.version())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("当前角色不在该客户来源/渠道维护范围内");

    update(
        "update identity.role_customer_source_scope set include_uncategorized=true where tenant_id=? and role_id=? and school_id=?",
        TENANT,
        role,
        SCHOOL);
    assertThat(as(scoped, () -> queries.list(SCHOOL, 0, 100).items()))
        .extracting(Customer::id)
        .containsExactlyInAnyOrder(allowed.id(), beforeScopeUncategorized.id(), mergePrimary.id());
    assertThat(as(scoped, () -> queries.pool(SCHOOL, 0, 100).items()))
        .extracting(Customer::id)
        .containsExactlyInAnyOrder(poolCategoryA.id(), poolUncategorized.id());
    var unclassified =
        created(
            scoped,
            new CustomerCommands.CustomerCreate(
                UUID.randomUUID(), SCHOOL, "允许未归类", uniquePhone(), null, null, null));
    assertThat(as(scoped, () -> queries.list(SCHOOL, 0, 100).items()))
        .extracting(Customer::id)
        .containsExactlyInAnyOrder(
            allowed.id(), beforeScopeUncategorized.id(), mergePrimary.id(), unclassified.id());
    assertThat(
            as(
                    scoped,
                    () ->
                        commands.claim(
                            poolCategoryA.id(),
                            new CustomerCommands.CustomerClaim(
                                UUID.randomUUID(), poolCategoryAReleased.version())))
                .customer()
                .id())
        .isEqualTo(poolCategoryA.id());
    assertThat(as(scoped, () -> queries.pool(SCHOOL, 0, 100).items()).stream().map(Customer::id))
        .doesNotContain(poolCategoryA.id());
  }

  @Test
  void ownerEditsRequireVersionAndUniquePhone() {
    var customer = created(A, input("资料原名", uniquePhone()));
    var taken = uniquePhone();
    created(A, input("已有号码", taken));
    var change =
        new CustomerCommands.BasicsUpdate(UUID.randomUUID(), customer.version(), "修正姓名", null);
    assertThatThrownBy(() -> as(B, () -> commands.updateBasics(customer.id(), change)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var updated = as(A, () -> commands.updateBasics(customer.id(), change));
    assertThat(updated.name()).isEqualTo("修正姓名");
    assertThat(updated.maskedPhone()).isEqualTo(customer.maskedPhone());
    assertThat(as(A, () -> commands.updateBasics(customer.id(), change))).isEqualTo(updated);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.updateBasics(
                            customer.id(),
                            new CustomerCommands.BasicsUpdate(
                                UUID.randomUUID(), customer.version(), "旧版本", null))))
        .isInstanceOf(CustomerConflict.class);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.updateBasics(
                            customer.id(),
                            new CustomerCommands.BasicsUpdate(
                                UUID.randomUUID(), updated.version(), "重复", taken))))
        .isInstanceOf(CustomerConflict.class);
    var next = uniquePhone();
    var changed =
        as(
            A,
            () ->
                commands.updateBasics(
                    customer.id(),
                    new CustomerCommands.BasicsUpdate(
                        UUID.randomUUID(), updated.version(), updated.name(), next)));
    assertThat(changed.maskedPhone()).isEqualTo("****" + next.substring(next.length() - 4));
  }

  Customer created(UUID user, CustomerCommands.CustomerCreate command) {
    var result = as(user, () -> commands.create(command));
    assertThat(result.status()).isEqualTo("CREATED");
    return result.customer();
  }

  @Test
  void followupsAreOwnerOnlyIdempotentAndAuditedWithoutContent() throws Exception {
    var customer = created(A, input("跟进测试", "13900001234"));
    var command =
        new CustomerFollowupCommands.FollowupCreate(
            UUID.randomUUID(), "电话沟通：敏感内容", "2026-11-01", "2026-11-10");
    var first = as(A, () -> followupCommands.create(customer.id(), command));
    assertThat(as(A, () -> followupCommands.create(customer.id(), command))).isEqualTo(first);
    var notice =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select body,todo_status,event_key from teaching.notification"
                        + " where tenant_id=? and ref_type='CUSTOMER' and ref_id=?"
                        + " and kind='CUSTOMER_FOLLOWUP_DUE'",
                    TENANT,
                    customer.id()));
    assertThat(notice.get("body", String.class)).doesNotContain("敏感内容");
    assertThat(notice.get("todo_status", String.class)).isEqualTo("OPEN");
    assertThat(notice.get("event_key", String.class)).isEqualTo("followup:" + first.id());
    assertThat(as(A, () -> followupQueries.list(customer.id(), 0, 20)).items())
        .containsExactly(first);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and customer_id=? and action='FOLLOWUP_VIEWED'",
                TENANT,
                customer.id()))
        .isEqualTo(1);
    assertThatThrownBy(
            () -> as(A, () -> tx.execute(TENANT, () -> followupQueries.list(customer.id(), 0, 20))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CUSTOMER_FOLLOWUP_REQUIRES_INDEPENDENT_TRANSACTION");
    assertThatThrownBy(() -> as(B, () -> followupQueries.list(customer.id(), 0, 20)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> as(LIMITED, () -> followupQueries.list(customer.id(), 0, 20)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(
            count(
                "select count(*) from audit.operation_failure where tenant_id=? and actor_id=? and action='CUSTOMER_FOLLOWUP_READ' and code='ACCESS_DENIED'",
                TENANT,
                B))
        .isGreaterThanOrEqualTo(1);
    var response =
        as(
            A,
            () ->
                new CustomerHttp(queries, commands, followupQueries, followupCommands, conversions)
                    .followups(customer.id(), 0, 20));
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    var changed =
        new CustomerFollowupCommands.FollowupCreate(
            command.requestId(), "不同内容", command.occurredOn(), command.nextContactOn());
    assertThatThrownBy(() -> as(A, () -> followupCommands.create(customer.id(), changed)))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        followupCommands.create(
                            customer.id(),
                            new CustomerFollowupCommands.FollowupCreate(
                                UUID.randomUUID(), "内容", "2026-02-30", null))))
        .isInstanceOf(IllegalArgumentException.class);
    as(
        A,
        () ->
            followupCommands.create(
                customer.id(),
                new CustomerFollowupCommands.FollowupCreate(
                    UUID.randomUUID(), "已完成回访", "2026-11-11", null)));
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select todo_status from teaching.notification where tenant_id=? and event_key=?",
                            TENANT,
                            "followup:" + first.id())
                        .get("todo_status", String.class)))
        .isEqualTo("CLOSED");
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and customer_id=? and action='FOLLOWUP_ADDED'",
                TENANT,
                customer.id()))
        .isEqualTo(2);
  }

  @Test
  void customerConversionCreatesStudentAndOwnerLinkAtomicallyAndIdempotently() throws Exception {
    var customer = created(A, input("王家长", "13900004567"));
    var requestId = UUID.randomUUID();
    var command =
        new ConvertCustomerToStudent(
            requestId,
            customer.version(),
            null,
            "王同学",
            null,
            "UNKNOWN",
            null,
            null,
            null,
            null,
            null,
            "GUARDIAN",
            false);
    var first = as(A, () -> conversions.convert(customer.id(), command));
    assertThat(first.creation().profile().ownerAccountId()).isNull();
    var replay = as(A, () -> conversions.convert(customer.id(), command));
    assertThat(replay.conversion()).isEqualTo(first.conversion());
    assertThat(replay.creation().profile().id()).isEqualTo(first.creation().profile().id());
    assertThat(
            count(
                "select count(*) from admissions.customer_student_link where tenant_id=? and customer_id=?",
                TENANT,
                customer.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from archive.student where tenant_id=? and id=?",
                TENANT,
                first.creation().profile().id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from archive.student_contact sc join archive.contact c on c.tenant_id=sc.tenant_id and c.id=sc.contact_id where sc.student_id=? and c.name='王家长' and c.phone='13900004567' and sc.relation='GUARDIAN' and sc.is_primary",
                first.creation().profile().id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and customer_id=? and action='STUDENT_LINKED'",
                TENANT,
                customer.id()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        conversions.convert(
                            customer.id(),
                            new ConvertCustomerToStudent(
                                requestId,
                                customer.version(),
                                null,
                                "不同姓名",
                                null,
                                "UNKNOWN",
                                null,
                                null,
                                null,
                                null,
                                null,
                                "GUARDIAN",
                                false))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        conversions.convert(
                            customer.id(),
                            new ConvertCustomerToStudent(
                                UUID.randomUUID(),
                                customer.version(),
                                null,
                                "王同学",
                                null,
                                "UNKNOWN",
                                null,
                                null,
                                null,
                                null,
                                null,
                                "GUARDIAN",
                                false))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CUSTOMER_ALREADY_CONVERTED");
    assertThat(as(A, () -> conversions.link(customer.id()))).isEqualTo(first.conversion());
  }

  @Test
  void enabledSchoolInheritsOnlyItsActiveCustomerOwnerAndPreservesConversionReplay()
      throws Exception {
    var employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)"
            + " on conflict (tenant_id,account_id) do nothing",
        employee,
        TENANT,
        SCHOOL,
        "转学员负责人",
        A);
    var initial = as(A, () -> queries.studentConversionPolicy(SCHOOL));
    assertThat(initial.inheritOwner()).isFalse();
    var enable =
        new CustomerCommands.UpdateStudentConversionPolicy(
            UUID.randomUUID(), true, initial.version());
    assertThatThrownBy(() -> as(A, () -> commands.updateStudentConversionPolicy(SCHOOL, enable)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    grant(B, SCHOOL, "STUDENT_ASSIGN");
    try {
      var setting = as(B, () -> commands.updateStudentConversionPolicy(SCHOOL, enable));
      assertThat(setting.inheritOwner()).isTrue();
      var customer = created(A, input("继承归属家长", "13900001853"));
      var command =
          new ConvertCustomerToStudent(
              UUID.randomUUID(),
              customer.version(),
              null,
              "继承归属学员",
              null,
              "UNKNOWN",
              null,
              null,
              null,
              null,
              null,
              "GUARDIAN",
              false);
      var converted = as(A, () -> conversions.convert(customer.id(), command));
      assertThat(converted.creation().profile().ownerAccountId()).isEqualTo(A);
      assertThat(
              count(
                  "select count(*) from archive.student_owner_assignment where student_id=? and to_account_id=?",
                  converted.creation().profile().id(),
                  A))
          .isEqualTo(1);
      var manuallyCreated =
          as(
              A,
              () ->
                  studentCommands.create(
                      new CreateStudent(
                          UUID.randomUUID(),
                          SCHOOL,
                          null,
                          "直接新建学员",
                          null,
                          "UNKNOWN",
                          null,
                          null,
                          null,
                          null,
                          null,
                          List.of(),
                          false,
                          null)));
      assertThat(manuallyCreated.profile().ownerAccountId()).isNull();
      update(
          "update organization.employee set active=false where tenant_id=? and account_id=? and school_id=?",
          TENANT,
          A,
          SCHOOL);
      var withoutEmployee = created(A, input("无有效员工归属家长", "13900001854"));
      var second =
          new ConvertCustomerToStudent(
              UUID.randomUUID(),
              withoutEmployee.version(),
              null,
              "无有效员工归属学员",
              null,
              "UNKNOWN",
              null,
              null,
              null,
              null,
              null,
              "GUARDIAN",
              false);
      assertThat(
              as(A, () -> conversions.convert(withoutEmployee.id(), second))
                  .creation()
                  .profile()
                  .ownerAccountId())
          .isNull();
      as(
          B,
          () ->
              commands.updateStudentConversionPolicy(
                  SCHOOL,
                  new CustomerCommands.UpdateStudentConversionPolicy(
                      UUID.randomUUID(), false, setting.version())));
      var replay = as(A, () -> conversions.convert(customer.id(), command));
      assertThat(replay.conversion()).isEqualTo(converted.conversion());
      assertThat(replay.creation().profile().ownerAccountId()).isEqualTo(A);
    } finally {
      update(
          "delete from identity.account_permission where account_id=? and action='STUDENT_ASSIGN'",
          B);
      update(
          "update organization.employee set active=true where tenant_id=? and account_id=? and school_id=?",
          TENANT,
          A,
          SCHOOL);
    }
  }

  @Test
  void failedStudentCreationDoesNotLeaveCustomerConversionLink() throws Exception {
    as(
        A,
        () ->
            studentCommands.create(
                new CreateStudent(
                    UUID.randomUUID(),
                    SCHOOL,
                    null,
                    "证件已占用学员",
                    null,
                    "UNKNOWN",
                    null,
                    "OTHER",
                    "ABCD1234",
                    null,
                    null,
                    List.of(),
                    false,
                    null)));
    var customer = created(A, input("待转家长", "13900004568"));
    var command =
        new ConvertCustomerToStudent(
            UUID.randomUUID(),
            customer.version(),
            null,
            "待转学生",
            null,
            "UNKNOWN",
            null,
            "OTHER",
            "ABCD1234",
            null,
            null,
            "GUARDIAN",
            false);
    assertThatThrownBy(() -> as(A, () -> conversions.convert(customer.id(), command)))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("DUPLICATE_CERTIFICATE");
    assertThat(
            count(
                "select count(*) from admissions.customer_student_link where tenant_id=? and customer_id=?",
                TENANT,
                customer.id()))
        .isZero();
    assertThat(
            count(
                "select count(*) from archive.student where tenant_id=? and school_id=? and cert_code='ABCD1234'",
                TENANT,
                SCHOOL))
        .isEqualTo(1);
  }

  @Test
  void customerConversionRequiresPhoneReadPermission() throws Exception {
    var customer = created(A, input("需电话权限的联系人", "13900004569"));
    update(
        "delete from identity.account_permission where tenant_id=? and account_id=? and school_id=? and action='CUSTOMER_PHONE_READ'",
        TENANT,
        A,
        SCHOOL);
    try {
      assertThatThrownBy(
              () ->
                  as(
                      A,
                      () ->
                          conversions.convert(
                              customer.id(),
                              new ConvertCustomerToStudent(
                                  UUID.randomUUID(),
                                  customer.version(),
                                  null,
                                  "无权读取联系人的学员",
                                  null,
                                  "UNKNOWN",
                                  null,
                                  null,
                                  null,
                                  null,
                                  null,
                                  "GUARDIAN",
                                  false))))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
      assertThat(
              count(
                  "select count(*) from admissions.customer_student_link where tenant_id=? and customer_id=?",
                  TENANT,
                  customer.id()))
          .isZero();
    } finally {
      grant(A, SCHOOL, "CUSTOMER_PHONE_READ");
    }
  }

  @Test
  void latestFollowupControlsOwnerOnlyDueReminder() {
    var customer = created(A, input("提醒客户", "13900001236"));
    var first =
        new CustomerFollowupCommands.FollowupCreate(
            UUID.randomUUID(), "安排本周回访", "2026-11-01", "2026-11-10");
    var followup = as(A, () -> followupCommands.create(customer.id(), first));
    var reminders = as(A, () -> followupQueries.reminders(SCHOOL, "2026-11-10", 0, 20));
    assertThat(reminders.items())
        .anySatisfy(
            reminder -> {
              assertThat(reminder.customerId()).isEqualTo(customer.id());
              assertThat(reminder.id()).isEqualTo(followup.id());
              assertThat(reminder.nextContactOn()).isEqualTo("2026-11-10");
            });
    assertThat(as(B, () -> followupQueries.reminders(SCHOOL, "2026-11-10", 0, 20)).items())
        .noneMatch(reminder -> reminder.customerId().equals(customer.id()));

    as(
        A,
        () ->
            followupCommands.create(
                customer.id(),
                new CustomerFollowupCommands.FollowupCreate(
                    UUID.randomUUID(), "已完成回访", "2026-11-10", null)));
    assertThat(as(A, () -> followupQueries.reminders(SCHOOL, "2026-11-20", 0, 20)).items())
        .noneMatch(reminder -> reminder.customerId().equals(customer.id()));
  }

  @Test
  void sameOwnerCustomerMergePreservesHistoryAndCanBeReversed() throws Exception {
    var source = created(A, input("合并来源线索", "13900002001"));
    var primary = created(A, input("保留主线索", "13900002002"));
    var followup =
        as(
            A,
            () ->
                followupCommands.create(
                    source.id(),
                    new CustomerFollowupCommands.FollowupCreate(
                        UUID.randomUUID(), "合并前沟通", "2026-11-01", null)));

    var merged = as(A, () -> commands.merge(source.id(), primary.id(), 0, 0));

    assertThat(merged.primaryId()).isEqualTo(primary.id());
    assertThat(merged.sourceVersion()).isEqualTo(1);
    assertThat(merged.primaryVersion()).isEqualTo(1);
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 100)).items())
        .extracting(Customer::id)
        .doesNotContain(source.id());
    assertThat(as(A, () -> queries.mergedInto(primary.id())))
        .extracting(CustomerQueries.MergedCustomer::sourceId)
        .containsExactly(source.id());
    assertThat(as(A, () -> followupQueries.list(primary.id(), 0, 20)).items())
        .containsExactly(followup);
    assertThatThrownBy(() -> as(B, () -> commands.reverseMerge(source.id(), 1)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(
            count(
                "select count(*) from audit.operation_failure where tenant_id=? and actor_id=? and action='CUSTOMER_MERGE_REVERSE' and code='ACCESS_DENIED'",
                TENANT,
                B))
        .isGreaterThanOrEqualTo(1);

    var reversed = as(A, () -> commands.reverseMerge(source.id(), 1));
    assertThat(reversed.primaryId()).isEqualTo(primary.id());
    assertThat(reversed.sourceVersion()).isEqualTo(2);
    assertThat(reversed.primaryVersion()).isEqualTo(2);
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 100)).items())
        .extracting(Customer::id)
        .contains(source.id());
    assertThat(as(A, () -> followupQueries.list(source.id(), 0, 20)).items())
        .containsExactly(followup);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and customer_id=? and action in ('MERGED','MERGE_REVERSED')",
                TENANT,
                source.id()))
        .isEqualTo(2);
  }

  @Test
  void concurrentCustomerMergeWithSameVersionsCanOnlyCommitOnce() throws Exception {
    var source = created(A, input("并发合并来源", "13900002011"));
    var primary = created(A, input("并发合并主档", "13900002012"));
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var one =
          pool.submit(
              () -> {
                start.await();
                return as(A, () -> commands.merge(source.id(), primary.id(), 0, 0));
              });
      var two =
          pool.submit(
              () -> {
                start.await();
                return as(A, () -> commands.merge(source.id(), primary.id(), 0, 0));
              });
      start.countDown();
      var succeeded = 0;
      var conflicted = 0;
      for (var future : List.of(one, two)) {
        try {
          future.get(10, TimeUnit.SECONDS);
          succeeded++;
        } catch (ExecutionException failure) {
          if (failure.getCause() instanceof CustomerConflict conflict
              && "VERSION_CONFLICT".equals(conflict.code())) conflicted++;
          else throw failure;
        }
      }
      assertThat(succeeded).isEqualTo(1);
      assertThat(conflicted).isEqualTo(1);
      assertThat(as(A, () -> queries.mergedInto(primary.id())))
          .extracting(CustomerQueries.MergedCustomer::sourceId)
          .containsExactly(source.id());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void duplicateNeedsServerChallengeAndExplicitConfirmation() throws Exception {
    var first = created(A, input("甲", "138 0000-1001"));
    assertThat(first.maskedPhone()).isEqualTo("****1001");
    var request = input("乙", "13800001001");
    var challenge = as(A, () -> commands.create(request));
    assertThat(challenge.status()).isEqualTo("DUPLICATE_CONFIRMATION_REQUIRED");
    assertThat(challenge.customer()).isNull();
    assertThat(challenge.confirmationToken()).isNotNull();
    assertThat(as(A, () -> commands.create(request)).confirmationToken())
        .isEqualTo(challenge.confirmationToken());
    assertThatThrownBy(() -> as(A, () -> commands.create(withToken(request, UUID.randomUUID()))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("DUPLICATE_CONFIRMATION_INVALID");
    var altered =
        new CustomerCommands.CustomerCreate(
            request.requestId(),
            SCHOOL,
            "其他名字",
            request.phone(),
            null,
            challenge.confirmationToken());
    assertThatThrownBy(() -> as(A, () -> commands.create(altered)))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () -> as(A, () -> commands.create(withToken(request, challenge.confirmationToken()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    grant(A, SCHOOL, "CUSTOMER_DUPLICATE_OVERRIDE");
    var confirmed = withToken(request, challenge.confirmationToken());
    var pendingReview = as(A, () -> commands.create(confirmed));
    assertThat(pendingReview.status()).isEqualTo("DUPLICATE_PENDING");
    var token = pendingReview.confirmationToken();
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.handleDuplicateReview(
                            token,
                            new CustomerCommands.DuplicateReviewDecision("APPROVE", "本人确认"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.handleDuplicateReview(
                            token, new CustomerCommands.DuplicateReviewDecision("EXECUTE", null))))
        .hasMessage("DUPLICATE_REVIEW_REQUIRED");
    var supervisor = duplicateSupervisor(TENANT, SCHOOL, A);
    as(
        supervisor,
        () ->
            commands.handleDuplicateReview(
                token, new CustomerCommands.DuplicateReviewDecision("APPROVE", "号码共用")));
    var second = created(A, confirmed);
    assertThat(second.id()).isNotEqualTo(first.id());
    assertThat(created(A, confirmed)).isEqualTo(second);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and customer_id=? and action='CREATED' and duplicate_confirmed",
                TENANT,
                second.id()))
        .isEqualTo(1);
    var reuse =
        new CustomerCommands.CustomerCreate(
            UUID.randomUUID(),
            SCHOOL,
            request.name(),
            request.phone(),
            null,
            challenge.confirmationToken());
    assertThatThrownBy(() -> as(A, () -> commands.create(reuse)))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("DUPLICATE_CONFIRMATION_INVALID");
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.create(
                            new CustomerCommands.CustomerCreate(
                                request.requestId(),
                                SCHOOL,
                                "修改名称",
                                request.phone(),
                                null,
                                challenge.confirmationToken()))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void expiredOrOtherActorChallengeCannotConfirm() throws Exception {
    created(A, input("甲", "13800001020"));
    var request = input("乙", "13800001020");
    var challenge = as(A, () -> commands.create(request));
    update(
        "update admissions.customer_duplicate_challenge set expires_at=CURRENT_TIMESTAMP - interval '1 second' where id=?",
        challenge.confirmationToken());
    assertThatThrownBy(
            () -> as(A, () -> commands.create(withToken(request, challenge.confirmationToken()))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("DUPLICATE_CONFIRMATION_INVALID");
    assertThat(as(B, () -> commands.create(input("丙", "13800001020")).status()))
        .isEqualTo("DUPLICATE_CONFIRMATION_REQUIRED");
    var other =
        new CustomerCommands.CustomerCreate(
            request.requestId(),
            SCHOOL,
            request.name(),
            request.phone(),
            null,
            challenge.confirmationToken());
    assertThatThrownBy(() -> as(B, () -> commands.create(other)))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("DUPLICATE_CONFIRMATION_INVALID");
  }

  @Test
  void otherCreatorCannotSeeOrRevealAndDuplicateDoesNotLeak() {
    var existing = created(A, input("本人", "13800001002"));
    assertThat(as(B, () -> queries.list(SCHOOL, 0, 100)).items())
        .extracting(Customer::id)
        .doesNotContain(existing.id());
    assertThatThrownBy(() -> as(B, () -> commands.revealPhone(existing.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var challenge = as(B, () -> commands.create(input("别人", "13800001002")));
    assertThat(challenge.status()).isEqualTo("DUPLICATE_CONFIRMATION_REQUIRED");
    assertThat(challenge.customer()).isNull();
    assertThat(challenge.confirmationToken()).isNotNull();
  }

  @Test
  void phoneRequiresSeparatePermissionAndIndependentCommittedAudit() throws Exception {
    grant(LIMITED, SCHOOL, "CUSTOMER_PHONE_READ");
    var customer = created(LIMITED, input("脱敏", "13800001003"));
    update(
        "delete from identity.account_permission where tenant_id=? and account_id=? and action='CUSTOMER_PHONE_READ'",
        TENANT,
        LIMITED);
    assertThatThrownBy(() -> as(LIMITED, () -> commands.create(input("无电话权限", "13800001030"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(as(LIMITED, () -> queries.list(SCHOOL, 0, 100)).items())
        .filteredOn(row -> row.id().equals(customer.id()))
        .singleElement()
        .satisfies(row -> assertThat(row.toString()).doesNotContain("13800001003"));
    assertThatThrownBy(() -> as(LIMITED, () -> commands.revealPhone(customer.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var own = created(A, input("审计", "13800001004"));
    assertThatThrownBy(() -> as(A, () -> tx.execute(TENANT, () -> commands.revealPhone(own.id()))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CUSTOMER_PHONE_REQUIRES_INDEPENDENT_TRANSACTION");
    var response =
        as(
            A,
            () ->
                new CustomerHttp(queries, commands, followupQueries, followupCommands, conversions)
                    .phone(own.id()));
    assertThat(response.getBody().phone()).isEqualTo("13800001004");
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and customer_id=? and action='PHONE_VIEWED'",
                TENANT,
                own.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.operation_failure where tenant_id=? and actor_id=? and action='CUSTOMER_PHONE_VIEW' and code='ACCESS_DENIED'",
                TENANT,
                LIMITED))
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  void roleTeamScopeExtendsCustomerReadAndFollowupOnlyForConfiguredMembersAndActions()
      throws Exception {
    UUID manager = UUID.randomUUID(), role = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        manager,
        TENANT,
        "customer-team-" + manager,
        "unused");
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "CUSTOMER_TEAM_" + role,
        "招生客户只读团队");
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_PHONE_READ"))
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,'ALLOW')",
          TENANT,
          role,
          action);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        manager,
        role,
        SCHOOL);
    update(
        "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id) values (?,?,?,'CUSTOMER','READ',?)",
        TENANT,
        role,
        SCHOOL,
        B);

    var customerPhone = uniquePhone();
    var customer = created(B, input("团队可读客户", customerPhone));
    var ownerFollowup =
        as(
            B,
            () ->
                followupCommands.create(
                    customer.id(),
                    new CustomerFollowupCommands.FollowupCreate(
                        UUID.randomUUID(), "团队跟进内容", "2026-12-10", null)));

    assertThat(as(manager, () -> queries.list(SCHOOL, 0, 100).items()))
        .extracting(Customer::id)
        .contains(customer.id());
    assertThat(as(manager, () -> commands.revealPhone(customer.id())).phone())
        .isEqualTo(customerPhone);
    assertThat(as(manager, () -> followupQueries.list(customer.id(), 0, 20).items()))
        .containsExactly(ownerFollowup);
    assertThatThrownBy(
            () ->
                as(
                    manager,
                    () ->
                        followupCommands.create(
                            customer.id(),
                            new CustomerFollowupCommands.FollowupCreate(
                                UUID.randomUUID(), "越权写入", "2026-12-10", null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> as(manager, () -> queries.list(OTHER, 0, 20)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    update(
        "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id) values (?,?,?,'CUSTOMER','READ',?)",
        TENANT,
        role,
        SCHOOL,
        A);
    var linkedCustomer = created(A, input("团队可读转化关联", uniquePhone()));
    var conversion =
        as(
                A,
                () ->
                    conversions.convert(
                        linkedCustomer.id(),
                        new ConvertCustomerToStudent(
                            UUID.randomUUID(),
                            linkedCustomer.version(),
                            null,
                            "团队关联学员",
                            null,
                            "UNKNOWN",
                            null,
                            null,
                            null,
                            null,
                            null,
                            "GUARDIAN",
                            false)))
            .conversion();
    assertThat(as(manager, () -> conversions.link(linkedCustomer.id()))).isEqualTo(conversion);
    assertThatThrownBy(() -> as(LIMITED, () -> conversions.link(linkedCustomer.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,'CUSTOMER_MAINTAIN','ALLOW')",
        TENANT,
        role);
    update(
        "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id) values (?,?,?,'CUSTOMER','MAINTAIN',?)",
        TENANT,
        role,
        SCHOOL,
        B);
    var teamFollowup =
        as(
            manager,
            () ->
                followupCommands.create(
                    customer.id(),
                    new CustomerFollowupCommands.FollowupCreate(
                        UUID.randomUUID(), "团队维护内容", "2026-12-10", null)));
    assertThat(as(manager, () -> followupQueries.list(customer.id(), 0, 20).items()))
        .contains(teamFollowup, ownerFollowup);
  }

  @Test
  void customerDepartmentScopeFiltersOwnersByRoleAndBlocksOutOfScopeWrites() throws Exception {
    var manager = UUID.randomUUID();
    var crossRoleManager = UUID.randomUUID();
    var outsideOwner = UUID.randomUUID();
    var parentDepartment = UUID.randomUUID();
    var childDepartment = UUID.randomUUID();
    var outsideDepartment = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values"
            + " (?,?,?,?),(?,?,?,?),(?,?,?,?)",
        manager,
        TENANT,
        "customer-department-manager-" + manager,
        "unused",
        crossRoleManager,
        TENANT,
        "customer-cross-role-manager-" + crossRoleManager,
        "unused",
        outsideOwner,
        TENANT,
        "customer-department-outside-" + outsideOwner,
        "unused");
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_PHONE_READ"))
      grant(outsideOwner, SCHOOL, action);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','客户范围父部门'),(?,?,?,'DEPARTMENT','客户范围外部门')",
        parentDepartment,
        TENANT,
        SCHOOL,
        outsideDepartment,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,parent_id,parent_kind)"
            + " values (?,?,?,'DEPARTMENT','客户范围子部门',?,'DEPARTMENT')",
        childDepartment,
        TENANT,
        SCHOOL,
        parentDepartment);
    update(
        "insert into organization.employee(id,tenant_id,school_id,department_id,name,account_id)"
            + " values (?,?,?,?,'客户父部门负责人',?),(?,?,?,?,'客户子部门负责人',?),"
            + " (?,?,?,?,'客户范围外负责人',?),(?,?,?,?,'客户范围管理员',?)"
            + " on conflict (tenant_id,account_id) do update set department_id=excluded.department_id,"
            + "name=excluded.name",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        parentDepartment,
        A,
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        childDepartment,
        B,
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        outsideDepartment,
        outsideOwner,
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        childDepartment,
        manager);
    var parentCustomer = created(A, input("客户部门-父", uniquePhone()));
    var childCustomer = created(B, input("客户部门-子", uniquePhone()));
    created(outsideOwner, input("客户部门-外", uniquePhone()));

    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "CUSTOMER_DEPARTMENT_" + role.toString().replace("-", "").substring(0, 12),
        "客户负责人部门范围");
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_PHONE_READ"))
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,'ALLOW')",
          TENANT,
          role,
          action);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        manager,
        role,
        SCHOOL);
    update(
        "insert into identity.role_department_scope(tenant_id,role_id,school_id,resource_kind,access_level,scope_mode)"
            + " values (?,?,?,'CUSTOMER','READ','SELECTED'),"
            + " (?,?,?,'CUSTOMER','MAINTAIN','SELECTED')",
        TENANT,
        role,
        SCHOOL,
        TENANT,
        role,
        SCHOOL);
    update(
        "insert into identity.role_department_member(tenant_id,role_id,school_id,resource_kind,access_level,department_id,include_subdepartments)"
            + " values (?,?,?,'CUSTOMER','READ',?,true),(?,?,?,'CUSTOMER','MAINTAIN',?,false)",
        TENANT,
        role,
        SCHOOL,
        parentDepartment,
        TENANT,
        role,
        SCHOOL,
        childDepartment);

    assertThat(
            as(manager, () -> queries.list(SCHOOL, 0, 100).items()).stream()
                .map(Customer::name)
                .filter(name -> name.startsWith("客户部门-"))
                .toList())
        .containsExactlyInAnyOrder("客户部门-父", "客户部门-子");
    var followup =
        as(
            manager,
            () ->
                followupCommands.create(
                    childCustomer.id(),
                    new CustomerFollowupCommands.FollowupCreate(
                        UUID.randomUUID(), "部门范围内跟进", "2026-12-10", null)));
    assertThat(as(manager, () -> followupQueries.list(childCustomer.id(), 0, 20).items()))
        .containsExactly(followup);
    assertThatThrownBy(
            () ->
                as(
                    manager,
                    () ->
                        followupCommands.create(
                            parentCustomer.id(),
                            new CustomerFollowupCommands.FollowupCreate(
                                UUID.randomUUID(), "部门范围外写入", "2026-12-10", null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var createdByScopedOwner = created(manager, input("客户部门-本人新建", uniquePhone()));
    assertThat(as(manager, () -> queries.list(SCHOOL, 0, 100).items()))
        .extracting(Customer::id)
        .contains(createdByScopedOwner.id());

    var firstCrossRole = UUID.randomUUID();
    var secondCrossRole = UUID.randomUUID();
    for (var crossRole : List.of(firstCrossRole, secondCrossRole))
      update(
          "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
          crossRole,
          TENANT,
          "CUSTOMER_CROSS_" + crossRole.toString().replace("-", "").substring(0, 12),
          "客户跨角色交叉范围");
    for (var crossRole : List.of(firstCrossRole, secondCrossRole)) {
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,'CUSTOMER_READ','ALLOW')",
          TENANT,
          crossRole);
      update(
          "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
          TENANT,
          crossRoleManager,
          crossRole,
          SCHOOL);
      update(
          "insert into identity.role_team_scope(tenant_id,role_id,school_id,resource_kind,access_level) values (?,?,?,'CUSTOMER','READ')",
          TENANT,
          crossRole,
          SCHOOL);
      update(
          "insert into identity.role_department_scope(tenant_id,role_id,school_id,resource_kind,access_level,scope_mode) values (?,?,?,'CUSTOMER','READ','SELECTED')",
          TENANT,
          crossRole,
          SCHOOL);
    }
    update(
        "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id)"
            + " values (?,?,?,'CUSTOMER','READ',?),(?,?,?,'CUSTOMER','READ',?)",
        TENANT,
        firstCrossRole,
        SCHOOL,
        A,
        TENANT,
        secondCrossRole,
        SCHOOL,
        B);
    update(
        "insert into identity.role_department_member(tenant_id,role_id,school_id,resource_kind,access_level,department_id,include_subdepartments)"
            + " values (?,?,?,'CUSTOMER','READ',?,false),(?,?,?,'CUSTOMER','READ',?,false)",
        TENANT,
        firstCrossRole,
        SCHOOL,
        childDepartment,
        TENANT,
        secondCrossRole,
        SCHOOL,
        parentDepartment);
    assertThat(as(crossRoleManager, () -> queries.list(SCHOOL, 0, 100).items())).isEmpty();
  }

  @Test
  void otherTenantCannotAccessCustomer() throws Exception {
    var tenant = UUID.randomUUID();
    var school = UUID.randomUUID();
    var actor = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'另一机构')", tenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','另一机构学校')",
        school,
        tenant,
        school);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        actor,
        tenant,
        "foreign-" + actor,
        "unused");
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_PHONE_READ"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          tenant,
          actor,
          school,
          action);
    var own = created(A, input("机构甲", "13800001022"));
    assertThatThrownBy(() -> as(actor, () -> queries.list(SCHOOL, 0, 20)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> as(actor, () -> commands.revealPhone(own.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void duplicateDetectionDoesNotLinkCustomersAcrossSchools() {
    var original =
        new CustomerCommands.CustomerCreate(
            UUID.randomUUID(), OTHER, "跨校本人", "13800001005", null, null);
    created(A, original);
    assertThat(as(A, () -> commands.create(input("跨校新客户", "13800001005"))).status())
        .isEqualTo("CREATED");
  }

  @Test
  void cancellationTombstonePreventsDelayedCreateAndDuplicateAuditUsesRequestSchool()
      throws Exception {
    var original =
        new CustomerCommands.CustomerCreate(
            UUID.randomUUID(), SCHOOL, "同校原客户", "13800001031", null, null);
    created(A, original);
    var request = input("新校重复", "13800001031");
    var challenge = as(A, () -> commands.create(request));
    assertThat(challenge.status()).isEqualTo("DUPLICATE_CONFIRMATION_REQUIRED");
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and school_id=? and request_id=? and action='DUPLICATE_DETECTED' and customer_id is null",
                TENANT,
                SCHOOL,
                request.requestId()))
        .isEqualTo(1);
    assertThat(as(A, () -> commands.cancel(request)).status()).isEqualTo("CANCELLED");
    assertThat(
            as(A, () -> commands.create(withToken(request, challenge.confirmationToken())))
                .status())
        .isEqualTo("CANCELLED");
    assertThat(as(A, () -> commands.cancel(request)).status()).isEqualTo("CANCELLED");
    assertThat(
            count(
                "select count(*) from admissions.customer where tenant_id=? and school_id=? and name='新校重复'",
                TENANT,
                SCHOOL))
        .isZero();
  }

  @Test
  void cancellationAfterSuccessfulCreateReportsExistingResult() {
    var request = input("已完成客户", "13800001032");
    var customer = created(A, request);
    var result = as(A, () -> commands.cancel(request));
    assertThat(result.status()).isEqualTo("CREATED");
    assertThat(result.customer()).isEqualTo(customer);
  }

  @Test
  void channelMustBeReadableActiveAndInSameSchool() {
    var channel =
        as(
            A,
            () ->
                channels.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "客户来源")));
    var command =
        new CustomerCommands.CustomerCreate(
            UUID.randomUUID(), SCHOOL, "关联来源", "13800001006", channel.id(), null);
    assertThat(created(A, command).channelId()).isEqualTo(channel.id());
    as(
        A,
        () ->
            channels.update(
                channel.id(), new ChannelCommands.ChannelUpdate(channel.name(), false, 0L)));
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.create(
                            new CustomerCommands.CustomerCreate(
                                UUID.randomUUID(),
                                SCHOOL,
                                "停用来源",
                                "13800001007",
                                channel.id(),
                                null))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CHANNEL_UNAVAILABLE");
  }

  @Test
  void revokedChannelReadDoesNotLeakChannelIdentifierOnListOrReplay() throws Exception {
    var user = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        user,
        TENANT,
        "customer-channel-" + user,
        "unused");
    for (var action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "CHANNEL_READ",
            "CHANNEL_MAINTAIN")) grant(user, SCHOOL, action);
    var channel =
        as(
            user,
            () ->
                channels.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "权限渠道")));
    var command =
        new CustomerCommands.CustomerCreate(
            UUID.randomUUID(), SCHOOL, "渠道受限客户", "13800001033", channel.id(), null);
    var customer = created(user, command);
    assertThat(customer.channelId()).isEqualTo(channel.id());
    update(
        "delete from identity.account_permission where tenant_id=? and account_id=? and action='CHANNEL_READ'",
        TENANT,
        user);
    assertThat(as(user, () -> queries.list(SCHOOL, 0, 20)).items())
        .singleElement()
        .satisfies(item -> assertThat(item.channelId()).isNull());
    assertThat(as(user, () -> commands.create(command)).customer().channelId()).isNull();
  }

  @Test
  void concurrentDuplicatesRequireConfirmationForOneRequest() throws Exception {
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<String>> futures = new ArrayList<>();
      for (int i = 0; i < 2; i++)
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return as(A, () -> commands.create(input("并发", "13800001008"))).status();
                }));
      start.countDown();
      var statuses = new ArrayList<String>();
      for (var f : futures) statuses.add(f.get(20, TimeUnit.SECONDS));
      assertThat(statuses).containsExactlyInAnyOrder("CREATED", "DUPLICATE_CONFIRMATION_REQUIRED");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void waitingCustomerListRechecksPermissionAfterRevocation() throws Exception {
    var user = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        user,
        TENANT,
        "customer-queued-" + user,
        "unused");
    grant(user, SCHOOL, "CUSTOMER_READ");
    var executor = Executors.newSingleThreadExecutor();
    try (var connection = EngineeringTest.admin()) {
      connection.setAutoCommit(false);
      try (var lock =
          connection.prepareStatement("select pg_advisory_xact_lock(hashtextextended(?,0))")) {
        lock.setString(1, "authorization:" + TENANT);
        lock.execute();
      }
      try (var revoke =
          connection.prepareStatement(
              "delete from identity.account_permission where tenant_id=? and account_id=? and action='CUSTOMER_READ'")) {
        revoke.setObject(1, TENANT);
        revoke.setObject(2, user);
        revoke.executeUpdate();
      }
      var queued = executor.submit(() -> as(user, () -> queries.list(SCHOOL, 0, 20)));
      boolean waiting = false;
      for (int i = 0; i < 100; i++) {
        if (count(
                "select count(*) from pg_stat_activity where usename='ts_app' and wait_event='advisory' and query like '%pg_advisory_xact_lock%'")
            > 0) {
          waiting = true;
          break;
        }
        Thread.sleep(25);
      }
      assertThat(waiting).isTrue();
      connection.commit();
      assertThatThrownBy(() -> queued.get(20, TimeUnit.SECONDS))
          .hasCauseInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void sameSchoolPublicPoolTransfersOwnerWithVersionAndPreservesFollowups() throws Exception {
    grant(A, SCHOOL, "CUSTOMER_POOL_MANAGE");
    grant(B, SCHOOL, "CUSTOMER_POOL_READ");
    var customer = created(A, input("公海流转", "13900001991"));
    var oldFollowup =
        as(
            A,
            () ->
                followupCommands.create(
                    customer.id(),
                    new CustomerFollowupCommands.FollowupCreate(
                        UUID.randomUUID(), "转入前跟进", "2026-11-01", null)));

    var released = as(A, () -> commands.releaseToPool(customer.id(), customer.version()));
    assertThat(released.version()).isEqualTo(customer.version() + 1);
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 20)).items())
        .noneMatch(row -> row.id().equals(customer.id()));
    assertThat(as(B, () -> queries.pool(SCHOOL, 0, 20)).items())
        .anyMatch(row -> row.id().equals(customer.id()));

    var claimed = as(B, () -> commands.claim(customer.id(), released.version()));
    assertThat(claimed.version()).isEqualTo(released.version() + 1);
    assertThat(as(B, () -> queries.list(SCHOOL, 0, 20)).items())
        .anyMatch(row -> row.id().equals(customer.id()));
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 20)).items())
        .noneMatch(row -> row.id().equals(customer.id()));
    assertThat(as(B, () -> followupQueries.list(customer.id(), 0, 20)).items())
        .anyMatch(row -> row.id().equals(oldFollowup.id()));
    assertThatThrownBy(() -> as(A, () -> commands.releaseToPool(customer.id(), released.version())))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(() -> as(B, () -> commands.claim(customer.id(), released.version())))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CUSTOMER_NOT_IN_POOL");
    as(
        B,
        () ->
            followupCommands.create(
                customer.id(),
                new CustomerFollowupCommands.FollowupCreate(
                    UUID.randomUUID(), "转入后跟进", "2026-11-04", null)));
    assertThat(as(B, () -> followupQueries.list(customer.id(), 0, 20)).items()).hasSize(2);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and customer_id=? and action in ('POOL_RELEASED','POOL_CLAIMED')",
                TENANT,
                customer.id()))
        .isEqualTo(2);
  }

  @Test
  void manualOwnerAssignmentIsScopedVersionedAuditedAndIdempotent() throws Exception {
    grant(A, SCHOOL, "CUSTOMER_ASSIGN");
    var employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)"
            + " on conflict (tenant_id,account_id) do nothing",
        employee,
        TENANT,
        SCHOOL,
        "负责人乙",
        B);
    var customer = created(A, input("负责人转派", "13900001771"));
    var priorFollowup =
        as(
            A,
            () ->
                followupCommands.create(
                    customer.id(),
                    new CustomerFollowupCommands.FollowupCreate(
                        UUID.randomUUID(), "转派前记录", "2026-11-03", null)));
    assertThat(as(A, () -> queries.assignableEmployees(SCHOOL)))
        .contains(new CustomerQueries.CustomerAssignee(B, "负责人乙"));

    var requestId = UUID.randomUUID();
    var request =
        new CustomerCommands.CustomerAssign(requestId, customer.version(), B, "按校区调整负责范围");
    var assigned = as(A, () -> commands.assignOwner(customer.id(), request));
    assertThat(assigned.version()).isEqualTo(customer.version() + 1);
    assertThat(as(A, () -> commands.assignOwner(customer.id(), request))).isEqualTo(assigned);
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 20)).items())
        .noneMatch(row -> row.id().equals(customer.id()));
    assertThat(as(B, () -> queries.list(SCHOOL, 0, 20)).items())
        .anyMatch(row -> row.id().equals(customer.id()));
    assertThat(as(B, () -> followupQueries.list(customer.id(), 0, 20)).items())
        .contains(priorFollowup);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.assignOwner(
                            customer.id(),
                            new CustomerCommands.CustomerAssign(
                                requestId, customer.version(), B, "不同原因"))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and customer_id=? and action='OWNER_ASSIGNED'",
                TENANT,
                customer.id()))
        .isEqualTo(1);
    assertThat(
            scalar(
                "select reason from admissions.customer_assignment_request where tenant_id=? and actor_id=? and request_id=?",
                TENANT,
                A,
                requestId))
        .isEqualTo("按校区调整负责范围");
  }

  @Test
  void poolClaimPolicyEnforcesRolesCapsAndApprovalSeparation() throws Exception {
    var claimSchool = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','认领规则测试学校')",
        claimSchool,
        TENANT,
        claimSchool);
    for (var action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "CUSTOMER_RECYCLE_POLICY_MANAGE",
            "CUSTOMER_POOL_MANAGE",
            "CUSTOMER_POOL_READ",
            "CHANNEL_READ",
            "CHANNEL_MAINTAIN")) grant(A, claimSchool, action);
    var claimant = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        claimant,
        TENANT,
        "customer-claim-" + claimant,
        "unused");
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_POOL_READ"))
      grant(claimant, claimSchool, action);
    var eligibleRole = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        eligibleRole,
        TENANT,
        "CUSTOMER_CLAIM_" + eligibleRole,
        "招生顾问");
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        claimant,
        eligibleRole,
        claimSchool);

    var initial = as(A, () -> queries.claimPolicy(claimSchool));
    assertThat(initial.mode()).isEqualTo("DIRECT");
    var configured =
        as(
            A,
            () ->
                commands.updateClaimPolicy(
                    claimSchool,
                    new UpdateCustomerClaimPolicy(
                        UUID.randomUUID(),
                        initial.version(),
                        "DIRECT",
                        List.of(eligibleRole),
                        0,
                        1,
                        "按招生顾问岗位限制每日认领")));

    var first = created(A, input(claimSchool, "认领上限客户一", "13900002101"));
    var firstPool = as(A, () -> commands.releaseToPool(first.id(), first.version()));
    var claimed =
        as(
            claimant,
            () ->
                commands.claim(
                    first.id(),
                    new CustomerCommands.CustomerClaim(UUID.randomUUID(), firstPool.version())));
    assertThat(claimed.status()).isEqualTo("CLAIMED");
    assertThat(claimed.customer().id()).isEqualTo(first.id());

    var second = created(A, input(claimSchool, "认领上限客户二", "13900002102"));
    var secondPool = as(A, () -> commands.releaseToPool(second.id(), second.version()));
    assertThatThrownBy(
            () ->
                as(
                    claimant,
                    () ->
                        commands.claim(
                            second.id(),
                            new CustomerCommands.CustomerClaim(
                                UUID.randomUUID(), secondPool.version()))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CUSTOMER_DAILY_CLAIM_LIMIT");

    var holdings =
        as(
            A,
            () ->
                commands.updateClaimPolicy(
                    claimSchool,
                    new UpdateCustomerClaimPolicy(
                        UUID.randomUUID(),
                        configured.version(),
                        "DIRECT",
                        List.of(eligibleRole),
                        1,
                        0,
                        "设置负责人持有上限")));
    assertThatThrownBy(
            () ->
                as(
                    claimant,
                    () ->
                        commands.claim(
                            second.id(),
                            new CustomerCommands.CustomerClaim(
                                UUID.randomUUID(), secondPool.version()))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CUSTOMER_HOLDING_LIMIT");

    var approval =
        as(
            A,
            () ->
                commands.updateClaimPolicy(
                    claimSchool,
                    new UpdateCustomerClaimPolicy(
                        UUID.randomUUID(),
                        holdings.version(),
                        "APPROVAL",
                        List.of(eligibleRole),
                        0,
                        0,
                        "高峰期改为主管审批")));
    var third = created(A, input(claimSchool, "审批认领客户", "13900002103"));
    var thirdPool = as(A, () -> commands.releaseToPool(third.id(), third.version()));
    var pending =
        as(
            claimant,
            () ->
                commands.claim(
                    third.id(),
                    new CustomerCommands.CustomerClaim(UUID.randomUUID(), thirdPool.version())));
    assertThat(pending.status()).isEqualTo("PENDING");
    assertThat(pending.customer()).isNull();
    assertThat(as(A, () -> queries.pendingClaims(claimSchool, 0, 20).items()))
        .extracting(CustomerClaimRequest::id)
        .contains(pending.claimRequestId());
    assertThat(
            as(
                    A,
                    () ->
                        commands.decideClaim(
                            pending.claimRequestId(),
                            new CustomerCommands.CustomerClaimDecision(0, true, "确认分配给顾问")))
                .status())
        .isEqualTo("APPROVED");
    assertThat(as(claimant, () -> queries.list(claimSchool, 0, 100).items()))
        .anyMatch(row -> row.id().equals(third.id()));
  }

  @Test
  void batchOwnerAssignmentIsAtomicVersionedIdempotentAndPreservesHistory() throws Exception {
    grant(A, SCHOOL, "CUSTOMER_ASSIGN");
    var assignee = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        assignee,
        TENANT,
        "customer-batch-" + assignee,
        "unused");
    grant(assignee, SCHOOL, "CUSTOMER_READ");
    grant(assignee, SCHOOL, "CUSTOMER_MAINTAIN");
    grant(assignee, SCHOOL, "CUSTOMER_PHONE_READ");
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        "批量分配负责人",
        assignee);
    var first = created(A, input("批量转派客户一", "13900002111"));
    var second = created(A, input("批量转派客户二", "13900002112"));
    var firstHistory =
        as(
            A,
            () ->
                followupCommands.create(
                    first.id(),
                    new CustomerFollowupCommands.FollowupCreate(
                        UUID.randomUUID(), "转派前历史", "2026-12-08", null)));
    var requestId = UUID.randomUUID();
    var request =
        new CustomerCommands.CustomerBatchAssign(
            requestId,
            SCHOOL,
            assignee,
            List.of(
                new CustomerCommands.CustomerVersion(first.id(), first.version()),
                new CustomerCommands.CustomerVersion(second.id(), second.version())),
            "按校区运营安排批量转派");
    var assigned = as(A, () -> commands.assignOwners(request));
    assertThat(assigned.assignedCount()).isEqualTo(2);
    assertThat(as(A, () -> commands.assignOwners(request))).isEqualTo(assigned);
    assertThat(as(assignee, () -> followupQueries.list(first.id(), 0, 20).items()))
        .contains(firstHistory);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and request_id=? and action='BATCH_OWNER_ASSIGNED'",
                TENANT,
                requestId))
        .isEqualTo(2);

    var third = created(A, input("批量冲突客户", "13900002113"));
    var conflict =
        new CustomerCommands.CustomerBatchAssign(
            UUID.randomUUID(),
            SCHOOL,
            assignee,
            List.of(
                new CustomerCommands.CustomerVersion(third.id(), third.version()),
                new CustomerCommands.CustomerVersion(first.id(), first.version())),
            "验证版本冲突不会部分改派");
    assertThatThrownBy(() -> as(A, () -> commands.assignOwners(conflict)))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 100).items()))
        .anyMatch(row -> row.id().equals(third.id()));
  }

  @Test
  void automaticRecycleReturnsOnlyStaleUnconvertedCustomersAndAuditsSystemActor() throws Exception {
    grant(A, SCHOOL, "CUSTOMER_RECYCLE_POLICY_MANAGE");
    var policy = as(A, () -> queries.recyclePolicy(SCHOOL));
    as(
        A,
        () ->
            commands.updateRecyclePolicy(
                SCHOOL,
                new UpdateCustomerRecyclePolicy(
                    UUID.randomUUID(),
                    policy.version(),
                    true,
                    7,
                    false,
                    15,
                    false,
                    "23:59",
                    "自动回收集成用例")));
    var stale = created(A, input("超期未跟进客户", "13900001772"));
    var fresh = created(A, input("新分配客户", "13900001773"));
    var contacted = created(A, input("已有效联系客户", "13900001774"));
    var reminderDue = created(A, input("即将回收提醒客户", "13900001775"));
    update(
        "update admissions.customer set owner_assigned_at=CURRENT_TIMESTAMP-interval '8 days' where id=?",
        stale.id());
    update(
        "update admissions.customer set owner_assigned_at=CURRENT_TIMESTAMP-interval '8 days' where id=?",
        contacted.id());
    update(
        "update admissions.customer set owner_assigned_at=CURRENT_TIMESTAMP-interval '5 days' where id=?",
        reminderDue.id());
    var today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString();
    as(
        A,
        () ->
            followupCommands.create(
                stale.id(),
                new CustomerFollowupCommands.FollowupCreate(
                    UUID.randomUUID(), "仅补充备注，不重置时限", today, null, "NOTE_ONLY", null)));
    as(
        A,
        () ->
            followupCommands.create(
                contacted.id(),
                new CustomerFollowupCommands.FollowupCreate(
                    UUID.randomUUID(), "已联系并确认结果", today, null, "CONTACTED", 20)));
    var preview =
        as(
            A,
            () ->
                queries.previewRecyclePolicy(
                    SCHOOL,
                    new CustomerQueries.RecyclePolicyPreviewCommand(
                        true, 7, false, 15, false, "23:59")));
    assertThat(preview.affectedCount()).isGreaterThan(0);
    assertThat(preview.examples())
        .anyMatch(example -> example.id().equals(stale.id()))
        .noneMatch(example -> example.id().equals(contacted.id()));
    assertThat(
            count(
                "select count(*) from admissions.customer where tenant_id=? and id=? and not in_pool",
                TENANT,
                stale.id()))
        .isEqualTo(1);

    var workers = Executors.newFixedThreadPool(2);
    try {
      var first = workers.submit(() -> autoRecycle.sweepTenant(TENANT));
      var second = workers.submit(() -> autoRecycle.sweepTenant(TENANT));
      // 共享测试库中其他用例遗留的过期客户也可能被本轮回收，这里只要求确有回收发生；
      // stale 的"只被回收一次"由下方 version 与再次 sweep 为 0 保证。
      assertThat(first.get() + second.get()).isGreaterThanOrEqualTo(1);
    } finally {
      workers.shutdownNow();
    }
    assertThat(
            count(
                "select count(*) from admissions.customer where tenant_id=? and id=? and in_pool",
                TENANT,
                stale.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from admissions.customer where tenant_id=? and id=? and not in_pool",
                TENANT,
                fresh.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from admissions.customer where tenant_id=? and id=? and not in_pool",
                TENANT,
                contacted.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from teaching.notification where tenant_id=? and kind='CUSTOMER_RECYCLE_REMINDER' and ref_id=?",
                TENANT,
                reminderDue.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.business_notification_event where tenant_id=? and kind='CUSTOMER_RECYCLE_REMINDER' and ref_id=? and actor_id is null",
                TENANT,
                reminderDue.id()))
        .isEqualTo(1);
    assertThat(
            scalar(
                "select actor_type||':'||detail from audit.customer_event where tenant_id=? and customer_id=? and action='AUTO_RECYCLED'",
                TENANT,
                stale.id()))
        .isEqualTo("SYSTEM:INACTIVITY");
    assertThat(autoRecycle.sweepTenant(TENANT)).isZero();
    var saved = as(A, () -> queries.recyclePolicy(SCHOOL));
    as(
        A,
        () ->
            commands.updateRecyclePolicy(
                SCHOOL,
                new UpdateCustomerRecyclePolicy(
                    UUID.randomUUID(),
                    saved.version(),
                    false,
                    7,
                    false,
                    15,
                    false,
                    "23:59",
                    2,
                    "关闭自动回收集成用例")));
  }

  @Test
  void recyclePolicyIsSchoolScopedVersionedIdempotentAndOffByDefault() throws Exception {
    var initial = as(A, () -> queries.recyclePolicy(OTHER));
    assertThat(initial.enabled()).isFalse();
    assertThat(initial.version()).isZero();
    assertThat(initial.reminderDays()).isEqualTo(2);
    var requestId = UUID.randomUUID();
    var command =
        new UpdateCustomerRecyclePolicy(
            requestId, 0, true, 9, true, 20, false, "20:30", "确认回收规则初版");
    assertThat(as(A, () -> queries.capabilities().schools()))
        .filteredOn(school -> school.id().equals(OTHER))
        .singleElement()
        .satisfies(
            school -> {
              assertThat(school.maintainable()).isTrue();
              assertThat(school.canManageRecyclePolicy()).isFalse();
            });
    assertThatThrownBy(() -> as(A, () -> commands.updateRecyclePolicy(OTHER, command)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    grant(A, OTHER, "CUSTOMER_RECYCLE_POLICY_MANAGE");
    assertThat(as(A, () -> queries.capabilities().schools()))
        .filteredOn(school -> school.id().equals(OTHER))
        .singleElement()
        .satisfies(school -> assertThat(school.canManageRecyclePolicy()).isTrue());
    var updated = as(A, () -> commands.updateRecyclePolicy(OTHER, command));
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.reminderDays()).isEqualTo(2);
    assertThat(as(A, () -> commands.updateRecyclePolicy(OTHER, command))).isEqualTo(updated);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.updateRecyclePolicy(
                            OTHER,
                            new UpdateCustomerRecyclePolicy(
                                requestId, 0, false, 9, true, 20, false, "20:30", "修改同请求"))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                as(
                    B,
                    () ->
                        commands.updateRecyclePolicy(
                            OTHER,
                            new UpdateCustomerRecyclePolicy(
                                UUID.randomUUID(), 0, false, 7, false, 15, false, "23:59", "无权限"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and school_id=? and action='RECYCLE_POLICY_UPDATED'",
                TENANT,
                OTHER))
        .isEqualTo(1);
  }

  @Test
  void consultPolicyIsSchoolScopedVersionedIdempotentAndAudited() throws Exception {
    var initial = as(A, () -> queries.consultPolicy(CONSULT));
    assertThat(initial.schoolId()).isEqualTo(CONSULT);
    assertThat(initial.effectiveSeconds()).isEqualTo(30);
    assertThat(initial.version()).isZero();
    var requestId = UUID.randomUUID();
    var command = new UpdateCustomerConsultPolicy(requestId, 0, 45);
    assertThatThrownBy(() -> as(A, () -> commands.updateConsultPolicy(CONSULT, command)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    grant(A, CONSULT, "CUSTOMER_RECYCLE_POLICY_MANAGE");
    var updated = as(A, () -> commands.updateConsultPolicy(CONSULT, command));
    assertThat(updated.schoolId()).isEqualTo(CONSULT);
    assertThat(updated.effectiveSeconds()).isEqualTo(45);
    assertThat(updated.version()).isEqualTo(1);
    assertThat(as(A, () -> commands.updateConsultPolicy(CONSULT, command))).isEqualTo(updated);
    assertThat(as(A, () -> queries.consultPolicy(CONSULT))).isEqualTo(updated);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.updateConsultPolicy(
                            CONSULT, new UpdateCustomerConsultPolicy(requestId, 0, 60))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.updateConsultPolicy(
                            CONSULT, new UpdateCustomerConsultPolicy(UUID.randomUUID(), 0, 60))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        commands.updateConsultPolicy(
                            CONSULT, new UpdateCustomerConsultPolicy(UUID.randomUUID(), 1, 4))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and school_id=? and action='CONSULT_POLICY_UPDATED'",
                TENANT,
                CONSULT))
        .isEqualTo(1);
  }

  @Test
  void effectiveConsultNeedsDurationAndKeepsFirstReachedTime() throws Exception {
    var customer = created(A, input("有效咨询测试", uniquePhone()));
    assertThat(
            as(A, () -> followupCommands.create(customer.id(), contacted("首次短通话", 10)))
                .durationSeconds())
        .isEqualTo(10);
    assertThat(
            scalar(
                "select effective_consult_at::text from admissions.customer where id=?",
                customer.id()))
        .isNull();
    as(A, () -> followupCommands.create(customer.id(), contacted("达标通话", 40)));
    var reached =
        scalar(
            "select effective_consult_at::text from admissions.customer where id=?", customer.id());
    assertThat(reached).isNotNull();
    update(
        "update admissions.customer set effective_consult_at='2026-01-01T00:00:00Z' where id=?",
        customer.id());
    as(A, () -> followupCommands.create(customer.id(), contacted("更长的后续通话", 300)));
    assertThat(
            scalar(
                "select effective_consult_at::text from admissions.customer where id=?",
                customer.id()))
        .startsWith("2026-01-01");
    assertThat(
            as(A, () -> queries.list(SCHOOL, 0, 100, null, null, true).items()).stream()
                .map(Customer::id))
        .contains(customer.id());
    assertThat(as(A, () -> queries.list(SCHOOL, 0, 100, null, null, true).items()))
        .allSatisfy(item -> assertThat(item.effectiveConsultAt()).isNotNull());
    assertThat(
            as(A, () -> queries.list(SCHOOL, 0, 100, null, null, false).items()).stream()
                .map(Customer::id))
        .doesNotContain(customer.id());
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        followupCommands.create(
                            customer.id(),
                            new CustomerFollowupCommands.FollowupCreate(
                                UUID.randomUUID(),
                                "已接通未填时长",
                                "2026-11-02",
                                null,
                                "CONTACTED",
                                null))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        followupCommands.create(
                            customer.id(),
                            new CustomerFollowupCommands.FollowupCreate(
                                UUID.randomUUID(),
                                "未接通却填时长",
                                "2026-11-02",
                                null,
                                "NO_ANSWER",
                                20))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void effectiveConsultFollowsConfiguredSchoolThreshold() throws Exception {
    update(
        "insert into admissions.customer_consult_policy(tenant_id,school_id,effective_seconds)"
            + " values (?,?,6)"
            + " on conflict (tenant_id,school_id) do update set effective_seconds=excluded.effective_seconds",
        TENANT,
        OTHER);
    var customer = created(A, input(OTHER, "阈值放宽客户", uniquePhone()));
    as(A, () -> followupCommands.create(customer.id(), contacted("短通话也达标", 8)));
    assertThat(
            scalar(
                "select effective_consult_at::text from admissions.customer where id=?",
                customer.id()))
        .isNotNull();
  }

  private CustomerFollowupCommands.FollowupCreate contacted(String content, int seconds) {
    return new CustomerFollowupCommands.FollowupCreate(
        UUID.randomUUID(), content, "2026-11-02", null, "CONTACTED", seconds);
  }

  private long count(String query, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  private String scalar(String query, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getString(1);
      }
    }
  }

  static UUID duplicateSupervisor(UUID tenant, UUID school, UUID applicant) throws Exception {
    var manager = UUID.randomUUID();
    var role = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        manager,
        tenant,
        "manager-" + manager,
        "unused");
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        tenant,
        "TEAM_" + role,
        "例外主管" + role);
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_ASSIGN"))
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,'ALLOW')",
          tenant,
          role,
          action);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        tenant,
        manager,
        role,
        school);
    for (var level : List.of("READ", "MAINTAIN"))
      update(
          "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id) values (?,?,?,'CUSTOMER',?,?)",
          tenant,
          role,
          school,
          level,
          applicant);
    return manager;
  }
}
