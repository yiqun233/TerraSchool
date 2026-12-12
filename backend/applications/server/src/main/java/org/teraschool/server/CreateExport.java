package org.teraschool.server;

import java.util.List;
import java.util.UUID;

record CreateExport(
    String exportType,
    UUID schoolId,
    UUID requestId,
    String from,
    String to,
    String format,
    List<String> columns,
    String search,
    String status,
    List<UUID> studentIds,
    String reportParams) {
  CreateExport {
    columns = columns == null ? null : List.copyOf(columns);
    studentIds = studentIds == null ? List.of() : List.copyOf(studentIds);
    reportParams = reportParams == null ? "" : reportParams;
  }

  CreateExport(
      String exportType, UUID schoolId, UUID requestId, String from, String to, String format) {
    this(exportType, schoolId, requestId, from, to, format, null, "", "", List.of(), "");
  }

  CreateExport(
      String exportType,
      UUID schoolId,
      UUID requestId,
      String from,
      String to,
      String format,
      List<String> columns) {
    this(exportType, schoolId, requestId, from, to, format, columns, "", "", List.of(), "");
  }

  CreateExport(String exportType, UUID schoolId, UUID requestId, String from, String to) {
    this(exportType, schoolId, requestId, from, to, "CSV");
  }

  CreateExport(
      String exportType,
      UUID schoolId,
      UUID requestId,
      String from,
      String to,
      String format,
      List<String> columns,
      String search,
      String status,
      List<UUID> studentIds) {
    this(
        exportType, schoolId, requestId, from, to, format, columns, search, status, studentIds, "");
  }
}
