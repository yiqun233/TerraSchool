package org.teraschool.migration.api;

import java.util.List;
import java.util.UUID;

/** 旧 H_Employee_Accessory 与 H_File_Store_Info 的合成/脱敏清单暂存和预检结果。 */
public final class LegacyPersonnelAttachments {
  private LegacyPersonnelAttachments() {}

  public record Manifest(List<Attachment> attachments, List<FileStore> files) {
    public Manifest {
      attachments = List.copyOf(attachments == null ? List.of() : attachments);
      files = List.copyOf(files == null ? List.of() : files);
    }
  }

  /** 旧 H_Employee_Accessory：Code、Employee_Code、Type、Name、File_Code。 */
  public record Attachment(
      String code, String employeeCode, Integer type, String name, String fileCode) {}

  /** 旧 H_File_Store_Info 元数据，加由只读提取器计算的内容摘要和可读取状态。 */
  public record FileStore(
      String code,
      String extension,
      Long size,
      Boolean uploadFinished,
      Boolean contentAvailable,
      String sha256) {}

  public record RowResult(
      String legacyCode,
      String employeeCode,
      String fileCode,
      Integer legacyType,
      String status,
      UUID targetEmployeeId,
      UUID targetAttachmentId,
      List<String> issues) {
    public RowResult {
      issues = List.copyOf(issues == null ? List.of() : issues);
    }
  }

  public record Report(
      UUID schoolId,
      int attachmentsStaged,
      int filesStaged,
      int ready,
      int importing,
      int imported,
      int blocked,
      int unreferencedFiles,
      List<RowResult> rows) {
    public Report {
      rows = List.copyOf(rows == null ? List.of() : rows);
    }
  }
}
