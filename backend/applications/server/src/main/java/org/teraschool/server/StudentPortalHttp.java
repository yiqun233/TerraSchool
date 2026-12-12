package org.teraschool.server;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.archive.api.StudentFollowups;
import org.teraschool.archive.api.StudentPortalAccounts;

/**
 * 学员档案后台的账号/家长与学习跟进端点（I01-02、I02-01）。
 *
 * <p>只做协议转换：权限、幂等与审计都在档案域服务内完成。
 */
@RestController
@RequestMapping(produces = "application/json")
public class StudentPortalHttp {
  private final StudentPortalAccounts accounts;
  private final StudentFollowups followups;

  public StudentPortalHttp(StudentPortalAccounts accounts, StudentFollowups followups) {
    this.accounts = accounts;
    this.followups = followups;
  }

  @GetMapping("/api/archive/students/{id}/portal")
  public StudentPortalAccounts.StudentPortalView portal(@PathVariable UUID id) {
    return accounts.portal(id);
  }

  @PostMapping(value = "/api/archive/students/{id}/account", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  public StudentPortalAccounts.StudentAccountView openAccount(
      @PathVariable UUID id, @RequestBody StudentPortalAccounts.OpenStudentAccount command) {
    return accounts.openAccount(id, command);
  }

  @PostMapping(value = "/api/archive/students/{id}/account/reset", consumes = "application/json")
  public StudentPortalAccounts.StudentAccountView resetPassword(
      @PathVariable UUID id,
      @RequestBody StudentPortalAccounts.ResetStudentAccountPassword command) {
    return accounts.resetPassword(id, command);
  }

  @DeleteMapping("/api/archive/students/{id}/account")
  public StudentPortalAccounts.StudentAccountView unbindAccount(@PathVariable UUID id) {
    return accounts.unbindAccount(id);
  }

  @PostMapping(value = "/api/archive/guardians", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  public StudentPortalAccounts.GuardianLinkView createGuardian(
      @RequestBody StudentPortalAccounts.CreateGuardian command) {
    return accounts.createGuardian(command);
  }

  @PostMapping(value = "/api/archive/guardians/{id}/bind", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  public StudentPortalAccounts.GuardianLinkView bindGuardian(
      @PathVariable UUID id, @RequestBody StudentPortalAccounts.BindGuardian command) {
    return accounts.bindGuardian(id, command);
  }

  @PostMapping("/api/archive/bindings/{id}/unbind")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void unbindGuardian(
      @PathVariable UUID id,
      @RequestBody(required = false) StudentPortalAccounts.UnbindGuardian command) {
    accounts.unbindGuardian(id, command);
  }

  @GetMapping("/api/archive/students/{id}/followups")
  public List<StudentFollowups.StudentFollowupView> followups(
      @PathVariable UUID id, @RequestParam(defaultValue = "50") int limit) {
    return followups.list(id, limit);
  }

  @PostMapping(value = "/api/archive/students/{id}/followups", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  public StudentFollowups.StudentFollowupView createFollowup(
      @PathVariable UUID id, @RequestBody StudentFollowups.CreateStudentFollowup command) {
    return followups.create(id, command);
  }

  @GetMapping("/api/archive/students/followups/due")
  public List<StudentFollowups.DueFollowupView> dueFollowups(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String until,
      @RequestParam(defaultValue = "50") int limit) {
    return followups.due(
        schoolId, until == null || until.isBlank() ? null : date(until, "到期日"), limit);
  }

  private static LocalDate date(String value, String label) {
    try {
      return LocalDate.parse(value.strip());
    } catch (RuntimeException error) {
      throw new IllegalArgumentException(label + "格式须为 yyyy-MM-dd");
    }
  }
}
