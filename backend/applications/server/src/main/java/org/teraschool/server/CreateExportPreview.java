package org.teraschool.server;

import java.util.List;
import java.util.UUID;

record CreateExportPreview(
    String exportType,
    UUID schoolId,
    String from,
    String to,
    String search,
    String status,
    List<UUID> studentIds,
    List<String> columns,
    String reportParams) {
  CreateExportPreview {
    studentIds = studentIds == null ? List.of() : List.copyOf(studentIds);
    columns = columns == null ? null : List.copyOf(columns);
    reportParams = reportParams == null ? "" : reportParams;
  }

  CreateExportPreview(
      String exportType,
      UUID schoolId,
      String from,
      String to,
      String search,
      String status,
      List<UUID> studentIds,
      List<String> columns) {
    this(exportType, schoolId, from, to, search, status, studentIds, columns, "");
  }
}
