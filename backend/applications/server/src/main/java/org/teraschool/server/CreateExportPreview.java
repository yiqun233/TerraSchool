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
    List<String> columns) {
  CreateExportPreview {
    studentIds = studentIds == null ? List.of() : List.copyOf(studentIds);
    columns = columns == null ? null : List.copyOf(columns);
  }
}
