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

/** 公转私与共享申请：审批改归属、共享只读、撤回与撤销。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomerAccessRequestTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      A = UUID.randomUUID(),
      B = UUID.randomUUID(),
      LEAD = UUID.randomUUID();

  @Autowired CustomerCommands customers;
  @Autowired CustomerQueries queries;
  @Autowired CustomerFollowupCommands followups;
  @Autowired CustomerFollowupQueries followupQueries;
  @Autowired CustomerAccessRequestCommands access;
  @Autowired CustomerAccessRequestQueries accessQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'申请学校机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','申请学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    for (var user : List.of(A, B, LEAD)) {
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          user,
          TENANT,
          "access-" + user,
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
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_PHONE_READ", "CUSTOMER_POOL_MANAGE"))
      grant(B, action);
    for (var action : List.of("CUSTOMER_READ", "CUSTOMER_ACCESS_AUDIT")) grant(LEAD, action);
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

  void asRun(UUID user, Runnable work) {
    as(
        user,
        () -> {
          work.run();
          return null;
        });
  }

  Customer created(UUID user, String name) {
    var phone =
        String.format(
            Locale.ROOT,
            "138%08d",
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

  boolean canSee(UUID user, UUID customerId) {
    return as(user, () -> queries.list(SCHOOL, 0, 100).items()).stream()
        .anyMatch(item -> item.id().equals(customerId));
  }

  @Test
  void transferApprovalMovesOwnerAndKeepsSinglePendingRequest() {
    var customer = created(A, "公转私客户");
    var command =
        new CustomerAccessRequestCommands.TransferCreate(
            UUID.randomUUID(), customer.id(), B, "客户由 B 继续跟进", null);
    var first = as(A, () -> access.createTransfer(command));
    assertThat(first.status()).isEqualTo("PENDING");
    assertThat(first.targetOwnerName()).isNotBlank();
    assertThat(as(A, () -> access.createTransfer(command)).id()).isEqualTo(first.id());
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        access.createTransfer(
                            new CustomerAccessRequestCommands.TransferCreate(
                                UUID.randomUUID(), customer.id(), B, "重复申请", null))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("TRANSFER_REQUEST_PENDING");
    assertThatThrownBy(
            () ->
                as(
                    A,
                    () ->
                        access.decideTransfer(
                            first.id(),
                            new CustomerAccessRequestCommands.Decision(
                                first.version(), true, "自己审批"))))
        .isInstanceOfAny(
            org.springframework.security.access.AccessDeniedException.class,
            CustomerConflict.class);
    var approved =
        as(
            LEAD,
            () ->
                access.decideTransfer(
                    first.id(),
                    new CustomerAccessRequestCommands.Decision(
                        first.version(), true, "同意转由 B 跟进")));
    assertThat(approved.status()).isEqualTo("APPROVED");
    assertThat(canSee(B, customer.id())).isTrue();
    assertThat(canSee(A, customer.id())).isFalse();
  }

  @Test
  void shareGrantsReadOnlyVisibilityUntilRevoked() {
    var customer = created(A, "共享客户");
    var request = UUID.randomUUID();
    var created =
        as(
            A,
            () ->
                access.createShare(
                    new CustomerAccessRequestCommands.ShareCreate(
                        request, customer.id(), List.of(B), "请 B 协助回访", null)));
    assertThat(created.status()).isEqualTo("PENDING");
    assertThat(
            as(
                    A,
                    () ->
                        access.createShare(
                            new CustomerAccessRequestCommands.ShareCreate(
                                request, customer.id(), List.of(B), "请 B 协助回访", null)))
                .id())
        .isEqualTo(created.id());
    var approved =
        as(
            LEAD,
            () ->
                access.decideShare(
                    created.id(),
                    new CustomerAccessRequestCommands.Decision(created.version(), true, "同意共享")));
    assertThat(approved.status()).isEqualTo("APPROVED");
    assertThat(canSee(B, customer.id())).isTrue();
    assertThat(as(A, () -> accessQueries.shares(customer.id()))).hasSize(1);
    var shared =
        as(B, () -> queries.list(SCHOOL, 0, 100).items()).stream()
            .filter(item -> item.id().equals(customer.id()))
            .findFirst()
            .orElseThrow();
    assertThat(shared.sharedOnly()).isTrue();
    assertThat(shared.ownedByMe()).isFalse();
    assertThatThrownBy(() -> as(B, () -> customers.releaseToPool(customer.id(), shared.version())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(as(B, () -> followupQueries.list(customer.id(), 0, 20).items())).isEmpty();
    assertThatThrownBy(
            () ->
                as(
                    B,
                    () ->
                        followups.create(
                            customer.id(),
                            new CustomerFollowupCommands.FollowupCreate(
                                UUID.randomUUID(), "共享人不能写跟进", "2026-12-11", "2026-12-12"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    asRun(A, () -> access.revokeShare(customer.id(), B));
    assertThat(canSee(B, customer.id())).isFalse();
  }

  @Test
  void withdrawClosesPendingRequestAndBlocksDecision() {
    var customer = created(A, "撤回客户");
    var pending =
        as(
            A,
            () ->
                access.createTransfer(
                    new CustomerAccessRequestCommands.TransferCreate(
                        UUID.randomUUID(), customer.id(), B, "先申请后撤回", null)));
    var withdrawn = as(A, () -> access.withdrawTransfer(pending.id(), pending.version()));
    assertThat(withdrawn.status()).isEqualTo("WITHDRAWN");
    assertThat(as(LEAD, () -> accessQueries.transferRequests(SCHOOL, "WITHDRAWN", 0, 20).items()))
        .extracting(CustomerAccessRequest::id)
        .contains(withdrawn.id());
    assertThatThrownBy(
            () ->
                as(
                    LEAD,
                    () ->
                        access.decideTransfer(
                            withdrawn.id(),
                            new CustomerAccessRequestCommands.Decision(
                                withdrawn.version(), true, "无效审批"))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("ACCESS_REQUEST_ALREADY_DECIDED");
  }
}
