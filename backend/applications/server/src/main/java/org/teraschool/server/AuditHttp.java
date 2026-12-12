package org.teraschool.server;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.identity.api.LoginEventQueries;

/**
 * 登录日志的 HTTP 适配：员工登录与学员登录共用同一张表，学员端认证尚未开发，只保留查询入口。
 *
 * <p>权限动作 AUDIT_READ 在服务层校验，学校范围只用于越权判断：登录事件是账号级事实，不归属某个学校， 因此 schoolId 不参与行过滤，仅用来挡住没有该校审计权限的调用方。
 */
@RestController
@RequestMapping(produces = "application/json")
class AuditHttp {
  private final LoginEventQueries logins;

  AuditHttp(LoginEventQueries logins) {
    this.logins = logins;
  }

  /** 审计页面筛选用的学校列表；与登录事件行无关，只用于授权范围内取名。 */
  @GetMapping("/api/audit/capabilities")
  LoginEventQueries.LoginEventCapabilities capabilities() {
    return logins.capabilities();
  }

  @GetMapping("/api/audit/login-events")
  LoginEventQueries.LoginEventPage loginEvents(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String subjectType,
      @RequestParam(required = false) String login,
      @RequestParam(required = false) Boolean succeeded,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return logins.list(
        new LoginEventQueries.LoginEventFilter(
            schoolId,
            subjectType,
            login,
            succeeded,
            date(from, "起始日期"),
            date(to, "结束日期"),
            page,
            size));
  }

  @GetMapping(value = "/api/audit/login-events/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportLoginEvents(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String subjectType,
      @RequestParam(required = false) String login,
      @RequestParam(required = false) Boolean succeeded,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(
        "login-events.csv",
        logins.exportCsv(
            new LoginEventQueries.LoginEventFilter(
                schoolId,
                subjectType,
                login,
                succeeded,
                date(from, "起始日期"),
                date(to, "结束日期"),
                0,
                0)));
  }

  /** 学员登录日志：当前系统没有学员端登录入口（N02-01 未开发），因此查询结果恒为空。 */
  @GetMapping("/api/audit/student-login-events")
  LoginEventQueries.LoginEventPage studentLoginEvents(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String login,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return logins.list(
        new LoginEventQueries.LoginEventFilter(
            schoolId, "STUDENT", login, null, date(from, "起始日期"), date(to, "结束日期"), page, size));
  }

  @GetMapping(
      value = "/api/audit/student-login-events/export",
      produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportStudentLoginEvents(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String login,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(
        "student-login-events.csv",
        logins.exportCsv(
            new LoginEventQueries.LoginEventFilter(
                schoolId, "STUDENT", login, null, date(from, "起始日期"), date(to, "结束日期"), 0, 0)));
  }

  private static ResponseEntity<String> csv(String filename, String body) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
        .body(body);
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
