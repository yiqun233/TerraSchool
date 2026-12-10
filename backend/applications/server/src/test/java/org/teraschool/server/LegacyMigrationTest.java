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
import org.teraschool.migration.api.*;

/** 旧库迁移：装载 → 干跑对账 → 确认导入（按旧主键幂等）。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LegacyMigrationTest {
  static final UUID TENANT = UUID.randomUUID(), SCHOOL = UUID.randomUUID(), OPS = UUID.randomUUID();

  @Autowired LegacyMigration migration;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "迁移机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','迁移学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        OPS,
        TENANT,
        "migration-ops-" + OPS,
        encoder.encode(UUID.randomUUID().toString()));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'MIGRATION_MANAGE','ALLOW')",
        TENANT,
        OPS,
        SCHOOL);
    for (var action : List.of("STUDENT_READ", "PERIOD_READ"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
  }

  /** 每个用例从空的暂存区与台账开始，避免相互累计。 */
  @BeforeEach
  void reset() throws Exception {
    update("delete from migration.import_log where tenant_id=?", TENANT);
    update("delete from migration.legacy_personnel_attachment where tenant_id=?", TENANT);
    update("delete from migration.legacy_personnel_file where tenant_id=?", TENANT);
    update("delete from migration.legacy_receipt where tenant_id=?", TENANT);
    update("delete from migration.legacy_student where tenant_id=?", TENANT);
    // 先删关联关系再删学员，避免外键约束。
    update(
        "delete from archive.student_contact sc using archive.student s"
            + " where sc.student_id=s.id and s.school_id=? and s.student_no like 'L%'",
        SCHOOL);
    update(
        "delete from archive.contact c where c.tenant_id=? and not exists"
            + " (select 1 from archive.student_contact sc where sc.contact_id=c.id)",
        TENANT);
    update("delete from archive.student where school_id=? and student_no like 'L%'", SCHOOL);
  }

  @Test
  void personnelAttachmentManifestResolvesEmployeeAndReportsFileBlockers() throws Exception {
    var employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,code) values (?,?,?,'迁移员工','E-100')",
        employee,
        TENANT,
        SCHOOL);
    var manifest =
        new LegacyPersonnelAttachments.Manifest(
            List.of(
                new LegacyPersonnelAttachments.Attachment("A-1", "e-100", 1, "劳动合同", "F-1"),
                new LegacyPersonnelAttachments.Attachment("A-2", "MISSING", 99, "历史附件", "F-2")),
            List.of(
                new LegacyPersonnelAttachments.FileStore(
                    "F-1",
                    "pdf",
                    5L,
                    true,
                    true,
                    "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"),
                new LegacyPersonnelAttachments.FileStore(
                    "F-2",
                    "bin",
                    6L,
                    true,
                    true,
                    "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824")));

    var first = asActor(OPS, () -> migration.stagePersonnelAttachments(SCHOOL, manifest));
    var again = asActor(OPS, () -> migration.preflightPersonnelAttachments(SCHOOL));

    assertThat(first.attachmentsStaged()).isEqualTo(2);
    assertThat(first.filesStaged()).isEqualTo(2);
    assertThat(first.ready()).isEqualTo(1);
    assertThat(first.blocked()).isEqualTo(1);
    assertThat(first.rows())
        .anySatisfy(
            row -> {
              assertThat(row.legacyCode()).isEqualTo("A-1");
              assertThat(row.status()).isEqualTo("READY");
              assertThat(row.targetEmployeeId()).isEqualTo(employee);
            });
    assertThat(first.rows())
        .anySatisfy(
            row -> {
              assertThat(row.legacyCode()).isEqualTo("A-2");
              assertThat(row.status()).isEqualTo("BLOCKED");
              assertThat(row.issues())
                  .contains("EMPLOYEE_NOT_FOUND", "UNKNOWN_LEGACY_TYPE_RETAINED");
            });
    assertThat(again).isEqualTo(first);
  }

  @Test
  void personnelAttachmentManifestRejectsDuplicateCodesAndMissingReadStatus() {
    var duplicateCodes =
        new LegacyPersonnelAttachments.Manifest(
            List.of(),
            List.of(
                new LegacyPersonnelAttachments.FileStore("F-1", "pdf", 1L, true, true, null),
                new LegacyPersonnelAttachments.FileStore(" f-1 ", "pdf", 1L, true, true, null)));
    assertThatThrownBy(
            () -> asActor(OPS, () -> migration.stagePersonnelAttachments(SCHOOL, duplicateCodes)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("清单内旧文件编码重复");

    var unknownStatus =
        new LegacyPersonnelAttachments.Manifest(
            List.of(),
            List.of(new LegacyPersonnelAttachments.FileStore("F-1", "pdf", 1L, null, true, null)));
    assertThatThrownBy(
            () -> asActor(OPS, () -> migration.stagePersonnelAttachments(SCHOOL, unknownStatus)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("旧文件上传状态和内容可读状态必填");
  }

  @Test
  void personnelAttachmentImportRejectsContentThatDoesNotMatchTheExtractedManifest()
      throws Exception {
    var employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,code) values (?,?,?,'摘要员工','E-HASH')",
        employee,
        TENANT,
        SCHOOL);
    byte[] expected = "verified bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    String sha256 =
        java.util.HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(expected));
    asActor(
        OPS,
        () ->
            migration.stagePersonnelAttachments(
                SCHOOL,
                new LegacyPersonnelAttachments.Manifest(
                    List.of(
                        new LegacyPersonnelAttachments.Attachment(
                            "A-HASH", "E-HASH", 1, "合同", "F-HASH")),
                    List.of(
                        new LegacyPersonnelAttachments.FileStore(
                            "F-HASH", "pdf", (long) expected.length, true, true, sha256)))));

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        migration.importPersonnelAttachment(
                            SCHOOL,
                            "A-HASH",
                            "modified bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8))))
        .isInstanceOf(MigrationConflict.class)
        .hasMessage("LEGACY_PERSONNEL_ATTACHMENT_CONTENT_MISMATCH");
    assertThat(asActor(OPS, () -> migration.preflightPersonnelAttachments(SCHOOL)).ready())
        .isEqualTo(1);
  }

  <T> T asActor(UUID account, Supplier<T> work) {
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

  List<StageStudent> students() {
    return List.of(
        new StageStudent(
            "L-S-1",
            "L0001",
            "旧学员甲",
            "FEMALE",
            "2014-05-06",
            "110101201405061234",
            "13900001111",
            "甲妈妈",
            "13900002222"),
        new StageStudent(
            "L-S-2", "L0002", "旧学员乙", "MALE", "2013-08-09", null, "13900003333", null, null));
  }

  List<StageReceipt> receipts() {
    return List.of(
        new StageReceipt("L-R-1", "L0001", "1000.00", "CASH", "2026-01-10"),
        new StageReceipt("L-R-2", "L0001", "500.00", "CASH", "2026-02-10"),
        // 学员号在暂存里不存在：干跑要报出来，确认时跳过。
        new StageReceipt("L-R-3", "L9999", "300.00", "CASH", "2026-03-10"));
  }

  @Test
  void preflightIsReadOnlyAndNeverAuthorizesCommit() {
    var input =
        new LegacyPreflight.PreflightRequest(
            "legacy-a",
            "snapshot-1",
            "mapping-1",
            List.of(
                new StageStudent(
                    "1", "L-P1", "合成学员", "FEMALE", "2014-05-06", null, null, null, null)),
            List.of(new StageReceipt("R1", "L-P1", "100.00", "CASH", "2026-01-10")));
    var before = studentCount();
    var first = asActor(OPS, () -> migration.previewLegacyLoad(SCHOOL, input));
    var again = asActor(OPS, () -> migration.previewLegacyLoad(SCHOOL, input));
    assertThat(first.issues()).isEmpty();
    assertThat(first.canCommit()).isFalse();
    assertThat(first.unchecked())
        .contains(
            "SOURCE_AUTHENTICITY",
            "CROSS_BATCH_DEDUPLICATION",
            "TARGET_OTHER_SCHOOLS_NUMBER_CONFLICT",
            "TARGET_SNAPSHOT_CONSISTENCY");
    assertThat(first.inputDigest()).hasSize(64).isEqualTo(again.inputDigest());
    assertThat(studentCount()).isEqualTo(before);
    assertThat(asActor(OPS, () -> migration.dryRun(SCHOOL)).studentsStaged()).isZero();
    var changed =
        new LegacyPreflight.PreflightRequest(
            "legacy-a", "snapshot-2", "mapping-1", input.students(), input.receipts());
    assertThat(asActor(OPS, () -> migration.previewLegacyLoad(SCHOOL, changed)).inputDigest())
        .isNotEqualTo(first.inputDigest());
    assertThatThrownBy(() -> asActor(OPS, () -> migration.commit(SCHOOL)))
        .isInstanceOf(MigrationConflict.class)
        .hasMessage("LEGACY_COMMIT_DISABLED");
  }

  @Test
  void preflightReportsDuplicatesMissingLinksCollisionsAndLockedPeriods() throws Exception {
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,'已有学员','FEMALE',?)",
        UUID.randomUUID(),
        TENANT,
        "L-P2",
        SCHOOL);
    update(
        "insert into finance.period(tenant_id,school_id,period,status) values (?,?,'2026-06','LOCKED')",
        TENANT,
        SCHOOL);
    var person = new StageStudent("same", "L-P2", "合成", "FEMALE", null, "1234", null, null, null);
    var receipt = new StageReceipt("receipt", "MISSING", "1E9999999", "CASH", "2026-06-12");
    var input =
        new LegacyPreflight.PreflightRequest(
            "legacy-a",
            "snapshot-3",
            "mapping-1",
            List.of(person, person),
            List.of(receipt, receipt));
    var result = asActor(OPS, () -> migration.previewLegacyLoad(SCHOOL, input));
    assertThat(result.issues())
        .extracting(LegacyPreflight.Issue::code)
        .contains(
            "DUPLICATE_SOURCE_KEY",
            "DUPLICATE_STUDENT_NUMBER",
            "TARGET_SAME_SCHOOL_STUDENT_NUMBER_EXISTS",
            "CERTIFICATE_TYPE_UNCONFIRMED",
            "SOURCE_STUDENT_NOT_IN_INPUT",
            "AMOUNT_INVALID",
            "PERIOD_LOCKED");
    assertThat(result.canCommit()).isFalse();
    assertThat(asActor(OPS, () -> migration.dryRun(SCHOOL)).studentsStaged()).isZero();
  }

  @Test
  void preflightChecksManyDistinctMonthsInChunks() throws Exception {
    update(
        "insert into finance.period(tenant_id,school_id,period,status) values (?,?,'2082-01','LOCKED')",
        TENANT,
        SCHOOL);
    var rows = new ArrayList<StageReceipt>();
    for (int i = 0; i < 605; i++) {
      var day = java.time.YearMonth.of(2040, 1).plusMonths(i).atDay(1).toString();
      rows.add(new StageReceipt("R" + i, "L-P3", "1.00", "CASH", day));
    }
    var input =
        new LegacyPreflight.PreflightRequest(
            "legacy-a",
            "snapshot-many",
            "mapping-1",
            List.of(new StageStudent("s", "L-P3", "合成学员", "FEMALE", null, null, null, null, null)),
            rows);
    var result = asActor(OPS, () -> migration.previewLegacyLoad(SCHOOL, input));
    assertThat(result.receiptCount()).isEqualTo(605);
    assertThat(result.issues())
        .filteredOn(issue -> "PERIOD_LOCKED".equals(issue.code()))
        .singleElement()
        .satisfies(issue -> assertThat(issue.rowNumber()).isEqualTo(505));
  }

  @Test
  void preflightDoesNotRevealOtherSchoolsStudentNumbers() throws Exception {
    var otherSchool = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','另一学校')",
        otherSchool,
        TENANT,
        otherSchool);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,'另一学校学员','FEMALE',?)",
        UUID.randomUUID(),
        TENANT,
        "L-PRIVATE",
        otherSchool);
    var input =
        new LegacyPreflight.PreflightRequest(
            "legacy",
            "snapshot-private",
            "mapping",
            List.of(
                new StageStudent("1", "L-PRIVATE", "合成学员", "FEMALE", null, null, null, null, null)),
            List.of());
    var report = asActor(OPS, () -> migration.previewLegacyLoad(SCHOOL, input));
    assertThat(report.issues())
        .extracting(LegacyPreflight.Issue::code)
        .doesNotContain("TARGET_SAME_SCHOOL_STUDENT_NUMBER_EXISTS");
    assertThat(report.unchecked()).contains("TARGET_OTHER_SCHOOLS_NUMBER_CONFLICT");
    assertThat(report.canCommit()).isFalse();
  }

  @Test
  void preflightRejectsDatesOutsideFourDigitGregorianYears() {
    var input =
        new LegacyPreflight.PreflightRequest(
            "legacy",
            "snapshot-dates",
            "mapping",
            List.of(
                new StageStudent(
                    "1", "L-DATE", "学员", "FEMALE", "0000-01-01", null, null, null, null)),
            List.of(new StageReceipt("1", "L-DATE", "1.00", "CASH", "+10000-01-01")));
    var report = asActor(OPS, () -> migration.previewLegacyLoad(SCHOOL, input));
    assertThat(report.issues())
        .extracting(LegacyPreflight.Issue::code)
        .contains("BIRTHDAY_INVALID", "DATE_INVALID");
  }

  @Test
  void preflightRequiresTargetReadPermissions() throws Exception {
    var limited = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        limited,
        TENANT,
        "preflight-limited",
        "x");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'MIGRATION_MANAGE','ALLOW')",
        TENANT,
        limited,
        SCHOOL);
    var input =
        new LegacyPreflight.PreflightRequest("source", "snapshot", "v1", students(), List.of());
    assertThatThrownBy(() -> asActor(limited, () -> migration.previewLegacyLoad(SCHOOL, input)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'STUDENT_READ','ALLOW')",
        TENANT,
        limited,
        SCHOOL);
    var withReceipts =
        new LegacyPreflight.PreflightRequest("source", "snapshot", "v1", students(), receipts());
    assertThatThrownBy(
            () -> asActor(limited, () -> migration.previewLegacyLoad(SCHOOL, withReceipts)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void dryRunReportsCountsAndIssues() {
    asActor(OPS, () -> migration.stage(SCHOOL, students(), receipts()));
    var report = asActor(OPS, () -> migration.dryRun(SCHOOL));
    assertThat(report.mode()).isEqualTo("DRY_RUN");
    assertThat(report.studentsStaged()).isEqualTo(2);
    assertThat(report.studentsImported()).isZero();
    assertThat(report.stagedReceiptTotal()).isEqualTo("1800.00");
    assertThat(report.issues())
        .anySatisfy(
            issue -> {
              assertThat(issue.kind()).isEqualTo("RECEIPT");
              assertThat(issue.detail()).contains("L9999");
            });
  }

  @Test
  void commitIsBlockedWithoutWritingBusinessData() {
    asActor(OPS, () -> migration.stage(SCHOOL, students(), receipts()));
    var before = studentCount();
    assertThatThrownBy(() -> asActor(OPS, () -> migration.commit(SCHOOL)))
        .isInstanceOf(MigrationConflict.class)
        .hasMessage("LEGACY_COMMIT_DISABLED");
    assertThat(studentCount()).isEqualTo(before);
    var report = asActor(OPS, () -> migration.dryRun(SCHOOL));
    assertThat(report.studentsImported()).isZero();
    assertThat(report.importedReceiptTotal()).isEqualTo("0.00");
  }

  @Test
  void duplicateStudentNumberIsReported() {
    asActor(
        OPS,
        () ->
            migration.stage(
                SCHOOL,
                List.of(
                    new StageStudent(
                        "L-D-1", "L0001", "重复甲", "FEMALE", null, null, null, null, null),
                    new StageStudent(
                        "L-D-2", "L0001", "重复乙", "MALE", null, null, null, null, null)),
                List.of()));
    var report = asActor(OPS, () -> migration.dryRun(SCHOOL));
    assertThat(report.issues())
        .anySatisfy(issue -> assertThat(issue.detail()).contains("同一学员号出现多次"));
  }

  @Test
  void stagingCannotOverwriteAnotherSchoolWithSameLegacyId() throws Exception {
    var otherSchool = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','另一学校')",
        otherSchool,
        TENANT,
        otherSchool);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'MIGRATION_MANAGE','ALLOW')",
        TENANT,
        OPS,
        otherSchool);
    asActor(OPS, () -> migration.stage(SCHOOL, students(), receipts()));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        migration.stage(
                            otherSchool,
                            List.of(
                                new StageStudent(
                                    "L-S-1", "X01", "篡改", "MALE", null, null, null, null, null)),
                            List.of())))
        .isInstanceOf(MigrationConflict.class)
        .hasMessage("LEGACY_SOURCE_SCHOOL_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        migration.stage(
                            otherSchool,
                            List.of(),
                            List.of(
                                new StageReceipt(
                                    "L-R-1", "X01", "9999.00", "CASH", "2026-01-10")))))
        .isInstanceOf(MigrationConflict.class)
        .hasMessage("LEGACY_SOURCE_SCHOOL_CONFLICT");
    assertThat(asActor(OPS, () -> migration.dryRun(SCHOOL)).stagedReceiptTotal())
        .isEqualTo("1800.00");
  }

  @Test
  void stagingRequiresMigrationPermission() {
    var other = UUID.randomUUID();
    try {
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          other,
          TENANT,
          "migration-nobody",
          "x");
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    assertThatThrownBy(
            () ->
                asActor(
                    other,
                    () ->
                        migration.stage(
                            SCHOOL,
                            List.of(
                                new StageStudent(
                                    "X", "X1", "X", "MALE", null, null, null, null, null)),
                            List.of())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  private int studentCount() {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement("select count(*) from archive.student where school_id=?")) {
      statement.setObject(1, SCHOOL);
      var rows = statement.executeQuery();
      rows.next();
      return rows.getInt(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  @Test
  void deactivatedSchoolCanStillBePreflightedAndStagedForHistoryButCannotCommit() throws Exception {
    update("update organization.unit set active=false where id=?", SCHOOL);
    try {
      var input =
          new LegacyPreflight.PreflightRequest(
              "legacy-closed",
              "snapshot-closed",
              "mapping-closed",
              List.of(
                  new StageStudent(
                      "L-CLOSED-1",
                      "L9001",
                      "停用校历史学员",
                      "FEMALE",
                      "2014-05-06",
                      null,
                      null,
                      null,
                      null)),
              List.of());
      var preview = asActor(OPS, () -> migration.previewLegacyLoad(SCHOOL, input));
      assertThat(preview.issues()).isEmpty();
      var report =
          asActor(
              OPS,
              () ->
                  migration.stage(
                      SCHOOL,
                      List.of(
                          new StageStudent(
                              "L-CLOSED-1",
                              "L9001",
                              "停用校历史学员",
                              "FEMALE",
                              "2014-05-06",
                              null,
                              null,
                              null,
                              null)),
                      List.of()));
      assertThat(report.mode()).isEqualTo("DRY_RUN");
      assertThatThrownBy(() -> asActor(OPS, () -> migration.commit(SCHOOL)))
          .isInstanceOf(MigrationConflict.class)
          .hasMessage("LEGACY_COMMIT_DISABLED");
      // 停用状态用管理连接核对；普通业务 DSL 受租户 RLS 约束，不能在这里直接读到无租户上下文的行。
      try (var connection = EngineeringTest.admin();
          var statement =
              connection.prepareStatement("select active from organization.unit where id=?")) {
        statement.setObject(1, SCHOOL);
        try (var rows = statement.executeQuery()) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getBoolean(1)).isFalse();
        }
      }
    } finally {
      update("update organization.unit set active=true where id=?", SCHOOL);
    }
  }
}
