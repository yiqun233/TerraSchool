package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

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
import org.teraschool.funds.api.AllocateReceipt;
import org.teraschool.funds.api.CreateReceipt;
import org.teraschool.funds.api.FundsCommands;
import org.teraschool.funds.api.FundsConflict;
import org.teraschool.funds.api.FundsQueries;
import org.teraschool.funds.api.Receipt;

/** 收款分配校验：跨校拒绝、超出可用余额拒绝、银行账号归属与状态校验。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AllocationValidationTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CLERK = UUID.randomUUID(),
      SCHOOL_ACCOUNT = UUID.randomUUID(),
      OTHER_ACCOUNT = UUID.randomUUID();

  @Autowired FundsCommands fundsCommands;
  @Autowired FundsQueries fundsQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "分配校验机构");
    for (var id : new UUID[] {SCHOOL, OTHER_SCHOOL})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          id,
          TENANT,
          id,
          id.equals(SCHOOL) ? "分配校验学校" : "分配校验他校");
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        CLERK,
        TENANT,
        "allocation-" + CLERK.toString().substring(0, 8),
        encoder.encode(UUID.randomUUID().toString()));
    for (var school : new UUID[] {SCHOOL, OTHER_SCHOOL})
      for (var action :
          new String[] {"FUNDS_READ", "FUNDS_RECEIPT", "FUNDS_ALLOCATE", "BANK_ACCOUNT_READ"})
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            TENANT,
            CLERK,
            school,
            action);
    insertAccount(SCHOOL_ACCOUNT, SCHOOL, "6222000000000201");
    insertAccount(OTHER_ACCOUNT, OTHER_SCHOOL, "6222000000000202");
  }

  static void insertAccount(UUID id, UUID school, String number) throws Exception {
    update(
        "insert into funds.school_bank_account(id,tenant_id,school_id,account_name,bank_name,"
            + "branch_name,account_number,currency,is_default,status)"
            + " values (?,?,?,'分配校验账号','中国银行','测试支行',?,'CNY',true,'ACTIVE')",
        id,
        TENANT,
        school,
        number);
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

  UUID freshStudent(UUID school) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "A" + id.toString().replace("-", "").substring(0, 8),
        "分配学员",
        "MALE",
        school);
    return id;
  }

  static UUID enroll(UUID school, UUID student) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,service_fee,"
            + "settlement_mode,status,enrollment_no) values (?,?,?,?,?,?,?,?,1000.00,10.00,0,0,"
            + " 'ACTIVE',?)",
        id,
        TENANT,
        school,
        student,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "分配课程",
        "分配产品",
        "E" + id.toString().replace("-", "").substring(0, 8));
    update(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount)"
            + " values (?,?,'ORIGINAL',1000.00)",
        TENANT,
        id);
    return id;
  }

  Receipt receipt(UUID school, UUID student, UUID account, String amount) {
    return asActor(
        CLERK,
        () ->
            fundsCommands.createReceipt(
                new CreateReceipt(
                    UUID.randomUUID(),
                    school,
                    student,
                    amount,
                    "BANK",
                    "2026-02-10",
                    "TUITION",
                    null,
                    account,
                    null,
                    null)));
  }

  void allocate(UUID receiptId, UUID enrollmentId, String amount) {
    asActor(
        CLERK, () -> fundsCommands.allocate(new AllocateReceipt(receiptId, enrollmentId, amount)));
  }

  @Test
  void allocatesWithinAvailableBalance() throws Exception {
    var student = freshStudent(SCHOOL);
    var receipt = receipt(SCHOOL, student, SCHOOL_ACCOUNT, "300");
    var enrollment = enroll(SCHOOL, student);
    asActor(
        CLERK, () -> fundsCommands.allocate(new AllocateReceipt(receipt.id(), enrollment, "300")));
    var allocations = asActor(CLERK, () -> fundsQueries.receipts(student));
    assertThat(allocations).hasSize(1);
    assertThat(allocations.get(0).allocatedAmount()).isEqualTo("300.00");
    assertThat(allocations.get(0).availableAmount()).isEqualTo("0.00");
  }

  @Test
  void rejectsAllocationAcrossSchools() throws Exception {
    var student = freshStudent(OTHER_SCHOOL);
    var receipt = receipt(OTHER_SCHOOL, student, OTHER_ACCOUNT, "300");
    var enrollment = enroll(SCHOOL, student);
    assertThatThrownBy(() -> allocate(receipt.id(), enrollment, "100"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("SCHOOL_MISMATCH");
  }

  @Test
  void rejectsAllocationBeyondAvailableBalance() throws Exception {
    var student = freshStudent(SCHOOL);
    var receipt = receipt(SCHOOL, student, SCHOOL_ACCOUNT, "300");
    var enrollment = enroll(SCHOOL, student);
    assertThatThrownBy(() -> allocate(receipt.id(), enrollment, "300.01"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_INSUFFICIENT");
  }

  @Test
  void rejectsReceiptWithInactiveBankAccount() throws Exception {
    var student = freshStudent(SCHOOL);
    var receipt = receipt(SCHOOL, student, SCHOOL_ACCOUNT, "300");
    var enrollment = enroll(SCHOOL, student);
    update("update funds.school_bank_account set status='INACTIVE' where id=?", SCHOOL_ACCOUNT);
    try {
      assertThatThrownBy(() -> allocate(receipt.id(), enrollment, "100"))
          .isInstanceOf(FundsConflict.class)
          .hasMessage("BANK_ACCOUNT_INACTIVE");
    } finally {
      update("update funds.school_bank_account set status='ACTIVE' where id=?", SCHOOL_ACCOUNT);
    }
  }

  @Test
  void rejectsReceiptWithBankAccountFromAnotherSchool() throws Exception {
    var student = freshStudent(SCHOOL);
    var receipt = receipt(SCHOOL, student, SCHOOL_ACCOUNT, "300");
    var enrollment = enroll(SCHOOL, student);
    update("update funds.receipt set bank_account_id=? where id=?", OTHER_ACCOUNT, receipt.id());
    assertThatThrownBy(() -> allocate(receipt.id(), enrollment, "100"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("BANK_ACCOUNT_SCHOOL_MISMATCH");
  }
}
