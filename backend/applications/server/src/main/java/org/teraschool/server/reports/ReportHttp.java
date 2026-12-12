package org.teraschool.server.reports;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 统计报表的 HTTP 适配：权限、区间与审计都在报表服务内处理，控制器只做参数传递。 */
@RestController
@RequestMapping(produces = "application/json")
class ReportHttp {
  private final ReportService reports;

  ReportHttp(ReportService reports) {
    this.reports = reports;
  }

  /** 报表页可选的学校与校区范围。 */
  @GetMapping("/api/reports/capabilities")
  Reports.ReportScope capabilities() {
    return reports.capabilities();
  }

  /** K01-01 每日运营概况。 */
  @GetMapping("/api/reports/daily")
  Reports.DailyOperations daily(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) UUID campusId) {
    return reports.dailyOperations(schoolId, from, to, campusId);
  }

  /** K02-01 多维经营汇总表。 */
  @GetMapping("/api/reports/summary")
  Reports.BusinessSummary summary(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "SCHOOL") String groupBy,
      @RequestParam(defaultValue = "") String module) {
    return reports.businessSummary(schoolId, from, to, groupBy, module);
  }

  /** K02-01 下钻：按指标与分组键查明细。 */
  @GetMapping("/api/reports/summary/details")
  Reports.MetricDetails details(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "SCHOOL") String groupBy,
      @RequestParam(defaultValue = "") String groupKey,
      @RequestParam String metric,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int size) {
    return reports.metricDetails(schoolId, from, to, groupBy, groupKey, metric, page, size);
  }

  /** K14-01 教务综合情况。 */
  @GetMapping("/api/reports/academic")
  Reports.AcademicOverview academic(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) UUID campusId) {
    return reports.academicOverview(schoolId, from, to, campusId);
  }

  /** K15-01 上课/签到/缺勤统计，asOf 为统计截止点。 */
  @GetMapping("/api/reports/attendance")
  Reports.Attendance attendance(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(required = false) String asOf,
      @RequestParam(required = false) UUID campusId,
      @RequestParam(required = false) UUID classId,
      @RequestParam(defaultValue = "") String teacherName) {
    return reports.attendance(schoolId, from, to, asOf, campusId, classId, teacherName);
  }

  /** K17-01 教室每日安排表，支持跨校区组合。 */
  @GetMapping("/api/reports/room")
  Reports.RoomSchedule room(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "") List<UUID> campusIds) {
    return reports.roomSchedule(schoolId, from, to, campusIds);
  }

  /** K22-01 各校报表列模板：列选择、别名与顺序。 */
  @GetMapping("/api/reports/templates")
  List<Reports.ColumnTemplate> templates(@RequestParam UUID schoolId) {
    var list = new java.util.ArrayList<Reports.ColumnTemplate>();
    for (var key : List.of("DAILY", "SUMMARY", "ACADEMIC", "ATTENDANCE", "ROOM"))
      list.add(reports.columnTemplate(schoolId, key));
    return list;
  }

  @GetMapping("/api/reports/templates/{reportKey}")
  Reports.ColumnTemplate template(@RequestParam UUID schoolId, @PathVariable String reportKey) {
    return reports.columnTemplate(schoolId, reportKey);
  }

  @PutMapping("/api/reports/templates/{reportKey}")
  Reports.ColumnTemplate saveTemplate(
      @RequestParam UUID schoolId,
      @PathVariable String reportKey,
      @RequestBody Reports.TemplateInput input) {
    return reports.saveColumnTemplate(schoolId, reportKey, input);
  }

  @DeleteMapping("/api/reports/templates/{reportKey}")
  boolean deleteTemplate(@RequestParam UUID schoolId, @PathVariable String reportKey) {
    return reports.deleteColumnTemplate(schoolId, reportKey);
  }
}
