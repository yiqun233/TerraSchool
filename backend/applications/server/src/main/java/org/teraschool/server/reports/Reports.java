package org.teraschool.server.reports;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 统计报表的对外载荷：只用 record，序列化后直接对应接口 JSON。 */
public final class Reports {
  private Reports() {}

  /** 七项核心指标：登记、报名、收款、退费、课次、耗课、在读学员，另附考勤明细。 金额与课时统一按两位小数返回，避免前端重复格式化。 */
  public record Metrics(
      long registeredCount,
      long enrolledCount,
      long receiptCount,
      String receiptAmount,
      long refundCount,
      String refundAmount,
      long lessonCount,
      String consumptionHours,
      String consumptionAmount,
      long attendanceCount,
      long presentCount,
      long partialCount,
      long absentCount,
      long leaveCount,
      long activeStudentCount) {}

  public record DailyRow(String day, Metrics metrics) {}

  public record CampusRow(UUID campusId, String campusName, Metrics metrics) {}

  public record DailyOperations(
      UUID schoolId,
      String schoolName,
      String from,
      String to,
      UUID campusId,
      List<String> metrics,
      List<DailyRow> rows,
      List<CampusRow> campuses,
      Metrics totals) {}

  public record SummaryRow(String groupKey, String groupLabel, Metrics metrics) {}

  public record BusinessSummary(
      UUID schoolId,
      String schoolName,
      String from,
      String to,
      String groupBy,
      String module,
      List<String> metrics,
      List<SummaryRow> rows,
      Metrics totals) {}

  public record DetailRow(
      String occurredOn,
      String studentNo,
      String studentName,
      String className,
      String description,
      String amount,
      long quantity) {}

  public record MetricDetails(
      String metric, String groupKey, int page, int size, long total, List<DetailRow> rows) {}

  public record StatusCount(String status, String label, long count) {}

  public record AcademicClass(
      String classId,
      String className,
      String status,
      String statusLabel,
      String teacherName,
      long lessonCount,
      String attendanceRate,
      long studentCount,
      String totalHours,
      String consumedHours,
      String hoursBalance,
      String totalAmount,
      String consumedAmount,
      String amountBalance) {}

  public record AcademicOverview(
      UUID schoolId,
      String schoolName,
      String from,
      String to,
      UUID campusId,
      long classCount,
      List<StatusCount> classStatusCounts,
      long lessonCount,
      long closedLessonCount,
      long attendanceCount,
      long presentCount,
      long partialCount,
      long absentCount,
      long leaveCount,
      String attendanceRate,
      long activeStudentCount,
      long activeEnrollmentCount,
      String totalAmount,
      String consumedAmount,
      String amountBalance,
      String totalHours,
      String consumedHours,
      String hoursBalance,
      long withdrawnCount,
      long transferredCount,
      List<AcademicClass> classes) {}

  public record AttendanceRow(
      String period,
      String className,
      String teacherName,
      String campusName,
      long lessonCount,
      long enrollmentCount,
      long presentCount,
      long partialCount,
      long absentCount,
      long leaveCount,
      String attendanceRate) {}

  public record Attendance(
      UUID schoolId,
      String schoolName,
      String from,
      String to,
      String asOf,
      UUID campusId,
      UUID classId,
      String teacherName,
      long lessonCount,
      long enrollmentCount,
      long presentCount,
      long partialCount,
      long absentCount,
      long leaveCount,
      String attendanceRate,
      List<AttendanceRow> rows) {}

  public record RoomSlot(
      String startsAt,
      String endsAt,
      String className,
      String teacherName,
      String topic,
      String status) {}

  public record RoomRow(
      UUID roomId,
      String roomName,
      Integer capacity,
      long lessonCount,
      String busyHours,
      List<RoomSlot> slots) {}

  public record RoomDay(String day, UUID campusId, String campusName, List<RoomRow> rooms) {}

  public record RoomSchedule(
      UUID schoolId,
      String schoolName,
      String from,
      String to,
      List<String> campusNames,
      List<RoomDay> days) {}

  public record ColumnOption(String key, String label, String kind) {}

  public record TemplateColumn(String key, String label, boolean visible, int order) {}

  public record ColumnTemplate(
      UUID schoolId,
      String reportKey,
      String reportName,
      List<ColumnOption> options,
      List<TemplateColumn> columns,
      Instant updatedAt) {}

  public record TemplateInput(List<TemplateColumn> columns) {}

  public record CampusOption(UUID id, String name) {}

  public record SchoolOption(UUID id, String name, List<CampusOption> campuses) {}

  /** 报表页可选的学校与校区范围，按当前账号的报表资源范围给出。 */
  public record ReportScope(List<SchoolOption> schools) {}
}
