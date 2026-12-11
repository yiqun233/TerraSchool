package org.teraschool.admissions.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 客户批量导入的批次与逐行结论查询。 */
public interface CustomerImportQueries {
  record ImportRowView(
      int rowNo,
      String name,
      String phone,
      String outcome,
      String errorCode,
      String message,
      UUID customerId) {}

  record ImportBatchView(
      UUID id,
      UUID schoolId,
      String fileName,
      int totalRows,
      int createdRows,
      int duplicateRows,
      int invalidRows,
      boolean duplicateOverride,
      String duplicateOverrideReason,
      String createdByName,
      Instant createdAt,
      List<ImportRowView> rows) {}

  ImportBatchView batch(UUID batchId, UUID schoolId);
}
