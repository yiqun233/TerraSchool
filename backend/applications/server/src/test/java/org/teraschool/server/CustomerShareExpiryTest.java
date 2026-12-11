package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.admissions.api.*;

/** 共享到期回收：授权到期即撤销，超期待审申请自动置为已过期，并各写一条审计。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomerShareExpiryTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      A = UUID.randomUUID(),
      B = UUID.randomUUID(),
      LEAD = UUID.randomUUID();

  @Autowired CustomerCommands customers;
  @Autowired CustomerQueries queries;
  @Autowired CustomerAccessRequestCommands access;
  @Autowired CustomerShareExpiryJob expiry;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'到期回收学校机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','到期回收学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    for (var user : List.of(A, B, LEAD)) {
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          user,
          TENANT,
          "expiry-" + user,
          "unused");
      update(
          "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
          UUID.randomUUID(),
          TENANT,
          SCHOOL,
          "员工-" + user,
          user);
    }
    for (var action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "CUSTOMER_TRANSFER_APPLY",
            "CUSTOMER_SHARE_APPLY")) grant(A, action);
    grant(B, "CUSTOMER_READ");
    grant(B, "CUSTOMER_PHONE_READ");
    grant(LEAD, "CUSTOMER_READ");
    grant(LEAD, "CUSTOMER_ACCESS_AUDIT");
  }

  static void grant(UUID user, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW') on conflict do nothing",
        TENANT,
        user,
        SCHOOL,
        action);
  }

  <T> T as(UUID user, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(user), null, List.of()));
    SecurityContextHolder.setContext(context);
    try (var trace =
        org.teraschool.platform.api.RequestTrace.open(
            org.teraschool.platform.api.RequestTrace.Source.APPLICATION)) {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  Customer created(UUID user, String name) {
    var phone =
        String.format(
            Locale.ROOT,
            "139%08d",
            Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
    var result =
        as(
            user,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        UUID.randomUUID(), SCHOOL, name, phone, null, null)));
    assertThat(result.status()).isEqualTo("CREATED");
    return result.customer();
  }

  @Test
  void expiredGrantIsRevokedAndStalePendingRequestIsExpired() throws Exception {
    var customer = created(A, "到期客户");
    var share =
        as(
            A,
            () ->
                access.createShare(
                    new CustomerAccessRequestCommands.ShareCreate(
                        UUID.randomUUID(),
                        customer.id(),
                        List.of(B),
                        "到期共享",
                        java.time.LocalDate.now().plusDays(2))));
    as(
        LEAD,
        () ->
            access.decideShare(
                share.id(),
                new CustomerAccessRequestCommands.Decision(share.version(), true, "同意共享")));
    assertThat(
            count(
                "select count(*) from admissions.customer_share where tenant_id=? and customer_id=? and revoked_at is null",
                TENANT,
                customer.id()))
        .isEqualTo(1L);

    var transfer =
        as(
            A,
            () ->
                access.createTransfer(
                    new CustomerAccessRequestCommands.TransferCreate(
                        UUID.randomUUID(),
                        customer.id(),
                        B,
                        "到期未审",
                        java.time.LocalDate.now().plusDays(3))));
    // 模拟历史数据：授权与申请的有效期都已过，但尚未被读到或撤销。
    update(
        "update admissions.customer_share set expires_at=current_date-1 where tenant_id=? and customer_id=?",
        TENANT,
        customer.id());
    update(
        "update admissions.customer_transfer_request set requested_until=current_date-1 where tenant_id=? and id=?",
        TENANT,
        transfer.id());

    assertThat(expiry.expireTenant(TENANT)).isEqualTo(2);

    assertThat(
            count(
                "select count(*) from admissions.customer_share where tenant_id=? and customer_id=? and revoked_at is not null",
                TENANT,
                customer.id()))
        .isEqualTo(1L);
    assertThat(as(B, () -> queries.list(SCHOOL, 0, 100).items()))
        .noneMatch(item -> item.id().equals(customer.id()));
    assertThat(
            scalar(
                "select status from admissions.customer_transfer_request where tenant_id=? and id=?",
                TENANT,
                transfer.id()))
        .isEqualTo("EXPIRED");
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and action in ('SHARE_EXPIRED','TRANSFER_EXPIRED')",
                TENANT))
        .isEqualTo(2L);

    // 重复执行不再产生新审计，说明回收是幂等的。
    assertThat(expiry.expireTenant(TENANT)).isZero();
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
}
