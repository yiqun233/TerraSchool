package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.funds.api.BankAccount;
import org.teraschool.funds.api.CreateBankAccount;
import org.teraschool.funds.api.CreateReceipt;
import org.teraschool.funds.api.FundsCommands;
import org.teraschool.funds.api.FundsConflict;
import org.teraschool.funds.api.FundsQueries;
import org.teraschool.funds.api.FundsVersion;
import org.teraschool.funds.api.UpdateBankAccount;

/** 学校银行账号：同校账号唯一、唯一默认、停用、权限与创建幂等。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BankAccountTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired FundsCommands fundsCommands;
  @Autowired FundsQueries fundsQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "银行账号机构");
    for (var id : new UUID[] {SCHOOL, OTHER_SCHOOL})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          id,
          TENANT,
          id,
          id.equals(SCHOOL) ? "银行账号学校" : "银行账号他校");
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        java.util.Map.of(
                ADMIN,
                "bank-admin-" + ADMIN.toString().substring(0, 8),
                READER,
                "bank-reader-" + READER.toString().substring(0, 8),
                NOBODY,
                "bank-none-" + NOBODY.toString().substring(0, 8))
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {"BANK_ACCOUNT_READ", "BANK_ACCOUNT_MAINTAIN", "FUNDS_READ", "FUNDS_RECEIPT"})
      grant(ADMIN, action);
    grant(READER, "BANK_ACCOUNT_READ");
  }

  static void grant(UUID account, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        SCHOOL,
        action);
  }

  <T> T asActor(UUID account, java.util.function.Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  BankAccount create(String number, boolean isDefault) {
    return create(UUID.randomUUID(), number, isDefault);
  }

  BankAccount create(UUID requestId, String number, boolean isDefault) {
    return asActor(
        ADMIN,
        () ->
            fundsCommands.createBankAccount(
                new CreateBankAccount(
                    requestId, SCHOOL, "账号测试学校", "中国银行", "测试支行", number, "CNY", isDefault)));
  }

  static String number() {
    return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
  }

  UUID freshStudent() throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "B" + id.toString().replace("-", "").substring(0, 8),
        "银行账号学员",
        "FEMALE",
        SCHOOL);
    return id;
  }

  long countAudit(String action, UUID resource) throws Exception {
    try (Connection c = EngineeringTest.admin();
        PreparedStatement s =
            c.prepareStatement(
                "select count(*) from audit.funds_event where action=? and resource_id=?")) {
      s.setString(1, action);
      s.setObject(2, resource);
      try (ResultSet r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  @Test
  void createsListsAndKeepsAccountNumberUniquePerSchool() throws Exception {
    var firstNumber = number();
    var first = create(firstNumber, true);
    assertThat(first.isDefault()).isTrue();
    assertThat(first.status()).isEqualTo("ACTIVE");
    assertThat(first.currency()).isEqualTo("CNY");
    assertThat(first.accountNumber()).isEqualTo(firstNumber.toUpperCase());

    assertThatThrownBy(() -> create(firstNumber, false))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("BANK_ACCOUNT_NUMBER_EXISTS");

    var listed = asActor(READER, () -> fundsQueries.bankAccounts(SCHOOL));
    assertThat(listed).extracting(BankAccount::id).contains(first.id());
    assertThat(countAudit("BANK_ACCOUNT_CREATED", first.id())).isEqualTo(1L);
  }

  @Test
  void movingDefaultKeepsExactlyOneDefaultAccount() throws Exception {
    var first = create(number(), true);
    var second = create(number(), false);
    assertThat(first.isDefault()).isTrue();

    var replaced =
        asActor(
            ADMIN,
            () ->
                fundsCommands.setDefaultBankAccount(
                    second.id(), new FundsVersion(second.version())));
    assertThat(replaced.isDefault()).isTrue();
    assertThat(replaced.version()).isEqualTo(1L);

    var defaults =
        asActor(ADMIN, () -> fundsQueries.bankAccounts(SCHOOL)).stream()
            .filter(BankAccount::isDefault)
            .toList();
    assertThat(defaults).extracting(BankAccount::id).containsExactly(second.id());
    assertThat(countAudit("BANK_ACCOUNT_DEFAULT_CHANGED", first.id())).isEqualTo(1L);
    assertThat(countAudit("BANK_ACCOUNT_DEFAULT_CHANGED", second.id())).isEqualTo(1L);
  }

  @Test
  void deactivatingClearsDefaultAndBlocksLaterDefault() {
    var account = create(number(), true);
    var inactive =
        asActor(
            ADMIN,
            () ->
                fundsCommands.updateBankAccount(
                    account.id(),
                    new UpdateBankAccount(
                        account.version(), null, null, null, null, "INACTIVE", null, "账号停用")));
    assertThat(inactive.status()).isEqualTo("INACTIVE");
    assertThat(inactive.isDefault()).isFalse();
    assertThat(inactive.version()).isEqualTo(1L);
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        fundsCommands.setDefaultBankAccount(
                            inactive.id(), new FundsVersion(inactive.version()))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("BANK_ACCOUNT_INACTIVE");
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        fundsCommands.updateBankAccount(
                            account.id(),
                            new UpdateBankAccount(
                                inactive.version(),
                                null,
                                null,
                                null,
                                null,
                                "INACTIVE",
                                true,
                                "停用并默认"))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("BANK_ACCOUNT_INACTIVE_CANNOT_DEFAULT");
  }

  @Test
  void creatingIsIdempotentAndRejectsChangedPayload() {
    var requestId = UUID.randomUUID();
    var accountNumber = number();
    var first = create(requestId, accountNumber, false);
    var replay = create(requestId, accountNumber, false);
    assertThat(replay.id()).isEqualTo(first.id());
    assertThatThrownBy(() -> create(requestId, number(), false))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void readAndMaintainPermissionsAreSeparate() {
    assertThat(asActor(READER, () -> fundsQueries.bankAccounts(SCHOOL))).isNotNull();
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        fundsCommands.createBankAccount(
                            new CreateBankAccount(
                                UUID.randomUUID(),
                                SCHOOL,
                                "账号测试学校",
                                "中国银行",
                                null,
                                number(),
                                "CNY",
                                false))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(NOBODY, () -> fundsQueries.bankAccounts(SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void inactiveOrOtherSchoolAccountCannotBeUsedForBankReceipt() throws Exception {
    var active = create(number(), false);
    var student = freshStudent();
    var receipt =
        asActor(
            ADMIN,
            () ->
                fundsCommands.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(),
                        SCHOOL,
                        student,
                        "10",
                        "BANK",
                        "2026-02-10",
                        null,
                        null,
                        active.id(),
                        null,
                        null)));
    assertThat(receipt.bankAccountId()).isEqualTo(active.id());
    assertThat(receipt.bankAccountLabel()).contains("中国银行");

    var inactive =
        asActor(
            ADMIN,
            () ->
                fundsCommands.updateBankAccount(
                    active.id(),
                    new UpdateBankAccount(
                        active.version(), null, null, null, null, "INACTIVE", null, "停用")));
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(),
                                SCHOOL,
                                student,
                                "10",
                                "BANK",
                                "2026-02-10",
                                null,
                                null,
                                inactive.id(),
                                null,
                                null))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("BANK_ACCOUNT_INACTIVE");

    var otherSchoolNumber = number();
    var otherSchoolAccount = UUID.randomUUID();
    try (Connection c = EngineeringTest.admin();
        PreparedStatement s =
            c.prepareStatement(
                "insert into funds.school_bank_account(id,tenant_id,school_id,account_name,"
                    + "bank_name,account_number,currency,is_default,status)"
                    + " values (?,?,?,'他校账号','中国银行',?,'CNY',false,'ACTIVE')")) {
      s.setObject(1, otherSchoolAccount);
      s.setObject(2, TENANT);
      s.setObject(3, OTHER_SCHOOL);
      s.setString(4, otherSchoolNumber);
      s.executeUpdate();
    }
    assertThatThrownBy(
            () ->
                asActor(
                    ADMIN,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(),
                                SCHOOL,
                                student,
                                "10",
                                "BANK",
                                "2026-02-10",
                                null,
                                null,
                                otherSchoolAccount,
                                null,
                                null))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("BANK_ACCOUNT_SCHOOL_MISMATCH");
  }
}
