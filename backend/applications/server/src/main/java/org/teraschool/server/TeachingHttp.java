package org.teraschool.server;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncTask;
import org.teraschool.teaching.api.*;

/** 教务的 HTTP 适配：班级、课次、考勤与消费固化都在应用服务内完成授权与校验。 */
@RestController
@RequestMapping(produces = "application/json")
class TeachingHttp {
  private final org.teraschool.teaching.api.SchedulingOperations scheduling;
  private final TeachingQueries queries;
  private final TeachingCommands commands;
  private final NotificationSettings notificationSettings;
  private final org.teraschool.teaching.api.RoomAdjustmentOperations adjustments;
  private final org.teraschool.teaching.api.SchedulingSettingsOperations schedulingSettings;
  private final AsyncTaskExecutor swapSearchExecutor;

  TeachingHttp(
      TeachingQueries queries,
      TeachingCommands commands,
      NotificationSettings notificationSettings,
      org.teraschool.teaching.api.SchedulingOperations scheduling,
      org.teraschool.teaching.api.RoomAdjustmentOperations adjustments,
      org.teraschool.teaching.api.SchedulingSettingsOperations schedulingSettings,
      @Qualifier("swapSearchExecutor") AsyncTaskExecutor swapSearchExecutor) {
    this.queries = queries;
    this.commands = commands;
    this.notificationSettings = notificationSettings;
    this.scheduling = scheduling;
    this.adjustments = adjustments;
    this.schedulingSettings = schedulingSettings;
    this.swapSearchExecutor = swapSearchExecutor;
  }

  @GetMapping("/api/teaching/capabilities")
  TeachingCapabilities capabilities() {
    return queries.capabilities();
  }

  @GetMapping("/api/teaching/me/achievements")
  List<TeachingQueries.TeacherAchievementRow> myAchievements(
      @RequestParam String from, @RequestParam String to) {
    return queries.myAchievements(from, to);
  }

  @GetMapping("/api/teaching/me/workbench")
  TeachingQueries.TeacherWorkbench myWorkbench(@RequestParam String from, @RequestParam String to) {
    return queries.myWorkbench(from, to);
  }

  @GetMapping("/api/teaching/me/classes/{id}")
  TeachingQueries.TeacherClassWorkbench myClass(@PathVariable UUID id) {
    return queries.myClass(id);
  }

  @GetMapping("/api/teaching/reports/resource-daily-schedule")
  TeachingQueries.DailyResourceSchedule dailyResourceSchedule(
      @RequestParam UUID schoolId,
      @RequestParam String day,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "100") int pageSize,
      @RequestParam(required = false) UUID classId) {
    return queries.dailyResourceSchedule(schoolId, day, page, pageSize, classId);
  }

  @GetMapping("/api/teaching/reports/timetable")
  java.util.List<org.teraschool.teaching.api.TimetableGroupRow> timetableRows(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "teacher") String view) {
    return queries.timetableRows(schoolId, from, to, view);
  }

  /** 学员消费明细：可按消费发生日期、学员、报名、班级与结算方式筛选。 */
  @GetMapping("/api/teaching/reports/student-consumption")
  TeachingQueries.StudentConsumptionPage studentConsumption(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) UUID studentId,
      @RequestParam(required = false) UUID enrollmentId,
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) Integer settlementMode,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "50") int size) {
    return queries.studentConsumption(
        schoolId, from, to, studentId, enrollmentId, classId, settlementMode, page, size);
  }

  /** 学员消费汇总：groupBy 取 ENROLLMENT、STUDENT、MODE 或 MONTH。 */
  @GetMapping("/api/teaching/reports/student-consumption/summary")
  TeachingQueries.StudentConsumptionSummary studentConsumptionSummary(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "ENROLLMENT") String groupBy) {
    return queries.studentConsumptionSummary(schoolId, from, to, groupBy);
  }

  /** 学员消费明细 CSV：UTF-8 BOM、单次最多 5000 行，导出写审计。 */
  @GetMapping(
      value = "/api/teaching/reports/student-consumption/export",
      produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> exportStudentConsumption(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) UUID studentId,
      @RequestParam(required = false) UUID enrollmentId,
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) Integer settlementMode) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"student-consumption.csv\"")
        .body(
            queries.exportStudentConsumptionCsv(
                schoolId, from, to, studentId, enrollmentId, classId, settlementMode));
  }

  /** 学员消费汇总 CSV：内容与汇总接口一致，末行合计，导出写审计。 */
  @GetMapping(
      value = "/api/teaching/reports/student-consumption/export-summary",
      produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> exportStudentConsumptionSummary(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "ENROLLMENT") String groupBy) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"student-consumption-summary.csv\"")
        .body(queries.exportStudentConsumptionSummaryCsv(schoolId, from, to, groupBy));
  }

  @GetMapping("/api/teaching/reports/attendance")
  TeachingQueries.AttendanceReport attendanceReport(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) String reasonCode) {
    return queries.attendanceReport(schoolId, from, to, reasonCode);
  }

  @GetMapping("/api/teaching/reports/overview")
  TeachingQueries.TeachingOverviewReport teachingOverviewReport(
      @RequestParam UUID schoolId, @RequestParam String from, @RequestParam String to) {
    return queries.teachingOverviewReport(schoolId, from, to);
  }

  @GetMapping("/api/teaching/reports/class-consumption")
  TeachingQueries.ClassConsumptionReport classConsumptionReport(
      @RequestParam UUID schoolId, @RequestParam String from, @RequestParam String to) {
    return queries.classConsumptionReport(schoolId, from, to);
  }

  /** 教师业绩报表：课次、课时、去重学员、出勤率、课消金额与活动酬劳（只读）。 */
  @GetMapping("/api/teaching/reports/teacher-achievement")
  TeachingQueries.TeacherAchievementReport teacherAchievementReport(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) UUID teacherId) {
    return queries.teacherAchievementReport(schoolId, from, to, teacherId);
  }

  /** 教师工作量报表：课次、课时、活动时长与酬劳、已批准请假时长（只读，时长按小时折算）。 */
  @GetMapping("/api/teaching/reports/teacher-workload")
  TeachingQueries.TeacherWorkloadReport teacherWorkloadReport(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) UUID teacherId) {
    return queries.teacherWorkloadReport(schoolId, from, to, teacherId);
  }

  /** 教师每日安排：某天各教师课次的时间、班级、教室、状态与在班学员数。 */
  @GetMapping("/api/teaching/reports/teacher-daily")
  TeachingQueries.TeacherDailySchedule teacherDailySchedule(
      @RequestParam UUID schoolId,
      @RequestParam String date,
      @RequestParam(required = false) UUID teacherId,
      @RequestParam(defaultValue = "false") boolean includeActivity,
      @RequestParam(defaultValue = "false") boolean includeLeave) {
    return queries.teacherDailySchedule(schoolId, date, teacherId, includeActivity, includeLeave);
  }

  /** 教师每日安排 CSV：UTF-8 BOM，用于打印版式导出，导出写审计。 */
  @GetMapping(
      value = "/api/teaching/reports/teacher-daily/export",
      produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> exportTeacherDaily(
      @RequestParam UUID schoolId,
      @RequestParam String date,
      @RequestParam(required = false) UUID teacherId,
      @RequestParam(defaultValue = "false") boolean includeActivity,
      @RequestParam(defaultValue = "false") boolean includeLeave) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"teacher-daily.csv\"")
        .body(
            queries.exportTeacherDailyCsv(
                schoolId, date, teacherId, includeActivity, includeLeave));
  }

  @GetMapping(value = "/api/teaching/class-calendar/export", produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> exportCalendar(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) UUID campusId,
      @RequestParam(defaultValue = "false") boolean noCampus) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=calendar.csv")
        .body(queries.exportCalendarCsv(schoolId, from, to, campusId, noCampus));
  }

  @GetMapping("/api/teaching/class-calendar")
  List<TeachingQueries.CalendarEntry> classCalendar(
      @RequestParam UUID schoolId, @RequestParam String from, @RequestParam String to) {
    return queries.classCalendar(schoolId, from, to);
  }

  @GetMapping("/api/teaching/classes")
  List<ClassView> classes(@RequestParam UUID schoolId) {
    return queries.classes(schoolId);
  }

  /** 班级开设的课程（多课程班按课程分别记课时/价格）。 */
  @GetMapping("/api/teaching/classes/{id}/curricula")
  List<ClassCurriculumView> classCurricula(@PathVariable UUID id) {
    return queries.classCurricula(id);
  }

  /** 指定时段的可选教师，已标注占用原因。 */
  @GetMapping("/api/teaching/classes/{id}/teacher-options")
  List<TeacherOption> teacherOptions(
      @PathVariable UUID id,
      @RequestParam String day,
      @RequestParam String startsAt,
      @RequestParam String endsAt,
      @RequestParam(required = false) UUID curriculumId) {
    return queries.teacherOptions(id, day, startsAt, endsAt, curriculumId);
  }

  /** 指定时段的可选教室，默认限定在班级所在校区。 */
  @GetMapping("/api/teaching/classes/{id}/room-options")
  List<RoomOption> roomOptions(
      @PathVariable UUID id,
      @RequestParam String day,
      @RequestParam String startsAt,
      @RequestParam String endsAt) {
    return queries.roomOptions(id, day, startsAt, endsAt);
  }

  /** 学校级时段模板，课表按它切行；同时带回说明与版本号。 */
  @GetMapping("/api/teaching/schools/{schoolId}/minute-spaces")
  SchedulingSettingsOperations.MinuteSpaceSettingsView minuteSpaces(@PathVariable UUID schoolId) {
    return schedulingSettings.minuteSpaces(schoolId);
  }

  /** 整表替换学校级时段模板；请求号用于原样重试幂等。 */
  @PutMapping(
      value = "/api/teaching/schools/{schoolId}/minute-spaces",
      consumes = "application/json")
  SchedulingSettingsOperations.MinuteSpaceSettingsView updateMinuteSpaces(
      @PathVariable UUID schoolId,
      @RequestBody SchedulingSettingsOperations.UpdateMinuteSpaces command) {
    return schedulingSettings.updateMinuteSpaces(schoolId, command);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/resources", consumes = "application/json")
  LessonResourceView assignLessonResources(
      @PathVariable UUID id, @RequestBody AssignLessonResources command) {
    return commands.assignLessonResources(id, command);
  }

  @GetMapping("/api/teaching/lessons/{id}/conflicts")
  List<LessonConflict> lessonConflicts(@PathVariable UUID id) {
    return queries.lessonConflicts(id);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/move-scheme", consumes = "application/json")
  MoveScheme moveScheme(@PathVariable UUID id, @RequestBody MoveSchemeQuery query) {
    return queries.moveScheme(id, query);
  }

  /** 课次调整可行性：按步长枚举候选时段，返回可用性、原因与严重度。 */
  @GetMapping("/api/teaching/lessons/{id}/move-options")
  List<MoveOption> lessonMoveOptions(
      @PathVariable UUID id,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(required = false) Integer stepMinutes) {
    return queries.lessonMoveOptions(id, from, to, stepMinutes);
  }

  /** 课次处理轨迹：审计事件、考勤、课次消费与更正记录合并倒序。 */
  @GetMapping("/api/teaching/lessons/{id}/timeline")
  List<LessonTimelineEntry> lessonTimeline(
      @PathVariable UUID id, @RequestParam(required = false) Integer limit) {
    return queries.lessonTimeline(id, limit);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/swap-schemes", consumes = "application/json")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(array = @ArraySchema(schema = @Schema(implementation = SwapSchemePlan.class))))
  WebAsyncTask<List<SwapSchemePlan>> swapSchemes(
      @PathVariable UUID id, @RequestBody SwapSchemeQuery query) {
    var task =
        new WebAsyncTask<>(
            SwapSchemeQuery.SEARCH_BUDGET.plusSeconds(2).toMillis(),
            swapSearchExecutor,
            () -> queries.swapSchemes(id, query));
    task.onTimeout(
        () -> {
          throw new TeachingConflict("SWAP_SEARCH_TIMEOUT");
        });
    return task;
  }

  @ExceptionHandler(org.springframework.core.task.TaskRejectedException.class)
  org.springframework.http.ResponseEntity<org.springframework.http.ProblemDetail> swapSearchBusy() {
    return Errors.problem(503, "SWAP_SEARCH_BUSY");
  }

  @PostMapping(
      value = "/api/teaching/lessons/{id}/swap-schemes/execute",
      consumes = "application/json")
  List<UUID> executeSwapScheme(@PathVariable UUID id, @RequestBody ExecuteSwapScheme command) {
    return commands.executeSwapScheme(id, command);
  }

  @PostMapping(value = "/api/teaching/lessons/batch", consumes = "application/json")
  BatchLessonResult createLessons(@RequestBody BatchLessons command) {
    return commands.createLessons(command);
  }

  @DeleteMapping("/api/teaching/lessons/{id}")
  org.springframework.http.ResponseEntity<Void> deleteLesson(
      @PathVariable UUID id, @RequestParam long expectedVersion) {
    commands.deleteLesson(id, expectedVersion);
    return org.springframework.http.ResponseEntity.noContent().build();
  }

  @PostMapping(value = "/api/teaching/schedule/batch/preview", consumes = "application/json")
  ScheduleBatchPreview previewBatch(@RequestBody ScheduleBatchRequest request) {
    return scheduling.previewBatch(request);
  }

  @PostMapping(value = "/api/teaching/schedule/batch/confirm", consumes = "application/json")
  ScheduleBatchResult confirmBatch(@RequestBody ScheduleBatchRequest request) {
    return scheduling.confirmBatch(request);
  }

  @GetMapping("/api/teaching/classes/{id}/members")
  List<ClassMemberView> members(@PathVariable UUID id) {
    return queries.members(id);
  }

  @GetMapping("/api/teaching/lessons")
  List<LessonView> lessons(@RequestParam UUID classId) {
    return queries.lessons(classId);
  }

  @GetMapping("/api/teaching/lessons/{id}/attendance")
  List<AttendanceView> attendance(@PathVariable UUID id) {
    return queries.attendance(id);
  }

  /** 单条报名的课时对账：购买、已消耗与剩余。 */
  @GetMapping("/api/teaching/enrollments/{id}/reconciliation")
  EnrollmentReconciliation reconciliation(@PathVariable UUID id) {
    return queries.reconciliation(id);
  }

  /** 期初已消耗（迁移用）：无课次，计入已消耗课时与金额。 */
  @PostMapping(
      value = "/api/teaching/enrollments/{id}/opening-consumption",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
  void openingConsumption(@PathVariable UUID id, @RequestBody OpeningConsumption command) {
    commands.openingConsumption(id, command);
  }

  /** 课次 CSV 导出：按学校与日期范围，导出写审计。 */
  @GetMapping(value = "/api/teaching/lessons/export", produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> exportLessons(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"lessons.csv\"")
        .body(queries.exportLessonsCsv(schoolId, from, to));
  }

  @PostMapping(value = "/api/teaching/classes", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ClassView createClass(@RequestBody CreateClass command) {
    return commands.createClass(command);
  }

  @PostMapping(
      value = "/api/teaching/enrollments/{id}/one-on-one-class",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ClassView createOneOnOneClass(@PathVariable UUID id, @RequestBody OneOnOneClass command) {
    return commands.createOneOnOneClass(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/capacity", consumes = "application/json")
  ClassView updateClassCapacity(@PathVariable UUID id, @RequestBody UpdateClassCapacity command) {
    return commands.updateClassCapacity(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/plan-dates", consumes = "application/json")
  ClassView updateClassPlanDates(@PathVariable UUID id, @RequestBody UpdateClassPlanDates command) {
    return commands.updateClassPlanDates(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/review", consumes = "application/json")
  ClassView reviewClass(@PathVariable UUID id, @RequestBody ClassLifecycleCommand command) {
    return commands.reviewClass(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/open", consumes = "application/json")
  ClassView openClass(@PathVariable UUID id, @RequestBody ClassLifecycleCommand command) {
    return commands.openClass(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/unlock", consumes = "application/json")
  ClassView unlockClassSchedule(@PathVariable UUID id, @RequestBody ClassLifecycleCommand command) {
    return commands.unlockClassSchedule(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/close", consumes = "application/json")
  ClassView closeClass(@PathVariable UUID id, @RequestBody ClassLifecycleCommand command) {
    return commands.closeClass(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/copy", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ClassView copyClass(@PathVariable UUID id, @RequestBody CopyClass command) {
    return commands.copyClass(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/cancel", consumes = "application/json")
  ClassView cancelClass(@PathVariable UUID id, @RequestBody CancelClass command) {
    return commands.cancelClass(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/members", consumes = "application/json")
  ClassView addMember(@PathVariable UUID id, @RequestBody AddClassMember command) {
    return commands.addMember(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/members/batch", consumes = "application/json")
  List<ClassView> addMembers(@RequestBody AddClassMembers command) {
    return commands.addMembers(command);
  }

  @PostMapping(
      value = "/api/teaching/enrollments/{id}/transfer-plans",
      consumes = "application/json")
  TransferPlan.TransferPlanView planTransfer(
      @PathVariable UUID id, @RequestBody TransferPlan plan) {
    return commands.planTransfer(id, plan);
  }

  @GetMapping("/api/teaching/transfer-plans")
  List<TransferPlan.TransferPlanView> transferPlans(
      @RequestParam UUID schoolId, @RequestParam(defaultValue = "false") boolean finance) {
    return commands.transferPlans(schoolId, finance);
  }

  @PostMapping(value = "/api/teaching/transfer-plans/{id}", consumes = "application/json")
  TransferPlan.TransferPlanView decideTransfer(
      @PathVariable UUID id, @RequestBody TransferPlan.TransferDecision decision) {
    return commands.decideTransfer(id, decision);
  }

  @PostMapping(value = "/api/teaching/enrollments/{id}/transfer", consumes = "application/json")
  ClassView transferMember(@PathVariable UUID id, @RequestBody TransferClassMember command) {
    return commands.transferMember(id, command);
  }

  @PostMapping(value = "/api/teaching/enrollments/{id}/withdraw", consumes = "application/json")
  ClassView withdrawMember(@PathVariable UUID id, @RequestBody WithdrawClassMember command) {
    return commands.withdrawMember(id, command);
  }

  @PostMapping(value = "/api/teaching/lessons", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  LessonView createLesson(@RequestBody CreateLesson command) {
    return commands.createLesson(command);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/publish", consumes = "application/json")
  LessonView publish(@PathVariable UUID id, @RequestBody LessonVersion command) {
    return commands.publishLesson(id, command);
  }

  @PostMapping(value = "/api/teaching/lessons/publish-batch", consumes = "application/json")
  BatchLessonOutcome publishBatch(@RequestBody BatchLessonIds command) {
    return commands.publishLessons(command);
  }

  @PostMapping(value = "/api/teaching/lessons/close-batch", consumes = "application/json")
  BatchLessonOutcome closeBatch(@RequestBody BatchLessonIds command) {
    return commands.closeLessons(command);
  }

  @PostMapping(value = "/api/teaching/lessons/confirm-batch", consumes = "application/json")
  BatchLessonOutcome confirmBatch(@RequestBody BatchLessonIds command) {
    return commands.confirmLessons(command);
  }

  @PostMapping(value = "/api/teaching/lessons/confirm-batch/preview", consumes = "application/json")
  BatchAttendancePreview previewBatchAttendance(@RequestBody BatchLessonIds command) {
    return commands.previewBatchAttendance(command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/lessons/shift", consumes = "application/json")
  BatchLessonOutcome shiftLessons(@PathVariable UUID id, @RequestBody ShiftLessons command) {
    return commands.shiftLessons(id, command);
  }

  @PostMapping(
      value = "/api/teaching/classes/{id}/lessons/copy-week",
      consumes = "application/json")
  BatchLessonResult copyWeek(@PathVariable UUID id, @RequestBody CopyWeek command) {
    return commands.copyWeek(id, command);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/reschedule", consumes = "application/json")
  LessonView reschedule(@PathVariable UUID id, @RequestBody RescheduleLesson command) {
    return commands.rescheduleLesson(id, command);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/swap", consumes = "application/json")
  LessonView swap(@PathVariable UUID id, @RequestBody SwapLessons command) {
    return commands.swapLessons(id, command);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/makeups", consumes = "application/json")
  LessonView makeup(@PathVariable UUID id, @RequestBody CreateMakeupLesson command) {
    return commands.createMakeupLesson(id, command);
  }

  /** 授课确认与考勤登记；必须覆盖全部在班报名。 */
  @PostMapping(value = "/api/teaching/lessons/{id}/attendance-draft", consumes = "application/json")
  LessonView saveAttendance(@PathVariable UUID id, @RequestBody SaveAttendance command) {
    return commands.saveAttendance(id, command);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/memo", consumes = "application/json")
  LessonView updateLessonNote(@PathVariable UUID id, @RequestBody UpdateLessonNote command) {
    return commands.updateLessonNote(id, command);
  }

  @PostMapping(value = "/api/teaching/lessons/{id}/attendance", consumes = "application/json")
  LessonView confirmAttendance(@PathVariable UUID id, @RequestBody ConfirmAttendance command) {
    return commands.confirmAttendance(id, command);
  }

  /** 关闭课次并固化消费；需要单独权限。 */
  @PostMapping(value = "/api/teaching/lessons/{id}/close", consumes = "application/json")
  LessonView close(@PathVariable UUID id, @RequestBody LessonVersion command) {
    return commands.closeLesson(id, command);
  }

  /** 自动排课预览：只计算可用与冲突，不写库。 */
  @PostMapping(value = "/api/teaching/classes/{id}/schedule/preview", consumes = "application/json")
  SchedulePreview schedulePreview(@PathVariable UUID id, @RequestBody ScheduleRule rule) {
    return scheduling.preview(id, rule);
  }

  /** 确认排课：只把可用时段写成草稿课次，发布仍走既有状态机。 */
  @PostMapping(value = "/api/teaching/classes/{id}/schedule/confirm", consumes = "application/json")
  ScheduleResult scheduleConfirm(@PathVariable UUID id, @RequestBody ScheduleRule rule) {
    return scheduling.confirm(id, rule);
  }

  /** 教室临时不可用登记前的有限影响预览；教师不可用不产生课次占用预览。 */
  @PostMapping(value = "/api/teaching/resource-blocks/preview", consumes = "application/json")
  ResourceBlockPreview previewBlock(@RequestBody ResourceBlock command) {
    return scheduling.previewBlock(command);
  }

  /** 资源不可用时间（教师活动/休假、教室预订）。 */
  @PostMapping(value = "/api/teaching/resource-blocks", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ResourceBlockView createBlock(@RequestBody ResourceBlock command) {
    return scheduling.createBlock(command);
  }

  @GetMapping("/api/teaching/resource-blocks")
  java.util.List<ResourceBlockView> blocks(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "false") boolean includeRevoked) {
    return scheduling.blocks(schoolId, from, to, includeRevoked);
  }

  /** 教室相关待调整课次：默认只看未解除，按课次日期和时段稳定排序。 */
  @GetMapping("/api/teaching/room-adjustments")
  org.teraschool.teaching.api.RoomAdjustmentOperations.AdjustmentPage adjustments(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) UUID roomId,
      @RequestParam(required = false) UUID lessonId,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return adjustments.adjustments(schoolId, status, roomId, lessonId, page, size);
  }

  /** 逐条处理/解除待调整关联；不改写课次本体和历史。 */
  @PostMapping(value = "/api/teaching/room-adjustments/{id}/resolve", consumes = "application/json")
  org.teraschool.teaching.api.RoomAdjustmentOperations.AdjustmentView resolveAdjustment(
      @PathVariable UUID id,
      @RequestBody org.teraschool.teaching.api.RoomAdjustmentOperations.ResolveAdjustment command) {
    return adjustments.resolve(id, command);
  }

  @DeleteMapping("/api/teaching/resource-blocks/{id}")
  @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
  void deleteBlock(@PathVariable UUID id) {
    scheduling.deleteBlock(id);
  }

  /** 学校级排课策略：最小课间间隔与是否把资源不可用降为警告。 */
  @GetMapping("/api/teaching/schedule-policy")
  SchedulePolicyView policy(@RequestParam UUID schoolId) {
    return scheduling.policyOf(schoolId);
  }

  @PostMapping(value = "/api/teaching/schedule-policy", consumes = "application/json")
  SchedulePolicyView savePolicy(@RequestParam UUID schoolId, @RequestBody SchedulePolicy command) {
    return scheduling.savePolicy(schoolId, command);
  }

  @PostMapping(value = "/api/teaching/school-closures", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  SchoolClosureView createSchoolClosure(@RequestBody CreateSchoolClosure command) {
    return scheduling.createSchoolClosure(command);
  }

  @GetMapping("/api/teaching/school-closures")
  List<SchoolClosureView> schoolClosures(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to) {
    return scheduling.schoolClosures(schoolId, from, to);
  }

  @PostMapping(value = "/api/teaching/school-closures/{id}/cancel", consumes = "application/json")
  SchoolClosureView cancelSchoolClosure(@PathVariable UUID id, @RequestBody LessonVersion command) {
    return scheduling.cancelSchoolClosure(id, command.expectedVersion());
  }

  /** 班级休息日：单班指定日期不排课，与学校整日停课叠加生效。 */
  @GetMapping("/api/teaching/classes/{id}/rest-days")
  List<SchedulingSettingsOperations.ClassRestDayView> classRestDays(@PathVariable UUID id) {
    return schedulingSettings.classRestDays(id);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/rest-days", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  SchedulingSettingsOperations.ClassRestDayView addClassRestDay(
      @PathVariable UUID id, @RequestBody SchedulingSettingsOperations.CreateClassRestDay command) {
    return schedulingSettings.addClassRestDay(id, command);
  }

  @DeleteMapping("/api/teaching/classes/{id}/rest-days/{restDayId}")
  @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
  void removeClassRestDay(@PathVariable UUID id, @PathVariable UUID restDayId) {
    schedulingSettings.removeClassRestDay(id, restDayId);
  }

  /** 教师可授时段模板：只作排课候选提示，不硬阻断排课。 */
  @GetMapping("/api/teaching/teacher-availability")
  List<SchedulingSettingsOperations.TeacherAvailabilityView> teacherAvailabilities(
      @RequestParam UUID teacherId, @RequestParam(required = false) Integer weekday) {
    return schedulingSettings.teacherAvailabilities(teacherId, weekday);
  }

  @PostMapping(value = "/api/teaching/teacher-availability", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  SchedulingSettingsOperations.TeacherAvailabilityView addTeacherAvailability(
      @RequestBody SchedulingSettingsOperations.CreateTeacherAvailability command) {
    return schedulingSettings.addTeacherAvailability(command);
  }

  @PostMapping(value = "/api/teaching/teacher-availability/batch", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  List<SchedulingSettingsOperations.TeacherAvailabilityView> addTeacherAvailabilities(
      @RequestBody SchedulingSettingsOperations.BatchTeacherAvailability command) {
    return schedulingSettings.addTeacherAvailabilities(command);
  }

  @DeleteMapping("/api/teaching/teacher-availability/{id}")
  @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
  void revokeTeacherAvailability(@PathVariable UUID id) {
    schedulingSettings.revokeTeacherAvailability(id);
  }

  @PostMapping(value = "/api/teaching/teacher-availability/copy", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  List<SchedulingSettingsOperations.TeacherAvailabilityView> copyTeacherAvailabilities(
      @RequestBody SchedulingSettingsOperations.CopyTeacherAvailability command) {
    return schedulingSettings.copyTeacherAvailabilities(command);
  }

  /** 教师/教室空闲时段反查：按日期返回合并后的连续可用区间。 */
  @GetMapping("/api/teaching/free-slots")
  List<SchedulingSettingsOperations.FreeSlotDay> freeSlots(
      @RequestParam String kind,
      @RequestParam(required = false) UUID campusId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) Integer weekday,
      @RequestParam(defaultValue = "08:00") String fromTime,
      @RequestParam(defaultValue = "21:00") String toTime,
      @RequestParam(defaultValue = "60") int durationMinutes,
      @RequestParam(required = false) UUID teacherId) {
    return schedulingSettings.freeSlots(
        kind,
        new SchedulingSettingsOperations.FreeSlotQuery(
            campusId, from, to, weekday, fromTime, toTime, durationMinutes, teacherId));
  }

  /** 教师下拉：教师模式筛选与改派用。 */
  @GetMapping("/api/teaching/schools/{schoolId}/teachers")
  List<TeacherBrief> teachers(@PathVariable UUID schoolId) {
    return queries.teachers(schoolId);
  }

  /** 学校下的校区。 */
  @GetMapping("/api/teaching/schools/{schoolId}/campuses")
  List<CampusBrief> campuses(@PathVariable UUID schoolId) {
    return queries.campuses(schoolId);
  }

  /** 全校冲突中心：日期段内按类型与班级/教师/教室/校区筛选，一次最多 62 天。 */
  @GetMapping("/api/teaching/conflicts")
  List<SchoolConflict> schoolConflicts(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) String type,
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) UUID teacherId,
      @RequestParam(required = false) UUID roomId,
      @RequestParam(required = false) UUID campusId) {
    return queries.schoolConflicts(schoolId, from, to, type, classId, teacherId, roomId, campusId);
  }

  /** 收入下钻第一层。 */
  @GetMapping("/api/teaching/reports/revenue")
  List<RevenueRow> revenue(
      @RequestParam UUID schoolId, @RequestParam String from, @RequestParam String to) {
    return queries.revenue(schoolId, from, to);
  }

  /** 学员进度：报名 × 课程的课时消耗与课节进度。 */
  @GetMapping("/api/teaching/reports/student-progress")
  List<StudentProgressView> studentProgress(
      @RequestParam UUID schoolId, @RequestParam(required = false) String keyword) {
    return queries.studentProgress(schoolId, keyword);
  }

  /** 收入下钻第二层。 */
  @GetMapping("/api/teaching/reports/revenue/details")
  List<RevenueDetail> revenueDetails(
      @RequestParam UUID schoolId,
      @RequestParam UUID classId,
      @RequestParam String from,
      @RequestParam String to) {
    return queries.revenueDetails(schoolId, classId, from, to);
  }

  /** 教师模式批量改派。 */
  @PostMapping(
      value = "/api/teaching/teachers/{teacherId}/lessons/reassign",
      consumes = "application/json")
  BatchLessonOutcome reassignTeacher(
      @PathVariable UUID teacherId, @RequestBody ReassignTeacher command) {
    return commands.reassignTeacher(teacherId, command);
  }

  /** 站内信列表。 */
  @GetMapping("/api/teaching/notifications")
  List<NotificationView> notifications(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(defaultValue = "false") boolean unreadOnly) {
    return queries.notifications(schoolId, unreadOnly);
  }

  /** 标记站内信已读。 */
  @PostMapping("/api/teaching/notifications/{id}/read")
  void markNotificationRead(@PathVariable UUID id) {
    commands.markNotificationRead(id);
  }

  @GetMapping("/api/teaching/notifications/settings")
  NotificationSettings.View notificationSettings(
      @RequestParam UUID schoolId, @RequestParam String kind) {
    return notificationSettings.get(schoolId, kind);
  }

  @GetMapping("/api/teaching/notifications/settings/schools")
  List<NotificationSettings.SchoolOption> notificationSettingsSchools() {
    return notificationSettings.schools();
  }

  /** 消息模板配置入口：可读/可维护动作与可操作学校。 */
  @GetMapping("/api/teaching/notifications/settings/capabilities")
  NotificationSettings.Capabilities notificationCapabilities() {
    return notificationSettings.capabilities();
  }

  /** 消息类型目录：内置类型叠加本校启停状态与模板。 */
  @GetMapping("/api/teaching/notifications/settings/types")
  List<NotificationSettings.TypeView> notificationTypes(@RequestParam UUID schoolId) {
    return notificationSettings.types(schoolId);
  }

  /** 启停消息类型；requestId 幂等，expectedVersion 冲突返回 409。 */
  @PostMapping(value = "/api/teaching/notifications/settings/types", consumes = "application/json")
  NotificationSettings.TypeView saveNotificationType(
      @RequestBody NotificationSettings.TypeCommand command) {
    return notificationSettings.saveType(command);
  }

  @GetMapping("/api/teaching/notifications/settings/candidates")
  List<NotificationSettings.Candidate> notificationCandidates(
      @RequestParam UUID schoolId,
      @RequestParam String kind,
      @RequestParam(required = false) String search) {
    return notificationSettings.candidates(schoolId, kind, search);
  }

  @PutMapping(
      value = "/api/teaching/notifications/settings/template",
      consumes = "application/json")
  NotificationSettings.View saveNotificationTemplate(
      @RequestBody NotificationSettings.TemplateCommand command) {
    return notificationSettings.saveTemplate(command);
  }

  @PostMapping(
      value = "/api/teaching/notifications/settings/recipients",
      consumes = "application/json")
  NotificationSettings.View addNotificationRecipient(
      @RequestBody NotificationSettings.RecipientCommand command) {
    return notificationSettings.addRecipient(command);
  }

  @DeleteMapping("/api/teaching/notifications/settings/recipients/{id}")
  NotificationSettings.View removeNotificationRecipient(@PathVariable UUID id) {
    return notificationSettings.removeRecipient(id);
  }

  /** 预进班登记：按班级、报名与状态筛选。 */
  @GetMapping("/api/teaching/preassignments")
  PreassignmentPage preassignments(
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) UUID enrollmentId,
      @RequestParam(required = false) String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return queries.preassignments(classId, enrollmentId, status, page, size);
  }

  /** 登记预进班（待审核）；同一报名只能有一条 PENDING。 */
  @PostMapping(value = "/api/teaching/preassignments", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  PreassignmentView createPreassignment(@RequestBody CreatePreassignment command) {
    return commands.createPreassignment(command);
  }

  /** 撤销待审核的预进班。 */
  @PostMapping(value = "/api/teaching/preassignments/{id}/cancel", consumes = "application/json")
  PreassignmentView cancelPreassignment(
      @PathVariable UUID id, @RequestBody CancelPreassignment command) {
    return commands.cancelPreassignment(id, command);
  }

  /** 确认预进班并在同一事务内正式入班。 */
  @PostMapping(value = "/api/teaching/preassignments/{id}/confirm", consumes = "application/json")
  PreassignmentView confirmPreassignment(
      @PathVariable UUID id, @RequestBody ConfirmPreassignment command) {
    return commands.confirmPreassignment(id, command);
  }

  /** 整班合并预览：人数、容量、未消课时、未来课次与阻断原因。 */
  @GetMapping("/api/teaching/classes/{id}/merge-preview")
  ClassMergePreview mergePreview(@PathVariable UUID id, @RequestParam UUID targetClassId) {
    return queries.mergePreview(id, targetClassId);
  }

  /** 整班合并：迁移在班学员与未来课次，源班关闭；requestId 幂等。 */
  @PostMapping(value = "/api/teaching/classes/{id}/merge", consumes = "application/json")
  ClassMergeResult mergeClass(@PathVariable UUID id, @RequestBody MergeClass command) {
    return commands.mergeClass(id, command);
  }

  /** 未进班监控：报名无在班关系，含应收/已收/未收与建议班级。 */
  @GetMapping("/api/teaching/unassigned-enrollments")
  UnassignedEnrollmentPage unassignedEnrollments(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) String paymentStatus,
      @RequestParam(required = false) String classHint,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return queries.unassignedEnrollments(schoolId, from, to, paymentStatus, classHint, page, size);
  }
}
