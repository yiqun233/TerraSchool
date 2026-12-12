package org.teraschool.server.audit;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计中心 HTTP 入口：统一事件检索与六类专题视图，全部只读。
 *
 * <p>权限、学校范围与时间跨度由 {@link AuditCenterQueries} 实现侧校验；导出接口返回带 BOM 的 CSV，并在 服务侧写入 AUDIT_EXPORTED
 * 留痕，敏感字段按调用者权限脱敏。
 */
@RestController
@RequestMapping(value = "/api/audit", produces = "application/json")
class AuditCenterHttp {
  private static final MediaType CSV = MediaType.parseMediaType("text/csv; charset=UTF-8");

  private final AuditCenterQueries queries;

  AuditCenterHttp(AuditCenterQueries queries) {
    this.queries = queries;
  }

  @GetMapping("/schools")
  ResponseEntity<java.util.List<AuditCenterQueries.SchoolOption>> schools() {
    return noStore(queries.visibleSchools());
  }

  @GetMapping("/events")
  ResponseEntity<AuditCenterQueries.Page<AuditCenterQueries.Event>> events(
      @RequestParam(required = false) String domain,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) String subjectId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(
        queries.events(domain, action, subjectId, actorId, schoolId, from, to, page, size));
  }

  @GetMapping(value = "/events/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportEvents(
      @RequestParam(required = false) String domain,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) String subjectId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(queries.exportEvents(domain, action, subjectId, actorId, schoolId, from, to));
  }

  @GetMapping("/customer-changes")
  ResponseEntity<AuditCenterQueries.Page<AuditCenterQueries.CustomerChange>> customerChanges(
      @RequestParam(required = false) UUID customerId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.customerChanges(customerId, actorId, schoolId, from, to, page, size));
  }

  @GetMapping(value = "/customer-changes/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportCustomerChanges(
      @RequestParam(required = false) UUID customerId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(queries.exportCustomerChanges(customerId, actorId, schoolId, from, to));
  }

  @GetMapping("/contact-access")
  ResponseEntity<AuditCenterQueries.Page<AuditCenterQueries.ContactAccess>> contactAccess(
      @RequestParam(required = false) UUID customerId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.contactAccess(customerId, actorId, schoolId, from, to, page, size));
  }

  @GetMapping(value = "/contact-access/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportContactAccess(
      @RequestParam(required = false) UUID customerId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(queries.exportContactAccess(customerId, actorId, schoolId, from, to));
  }

  @GetMapping("/student-changes")
  ResponseEntity<AuditCenterQueries.Page<AuditCenterQueries.StudentChange>> studentChanges(
      @RequestParam(required = false) UUID studentId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.studentChanges(studentId, actorId, schoolId, from, to, page, size));
  }

  @GetMapping(value = "/student-changes/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportStudentChanges(
      @RequestParam(required = false) UUID studentId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(queries.exportStudentChanges(studentId, actorId, schoolId, from, to));
  }

  @GetMapping("/student-memberships")
  ResponseEntity<java.util.List<AuditCenterQueries.StudentMembership>> studentMemberships(
      @RequestParam(required = false) UUID studentId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return noStore(queries.studentMemberships(studentId, schoolId, from, to));
  }

  @GetMapping(value = "/student-memberships/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportStudentMemberships(
      @RequestParam(required = false) UUID studentId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(queries.exportStudentMemberships(studentId, schoolId, from, to));
  }

  @GetMapping("/lesson-operations")
  ResponseEntity<AuditCenterQueries.Page<AuditCenterQueries.LessonOperation>> lessonOperations(
      @RequestParam(required = false) UUID lessonId,
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(
        queries.lessonOperations(lessonId, classId, action, schoolId, from, to, page, size));
  }

  @GetMapping(value = "/lesson-operations/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportLessonOperations(
      @RequestParam(required = false) UUID lessonId,
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(queries.exportLessonOperations(lessonId, classId, action, schoolId, from, to));
  }

  @GetMapping("/export-tasks")
  ResponseEntity<AuditCenterQueries.Page<AuditCenterQueries.ExportTask>> exportTasks(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.exportTasks(schoolId, actorId, status, from, to, page, size));
  }

  @GetMapping(value = "/export-tasks/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportTasksCsv(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) UUID actorId,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(queries.exportTasksCsv(schoolId, actorId, status, from, to));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  private static ResponseEntity<String> csv(AuditCenterQueries.Export export) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .contentType(CSV)
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(export.fileName(), StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(export.csv());
  }
}
