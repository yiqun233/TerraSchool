package org.teraschool.server;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.TeacherAttendanceOperations;
import org.teraschool.teaching.api.TeacherAttendanceOperations.*;
import org.teraschool.teaching.api.TeacherSelfUnavailableException;

/** 教师课次签到、员工考勤台账与考勤申诉（G02-01）的 HTTP 端点。 */
@RestController
@RequestMapping(value = "/api/teaching", produces = "application/json")
class TeacherAttendanceHttp {
  private final TeacherAttendanceOperations operations;

  TeacherAttendanceHttp(TeacherAttendanceOperations operations) {
    this.operations = operations;
  }

  /** 教师本人入口不可用，或签到非本人课次：按 403 返回并带上可区分的中文码。 */
  @ExceptionHandler(TeacherSelfUnavailableException.class)
  ResponseEntity<Map<String, String>> selfUnavailable(TeacherSelfUnavailableException error) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body(Map.of("code", error.code(), "detail", error.getMessage()));
  }

  /** 我的签到：只返回本人任课课次的签到情况；date 与 from/to 二选一，都不传默认今天。 */
  @GetMapping("/teacher-check-ins")
  List<MyCheckInRow> checkIns(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) String date) {
    if (date != null && !date.isBlank()) return operations.myCheckIns(schoolId, date, date);
    return operations.myCheckIns(schoolId, from, to);
  }

  /** 课次签到：教师本人或教务代签，同一教师同一课次只留首次签到。 */
  @PostMapping(value = "/lessons/{id}/check-in", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  TeacherCheckInView checkIn(@PathVariable UUID id, @RequestBody LessonCheckIn command) {
    return operations.checkIn(id, command);
  }

  /** 考勤台账：按日期区间与教师筛选，含准时/迟到/未签到汇总与待处理申诉数。 */
  @GetMapping("/teacher-attendance")
  TeacherAttendanceLedger attendance(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) UUID teacherId) {
    return operations.teacherAttendance(schoolId, from, to, teacherId);
  }

  /** 更正台账结果：必填原因，带版本号做乐观锁，重复请求按请求号幂等。 */
  @PostMapping(value = "/teacher-attendance/{id}/correct", consumes = "application/json")
  TeacherAttendanceRow correct(
      @PathVariable UUID id, @RequestBody CorrectTeacherAttendance command) {
    return operations.correct(id, command);
  }

  /** 申诉列表：教师本人只看自己的申诉，教务可看本校全部。 */
  @GetMapping("/teacher-attendance-appeals")
  List<AttendanceAppealView> appeals(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String status,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) UUID teacherId) {
    return operations.appeals(schoolId, status, from, to, teacherId);
  }

  /** 教师发起考勤申诉：同一课次只允许一条待处理申诉。 */
  @PostMapping(value = "/teacher-attendance-appeals", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  AttendanceAppealView appeal(@RequestBody CreateAttendanceAppeal command) {
    return operations.appeal(command);
  }

  /** 教务处理申诉：通过即改写台账结果并留痕，驳回只改申诉状态。 */
  @PostMapping(value = "/teacher-attendance-appeals/{id}/decide", consumes = "application/json")
  AttendanceAppealView decideAppeal(
      @PathVariable UUID id, @RequestBody DecideAttendanceAppeal command) {
    return operations.decideAppeal(id, command);
  }
}
