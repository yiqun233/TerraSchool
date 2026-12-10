package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.teraschool.migration.api.*;

/** 旧库迁移 HTTP 适配；旧主体确认导入暂时停用，授权与对账由应用服务执行。 */
@RestController
@RequestMapping(value = "/api/migration", produces = "application/json")
class MigrationHttp {
  record StageRequest(List<StageStudent> students, List<StageReceipt> receipts) {}

  record OpeningImportHttpRow(String studentNo, String status, String detail) {}

  record OpeningImportHttpResponse(
      String batchId,
      String mode,
      int ok,
      int skipped,
      int failed,
      String totalAmount,
      String totalHours,
      List<OpeningImportHttpRow> rows) {}

  record PersonnelAttachmentStageRequest(
      List<LegacyPersonnelAttachments.Attachment> attachments,
      List<LegacyPersonnelAttachments.FileStore> files) {}

  private final LegacyMigration migration;

  MigrationHttp(LegacyMigration migration) {
    this.migration = migration;
  }

  /** 暂存旧 SQL Server 员工附件关系与文件元数据，不读取旧库或写入业务附件。 */
  @PostMapping(value = "/personnel-attachments/staging", consumes = "application/json")
  LegacyPersonnelAttachments.Report stagePersonnelAttachments(
      @RequestParam UUID schoolId, @RequestBody PersonnelAttachmentStageRequest request) {
    if (request == null) throw new IllegalArgumentException("需要人事附件迁移清单");
    return migration.stagePersonnelAttachments(
        schoolId, new LegacyPersonnelAttachments.Manifest(request.attachments(), request.files()));
  }

  /** 只读复查旧文件元数据、员工编码映射与当前系统的附件导入边界。 */
  @GetMapping("/personnel-attachments/preflight")
  LegacyPersonnelAttachments.Report preflightPersonnelAttachments(@RequestParam UUID schoolId) {
    return migration.preflightPersonnelAttachments(schoolId);
  }

  /** 单文件导入：服务端先复核清单中的长度和 SHA-256，再以稳定旧附件编码幂等写入私有存储。 */
  @PostMapping(
      value = "/personnel-attachments/{legacyCode}/content",
      consumes = "multipart/form-data")
  @ResponseStatus(HttpStatus.OK)
  LegacyPersonnelAttachments.Report importPersonnelAttachment(
      @RequestParam UUID schoolId,
      @PathVariable String legacyCode,
      @RequestPart("file") MultipartFile file)
      throws java.io.IOException {
    if (file == null || file.getSize() > 5 * 1024 * 1024)
      throw new IllegalArgumentException("旧附件正文须不超过 5 MB");
    return migration.importPersonnelAttachment(schoolId, legacyCode, file.getBytes());
  }

  @PostMapping(value = "/staging", consumes = "application/json")
  MigrationReport stage(@RequestParam UUID schoolId, @RequestBody StageRequest request) {
    return migration.stage(schoolId, request.students(), request.receipts());
  }

  /** 期初导入：逐行导入历史余额与已消耗课时，逐行返回结果。 */
  @PostMapping(value = "/openings", consumes = "application/json")
  OpeningImportHttpResponse importOpenings(
      @RequestParam UUID schoolId, @RequestBody OpeningImport request) {
    var report = migration.importOpenings(schoolId, request);
    return new OpeningImportHttpResponse(
        report.batchId(),
        report.mode(),
        report.ok(),
        report.skipped(),
        report.failed(),
        report.totalAmount(),
        report.totalHours(),
        report.rows().stream()
            .map(row -> new OpeningImportHttpRow(row.studentNo(), row.status(), row.detail()))
            .toList());
  }

  /** 期初对账：按批次对比应有值与系统当前实际值。 */
  @GetMapping("/openings/reconciliation")
  OpeningReconciliation reconcileOpenings(
      @RequestParam UUID schoolId, @RequestParam String batchId) {
    return migration.reconcileOpenings(schoolId, batchId);
  }

  @GetMapping("/dry-run")
  MigrationReport dryRun(@RequestParam UUID schoolId) {
    return migration.dryRun(schoolId);
  }

  @PostMapping(value = "/preflight", consumes = "application/json")
  LegacyPreflight.PreflightReport preflight(
      @RequestParam UUID schoolId, @RequestBody LegacyPreflight.PreflightRequest request) {
    return migration.previewLegacyLoad(schoolId, request);
  }

  /** 兼容保留旧入口；服务端返回停用冲突，不写业务数据。 */
  @PostMapping("/commit")
  MigrationReport commit(@RequestParam UUID schoolId) {
    return migration.commit(schoolId);
  }
}
