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

/** 客户批量导入：预览、逐行结论、幂等重放、权限与批次审计。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomerImportTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      IMPORTER = UUID.randomUUID(),
      OWNER = UUID.randomUUID(),
      IMPORTER_EMPLOYEE = UUID.randomUUID(),
      OWNER_EMPLOYEE = UUID.randomUUID(),
      IMPORTER_NO_OVERRIDE = UUID.randomUUID();

  @Autowired CustomerImportCommands imports;
  @Autowired CustomerImportQueries importQueries;
  @Autowired CustomerCommands customers;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'导入机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','导入学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    for (var user : List.of(IMPORTER, OWNER, IMPORTER_NO_OVERRIDE))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          user,
          TENANT,
          "import-" + user,
          "unused");
    for (var action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "CUSTOMER_IMPORT",
            "CUSTOMER_DUPLICATE_OVERRIDE")) grant(IMPORTER, action);
    for (var action :
        List.of("CUSTOMER_READ", "CUSTOMER_MAINTAIN", "CUSTOMER_PHONE_READ", "CUSTOMER_IMPORT"))
      grant(IMPORTER_NO_OVERRIDE, action);
    grant(OWNER, "CUSTOMER_READ");
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,'导入专员',?)",
        IMPORTER_EMPLOYEE,
        TENANT,
        SCHOOL,
        IMPORTER);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,'归属顾问',?)",
        OWNER_EMPLOYEE,
        TENANT,
        SCHOOL,
        OWNER);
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
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  String uniquePhone() {
    return String.format(
        Locale.ROOT,
        "139%08d",
        Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
  }

  static CustomerImportCommands.ImportRow row(String name, String phone) {
    return new CustomerImportCommands.ImportRow(name, phone, null, null, null, null);
  }

  static CustomerImportCommands.Commit commit(
      UUID requestId, String fileName, List<CustomerImportCommands.ImportRow> rows, String remark) {
    return new CustomerImportCommands.Commit(requestId, fileName, rows, remark, false, null);
  }

  static CustomerImportCommands.Commit overrideCommit(
      UUID requestId, List<CustomerImportCommands.ImportRow> rows, String reason) {
    return new CustomerImportCommands.Commit(requestId, "例外导入.xlsx", rows, "按例外补录", true, reason);
  }

  CustomerImportQueries.ImportBatchView commit(
      UUID requestId, List<CustomerImportCommands.ImportRow> rows) {
    return as(IMPORTER, () -> imports.commit(commit(requestId, "客户资源.xlsx", rows, "早间导入"), SCHOOL));
  }

  @Test
  void commitCreatesAllRowsAssignsOwnerAndWritesImportAudit() throws Exception {
    var requestId = UUID.randomUUID();
    var first = uniquePhone();
    var second = uniquePhone();
    var third = uniquePhone();
    var preview =
        as(
            IMPORTER,
            () ->
                imports.preview(
                    new CustomerImportCommands.ImportPreviewRequest(
                        List.of(
                            new CustomerImportCommands.ImportRow(
                                "张三", first, null, null, OWNER_EMPLOYEE, "意向强"),
                            row("李四", second),
                            row("王五", third))),
                    SCHOOL));
    assertThat(preview.total()).isEqualTo(3);
    assertThat(preview.creatable()).isEqualTo(3);
    assertThat(preview.duplicate()).isZero();
    assertThat(preview.invalid()).isZero();
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=any(string_to_array(?,','))",
                SCHOOL,
                String.join(",", first, second, third)))
        .isZero();

    var batch =
        commit(
            requestId,
            List.of(
                new CustomerImportCommands.ImportRow(
                    "张三", first, null, null, OWNER_EMPLOYEE, "意向强"),
                row("李四", second),
                row("王五", third)));
    assertThat(batch.totalRows()).isEqualTo(3);
    assertThat(batch.createdRows()).isEqualTo(3);
    assertThat(batch.duplicateRows()).isZero();
    assertThat(batch.invalidRows()).isZero();
    assertThat(batch.fileName()).isEqualTo("客户资源.xlsx");
    assertThat(batch.createdByName()).isEqualTo("导入专员");
    assertThat(batch.rows()).hasSize(3);
    assertThat(batch.rows())
        .extracting(CustomerImportQueries.ImportRowView::outcome)
        .containsExactly("CREATED", "CREATED", "CREATED");
    assertThat(batch.rows().get(0).customerId()).isNotNull();
    assertThat(
            count(
                "select count(*) from admissions.customer_import_row where batch_id=?", batch.id()))
        .isEqualTo(3);
    assertThat(
            scalar(
                "select a.login from admissions.customer c join identity.account a on a.id=c.owner_id where c.school_id=? and c.normalized_phone=?",
                SCHOOL,
                first))
        .isEqualTo("import-" + OWNER);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and action='IMPORTED' and request_id=? and customer_id is null",
                TENANT,
                requestId))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and action='OWNER_ASSIGNED' and customer_id=?",
                TENANT,
                batch.rows().get(0).customerId()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and action='CREATED' and customer_id=?",
                TENANT,
                batch.rows().get(0).customerId()))
        .isEqualTo(1);
  }

  @Test
  void existingPhoneInSchoolIsReportedAsDuplicateAndNotRecreated() throws Exception {
    var existing = uniquePhone();
    var created =
        as(
            IMPORTER,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        UUID.randomUUID(), SCHOOL, "存量客户", existing, null, null, null, null)));
    assertThat(created.status()).isEqualTo("CREATED");
    var fresh = uniquePhone();
    var requestId = UUID.randomUUID();
    var preview =
        as(
            IMPORTER,
            () ->
                imports.preview(
                    new CustomerImportCommands.ImportPreviewRequest(
                        List.of(row("重复客户", existing), row("新客户", fresh))),
                    SCHOOL));
    assertThat(preview.total()).isEqualTo(2);
    assertThat(preview.creatable()).isEqualTo(1);
    assertThat(preview.duplicate()).isEqualTo(1);

    var batch = commit(requestId, List.of(row("重复客户", existing), row("新客户", fresh)));
    assertThat(batch.createdRows()).isEqualTo(1);
    assertThat(batch.duplicateRows()).isEqualTo(1);
    assertThat(batch.rows().get(0).outcome()).isEqualTo("DUPLICATE");
    assertThat(batch.rows().get(0).errorCode()).isEqualTo("DUPLICATE_EXISTING");
    assertThat(batch.rows().get(0).customerId()).isNull();
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=?",
                SCHOOL,
                existing))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=?",
                SCHOOL,
                fresh))
        .isEqualTo(1);
  }

  @Test
  void samePhoneTwiceInFileKeepsFirstRow() throws Exception {
    var phone = uniquePhone();
    var formatted = phone.substring(0, 3) + "-" + phone.substring(3, 7) + "-" + phone.substring(7);
    var batch = commit(UUID.randomUUID(), List.of(row("先到", phone), row("后到", formatted)));
    assertThat(batch.createdRows()).isEqualTo(1);
    assertThat(batch.duplicateRows()).isEqualTo(1);
    assertThat(batch.rows().get(1).outcome()).isEqualTo("DUPLICATE");
    assertThat(batch.rows().get(1).errorCode()).isEqualTo("DUPLICATE_IN_FILE");
    assertThat(batch.rows().get(1).message()).contains("第 1 行");
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=?",
                SCHOOL,
                phone))
        .isEqualTo(1);
  }

  @Test
  void invalidRowsCarryChineseErrorCodesAndCreateNothing() throws Exception {
    var requestId = UUID.randomUUID();
    var batch =
        commit(requestId, List.of(row("", uniquePhone()), row("号码无效", "123"), row("缺号码", null)));
    assertThat(batch.totalRows()).isEqualTo(3);
    assertThat(batch.createdRows()).isZero();
    assertThat(batch.invalidRows()).isEqualTo(3);
    assertThat(batch.rows())
        .extracting(CustomerImportQueries.ImportRowView::errorCode)
        .containsExactly("NAME_REQUIRED", "PHONE_INVALID", "PHONE_INVALID");
    assertThat(batch.rows().get(0).message()).isEqualTo("姓名必填");
    assertThat(batch.rows().get(1).message()).isEqualTo("联系电话格式无效");
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=any(string_to_array(?,','))",
                SCHOOL,
                String.join(
                    ",",
                    batch.rows().get(0).phone() == null ? "" : batch.rows().get(0).phone(),
                    "123")))
        .isZero();
    assertThat(
            count("select count(*) from admissions.customer_import_batch where id=?", batch.id()))
        .isEqualTo(1);
  }

  @Test
  void replayReturnsSameBatchAndChangedContentConflicts() throws Exception {
    var requestId = UUID.randomUUID();
    var phone = uniquePhone();
    var command = commit(requestId, "重放.xlsx", List.of(row("重放客户", phone)), null);
    var first = as(IMPORTER, () -> imports.commit(command, SCHOOL));
    var replay = as(IMPORTER, () -> imports.commit(command, SCHOOL));
    assertThat(replay.id()).isEqualTo(first.id());
    assertThat(replay.createdRows()).isEqualTo(1);
    assertThat(
            count(
                "select count(*) from admissions.customer_import_batch where tenant_id=? and actor_id=? and request_id=?",
                TENANT,
                IMPORTER,
                requestId))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=?",
                SCHOOL,
                phone))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    IMPORTER,
                    () ->
                        imports.commit(
                            commit(requestId, "重放.xlsx", List.of(row("重放客户", uniquePhone())), null),
                            SCHOOL)))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void moreThanFiveHundredRowsIsRejected() {
    var rows = new ArrayList<CustomerImportCommands.ImportRow>(501);
    for (int index = 0; index < 501; index++) rows.add(row("批量客户", uniquePhone()));
    assertThatThrownBy(
            () ->
                as(
                    IMPORTER,
                    () ->
                        imports.preview(
                            new CustomerImportCommands.ImportPreviewRequest(rows), SCHOOL)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("1 到 500");
    assertThatThrownBy(
            () ->
                as(
                    IMPORTER,
                    () -> imports.commit(commit(UUID.randomUUID(), "超量.xlsx", rows, null), SCHOOL)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("1 到 500");
  }

  @Test
  void importEndpointsRequireImportPermission() throws Exception {
    var phone = uniquePhone();
    assertThatThrownBy(
            () ->
                as(
                    OWNER,
                    () ->
                        imports.preview(
                            new CustomerImportCommands.ImportPreviewRequest(
                                List.of(row("无权", phone))),
                            SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                as(
                    OWNER,
                    () ->
                        imports.commit(
                            commit(UUID.randomUUID(), "无权.xlsx", List.of(row("无权", phone)), null),
                            SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=?",
                SCHOOL,
                phone))
        .isZero();
  }

  @Test
  void importedBatchIsReadableByIdAndHttpCommitReturnsCreated() throws Exception {
    var requestId = UUID.randomUUID();
    var phone = uniquePhone();
    var command = commit(requestId, "接口.xlsx", List.of(row("接口客户", phone)), "走接口");
    var http = new CustomerImportHttp(imports, importQueries);
    var response = as(IMPORTER, () -> http.commit(SCHOOL, command));
    assertThat(response.getStatusCode().value()).isEqualTo(201);
    var batch = response.getBody();
    assertThat(batch).isNotNull();
    assertThat(batch.createdRows()).isEqualTo(1);
    assertThat(batch.rows()).hasSize(1);
    assertThat(batch.rows().get(0).rowNo()).isEqualTo(1);
    assertThat(batch.rows().get(0).name()).isEqualTo("接口客户");
    var fetched = as(IMPORTER, () -> importQueries.batch(batch.id(), SCHOOL));
    assertThat(fetched.id()).isEqualTo(batch.id());
    assertThat(fetched.rows())
        .extracting(CustomerImportQueries.ImportRowView::rowNo)
        .containsExactly(1);
    assertThat(as(OWNER, () -> importQueries.batch(batch.id(), SCHOOL)).id()).isEqualTo(batch.id());
  }

  @Test
  void duplicateRowsCanBeCreatedWithOverrideAndReason() throws Exception {
    var existing = uniquePhone();
    as(
        IMPORTER,
        () ->
            customers.create(
                new CustomerCommands.CustomerCreate(
                    UUID.randomUUID(), SCHOOL, "存量客户", existing, null, null, null, null)));
    var requestId = UUID.randomUUID();
    var command = overrideCommit(requestId, List.of(row("重复客户", existing)), "老客户二次登记");
    var waiting = as(IMPORTER, () -> imports.commit(command, SCHOOL));
    assertThat(waiting.createdRows()).isZero();
    var supervisor = CustomerTest.duplicateSupervisor(TENANT, SCHOOL, IMPORTER);
    var review =
        as(supervisor, () -> customers.duplicateReviews(SCHOOL)).stream()
            .filter(x -> waiting.id().equals(x.batchId()))
            .findFirst()
            .orElseThrow();
    assertThat(review.canDecide()).isTrue();
    as(
        supervisor,
        () ->
            customers.handleDuplicateReview(
                review.id(), new CustomerCommands.DuplicateReviewDecision("APPROVE", "已核对")));
    as(
        IMPORTER,
        () ->
            customers.handleDuplicateReview(
                review.id(), new CustomerCommands.DuplicateReviewDecision("EXECUTE", null)));
    var batch = as(IMPORTER, () -> imports.commit(command, SCHOOL));
    assertThat(batch.createdRows()).isEqualTo(1);
    assertThat(batch.duplicateRows()).isZero();
    assertThat(batch.duplicateOverride()).isTrue();
    assertThat(batch.duplicateOverrideReason()).isEqualTo("老客户二次登记");
    assertThat(batch.rows().get(0).outcome()).isEqualTo("CREATED");
    assertThat(batch.rows().get(0).message()).contains("老客户二次登记");
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=?",
                SCHOOL,
                existing))
        .isEqualTo(2);
    assertThat(
            count(
                "select count(*) from admissions.customer_import_batch where id=? and duplicate_override and duplicate_override_reason=?",
                batch.id(),
                "老客户二次登记"))
        .isEqualTo(1);
  }

  @Test
  void overrideRequiresPermissionAndReason() throws Exception {
    var existing = uniquePhone();
    as(
        IMPORTER,
        () ->
            customers.create(
                new CustomerCommands.CustomerCreate(
                    UUID.randomUUID(), SCHOOL, "存量客户", existing, null, null, null, null)));
    assertThatThrownBy(
            () ->
                as(
                    IMPORTER_NO_OVERRIDE,
                    () ->
                        imports.commit(
                            overrideCommit(
                                UUID.randomUUID(), List.of(row("无权限", existing)), "想直接补录"),
                            SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                as(
                    IMPORTER,
                    () ->
                        imports.commit(
                            new CustomerImportCommands.Commit(
                                UUID.randomUUID(),
                                "缺原因.xlsx",
                                List.of(row("缺原因", existing)),
                                null,
                                true,
                                "  "),
                            SCHOOL)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("必须填写例外原因");
    assertThat(
            count(
                "select count(*) from admissions.customer where school_id=? and normalized_phone=?",
                SCHOOL,
                existing))
        .isEqualTo(1);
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
