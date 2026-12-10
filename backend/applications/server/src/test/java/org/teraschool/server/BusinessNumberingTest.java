package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.BusinessNumbering;
import org.teraschool.platform.api.TenantTransactions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class BusinessNumberingTest {
  static final UUID TENANT = UUID.randomUUID();
  static final UUID SCHOOL_A = UUID.randomUUID();
  static final UUID SCHOOL_B = UUID.randomUUID();
  static final UUID CAMPUS_A = UUID.randomUUID();
  static final UUID ACTOR = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired BusinessNumbering numbering;
  @Autowired TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?, '编号测试机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,code)"
            + " values (?,?,?,'SCHOOL','编号学校甲','NUM-A'),"
            + " (?,?,?,'SCHOOL','编号学校乙','NUM-B')",
        SCHOOL_A,
        TENANT,
        SCHOOL_A,
        SCHOOL_B,
        TENANT,
        SCHOOL_B);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,code)"
            + " values (?,?,?,'CAMPUS','编号校区甲','BR-A')",
        CAMPUS_A,
        TENANT,
        SCHOOL_A);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        ACTOR,
        TENANT,
        "numbering-maintainer-" + ACTOR,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    for (var school : List.of(SCHOOL_A, SCHOOL_B)) {
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'ORGANIZATION_READ','ALLOW'),"
              + " (?,?,?,'ORGANIZATION_MAINTAIN','ALLOW')",
          TENANT,
          ACTOR,
          school,
          TENANT,
          ACTOR,
          school);
    }
  }

  <T> T asActor(Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(ACTOR.toString(), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  @Test
  void defaultsCanBeScopedPreviewedAndIssuedAtomically() throws Exception {
    var tenantRules = asActor(() -> numbering.rules(null));
    assertThat(tenantRules).hasSize(5);
    var studentRule =
        tenantRules.stream()
            .filter(rule -> rule.kind().equals("STUDENT"))
            .findFirst()
            .orElseThrow();
    assertThat(studentRule.prefix()).isEqualTo("S");
    assertThat(studentRule.serialWidth()).isEqualTo(6);

    var preview =
        asActor(
            () ->
                numbering.preview(
                    null, "STUDENT", new BusinessNumbering.RuleChange(0L, "ST-", 0, 6, "TENANT")));
    assertThat(preview.examples())
        .singleElement()
        .satisfies(example -> assertThat(example.number()).isEqualTo("ST-000001"));
    var updated =
        asActor(
            () ->
                numbering.update(
                    null, "STUDENT", new BusinessNumbering.RuleChange(0L, "ST-", 0, 6, "TENANT")));
    assertThat(updated.version()).isEqualTo(1);
    var rereadStudentRule =
        asActor(() -> numbering.rules(null)).stream()
            .filter(rule -> rule.kind().equals("STUDENT"))
            .findFirst()
            .orElseThrow();
    assertThat(rereadStudentRule.version()).isEqualTo(updated.version());
    UUID firstSource = UUID.randomUUID();
    String first = issue(firstSource, "STUDENT", SCHOOL_A, null, LocalDate.of(2027, 1, 1));
    assertThat(first).isEqualTo("ST-000001");
    assertThat(issue(firstSource, "STUDENT", SCHOOL_A, null, LocalDate.of(2027, 1, 1)))
        .isEqualTo(first);
    assertThat(issue(firstSource, "STUDENT", SCHOOL_B, null, LocalDate.of(2027, 1, 1)))
        .isEqualTo(first);

    var schoolRules = asActor(() -> numbering.rules(SCHOOL_A));
    var staleEnrollmentRule =
        schoolRules.stream()
            .filter(rule -> rule.kind().equals("ENROLLMENT"))
            .findFirst()
            .orElseThrow();
    assertThat(staleEnrollmentRule.inherited()).isTrue();
    var tenantEnrollmentRule =
        tenantRules.stream()
            .filter(rule -> rule.kind().equals("ENROLLMENT"))
            .findFirst()
            .orElseThrow();
    asActor(
        () ->
            numbering.update(
                null,
                "ENROLLMENT",
                new BusinessNumbering.RuleChange(
                    tenantEnrollmentRule.version(), "ENX", 4, 6, "TENANT")));
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        numbering.update(
                            SCHOOL_A,
                            "ENROLLMENT",
                            new BusinessNumbering.RuleChange(
                                staleEnrollmentRule.version(),
                                staleEnrollmentRule.sourceVersion(),
                                "EA",
                                4,
                                4,
                                "SCHOOL"))))
        .isInstanceOf(org.teraschool.organization.api.OrganizationConflict.class)
        .hasMessage("BUSINESS_NUMBER_RULE_SOURCE_STALE");
    var enrollmentRule =
        asActor(() -> numbering.rules(SCHOOL_A)).stream()
            .filter(rule -> rule.kind().equals("ENROLLMENT"))
            .findFirst()
            .orElseThrow();
    var schoolRule =
        asActor(
            () ->
                numbering.update(
                    SCHOOL_A,
                    "ENROLLMENT",
                    new BusinessNumbering.RuleChange(
                        enrollmentRule.version(),
                        enrollmentRule.sourceVersion(),
                        "EA",
                        4,
                        4,
                        "SCHOOL")));
    assertThat(schoolRule.inherited()).isFalse();
    assertThat(issue(UUID.randomUUID(), "ENROLLMENT", SCHOOL_A, null, LocalDate.of(2027, 3, 4)))
        .isEqualTo("EA-NUM-A-2027-0001");
    var inherited = asActor(() -> numbering.inherit(SCHOOL_A, "ENROLLMENT", schoolRule.version()));
    assertThat(inherited.inherited()).isTrue();
    assertThat(inherited.prefix()).isEqualTo("ENX");
    var enrollmentHistory = asActor(() -> numbering.history(SCHOOL_A, "ENROLLMENT"));
    assertThat(enrollmentHistory)
        .extracting(BusinessNumbering.RuleHistory::action)
        .containsExactly("INHERIT", "SET");
    var restored =
        asActor(
            () ->
                numbering.restore(
                    SCHOOL_A, "ENROLLMENT", enrollmentHistory.get(1).id(), inherited.version()));
    assertThat(restored.inherited()).isFalse();
    assertThat(restored.prefix()).isEqualTo("EA");
    assertThat(issue(UUID.randomUUID(), "ENROLLMENT", SCHOOL_A, null, LocalDate.of(2027, 3, 4)))
        .isEqualTo("EA-NUM-A-2027-0002");

    var receiptRule =
        tenantRules.stream()
            .filter(rule -> rule.kind().equals("RECEIPT"))
            .findFirst()
            .orElseThrow();
    asActor(
        () ->
            numbering.update(
                null,
                "RECEIPT",
                new BusinessNumbering.RuleChange(receiptRule.version(), "ST", 0, 6, "TENANT")));
    assertThat(issue(UUID.randomUUID(), "RECEIPT", SCHOOL_A, null, LocalDate.of(2027, 3, 4)))
        .isEqualTo("ST-000002");
    var currentReceiptRule =
        asActor(() -> numbering.rules(SCHOOL_A)).stream()
            .filter(rule -> rule.kind().equals("RECEIPT"))
            .findFirst()
            .orElseThrow();
    asActor(
        () ->
            numbering.update(
                SCHOOL_A,
                "RECEIPT",
                new BusinessNumbering.RuleChange(
                    currentReceiptRule.version(),
                    currentReceiptRule.sourceVersion(),
                    "RX",
                    0,
                    4,
                    "CAMPUS")));
    assertThat(issue(UUID.randomUUID(), "RECEIPT", SCHOOL_A, CAMPUS_A, LocalDate.of(2027, 3, 4)))
        .isEqualTo("RX-NUM-A~BR-A-0001");

    var executor = Executors.newFixedThreadPool(8);
    try {
      var start = new CountDownLatch(1);
      var tasks = new ArrayList<CompletableFuture<String>>();
      for (int i = 0; i < 8; i++) {
        var source = UUID.randomUUID();
        tasks.add(
            CompletableFuture.supplyAsync(
                () -> {
                  try {
                    start.await();
                  } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(error);
                  }
                  return issue(source, "STUDENT", SCHOOL_A, null, LocalDate.of(2027, 1, 1));
                },
                executor));
      }
      start.countDown();
      var issued = tasks.stream().map(CompletableFuture::join).toList();
      assertThat(issued).hasSize(8).doesNotHaveDuplicates();
    } finally {
      executor.shutdownNow();
    }
    assertThat(updated.version()).isEqualTo(1);
  }

  private String issue(UUID source, String kind, UUID school, UUID campus, LocalDate date) {
    return tx.execute(TENANT, () -> numbering.next(source, kind, school, campus, date));
  }
}
