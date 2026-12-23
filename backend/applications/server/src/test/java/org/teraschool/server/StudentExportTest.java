package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.*;
import java.util.function.Supplier;
import org.jooq.DSLContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.archive.api.*;
import org.teraschool.platform.api.TenantTransactions;

/** 学员导出：字段按授权脱敏，导出写审计，跨学校范围受限。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StudentExportTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      STUDENT = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      PHONE_ONLY = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired StudentQueries students;
  @Autowired StudentExportTaskService exportTasks;
  @Autowired TenantTransactions tx;
  @Autowired DSLContext sql;
  @Autowired org.teraschool.identity.api.ListViewPreferences preferences;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "导出机构");
    for (var entry : Map.of(SCHOOL, "导出学校", OTHER_SCHOOL, "别的学校").entrySet())
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          entry.getKey(),
          TENANT,
          entry.getKey(),
          entry.getValue());
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,birthday,cert_type,cert_code,"
            + " phone,email,school_id) values (?,?,?,?,?,?,?,?,?,?,?)",
        STUDENT,
        TENANT,
        "E0001",
        "导出学员",
        "FEMALE",
        java.time.LocalDate.of(2015, 3, 4),
        "ID_CARD",
        "110101201503041234",
        "13800001111",
        "kid@example.com",
        SCHOOL);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry : Map.of(READER, "export-reader", PHONE_ONLY, "export-phone").entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var account : List.of(READER, PHONE_ONLY))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'STUDENT_READ','ALLOW')",
          TENANT,
          account,
          SCHOOL);
    for (var account : List.of(READER, PHONE_ONLY))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'STUDENT_EXPORT','ALLOW')",
          TENANT,
          account,
          SCHOOL);
    for (var account : List.of(READER, PHONE_ONLY))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'EXPORT_DOWNLOAD','ALLOW')",
          TENANT,
          account,
          SCHOOL);
    for (String action :
        List.of(
            "ENROLLMENT_READ",
            "FUNDS_READ",
            "TEACHING_READ",
            "ENROLLMENT_EXPORT",
            "RECEIPTS_EXPORT",
            "LESSONS_EXPORT"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          READER,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'STUDENT_CLEAR_EXPORT','ALLOW')",
        TENANT,
        PHONE_ONLY,
        SCHOOL);
    update(
        "insert into identity.field_grant(tenant_id,account_id,school_id,field_key,effect)"
            + " values (?,?,?,'STUDENT_PHONE','ALLOW')",
        TENANT,
        PHONE_ONLY,
        SCHOOL);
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

  @Test
  void exportMasksFieldsWithoutGrant() {
    var csv = asActor(READER, () -> students.exportCsv(SCHOOL));
    var lines = csv.split("\\R");
    assertThat(lines[0]).startsWith("学员号,姓名,性别");
    assertThat(csv).contains("138****1111").contains("****1234");
    assertThat(csv).doesNotContain("13800001111").doesNotContain("110101201503041234");
  }

  @Test
  void exportRevealsGrantedFieldOnly() {
    var csv = asActor(PHONE_ONLY, () -> students.exportCsv(SCHOOL));
    assertThat(csv).contains("13800001111");
    assertThat(csv).doesNotContain("110101201503041234");
  }

  @Test
  void persistentExportTaskReusesSameRequestAndDownloadRechecksSensitiveFields() throws Exception {
    var request = new CreateStudentExport(SCHOOL, UUID.randomUUID());
    var created = asActor(READER, () -> exportTasks.create(request));
    var repeated = asActor(READER, () -> exportTasks.create(request));
    assertThat(repeated.id()).isEqualTo(created.id());
    assertThat(repeated.schoolId()).isEqualTo(SCHOOL);

    var artifact = asActor(PHONE_ONLY, () -> students.exportCsvArtifact(SCHOOL));
    assertThat(artifact.exposedFields()).contains("STUDENT_PHONE").doesNotContain("STUDENT_CERT");
    asActor(
        PHONE_ONLY,
        () -> {
          var rows = students.countExportRows(SCHOOL, "", "", List.of());
          students.authorizeCsvDownload(SCHOOL, "", "", List.of(), rows, artifact.exposedFields());
          return null;
        });
    update(
        "delete from identity.field_grant where tenant_id=? and account_id=? and school_id=? and field_key='STUDENT_PHONE'",
        TENANT,
        PHONE_ONLY,
        SCHOOL);
    assertThatThrownBy(
            () ->
                asActor(
                    PHONE_ONLY,
                    () -> {
                      var rows = students.countExportRows(SCHOOL, "", "", List.of());
                      students.authorizeCsvDownload(
                          SCHOOL, "", "", List.of(), rows, artifact.exposedFields());
                      return null;
                    }))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    update(
        "insert into identity.field_grant(tenant_id,account_id,school_id,field_key,effect)"
            + " values (?,?,?,'STUDENT_PHONE','ALLOW')",
        TENANT,
        PHONE_ONLY,
        SCHOOL);
  }

  @Test
  void persistentStudentExportRunsAndCanBeDownloadedByItsOwner() throws Exception {
    var created =
        asActor(
            PHONE_ONLY,
            () ->
                exportTasks.create(
                    new CreateExport(
                        "STUDENT",
                        SCHOOL,
                        UUID.randomUUID(),
                        null,
                        null,
                        "CSV",
                        List.of("studentNo", "name", "phone"),
                        "导出学员",
                        "",
                        List.of())));
    var deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
    StudentExportTask status;
    do {
      exportTasks.dispatchPending();
      status = asActor(PHONE_ONLY, () -> exportTasks.get(created.id()));
      if ("COMPLETED".equals(status.status())) break;
      Thread.sleep(50);
    } while (System.nanoTime() < deadline);
    assertThat(status.status()).isEqualTo("COMPLETED");
    assertThat(status.rowCount()).isEqualTo(1);
    assertThat(status.columnCount()).isEqualTo(3);
    update(
        "delete from identity.account_permission where account_id=? and action='EXPORT_DOWNLOAD'",
        PHONE_ONLY);
    try {
      assertThatThrownBy(() -> asActor(PHONE_ONLY, () -> exportTasks.download(created.id())))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'EXPORT_DOWNLOAD','ALLOW')",
          TENANT,
          PHONE_ONLY,
          SCHOOL);
    }
    assertThat(status.snapshotAt()).isNotNull();
    var content =
        asActor(
            PHONE_ONLY,
            () ->
                new String(
                    exportTasks.download(created.id()), java.nio.charset.StandardCharsets.UTF_8));
    assertThat(content).contains("导出学员").contains("13800001111");
    assertThat(content).doesNotContain("110101201503041234");
    update(
        "delete from identity.account_permission where account_id=? and action='STUDENT_CLEAR_EXPORT'",
        PHONE_ONLY);
    try {
      assertThat(asActor(PHONE_ONLY, () -> students.exportCsv(SCHOOL)))
          .doesNotContain("13800001111");
      assertThatThrownBy(() -> asActor(PHONE_ONLY, () -> exportTasks.download(created.id())))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'STUDENT_CLEAR_EXPORT','ALLOW')",
          TENANT,
          PHONE_ONLY,
          SCHOOL);
    }
    var replacement = UUID.randomUUID();
    try {
      update("update archive.student set name='已移出' where id=?", STUDENT);
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values(?,?,'E0002','导出学员乙','FEMALE',?)",
          replacement,
          TENANT,
          SCHOOL);
      assertThatThrownBy(() -> asActor(PHONE_ONLY, () -> exportTasks.download(created.id())))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      update("delete from archive.student where id=?", replacement);
      update("update archive.student set name='导出学员' where id=?", STUDENT);
    }
  }

  @Test
  void exportPreviewUsesFilteredAndSelectedStudentScopeAndRejectsHiddenColumns() {
    var filtered =
        asActor(
            READER,
            () ->
                exportTasks.preview(
                    new CreateExportPreview(
                        "STUDENT",
                        SCHOOL,
                        null,
                        null,
                        "导出学员",
                        "",
                        List.of(),
                        List.of("studentNo", "name"))));
    assertThat(filtered.rowCount()).isEqualTo(1);
    assertThat(filtered.columnCount()).isEqualTo(2);
    assertThat(filtered.overLimit()).isFalse();

    var selected =
        asActor(
            READER,
            () ->
                exportTasks.preview(
                    new CreateExportPreview(
                        "STUDENT", SCHOOL, null, null, "", "", List.of(STUDENT), List.of("name"))));
    assertThat(selected.rowCount()).isEqualTo(1);
    assertThat(selected.columnCount()).isEqualTo(1);

    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        exportTasks.preview(
                            new CreateExportPreview(
                                "STUDENT",
                                SCHOOL,
                                null,
                                null,
                                "",
                                "",
                                List.of(),
                                List.of("studentNo", "phone")))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void studentExportPersistsItsSelectedColumnsAndActualSnapshot() throws Exception {
    var requestId = UUID.randomUUID();
    var created =
        asActor(
            READER,
            () ->
                exportTasks.create(
                    new CreateExport(
                        "STUDENT",
                        SCHOOL,
                        requestId,
                        null,
                        null,
                        "CSV",
                        List.of("name", "studentNo"),
                        "导出学员",
                        "",
                        List.of())));
    var deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
    StudentExportTask status;
    do {
      exportTasks.dispatchPending();
      status = asActor(READER, () -> exportTasks.get(created.id()));
      if ("COMPLETED".equals(status.status())) break;
      Thread.sleep(50);
    } while (System.nanoTime() < deadline);

    assertThat(status.status()).isEqualTo("COMPLETED");
    assertThat(status.rowCount()).isEqualTo(1);
    assertThat(status.columnCount()).isEqualTo(2);
    assertThat(status.snapshotAt()).isNotNull();
    var csv =
        asActor(
            READER,
            () ->
                new String(
                    exportTasks.download(created.id()), java.nio.charset.StandardCharsets.UTF_8));
    assertThat(csv).startsWith("姓名,学员号\n").contains("导出学员,E0001");
    assertThat(csv).doesNotContain("电话");
  }

  @Test
  void exportViewPersonalTemplateCanBeRestoredWithoutDeletingItsSavedColumns() {
    var initial = asActor(READER, () -> preferences.get("export.STUDENT"));
    var savedColumns =
        List.of(
            new org.teraschool.identity.api.ListViewPreferences.Column("studentNo", true, 0, 180),
            new org.teraschool.identity.api.ListViewPreferences.Column("name", false, 1, 220));
    var saved =
        asActor(
            READER,
            () ->
                preferences.savePersonal(
                    "export.STUDENT",
                    new org.teraschool.identity.api.ListViewPreferences.SavePersonal(
                        initial.personalVersion(),
                        null,
                        new org.teraschool.identity.api.ListViewPreferences.Preference(
                            savedColumns,
                            new org.teraschool.identity.api.ListViewPreferences.Sort(
                                "studentNo", "ASC"),
                            Map.of()))));
    var restored =
        asActor(
            READER,
            () ->
                preferences.resetPersonal(
                    "export.STUDENT",
                    new org.teraschool.identity.api.ListViewPreferences.ResetPersonal(
                        saved.personalVersion(), null)));

    assertThat(restored.personalOverride()).isFalse();
    assertThat(restored.personal()).isEqualTo(saved.personal());
    assertThat(restored.effective().columns())
        .filteredOn(column -> column.key().equals("studentNo"))
        .singleElement()
        .satisfies(column -> assertThat(column.visible()).isTrue());
  }

  /** 清理任务尚未运行时也须拒绝到期原件；事务内推进有效期避免后台调度竞争掩盖缺陷。 */
  @Test
  void downloadRejectsExpiredCompletedArtifactsBeforeCleanup() throws Exception {
    var content = "private export".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    for (var type : List.of("STUDENT", "ENROLLMENT", "RECEIPTS", "LESSONS")) {
      for (var format : List.of("CSV", "XLSX", "PDF")) {
        var id = UUID.randomUUID();
        update(
            "insert into infra.export_task(id,tenant_id,owner_account_id,school_id,principal_name,"
                + "request_id,request_hash,status,expires_at,content,row_count,export_type,export_format)"
                + " values (?,?,?,?,?,?,?,'COMPLETED',clock_timestamp()+interval '1 hour',?,1,?,?)",
            id,
            TENANT,
            READER,
            SCHOOL,
            EngineeringTest.principal(READER),
            UUID.randomUUID(),
            "a".repeat(64),
            content,
            type,
            format);
        if (type.equals("STUDENT")) {
          assertThatThrownBy(() -> asActor(READER, () -> exportTasks.download(id)))
              .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
              .hasMessageContaining("原始学员范围");
          update(
              "update infra.export_task set snapshot_student_ids=? where id=?",
              STUDENT.toString(),
              id);
        }
        assertThat(asActor(READER, () -> exportTasks.download(id))).isEqualTo(content);
        assertThatThrownBy(
                () ->
                    asActor(
                        READER,
                        () ->
                            tx.execute(
                                TENANT,
                                () -> {
                                  sql.execute(
                                      "update infra.export_task set expires_at=clock_timestamp() where id=?",
                                      id);
                                  assertThat(exportTasks.get(id).status()).isEqualTo("COMPLETED");
                                  return exportTasks.download(id);
                                })))
            .as("%s/%s 到期后不可下载", type, format)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("过期");
      }
    }
  }

  @Test
  void exportOutsideSchoolScopeIsRejected() {
    assertThatThrownBy(() -> asActor(READER, () -> students.exportCsv(OTHER_SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void readPermissionAloneCannotStartAnExport() throws Exception {
    update(
        "delete from identity.account_permission where tenant_id=? and account_id=? and school_id=? and action='STUDENT_EXPORT'",
        TENANT,
        READER,
        SCHOOL);
    try {
      assertThatThrownBy(
              () ->
                  asActor(
                      READER,
                      () -> exportTasks.create(new CreateStudentExport(SCHOOL, UUID.randomUUID()))))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
      assertThat(asActor(READER, () -> students.capabilities()).canExport()).isFalse();
    } finally {
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'STUDENT_EXPORT','ALLOW')",
          TENANT,
          READER,
          SCHOOL);
    }
  }

  @Test
  void pendingExportCanBeCancelledByItsOwner() {
    var created =
        asActor(
            READER, () -> exportTasks.create(new CreateStudentExport(SCHOOL, UUID.randomUUID())));
    var cancelled = asActor(READER, () -> exportTasks.cancel(created.id()));
    assertThat(cancelled.status()).isEqualTo("CANCELLED");
  }

  @Test
  void taskStatusAndCancellationRecheckCurrentExportPermission() throws Exception {
    var created =
        asActor(
            READER, () -> exportTasks.create(new CreateStudentExport(SCHOOL, UUID.randomUUID())));
    update(
        "delete from identity.account_permission where tenant_id=? and account_id=? and school_id=? and action='STUDENT_EXPORT'",
        TENANT,
        READER,
        SCHOOL);
    try {
      assertThatThrownBy(() -> asActor(READER, () -> exportTasks.get(created.id())))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
      assertThatThrownBy(() -> asActor(READER, () -> exportTasks.cancel(created.id())))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'STUDENT_EXPORT','ALLOW')",
          TENANT,
          READER,
          SCHOOL);
    }
  }

  @Test
  void workerRejectsASelectedSensitiveColumnWhosePermissionWasRevoked() throws Exception {
    var created =
        asActor(
            PHONE_ONLY,
            () ->
                exportTasks.create(
                    new CreateExport(
                        "STUDENT",
                        SCHOOL,
                        UUID.randomUUID(),
                        null,
                        null,
                        "CSV",
                        List.of("phone"),
                        "",
                        "",
                        List.of())));
    update(
        "delete from identity.field_grant where tenant_id=? and account_id=? and school_id=? and field_key='STUDENT_PHONE'",
        TENANT,
        PHONE_ONLY,
        SCHOOL);
    try {
      var deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
      StudentExportTask status;
      do {
        exportTasks.dispatchPending();
        status = asActor(PHONE_ONLY, () -> exportTasks.get(created.id()));
        if ("FAILED".equals(status.status())) break;
        Thread.sleep(50);
      } while (System.nanoTime() < deadline);
      assertThat(status.status()).isEqualTo("FAILED");
      assertThat(status.errorCode()).isEqualTo("EXPORT_ACCESS_REVOKED");
      assertThat(status.snapshotAt()).isNull();
    } finally {
      update(
          "insert into identity.field_grant(tenant_id,account_id,school_id,field_key,effect)"
              + " values (?,?,?,'STUDENT_PHONE','ALLOW')",
          TENANT,
          PHONE_ONLY,
          SCHOOL);
    }
  }

  @Test
  void persistentEnrollmentReceiptAndLessonExportsUseTheirOwnReadScope() throws Exception {
    var cases =
        Map.of(
            "ENROLLMENT", "报名号,学员号,学员姓名,产品,课程",
            "RECEIPTS", "学员号,学员姓名,金额,方式,收款日期,状态",
            "LESSONS", "班级,日期,开始,结束,教师,教室,课时,状态");
    for (var entry : cases.entrySet()) {
      var command = new CreateExport(entry.getKey(), SCHOOL, UUID.randomUUID(), "", "");
      var created = asActor(READER, () -> exportTasks.create(command));
      assertThat(created.exportType()).isEqualTo(entry.getKey());
      assertThat(asActor(READER, () -> exportTasks.list(entry.getKey(), SCHOOL)))
          .extracting(StudentExportTask::id)
          .contains(created.id());
      var deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
      StudentExportTask status;
      do {
        exportTasks.dispatchPending();
        status = asActor(READER, () -> exportTasks.get(created.id()));
        if ("COMPLETED".equals(status.status())) break;
        Thread.sleep(50);
      } while (System.nanoTime() < deadline);
      assertThat(status.status()).isEqualTo("COMPLETED");
      var csv =
          asActor(
              READER,
              () ->
                  new String(
                      exportTasks.download(created.id()), java.nio.charset.StandardCharsets.UTF_8));
      assertThat(csv).startsWith(entry.getValue());
    }
  }

  @Test
  void xlsxExportStoresTextWorkbookAndFormatParticipatesInIdempotency() throws Exception {
    var requestId = UUID.randomUUID();
    var created =
        asActor(
            READER,
            () ->
                exportTasks.create(
                    new CreateExport("ENROLLMENT", SCHOOL, requestId, null, null, "XLSX")));
    assertThat(created.format()).isEqualTo("XLSX");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        exportTasks.create(
                            new CreateExport("ENROLLMENT", SCHOOL, requestId, null, null, "CSV"))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("不同导出参数");

    var deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
    StudentExportTask status;
    do {
      exportTasks.dispatchPending();
      status = asActor(READER, () -> exportTasks.get(created.id()));
      if ("COMPLETED".equals(status.status())) break;
      Thread.sleep(50);
    } while (System.nanoTime() < deadline);
    assertThat(status.status()).isEqualTo("COMPLETED");
    byte[] content = asActor(READER, () -> exportTasks.download(created.id()));
    assertThat(content).startsWith((byte) 'P', (byte) 'K');
    try (var workbook =
        new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(content))) {
      assertThat(workbook.getNumberOfSheets()).isEqualTo(1);
      assertThat(workbook.getSheetAt(0).getRow(0).getCell(0).getCellType())
          .isEqualTo(org.apache.poi.ss.usermodel.CellType.STRING);
      assertThat(workbook.getSheetAt(0).getRow(0).getCell(0).getStringCellValue()).isEqualTo("报名号");
    }
  }

  @Test
  void xlsxConverterPreservesQuotedRecordsAndNeverCreatesFormulaCells() throws Exception {
    String csv = "标题,文本\r\n\"=SUM(1,2)\",\"第一行\n第二行\"\r\n";
    byte[] content = ExportWorkbook.fromCsv(csv);
    assertThat(ExportWorkbook.dataRowCount(csv)).isEqualTo(1);
    try (var workbook =
        new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(content))) {
      var row = workbook.getSheetAt(0).getRow(1);
      assertThat(row.getCell(0).getCellType())
          .isEqualTo(org.apache.poi.ss.usermodel.CellType.STRING);
      assertThat(row.getCell(0).getStringCellValue()).isEqualTo("=SUM(1,2)");
      assertThat(row.getCell(1).getStringCellValue()).isEqualTo("第一行\n第二行");
    }
  }

  @Test
  void xlsxExportUsesNumberAndDateTypesWhileKeepingIdentifiersAsText() throws Exception {
    String csv =
        "报名号,学员号,学员姓名,产品,课程,价格,课时,净应收,状态,报名时间\n"
            + "R-0001,000042,测试学员,产品甲,课程甲,19.95,1.50,19.95,ACTIVE,2026-12-09T08:00:00Z\n";
    byte[] content = ExportWorkbook.fromCsv(csv, "ENROLLMENT");
    try (var workbook =
        new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(content))) {
      var row = workbook.getSheetAt(0).getRow(1);
      assertThat(row.getCell(0).getCellType())
          .isEqualTo(org.apache.poi.ss.usermodel.CellType.STRING);
      assertThat(row.getCell(1).getStringCellValue()).isEqualTo("000042");
      assertThat(row.getCell(5).getCellType())
          .isEqualTo(org.apache.poi.ss.usermodel.CellType.NUMERIC);
      assertThat(row.getCell(5).getNumericCellValue()).isEqualTo(19.95d);
      assertThat(row.getCell(9).getCellType())
          .isEqualTo(org.apache.poi.ss.usermodel.CellType.NUMERIC);
      assertThat(row.getCell(9).getCellStyle().getDataFormatString()).isEqualTo("yyyy-mm-dd hh:mm");
    }
  }

  @Test
  void pdfHtmlEscapesCellContentAndRepeatsTableHeaders() {
    String html = ExportPdf.html("标题,备注\n课程,<script>alert('x')</script>\n");
    assertThat(html).contains("<thead>").contains("<th>标题</th>");
    assertThat(html).contains("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;");
    assertThat(html).doesNotContain("<script>");
  }

  @Test
  void pdfRendererProducesDocumentWhenChromiumExecutableIsConfigured() {
    String executablePath = System.getProperty("teraschool.export.pdf.chromium-path");
    if (executablePath == null || executablePath.isBlank()) {
      assertThat(Boolean.getBoolean("teraschool.test.require-pdf-renderer"))
          .as("强制 PDF 渲染时必须配置 Chromium 可执行文件")
          .isFalse();
      return;
    }
    byte[] pdf = ExportPdf.fromCsv("字段,内容\n课程,中文 PDF 渲染冒烟测试\n", executablePath);
    assertThat(pdf).startsWith("%PDF-".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
  }

  @Test
  void exportRequestIdentityIncludesDateFiltersAndRejectsInvalidRanges() {
    var requestId = UUID.randomUUID();
    asActor(
        READER,
        () ->
            exportTasks.create(
                new CreateExport("RECEIPTS", SCHOOL, requestId, "2026-11-01", "2026-11-03")));
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        exportTasks.create(
                            new CreateExport(
                                "RECEIPTS", SCHOOL, requestId, "2026-11-02", "2026-11-03"))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("不同导出参数");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        exportTasks.create(
                            new CreateExport(
                                "LESSONS", SCHOOL, UUID.randomUUID(), "2026-11-03", "2026-11-02"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结束日期");
  }

  @Test
  void persistentEnrollmentDownloadRechecksCurrentReadScope() throws Exception {
    var created =
        asActor(
            READER,
            () ->
                exportTasks.create(
                    new CreateExport("ENROLLMENT", SCHOOL, UUID.randomUUID(), null, null)));
    var deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
    StudentExportTask status;
    do {
      exportTasks.dispatchPending();
      status = asActor(READER, () -> exportTasks.get(created.id()));
      if ("COMPLETED".equals(status.status())) break;
      Thread.sleep(50);
    } while (System.nanoTime() < deadline);
    assertThat(status.status()).isEqualTo("COMPLETED");
    update(
        "delete from identity.account_permission where tenant_id=? and account_id=? and school_id=? and action='ENROLLMENT_READ'",
        TENANT,
        READER,
        SCHOOL);
    try {
      assertThatThrownBy(() -> asActor(READER, () -> exportTasks.download(created.id())))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'ENROLLMENT_READ','ALLOW')",
          TENANT,
          READER,
          SCHOOL);
    }
  }
}
