package org.teraschool.server;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.archive.api.*;

/** 学员档案的 HTTP 适配：只做协议转换，授权、校验、版本与审计在应用服务内。 */
@RestController
@RequestMapping(produces = "application/json")
class StudentHttp {
  private final StudentQueries queries;
  private final StudentCommands commands;
  private final StudentExportTaskService exports;
  private final StudentProfileFormPolicy formPolicy;

  StudentHttp(
      StudentQueries queries,
      StudentCommands commands,
      StudentExportTaskService exports,
      StudentProfileFormPolicy formPolicy) {
    this.queries = queries;
    this.commands = commands;
    this.exports = exports;
    this.formPolicy = formPolicy;
  }

  @PostMapping(value = "/api/archive/students/{id}/field", consumes = "application/json")
  StudentQueries.FieldValue studentField(
      @PathVariable UUID id, @RequestBody StudentQueries.FieldRequest request) {
    return queries.studentField(id, request);
  }

  @GetMapping("/api/archive/capabilities")
  StudentCapabilities capabilities() {
    return queries.capabilities();
  }

  @GetMapping("/api/archive/student-profile-form")
  StudentProfileFormPolicy.View studentProfileForm(@RequestParam UUID schoolId) {
    return formPolicy.effective(schoolId);
  }

  @GetMapping("/api/archive/student-profile-form/tenant-defaults")
  StudentProfileFormPolicy.View studentProfileFormTenantDefaults() {
    return formPolicy.tenantDefaults();
  }

  @PutMapping(
      value = "/api/archive/student-profile-form/schools/{schoolId}",
      consumes = "application/json")
  StudentProfileFormPolicy.View saveStudentProfileForm(
      @PathVariable UUID schoolId, @RequestBody StudentProfileFormPolicy.Update update) {
    return formPolicy.saveSchool(schoolId, update);
  }

  @PutMapping(
      value = "/api/archive/student-profile-form/tenant-defaults",
      consumes = "application/json")
  StudentProfileFormPolicy.View saveStudentProfileFormTenantDefaults(
      @RequestBody StudentProfileFormPolicy.Update update) {
    return formPolicy.saveTenantDefaults(update);
  }

  @PostMapping(
      value = "/api/archive/student-profile-form/schools/{schoolId}/inherit",
      consumes = "application/json")
  StudentProfileFormPolicy.View inheritStudentProfileForm(
      @PathVariable UUID schoolId, @RequestBody RuleVersionInput input) {
    return formPolicy.inheritTenantDefaults(schoolId, input.expectedVersion());
  }

  record RuleVersionInput(Long expectedVersion) {}

  @GetMapping("/api/archive/students/assignees")
  java.util.List<org.teraschool.organization.api.OrganizationQueries.EmployeeAssignmentOption>
      assignees(@RequestParam UUID schoolId) {
    return queries.assignmentOptions(schoolId);
  }

  @GetMapping("/api/archive/students")
  StudentPage list(
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size,
      @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(required = false) java.util.UUID schoolId,
      @RequestParam(defaultValue = "") String reviewStatus,
      @RequestParam(defaultValue = "studentNo") String sort,
      @RequestParam(defaultValue = "ASC") String direction) {
    return queries.list(page, size, search, status, schoolId, reviewStatus, sort, direction);
  }

  @GetMapping("/api/archive/students/counts")
  org.teraschool.archive.api.StudentCounts counts(
      @RequestParam(defaultValue = "") String search,
      @RequestParam(required = false) java.util.UUID schoolId) {
    return queries.counts(search, schoolId);
  }

  @GetMapping("/api/archive/students/{id}")
  StudentProfile detail(@PathVariable UUID id) {
    return queries.detail(id);
  }

  @GetMapping("/api/archive/students/{id}/merges")
  java.util.List<StudentMergeHistory> mergeHistory(@PathVariable UUID id) {
    return queries.mergeHistory(id);
  }

  /** 学校级合并记录：原档-主档关系、操作人、时间与撤销留痕，可筛选。 */
  @GetMapping("/api/archive/merge-records")
  StudentMergePage mergeRecords(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return queries.mergeRecords(schoolId, from, to, status, page, size);
  }

  @GetMapping(value = "/api/archive/merge-records/export", produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> exportMergeRecords(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "") String status) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"student-merge-records.csv\"")
        .body(queries.mergeRecordsCsv(schoolId, from, to, status));
  }

  @PostMapping(value = "/api/archive/students", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  StudentCreation create(@RequestBody CreateStudent command) {
    return commands.create(command);
  }

  /** 使用 POST 而非 PATCH，避免“部分字段缺失/null/清空”语义在首片被误用；整套提交带版本。 */
  @PostMapping(value = "/api/archive/students/{id}/update", consumes = "application/json")
  StudentProfile update(@PathVariable UUID id, @RequestBody UpdateStudent command) {
    return commands.update(id, command);
  }

  /** 只改启停状态；不需要提交敏感字段，避免把脱敏值写回。 */
  @PostMapping(value = "/api/archive/students/{id}/status", consumes = "application/json")
  StudentProfile changeStatus(@PathVariable UUID id, @RequestBody ChangeStudentStatus command) {
    return commands.changeStatus(id, command);
  }

  /** 学员档案审核：通过、驳回或退回待审；驳回必须给出原因，退回待审须无报名事实。 */
  @PostMapping(value = "/api/archive/students/{id}/review", consumes = "application/json")
  StudentProfile reviewStudent(@PathVariable UUID id, @RequestBody StudentReview command) {
    return commands.reviewStudent(id, command);
  }

  @PostMapping(value = "/api/archive/students/{id}/owner", consumes = "application/json")
  StudentProfile assignOwner(@PathVariable UUID id, @RequestBody AssignStudent command) {
    return commands.assignOwner(id, command);
  }

  @PostMapping(value = "/api/archive/students/{id}/merge", consumes = "application/json")
  StudentMergeResult merge(@PathVariable UUID id, @RequestBody MergeStudent command) {
    return commands.merge(id, command);
  }

  @PostMapping(value = "/api/archive/students/{id}/merge/reverse", consumes = "application/json")
  StudentMergeResult reverseMerge(@PathVariable UUID id, @RequestBody ReverseStudentMerge command) {
    return commands.reverseMerge(id, command);
  }

  /** 导出学员 CSV：字段按字段级授权脱敏，导出写审计。 */
  @GetMapping(value = "/api/archive/students/export", produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> export(@RequestParam UUID schoolId) {
    var csv = queries.exportCsv(schoolId);
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"students-" + schoolId + ".csv\"")
        .body(csv);
  }

  @PostMapping(value = "/api/archive/student-exports", consumes = "application/json")
  org.springframework.http.ResponseEntity<StudentExportTask> createExport(
      @RequestBody CreateStudentExport command) {
    return org.springframework.http.ResponseEntity.accepted().body(exports.create(command));
  }

  @GetMapping("/api/archive/student-exports/{id}")
  StudentExportTask exportStatus(@PathVariable UUID id) {
    return exports.get(id);
  }

  @PostMapping("/api/archive/student-exports/{id}/cancel")
  StudentExportTask cancelExport(@PathVariable UUID id) {
    return exports.cancel(id);
  }

  @PostMapping("/api/archive/student-exports/{id}/retry")
  StudentExportTask retryExport(@PathVariable UUID id) {
    return exports.retry(id);
  }

  @GetMapping(
      value = "/api/archive/student-exports/{id}/download",
      produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<byte[]> downloadExport(@PathVariable UUID id) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"students-" + id + ".csv\"")
        .body(exports.download(id));
  }
}
