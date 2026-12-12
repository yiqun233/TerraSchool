package org.teraschool.server;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.TeacherLeaveOperations;
import org.teraschool.teaching.api.TeacherLeaveOperations.*;
import org.teraschool.teaching.api.TeacherSelfUnavailableException;

/** 教师休假审批、年度额度与活动酬劳（F16-01/F16-02）的 HTTP 端点。 */
@RestController
@RequestMapping(value = "/api/teaching", produces = "application/json")
class TeacherLeaveHttp {
  private final TeacherLeaveOperations operations;

  TeacherLeaveHttp(TeacherLeaveOperations operations) {
    this.operations = operations;
  }

  /**
   * 教师本人自助入口不可用：按 403 返回，并带上区分「未关联教师」与「只能操作本人」的码与中文说明。
   *
   * <p>教务维护权限不足仍走全局的 ACCESS_DENIED，两类拒绝在前端提示不同。
   */
  @ExceptionHandler(TeacherSelfUnavailableException.class)
  ResponseEntity<Map<String, String>> selfUnavailable(TeacherSelfUnavailableException error) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body(Map.of("code", error.code(), "detail", error.getMessage()));
  }

  /** 休假申请列表：默认只查今天起 60 天，status 留空表示全部状态。 */
  @GetMapping("/teacher-leaves")
  List<TeacherLeaveView> leaves(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) UUID teacherId) {
    return operations.leaves(schoolId, from, to, status, teacherId);
  }

  /** 登记休假申请（PENDING）；同一天带起止时间算半天，跨天必须整日。 */
  @PostMapping(value = "/teacher-leaves", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  TeacherLeaveView submitLeave(@RequestBody CreateTeacherLeave command) {
    return operations.submitLeave(command);
  }

  /** 审批：通过时按天写入排课占用，驳回或撤回只改状态。 */
  @PostMapping(value = "/teacher-leaves/{id}/decide", consumes = "application/json")
  TeacherLeaveView decideLeave(@PathVariable UUID id, @RequestBody DecideTeacherLeave command) {
    return operations.decideLeave(id, command);
  }

  /** 某教师某年度的休假额度、已批天数、待批天数与结余；教师本人可省略 teacherId。 */
  @GetMapping("/teacher-leave-balance")
  LeaveBalanceView leaveBalance(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) UUID teacherId,
      @RequestParam(required = false) Integer year) {
    return operations.leaveBalance(schoolId, teacherId, year);
  }

  /** 已维护的年度额度列表。 */
  @GetMapping("/teacher-leave-entitlements")
  List<LeaveEntitlementView> entitlements(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) Integer year,
      @RequestParam(required = false) UUID teacherId) {
    return operations.entitlements(schoolId, year, teacherId);
  }

  /** 设置年度额度；同一教师+年度+类型只保留一条，重复设置按请求号幂等。 */
  @PostMapping(value = "/teacher-leave-entitlements", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  LeaveEntitlementView setEntitlement(@RequestBody SetLeaveEntitlement command) {
    return operations.setEntitlement(command);
  }

  /** 活动与非教务课时列表：默认只查今天起 60 天。 */
  @GetMapping("/teacher-activities")
  List<TeacherActivityView> activities(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) UUID teacherId) {
    return operations.activities(schoolId, from, to, teacherId);
  }

  /** 登记活动；登记成功即形成排课占用并按小时或固定额计算酬劳。 */
  @PostMapping(value = "/teacher-activities", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  TeacherActivityView recordActivity(@RequestBody CreateTeacherActivity command) {
    return operations.recordActivity(command);
  }

  /** 撤销活动：软撤销占用，报表不再统计。 */
  @DeleteMapping("/teacher-activities/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void cancelActivity(@PathVariable UUID id) {
    operations.cancelActivity(id);
  }

  /** 期间酬劳报表：只统计未撤销的活动和已批准的休假。 */
  @GetMapping("/teacher-payroll")
  PayrollReport payroll(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to) {
    return operations.payroll(schoolId, from, to);
  }
}
