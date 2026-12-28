package org.teraschool.archive.api;

import java.util.UUID;

public interface StudentQueries {
  /** 学员目录按审核状态过滤并按指定字段排序；审核状态为空表示不筛选。 */
  StudentPage list(
      int page,
      int size,
      String search,
      String status,
      java.util.UUID schoolId,
      String reviewStatus,
      String sort,
      String direction);

  /** 兼容旧调用：不按审核状态筛选，学员号升序。 */
  default StudentPage list(
      int page, int size, String search, String status, java.util.UUID schoolId) {
    return list(page, size, search, status, schoolId, null, "studentNo", "ASC");
  }

  /** 兼容旧调用：不按审核状态筛选。 */
  default StudentPage list(
      int page,
      int size,
      String search,
      String status,
      java.util.UUID schoolId,
      String sort,
      String direction) {
    return list(page, size, search, status, schoolId, null, sort, direction);
  }

  /** 兼容既有调用：不按状态、学校过滤。 */
  default StudentPage list(int page, int size, String search) {
    return list(page, size, search, "", null);
  }

  StudentCounts counts(String search, java.util.UUID schoolId);

  default StudentCounts counts(String search) {
    return counts(search, null);
  }

  StudentProfile detail(UUID id);

  record FieldRequest(String fieldKey, UUID contactId, UUID bindingId, String operation) {}

  record FieldValue(String value) {}

  FieldValue studentField(UUID id, FieldRequest request);

  StudentCapabilities capabilities();

  java.util.List<org.teraschool.organization.api.OrganizationQueries.EmployeeAssignmentOption>
      assignmentOptions(UUID schoolId);

  /**
   * 导出学员 CSV：字段按字段级授权脱敏，导出本身写审计。
   *
   * <p>返回的是完整 CSV 文本（含表头），调用方直接作为附件返回，不在服务端落文件。
   */
  String exportCsv(UUID schoolId);

  StudentCsvExport exportCsvArtifact(UUID schoolId);

  StudentCsvExport exportCsvArtifact(
      UUID schoolId, String search, String status, java.util.List<UUID> studentIds);

  /** 按本次任务选择的列再次检查字段权限后读取导出快照。 */
  StudentCsvExport exportCsvArtifact(
      UUID schoolId,
      String search,
      String status,
      java.util.List<UUID> studentIds,
      java.util.List<String> selectedColumns);

  long countExportRows(
      UUID schoolId, String search, String status, java.util.List<UUID> studentIds);

  java.util.List<StudentExportField> exportableFields(UUID schoolId);

  void authorizeCsvDownload(
      UUID schoolId,
      String search,
      String status,
      java.util.List<UUID> studentIds,
      long expectedRows,
      java.util.Set<String> exposedFields);

  java.util.List<StudentMergeHistory> mergeHistory(UUID primaryStudentId);

  /** 学校级合并记录：按合并时间倒序，含撤销留痕，供查询与导出。 */
  StudentMergePage mergeRecords(
      UUID schoolId, String from, String to, String status, int page, int size);

  String mergeRecordsCsv(UUID schoolId, String from, String to, String status);
}
