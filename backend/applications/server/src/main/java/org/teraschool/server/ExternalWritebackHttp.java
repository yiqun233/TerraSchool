package org.teraschool.server;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.teaching.api.ExternalWritebackQueries;

/**
 * 课次外部回写日志的 HTTP 适配。
 *
 * <p>DEC-038 明确当前不对接外部排课系统，因此日志里只会出现“未发起外部请求”的 NOT_CONFIGURED 事实； 查询权限用
 * AUDIT_READ（这是审计页），按学校范围过滤，避免跨校查看课次标识。
 */
@RestController
@RequestMapping(produces = "application/json")
class ExternalWritebackHttp {
  private final ExternalWritebackQueries writebacks;

  ExternalWritebackHttp(ExternalWritebackQueries writebacks) {
    this.writebacks = writebacks;
  }

  @GetMapping("/api/teaching/external-writebacks")
  ExternalWritebackQueries.ExternalWritebackPage list(
      @RequestParam(required = false) UUID lessonId,
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return writebacks.list(filter(lessonId, classId, schoolId, status, from, to, page, size));
  }

  @GetMapping(
      value = "/api/teaching/external-writebacks/export",
      produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam(required = false) UUID lessonId,
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"external-writebacks.csv\"")
        .body(writebacks.exportCsv(filter(lessonId, classId, schoolId, status, from, to, 0, 0)));
  }

  private static ExternalWritebackQueries.ExternalWritebackFilter filter(
      UUID lessonId,
      UUID classId,
      UUID schoolId,
      String status,
      String from,
      String to,
      int page,
      int size) {
    return new ExternalWritebackQueries.ExternalWritebackFilter(
        lessonId, classId, schoolId, status, date(from, "起始日期"), date(to, "结束日期"), page, size);
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) return null;
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException(label + "格式应为 yyyy-MM-dd");
    }
  }
}
