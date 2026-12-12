package org.teraschool.server.reports;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CodedValueScope;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.server.ExportColumnCatalog;

/**
 * 统计报表读服务：统一「学校/校区 × 日期段 + 指标」口径。
 *
 * <p>登记、报名、收款、退费、课次、耗课、在读学员七项指标共用同一套 SQL 片段与同一份导出语句，报表页面与导出结果因此不会出现口径漂移。 报表横跨招生、报名、资金与教务四个模块，放在
 * server 适配层，避免任一业务模块反向依赖其他模块；裸 SQL 仍受行级安全策略保护，租户上下文由 TenantTransactions 设置。
 *
 * <p>权限：查询需要 {@code REPORT_READ}，导出需要 {@code REPORT_EXPORT}，列模板维护需要 {@code
 * REPORT_TEMPLATE_MAINTAIN}，三者都按学校生效；金额类指标同时受金额类型范围约束，与资金报表口径一致。
 */
@Service
public class ReportService {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

  /** 单次查询最长 366 天跨度（含首尾 367 天），与资金报表的口径一致。 */
  private static final int MAX_DAILY_DAYS = 367;

  /** 教室每日安排是逐日打印版式，限制 31 天，避免一次拉出整学期明细。 */
  private static final int MAX_ROOM_DAYS = 31;

  private static final String EXPORT_PREFIX = "REPORT_";
  private static final ObjectMapper JSON = new ObjectMapper();

  /**
   * 报表键与导出类型的固定映射：导出类型是 REPORT_ 前缀加报表键（REPORT_DAILY 等），落在 infra.export_task.export_type，与既有
   * STUDENT/ENROLLMENT/RECEIPTS/LESSONS 同列区分。
   */
  private static final List<String> REPORT_KEYS =
      List.of("DAILY", "SUMMARY", "ACADEMIC", "ATTENDANCE", "ROOM");

  private static final Map<String, String> REPORT_NAMES =
      Map.of(
          "DAILY",
          "每日运营概况",
          "SUMMARY",
          "多维经营汇总表",
          "ACADEMIC",
          "教务综合情况",
          "ATTENDANCE",
          "上课签到缺勤统计",
          "ROOM",
          "教室每日安排");

  /** 全部指标键的稳定顺序，前端表格按此顺序铺列。 */
  public static final List<String> METRIC_KEYS =
      List.of(
          "registeredCount",
          "enrolledCount",
          "receiptCount",
          "receiptAmount",
          "refundCount",
          "refundAmount",
          "lessonCount",
          "consumptionHours",
          "consumptionAmount",
          "attendanceCount",
          "presentCount",
          "partialCount",
          "absentCount",
          "leaveCount",
          "activeStudentCount");

  private static final Map<String, List<String>> MODULE_METRICS =
      Map.of(
          "ADMISSION",
          List.of("registeredCount", "enrolledCount", "receiptCount", "receiptAmount"),
          "TEACHING",
          List.of(
              "lessonCount",
              "consumptionHours",
              "consumptionAmount",
              "attendanceCount",
              "presentCount",
              "partialCount",
              "absentCount",
              "leaveCount",
              "activeStudentCount"),
          "FINANCE",
          List.of("receiptCount", "receiptAmount", "refundCount", "refundAmount"));

  private static final Set<String> GROUP_BYS = Set.of("SCHOOL", "CAMPUS", "DAY", "MONTH");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final JdbcTemplate app;

  public ReportService(
      CurrentActor actors,
      TenantTransactions tx,
      @Qualifier("appDataSource") DataSource appSource) {
    this.actors = actors;
    this.tx = tx;
    this.app = new JdbcTemplate(appSource);
  }

  /** 导出类型是否属于统计报表；持久导出服务据此走报表分支。 */
  public static boolean isReportExportType(String exportType) {
    if (exportType == null) return false;
    var value = exportType.trim().toUpperCase(Locale.ROOT);
    return value.startsWith(EXPORT_PREFIX)
        && REPORT_KEYS.contains(value.substring(EXPORT_PREFIX.length()));
  }

  /** 报表键对应的导出类型。 */
  public static String exportTypeOf(String reportKey) {
    return EXPORT_PREFIX + normalizeReportKey(reportKey);
  }

  /** 导出类型对应的报表键；非报表导出类型抛「不支持的报表类型」。 */
  public static String reportKeyOf(String exportType) {
    if (!isReportExportType(exportType)) throw new IllegalArgumentException("不支持的报表类型");
    return exportType.trim().toUpperCase(Locale.ROOT).substring(EXPORT_PREFIX.length());
  }

  /** 报表键的中文名称；也接受 REPORT_ 前缀的导出类型。 */
  public static String reportName(String reportKey) {
    var key =
        isReportExportType(reportKey) ? reportKeyOf(reportKey) : normalizeReportKey(reportKey);
    return REPORT_NAMES.get(key);
  }

  static String normalizeReportKey(String reportKey) {
    if (reportKey == null) throw new IllegalArgumentException("报表类型必填");
    var key = reportKey.trim().toUpperCase(Locale.ROOT);
    if (!REPORT_KEYS.contains(key)) throw new IllegalArgumentException("不支持的报表类型");
    return key;
  }

  // region 查询入口
  /** K01-01 每日运营概况：按日铺开七项指标，并附区间内各校区合计。 */
  public Reports.DailyOperations dailyOperations(
      UUID schoolId, String from, String to, UUID campusId) {
    var range = range(from, to, MAX_DAILY_DAYS);
    return read(
        "REPORT_READ",
        schoolId,
        (scope, amountTypes) -> {
          var grid = grid(schoolId, range, "DAY", campusId, amountTypes);
          var rows = new ArrayList<Reports.DailyRow>();
          for (var day = range.from(); !day.isAfter(range.to()); day = day.plusDays(1))
            rows.add(new Reports.DailyRow(day.toString(), metrics(grid.get(day.toString()))));
          var campusGrid = grid(schoolId, range, "CAMPUS", campusId, amountTypes);
          var names = campusNames(schoolId);
          var campuses = new ArrayList<Reports.CampusRow>();
          for (var key : sortedCampusKeys(campusGrid.keySet(), names))
            campuses.add(
                new Reports.CampusRow(
                    key.isBlank() ? null : UUID.fromString(key),
                    campusLabel(names, key),
                    metrics(campusGrid.get(key))));
          auditQuery(scope, schoolId, "DAILY", rows.size(), range);
          return new Reports.DailyOperations(
              schoolId,
              schoolName(schoolId),
              range.from().toString(),
              range.to().toString(),
              campusId,
              METRIC_KEYS,
              rows,
              campuses,
              metrics(snapshotTotals(schoolId, range, campusId, amountTypes)));
        });
  }

  /** K02-01 多维经营汇总表：日期段 ×（学校/校区/日/月）× 指标矩阵，可按模块只看相关指标。 */
  public Reports.BusinessSummary businessSummary(
      UUID schoolId, String from, String to, String groupBy, String module) {
    var range = range(from, to, MAX_DAILY_DAYS);
    var dimension = normalizeGroupBy(groupBy);
    var metricModule = normalizeModule(module);
    return read(
        "REPORT_READ",
        schoolId,
        (scope, amountTypes) -> {
          var grid = grid(schoolId, range, dimension, null, amountTypes);
          var names = campusNames(schoolId);
          var name = schoolName(schoolId);
          // 校区维度要把没有数据的校区也铺出来，否则校方会误以为该校区未纳入。
          if ("CAMPUS".equals(dimension))
            for (var key : names.keySet()) grid.putIfAbsent(key.toString(), new Acc());
          var rows = new ArrayList<Reports.SummaryRow>();
          var keys =
              "CAMPUS".equals(dimension)
                  ? sortedCampusKeys(grid.keySet(), names)
                  : new ArrayList<>(new TreeSet<>(grid.keySet()));
          for (var key : keys)
            rows.add(
                new Reports.SummaryRow(
                    key, labelOf(dimension, key, names, name), metrics(grid.get(key))));
          var visible = metricModule.isEmpty() ? METRIC_KEYS : MODULE_METRICS.get(metricModule);
          auditQuery(scope, schoolId, "SUMMARY", rows.size(), range);
          return new Reports.BusinessSummary(
              schoolId,
              name,
              range.from().toString(),
              range.to().toString(),
              dimension,
              metricModule.isEmpty() ? "ALL" : metricModule,
              visible,
              rows,
              metrics(snapshotTotals(schoolId, range, null, amountTypes)));
        });
  }

  /** 汇总表下钻：按指标查出分组范围内的明细行。 */
  public Reports.MetricDetails metricDetails(
      UUID schoolId,
      String from,
      String to,
      String groupBy,
      String groupKey,
      String metric,
      int page,
      int size) {
    var range = range(from, to, MAX_DAILY_DAYS);
    var dimension = normalizeGroupBy(groupBy);
    var metricKey = metric == null ? "" : metric.trim();
    if (!METRIC_KEYS.contains(metricKey)) throw new IllegalArgumentException("不支持的指标");
    var safePage = Math.max(1, page);
    var safeSize = Math.min(200, Math.max(1, size));
    var key = groupKey == null ? "" : groupKey.trim();
    return read(
        "REPORT_READ",
        schoolId,
        (scope, amountTypes) -> {
          var detail = detailQuery(schoolId, range, dimension, key, metricKey, amountTypes);
          var total = count(detail);
          var rows =
              app.query(
                  detail.sql() + " limit ? offset ?",
                  (rs, index) ->
                      new Reports.DetailRow(
                          text(rs, 1),
                          text(rs, 2),
                          text(rs, 3),
                          text(rs, 4),
                          text(rs, 5),
                          money(rs.getBigDecimal(6)),
                          rs.getLong(7)),
                  append(detail.args(), safeSize, (safePage - 1) * safeSize));
          auditQuery(scope, schoolId, "DETAIL", rows.size(), range);
          return new Reports.MetricDetails(metricKey, key, safePage, safeSize, total, rows);
        });
  }

  // endregion

  // region 教务与考勤
  /** K14-01 教务综合情况：班级状态分布、课次与考勤率、学员金额与课时余量、退班转班。 */
  public Reports.AcademicOverview academicOverview(
      UUID schoolId, String from, String to, UUID campusId) {
    var range = range(from, to, MAX_DAILY_DAYS);
    return read(
        "REPORT_READ",
        schoolId,
        (scope, amountTypes) -> {
          var name = schoolName(schoolId);
          var rows = classRows(schoolId, range, campusId);
          var classes = academicClasses(rows);
          var statusCounts = new ArrayList<Reports.StatusCount>();
          var byStatus = new TreeMap<String, Long>();
          for (var item : classes) byStatus.merge(item.status(), 1L, Long::sum);
          for (var entry : byStatus.entrySet())
            statusCounts.add(
                new Reports.StatusCount(
                    entry.getKey(), classStatusLabel(entry.getKey()), entry.getValue()));
          long lessons = 0;
          long closed = 0;
          for (var row :
              app.queryForList(
                  "select count(*) as total,count(*) filter (where l.status='CLOSED') as closed"
                      + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                      + " where c.school_id=? and l.lesson_date between ? and ?"
                      + " and l.status not in ('DRAFT','CANCELLED')"
                      + campusClassFilter(campusId),
                  campusId == null
                      ? new Object[] {schoolId, range.from(), range.to()}
                      : new Object[] {schoolId, range.from(), range.to(), campusId})) {
            lessons += number(row, "total");
            closed += number(row, "closed");
          }
          long withdrawals = 0;
          long transfers = 0;
          for (var row :
              app.queryForList(
                  "select count(*) filter (where ec.left_kind='WITHDRAWN') as withdrawn"
                      + ",count(*) filter (where ec.left_kind='TRANSFERRED') as transferred"
                      + " from teaching.enrollment_class ec join teaching.class c on c.id=ec.class_id"
                      + " where c.school_id=? and ec.left_on between ? and ?"
                      + campusClassFilter(campusId),
                  campusId == null
                      ? new Object[] {schoolId, range.from(), range.to()}
                      : new Object[] {schoolId, range.from(), range.to(), campusId})) {
            withdrawals += number(row, "withdrawn");
            transfers += number(row, "transferred");
          }
          long attendance = 0;
          long present = 0;
          long partial = 0;
          long absent = 0;
          long leave = 0;
          BigDecimal totalAmount = BigDecimal.ZERO;
          BigDecimal totalHours = BigDecimal.ZERO;
          BigDecimal consumedAmount = BigDecimal.ZERO;
          BigDecimal consumedHours = BigDecimal.ZERO;
          for (var row : rows) {
            attendance += number(row, "attendance_count");
            present += number(row, "present_count");
            partial += number(row, "partial_count");
            absent += number(row, "absent_count");
            leave += number(row, "leave_count");
            totalAmount = totalAmount.add(decimal(row, "total_amount"));
            totalHours = totalHours.add(decimal(row, "total_hours"));
            consumedAmount = consumedAmount.add(decimal(row, "consumed_amount"));
            consumedHours = consumedHours.add(decimal(row, "consumed_hours"));
          }
          var active = activeEnrollmentTotals(schoolId, range.to(), campusId);
          auditQuery(scope, schoolId, "ACADEMIC", classes.size(), range);
          return new Reports.AcademicOverview(
              schoolId,
              name,
              range.from().toString(),
              range.to().toString(),
              campusId,
              classes.size(),
              statusCounts,
              lessons,
              closed,
              attendance,
              present,
              partial,
              absent,
              leave,
              rate(present + partial, attendance),
              active[0],
              active[1],
              money(totalAmount),
              money(consumedAmount),
              money(totalAmount.subtract(consumedAmount)),
              qty(totalHours),
              qty(consumedHours),
              qty(totalHours.subtract(consumedHours)),
              withdrawals,
              transfers,
              classes);
        });
  }

  /** 在读学员与在读报名：统计截止日仍在班的报名，与仪表盘口径一致。 */
  private long[] activeEnrollmentTotals(UUID schoolId, LocalDate asOf, UUID campusId) {
    var args = new ArrayList<Object>();
    var sql =
        new StringBuilder(
            "select count(distinct e.student_id) as students,count(distinct e.id) as enrollments"
                + " from enrollment.enrollment e join archive.student s on s.id=e.student_id"
                + " join teaching.enrollment_class ec on ec.enrollment_id=e.id"
                + " join teaching.class c on c.id=ec.class_id"
                + " where c.school_id=? and ec.active"
                + " and coalesce(e.approved_at,e.created_at)::date<=?"
                + " and (ec.left_on is null or ec.left_on>?)");
    args.add(schoolId);
    args.add(asOf);
    args.add(asOf);
    if (campusId != null) {
      sql.append(" and coalesce(e.campus_id,s.campus_id)=?");
      args.add(campusId);
    }
    for (var row : app.queryForList(sql.toString(), args.toArray()))
      return new long[] {number(row, "students"), number(row, "enrollments")};
    return new long[] {0, 0};
  }

  /** 班级明细分行：金额与课时余量按当前在班报名累计，销课按区间内课次消费累计。 */
  private List<Map<String, Object>> classRows(UUID schoolId, Range range, UUID campusId) {
    var args = new ArrayList<Object>();
    var sql =
        new StringBuilder(
            "select c.id,c.name,c.status,"
                + asCounts(range)
                + " from teaching.class c where c.school_id=? and c.created_at::date<=?");
    for (var index = 0; index < 9; index++) {
      args.add(range.from());
      args.add(range.to());
    }
    args.add(schoolId);
    args.add(range.to());
    sql.append(campusClassFilter(campusId));
    if (campusId != null) args.add(campusId);
    sql.append(" order by c.name");
    return app.queryForList(sql.toString(), args.toArray());
  }

  /** 按校区限制班级：该校区存在对应教室的有效课次。非校区维度时返回空串。 */
  private static String campusClassFilter(UUID campusId) {
    if (campusId == null) return "";
    return " and exists (select 1 from teaching.lesson l2 join lateral"
        + " (select r.campus_id from organization.room r where r.school_id=c.school_id and r.name=l2.room_name"
        + " order by r.active desc,r.id limit 1) rm2 on true where l2.class_id=c.id"
        + " and l2.status not in ('DRAFT','CANCELLED') and rm2.campus_id=?)";
  }

  private static String asCounts(Range range) {
    var between = " between ? and ? and l.status not in ('DRAFT','CANCELLED')";
    return " coalesce((select l.teacher_name from teaching.lesson l where l.class_id=c.id and l.lesson_date"
        + between
        + " and l.teacher_name is not null group by l.teacher_name order by count(*) desc,l.teacher_name limit 1),'') as teacher_name,"
        + " (select count(*) from teaching.lesson l where l.class_id=c.id and l.lesson_date between ? and ?"
        + " and l.status not in ('DRAFT','CANCELLED')) as lesson_count,"
        + " (select count(*) from teaching.attendance a join teaching.lesson l on l.id=a.lesson_id"
        + " where l.class_id=c.id and l.lesson_date between ? and ?) as attendance_count,"
        + " (select count(*) from teaching.attendance a join teaching.lesson l on l.id=a.lesson_id"
        + " where l.class_id=c.id and l.lesson_date between ? and ? and a.status='PRESENT') as present_count,"
        + " (select count(*) from teaching.attendance a join teaching.lesson l on l.id=a.lesson_id"
        + " where l.class_id=c.id and l.lesson_date between ? and ? and a.status='PARTIAL') as partial_count,"
        + " (select count(*) from teaching.attendance a join teaching.lesson l on l.id=a.lesson_id"
        + " where l.class_id=c.id and l.lesson_date between ? and ? and a.status='ABSENT') as absent_count,"
        + " (select count(*) from teaching.attendance a join teaching.lesson l on l.id=a.lesson_id"
        + " where l.class_id=c.id and l.lesson_date between ? and ? and a.status='LEAVE') as leave_count,"
        + " (select count(distinct ec.enrollment_id) from teaching.enrollment_class ec"
        + " where ec.class_id=c.id and ec.active) as student_count,"
        + " coalesce((select sum(e.hours) from teaching.enrollment_class ec"
        + " join enrollment.enrollment e on e.id=ec.enrollment_id where ec.class_id=c.id and ec.active),0) as total_hours,"
        + " coalesce((select sum(e.price) from teaching.enrollment_class ec"
        + " join enrollment.enrollment e on e.id=ec.enrollment_id where ec.class_id=c.id and ec.active),0) as total_amount,"
        + " coalesce((select sum(k.hours) from teaching.consumption k join teaching.lesson l on l.id=k.lesson_id"
        + " where l.class_id=c.id and l.lesson_date between ? and ?),0) as consumed_hours,"
        + " coalesce((select sum(k.amount) from teaching.consumption k join teaching.lesson l on l.id=k.lesson_id"
        + " where l.class_id=c.id and l.lesson_date between ? and ?),0) as consumed_amount";
  }

  private List<Reports.AcademicClass> academicClasses(List<Map<String, Object>> rows) {
    var classes = new ArrayList<Reports.AcademicClass>();
    for (var row : rows) {
      var present = number(row, "present_count");
      var partial = number(row, "partial_count");
      var attendance = number(row, "attendance_count");
      var totalHours = decimal(row, "total_hours");
      var consumedHours = decimal(row, "consumed_hours");
      var totalAmount = decimal(row, "total_amount");
      var consumedAmount = decimal(row, "consumed_amount");
      classes.add(
          new Reports.AcademicClass(
              text(row, "id"),
              text(row, "name"),
              text(row, "status"),
              classStatusLabel(text(row, "status")),
              text(row, "teacher_name"),
              number(row, "lesson_count"),
              rate(present + partial, attendance),
              number(row, "student_count"),
              qty(totalHours),
              qty(consumedHours),
              qty(totalHours.subtract(consumedHours)),
              money(totalAmount),
              money(consumedAmount),
              money(totalAmount.subtract(consumedAmount))));
    }
    return classes;
  }

  // endregion

  // region 上课签到缺勤
  /**
   * K15-01 上课/签到/缺勤统计：按日期段、时段与班级铺开，统计截止点 asOf 之后的教学安排不计入。
   *
   * <p>旧系统只按学校与日期汇总考勤状态，这里补人员（教师）与组织（校区、班级）维度，并显式暴露截止点，便于按周中口径复核。
   */
  public Reports.Attendance attendance(
      UUID schoolId,
      String from,
      String to,
      String asOf,
      UUID campusId,
      UUID classId,
      String teacherName) {
    var range = range(from, to, MAX_DAILY_DAYS);
    var cutoff = cutoff(asOf, range);
    var teacher = teacherName == null ? "" : teacherName.trim();
    return read(
        "REPORT_READ",
        schoolId,
        (scope, amountTypes) -> {
          var args = new ArrayList<Object>();
          var sql =
              new StringBuilder(
                      "select x.d,x.period,coalesce(max(x.teacher_name),'') as teacher_name,"
                          + "x.class_name")
                  .append(",count(distinct x.lesson_id) as lesson_count")
                  .append(",count(distinct x.enrollment_id) as enrollment_count")
                  .append(
                      ",count(x.attendance_status) filter (where x.attendance_status='PRESENT') as present_count")
                  .append(
                      ",count(x.attendance_status) filter (where x.attendance_status='PARTIAL') as partial_count")
                  .append(
                      ",count(x.attendance_status) filter (where x.attendance_status='ABSENT') as absent_count")
                  .append(
                      ",count(x.attendance_status) filter (where x.attendance_status='LEAVE') as leave_count")
                  .append(" from (select l.lesson_date as d,")
                  .append(
                      " case when l.starts_at<time '12:00' then '上午' when l.starts_at<time '18:00' then '下午'")
                  .append(
                      " else '晚间' end as period,l.teacher_name,l.id as lesson_id,c.name as class_name")
                  .append(",a.enrollment_id,a.status as attendance_status")
                  .append(" from teaching.lesson l join teaching.class c on c.id=l.class_id")
                  .append(" left join teaching.attendance a on a.lesson_id=l.id")
                  .append(" left join lateral (select r.campus_id from organization.room r")
                  .append(" where r.school_id=c.school_id and r.name=l.room_name")
                  .append(" order by r.active desc,r.id limit 1) rm on true")
                  .append(
                      " where c.school_id=? and l.lesson_date between ? and ? and l.lesson_date<=?")
                  .append(" and l.status not in ('DRAFT','CANCELLED')");
          args.add(schoolId);
          args.add(range.from());
          args.add(range.to());
          args.add(cutoff);
          if (campusId != null) {
            sql.append(" and rm.campus_id=?");
            args.add(campusId);
          }
          if (classId != null) {
            sql.append(" and l.class_id=?");
            args.add(classId);
          }
          if (!teacher.isEmpty()) {
            sql.append(" and l.teacher_name ilike ?");
            args.add("%" + teacher + "%");
          }
          sql.append(") x group by x.d,x.period,x.class_name order by x.d,x.period,x.class_name");
          var names = campusNames(schoolId);
          var campusOfClass = classCampuses(schoolId);
          var rows = new ArrayList<Reports.AttendanceRow>();
          for (var row : app.queryForList(sql.toString(), args.toArray())) {
            var present = number(row, "present_count");
            var partial = number(row, "partial_count");
            var absent = number(row, "absent_count");
            var leave = number(row, "leave_count");
            var className = text(row, "class_name");
            rows.add(
                new Reports.AttendanceRow(
                    text(row, "d") + " " + text(row, "period"),
                    className,
                    text(row, "teacher_name"),
                    campusLabel(names, campusOfClass.get(className)),
                    number(row, "lesson_count"),
                    number(row, "enrollment_count"),
                    present,
                    partial,
                    absent,
                    leave,
                    rate(present + partial, present + partial + absent + leave)));
          }
          var totalArgs = new ArrayList<Object>();
          var totalSql =
              new StringBuilder(
                      "select count(distinct l.id) as lesson_count"
                          + ",count(distinct a.enrollment_id) as enrollment_count")
                  .append(
                      ",count(a.enrollment_id) filter (where a.status='PRESENT') as present_count")
                  .append(
                      ",count(a.enrollment_id) filter (where a.status='PARTIAL') as partial_count")
                  .append(
                      ",count(a.enrollment_id) filter (where a.status='ABSENT') as absent_count")
                  .append(",count(a.enrollment_id) filter (where a.status='LEAVE') as leave_count")
                  .append(" from teaching.lesson l join teaching.class c on c.id=l.class_id")
                  .append(" left join teaching.attendance a on a.lesson_id=l.id")
                  .append(" left join lateral (select r.campus_id from organization.room r")
                  .append(" where r.school_id=c.school_id and r.name=l.room_name")
                  .append(" order by r.active desc,r.id limit 1) rm on true")
                  .append(
                      " where c.school_id=? and l.lesson_date between ? and ? and l.lesson_date<=?")
                  .append(" and l.status not in ('DRAFT','CANCELLED')");
          totalArgs.add(schoolId);
          totalArgs.add(range.from());
          totalArgs.add(range.to());
          totalArgs.add(cutoff);
          if (campusId != null) {
            totalSql.append(" and rm.campus_id=?");
            totalArgs.add(campusId);
          }
          if (classId != null) {
            totalSql.append(" and l.class_id=?");
            totalArgs.add(classId);
          }
          if (!teacher.isEmpty()) {
            totalSql.append(" and l.teacher_name ilike ?");
            totalArgs.add("%" + teacher + "%");
          }
          long lessonCount = 0;
          long enrollmentCount = 0;
          long present = 0;
          long partial = 0;
          long absent = 0;
          long leave = 0;
          for (var row : app.queryForList(totalSql.toString(), totalArgs.toArray())) {
            lessonCount = number(row, "lesson_count");
            enrollmentCount = number(row, "enrollment_count");
            present = number(row, "present_count");
            partial = number(row, "partial_count");
            absent = number(row, "absent_count");
            leave = number(row, "leave_count");
          }
          auditQuery(scope, schoolId, "ATTENDANCE", rows.size(), range);
          return new Reports.Attendance(
              schoolId,
              schoolName(schoolId),
              range.from().toString(),
              range.to().toString(),
              cutoff.toString(),
              campusId,
              classId,
              teacher,
              lessonCount,
              enrollmentCount,
              present,
              partial,
              absent,
              leave,
              rate(present + partial, present + partial + absent + leave),
              rows);
        });
  }

  /** 班级到校区的映射：课次只存教室名，教室归属决定班级所在校区。 */
  private Map<String, String> classCampuses(UUID schoolId) {
    var result = new LinkedHashMap<String, String>();
    for (var row :
        app.queryForList(
            "select distinct c.name as class_name,rm.campus_id"
                + " from teaching.class c join teaching.lesson l on l.class_id=c.id"
                + " join lateral (select r.campus_id from organization.room r"
                + " where r.school_id=c.school_id and r.name=l.room_name"
                + " order by r.active desc,r.id limit 1) rm on true"
                + " where c.school_id=? and rm.campus_id is not null"
                + " order by c.name",
            schoolId)) result.putIfAbsent(text(row, "class_name"), text(row, "campus_id"));
    return result;
  }

  // endregion

  // region 教室安排
  /** K17-01 教室每日安排：按校区 × 日期 × 教室列出课次与占用，供 A4 打印。 */
  public Reports.RoomSchedule roomSchedule(
      UUID schoolId, String from, String to, List<UUID> campusIds) {
    var range = range(from, to, MAX_ROOM_DAYS);
    var wanted = new LinkedHashSet<UUID>();
    if (campusIds != null) for (var id : campusIds) if (id != null) wanted.add(id);
    return read(
        "REPORT_READ",
        schoolId,
        (scope, amountTypes) -> {
          var names = campusNames(schoolId);
          var rooms =
              app.queryForList(
                  "select id,campus_id,name,capacity from organization.room"
                      + " where school_id=? and active order by name",
                  schoolId);
          var args = new ArrayList<Object>();
          var sql =
              new StringBuilder(
                  "select l.lesson_date,coalesce(rm.campus_id,c.school_id) as campus_id"
                      + ",coalesce(l.room_name,'') as room_name,c.name as class_name"
                      + ",l.starts_at,l.ends_at,coalesce(l.teacher_name,'') as teacher_name"
                      + ",coalesce(l.topic,'') as topic,l.status,l.hours"
                      + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                      + " left join lateral (select r.campus_id from organization.room r"
                      + " where r.school_id=c.school_id and r.name=l.room_name"
                      + " order by r.active desc,r.id limit 1) rm on true"
                      + " where c.school_id=? and l.lesson_date between ? and ?"
                      + " and l.status not in ('DRAFT','CANCELLED')");
          args.add(schoolId);
          args.add(range.from());
          args.add(range.to());
          if (!wanted.isEmpty()) {
            sql.append(" and coalesce(rm.campus_id,c.school_id) in (");
            var first = true;
            for (var id : wanted) {
              if (!first) sql.append(",");
              sql.append("?");
              first = false;
              args.add(id);
            }
            sql.append(")");
          }
          sql.append(
              " order by l.lesson_date,coalesce(rm.campus_id,c.school_id),l.starts_at,c.name");
          var lessonsByDay = new LinkedHashMap<String, List<Map<String, Object>>>();
          for (var row : app.queryForList(sql.toString(), args.toArray()))
            lessonsByDay
                .computeIfAbsent(text(row, "lesson_date"), key -> new ArrayList<>())
                .add(row);
          var campusNamesSeen = new LinkedHashSet<String>();
          var days = new ArrayList<Reports.RoomDay>();
          for (var day = range.from(); !day.isAfter(range.to()); day = day.plusDays(1)) {
            var dayText = day.toString();
            var buffered = lessonsByDay.getOrDefault(dayText, List.of());
            var campusOrder = new ArrayList<String>();
            for (var row : buffered) {
              var campusId = text(row, "campus_id");
              var label = campusLabel(names, campusId);
              if (!campusNamesSeen.contains(label)) campusNamesSeen.add(label);
              if (!campusOrder.contains(label)) campusOrder.add(label);
            }
            if (buffered.isEmpty()) {
              // 没有课次的日期也保留一行，打印版面上能直接看到空档。
              days.add(new Reports.RoomDay(dayText, null, "", List.of()));
              continue;
            }
            for (var label : campusOrder) {
              var campusId = campusIdOf(label, names, buffered);
              var roomsOfDay = new ArrayList<Reports.RoomRow>();
              var byRoom = new LinkedHashMap<String, List<Map<String, Object>>>();
              for (var row : buffered) {
                if (!campusLabel(names, text(row, "campus_id")).equals(label)) continue;
                byRoom.computeIfAbsent(text(row, "room_name"), key -> new ArrayList<>()).add(row);
              }
              var ordered = new ArrayList<String>();
              for (var row : rooms)
                if (matchesCampus(row, campusId) && byRoom.containsKey(text(row, "name")))
                  ordered.add(text(row, "name"));
              for (var roomName : byRoom.keySet())
                if (!ordered.contains(roomName)) ordered.add(roomName);
              for (var roomName : ordered) {
                var slots = new ArrayList<Reports.RoomSlot>();
                BigDecimal busy = BigDecimal.ZERO;
                Map<String, Object> roomRow = null;
                for (var row : rooms)
                  if (text(row, "name").equals(roomName) && matchesCampus(row, campusId)) {
                    roomRow = row;
                    break;
                  }
                for (var row : byRoom.get(roomName)) {
                  slots.add(
                      new Reports.RoomSlot(
                          time(row, "starts_at"),
                          time(row, "ends_at"),
                          text(row, "class_name"),
                          text(row, "teacher_name"),
                          text(row, "topic"),
                          lessonStatusLabel(text(row, "status"))));
                  busy = busy.add(decimal(row, "hours"));
                }
                roomsOfDay.add(
                    new Reports.RoomRow(
                        roomRow == null ? null : (UUID) roomRow.get("id"),
                        roomName.isBlank() ? "未指定教室" : roomName,
                        roomRow == null ? null : (Integer) roomRow.get("capacity"),
                        slots.size(),
                        qty(busy),
                        slots));
              }
              days.add(
                  new Reports.RoomDay(
                      dayText,
                      campusId == null || campusId.isBlank() ? null : UUID.fromString(campusId),
                      label,
                      roomsOfDay));
            }
          }
          auditQuery(scope, schoolId, "ROOM", days.size(), range);
          return new Reports.RoomSchedule(
              schoolId,
              schoolName(schoolId),
              range.from().toString(),
              range.to().toString(),
              new ArrayList<>(campusNamesSeen),
              days);
        });
  }

  private static boolean matchesCampus(Map<String, Object> room, String campusId) {
    var value = text(room, "campus_id");
    return campusId == null || campusId.equals(value);
  }

  private static String campusIdOf(
      String label, Map<UUID, String> names, List<Map<String, Object>> rows) {
    for (var row : rows) {
      var value = text(row, "campus_id");
      if (campusLabel(names, value).equals(label)) return value;
    }
    return null;
  }

  // endregion

  /** 报表页的学校与校区范围：只列当前账号在报表资源范围内可读的学校。 */
  public Reports.ReportScope capabilities() {
    actors.requireAction("REPORT_READ");
    var scope = actors.requireResourceScope("REPORT");
    var readable = scope.readableSchoolIds();
    if (readable.isEmpty()) return new Reports.ReportScope(List.of());
    return tx.execute(
        scope.tenantId(),
        () -> {
          var schools = new ArrayList<Reports.SchoolOption>();
          var campuses = new java.util.HashMap<UUID, List<Reports.CampusOption>>();
          for (var row :
              app.queryForList(
                  "select id,school_id,name from organization.unit where kind='CAMPUS'"
                      + " order by name")) {
            var schoolId = (UUID) row.get("school_id");
            if (!readable.contains(schoolId)) continue;
            campuses
                .computeIfAbsent(schoolId, key -> new ArrayList<>())
                .add(new Reports.CampusOption((UUID) row.get("id"), text(row, "name")));
          }
          for (var row :
              app.queryForList(
                  "select id,name from organization.unit where kind='SCHOOL' order by name")) {
            var id = (UUID) row.get("id");
            if (!readable.contains(id)) continue;
            schools.add(
                new Reports.SchoolOption(
                    id, text(row, "name"), campuses.getOrDefault(id, List.of())));
          }
          return new Reports.ReportScope(schools);
        });
  }

  // region 列模板与导出
  /** K22-01 报表列模板：未保存时给出目录默认列，保存后返回各校自定义的顺序、别名与显隐。 */
  public Reports.ColumnTemplate columnTemplate(UUID schoolId, String reportKey) {
    var key = normalizeReportKey(reportKey);
    return read("REPORT_READ", schoolId, (scope, amountTypes) -> templateView(schoolId, key));
  }

  /** 保存列模板：只允许目录内的列，顺序按提交顺序重排。 */
  public Reports.ColumnTemplate saveColumnTemplate(
      UUID schoolId, String reportKey, Reports.TemplateInput input) {
    var key = normalizeReportKey(reportKey);
    var columns = normalizeTemplateColumns(key, input == null ? null : input.columns());
    return write(
        "REPORT_TEMPLATE_MAINTAIN",
        schoolId,
        (scope, amountTypes) -> {
          app.update(
              "insert into report.column_template"
                  + " (tenant_id,school_id,report_key,columns,updated_by)"
                  + " values (?,?,?,?::jsonb,?) on conflict (tenant_id,school_id,report_key)"
                  + " do update set columns=excluded.columns,updated_by=excluded.updated_by,"
                  + " updated_at=current_timestamp,version=report.column_template.version+1",
              scope.tenantId(),
              schoolId,
              key,
              templateJson(columns),
              scope.accountId());
          auditTemplate(scope, schoolId, key, "REPORT_TEMPLATE_SAVED");
          return templateView(schoolId, key);
        });
  }

  /** 删除列模板：回到目录默认列。 */
  public boolean deleteColumnTemplate(UUID schoolId, String reportKey) {
    var key = normalizeReportKey(reportKey);
    return write(
        "REPORT_TEMPLATE_MAINTAIN",
        schoolId,
        (scope, amountTypes) -> {
          var deleted =
              app.update(
                  "delete from report.column_template where tenant_id=? and school_id=? and report_key=?",
                  scope.tenantId(),
                  schoolId,
                  key);
          if (deleted == 0) throw new IllegalArgumentException("该报表还没有自定义列模板");
          auditTemplate(scope, schoolId, key, "REPORT_TEMPLATE_DELETED");
          return true;
        });
  }

  /** 规范化报表条件：非法 JSON 或非法标识立即拒绝，条件随任务快照保存。 */
  public static String normalizeReportParams(String raw) {
    return Params.json(Params.parse(raw));
  }

  /** 导出预览：与导出正文共用同一条取数语句，保证预览行数等于导出行数。 */
  public long rowCount(
      String exportType, UUID schoolId, String from, String to, String reportParams) {
    var key = reportKeyOf(exportType);
    var params = Params.parse(reportParams);
    var range = range(from, to, "ROOM".equals(key) ? MAX_ROOM_DAYS : MAX_DAILY_DAYS);
    return read(
        "REPORT_EXPORT",
        schoolId,
        (scope, amountTypes) ->
            (long) exportRows(key, schoolId, range, params, amountTypes).size());
  }

  /** 生成报表 CSV：列选择与别名来自列模板，超出行数上限按导出框架规则拒绝。 */
  public String exportCsv(
      String exportType,
      UUID schoolId,
      String from,
      String to,
      String reportParams,
      List<String> columns) {
    var key = reportKeyOf(exportType);
    var params = Params.parse(reportParams);
    var range = range(from, to, "ROOM".equals(key) ? MAX_ROOM_DAYS : MAX_DAILY_DAYS);
    return read(
        "REPORT_EXPORT",
        schoolId,
        (scope, amountTypes) -> {
          var rows = exportRows(key, schoolId, range, params, amountTypes);
          CsvExport.requireComplete(rows.size());
          var catalog = ExportColumnCatalog.columns(exportTypeOf(key));
          var selected = columns == null ? new ArrayList<String>() : new ArrayList<>(columns);
          if (selected.isEmpty()) for (var column : catalog) selected.add(column.key());
          var aliases = new LinkedHashMap<String, String>();
          for (var column : templateColumns(schoolId, key))
            aliases.put(column.key(), column.label());
          var positions = new LinkedHashMap<String, Integer>();
          for (var index = 0; index < catalog.size(); index++)
            positions.put(catalog.get(index).key(), index);
          var text = new StringBuilder();
          var first = true;
          for (var columnKey : selected) {
            var column = ExportColumnCatalog.require(exportTypeOf(key), columnKey);
            if (!first) text.append(',');
            text.append(CsvExport.cell(aliases.getOrDefault(columnKey, column.label())));
            first = false;
          }
          text.append('\n');
          for (var row : rows) {
            first = true;
            for (var columnKey : selected) {
              var position = positions.get(columnKey);
              if (!first) text.append(',');
              text.append(
                  CsvExport.cell(
                      position == null || position >= row.size() ? "" : row.get(position)));
              first = false;
            }
            text.append('\n');
          }
          auditExport(scope, schoolId, key, rows.size(), range);
          return text.toString();
        });
  }

  /** 按列模板返回某张报表的有效列（导出表头与前端列选择共用）。 */
  public List<Reports.TemplateColumn> templateColumns(UUID schoolId, String reportKey) {
    var key = normalizeReportKey(reportKey);
    var scope = actors.requireResourceScope("REPORT");
    return tx.execute(scope.tenantId(), () -> effectiveColumns(schoolId, key));
  }

  /** 列模板的取数主体：调用方必须已进入租户事务（行级安全依赖事务内的租户会话变量）。 */
  private List<Reports.TemplateColumn> effectiveColumns(UUID schoolId, String key) {
    var stored = storedTemplates(schoolId).get(key);
    if (stored == null) {
      var defaults = new ArrayList<Reports.TemplateColumn>();
      var index = 0;
      for (var column : ExportColumnCatalog.columns(exportTypeOf(key)))
        defaults.add(new Reports.TemplateColumn(column.key(), column.label(), true, index++));
      return defaults;
    }
    return normalizeTemplateColumns(key, parseTemplate(stored.columns()));
  }

  /** 把列键转成展示标题，应用的列模板别名优先。 */
  public List<String> applyAliases(UUID schoolId, String reportKey, List<String> keys) {
    var key = normalizeReportKey(reportKey);
    var aliases = new LinkedHashMap<String, String>();
    for (var column : templateColumns(schoolId, key)) aliases.put(column.key(), column.label());
    var labels = new ArrayList<String>();
    for (var columnKey : keys) {
      var column = ExportColumnCatalog.require(exportTypeOf(key), columnKey);
      labels.add(aliases.getOrDefault(columnKey, column.label()));
    }
    return labels;
  }

  private Reports.ColumnTemplate templateView(UUID schoolId, String key) {
    var catalog = ExportColumnCatalog.columns(exportTypeOf(key));
    var options = new ArrayList<Reports.ColumnOption>();
    for (var column : catalog)
      options.add(new Reports.ColumnOption(column.key(), column.label(), column.kind().name()));
    var stored = storedTemplates(schoolId).get(key);
    var columns =
        stored == null ? null : normalizeTemplateColumns(key, parseTemplate(stored.columns()));
    if (columns == null) {
      columns = new ArrayList<>();
      var index = 0;
      for (var column : catalog)
        columns.add(new Reports.TemplateColumn(column.key(), column.label(), true, index++));
    }
    return new Reports.ColumnTemplate(
        schoolId,
        key,
        REPORT_NAMES.get(key),
        options,
        columns,
        stored == null ? null : stored.updatedAt());
  }

  private Map<String, StoredTemplate> storedTemplates(UUID schoolId) {
    var result = new LinkedHashMap<String, StoredTemplate>();
    for (var row :
        app.queryForList(
            "select report_key,columns::text as columns,updated_at from report.column_template"
                + " where school_id=?",
            schoolId))
      result.put(
          text(row, "report_key"),
          new StoredTemplate(text(row, "columns"), timestamp(row, "updated_at")));
    return result;
  }

  private List<Reports.TemplateColumn> normalizeTemplateColumns(
      String key, List<Reports.TemplateColumn> input) {
    if (input == null || input.isEmpty()) throw new IllegalArgumentException("至少保留一列");
    var seen = new LinkedHashSet<String>();
    var result = new ArrayList<Reports.TemplateColumn>();
    var order = 0;
    for (var column : input) {
      if (column == null) throw new IllegalArgumentException("报表列不能为空");
      var definition = ExportColumnCatalog.require(exportTypeOf(key), column.key());
      if (!seen.add(column.key())) throw new IllegalArgumentException("报表列不能重复");
      var label =
          column.label() == null || column.label().isBlank()
              ? definition.label()
              : column.label().trim();
      if (label.length() > 24) throw new IllegalArgumentException("列别名不能超过24个字符");
      result.add(new Reports.TemplateColumn(column.key(), label, column.visible(), order++));
    }
    return result;
  }

  private List<Reports.TemplateColumn> parseTemplate(String json) {
    var columns = new ArrayList<Reports.TemplateColumn>();
    try {
      var root = JSON.readTree(json);
      if (root == null || !root.isArray()) return columns;
      for (var node : root) {
        var key = node.path("key").asText("");
        if (key.isBlank()) continue;
        columns.add(
            new Reports.TemplateColumn(
                key,
                node.path("label").asText(""),
                node.path("visible").asBoolean(true),
                node.path("order").asInt(columns.size())));
      }
    } catch (Exception error) {
      throw new IllegalStateException("报表列模板格式不正确", error);
    }
    return columns;
  }

  private static String templateJson(List<Reports.TemplateColumn> columns) {
    var array = JSON.createArrayNode();
    for (var column : columns) {
      var node = JSON.createObjectNode();
      node.put("key", column.key());
      node.put("label", column.label());
      node.put("visible", column.visible());
      node.put("order", column.order());
      array.add(node);
    }
    return array.toString();
  }

  // endregion

  // region 指标取数
  private Map<String, Acc> grid(
      UUID schoolId, Range range, String groupBy, UUID campusId, CodedValueScope amountTypes) {
    var result = new TreeMap<String, Acc>();
    var dimension = groupBy;
    var campusDimension = "CAMPUS".equals(dimension) || "DAY_CAMPUS".equals(dimension);
    if (!campusDimension && campusId == null) {
      // 登记量来自咨询客户，客户没有校区归属，因此只在非校区维度计入。
      var args = new ArrayList<Object>();
      args.add(schoolId);
      args.add(range.from());
      args.add(range.to());
      accumulate(
          result,
          "select "
              + keyExpr(dimension, "c.created_at::date", "null::uuid")
              + " as k,count(*) as v1 from admissions.customer c"
              + " where c.school_id=? and c.created_at::date between ? and ? group by 1",
          args,
          "registeredCount");
    }
    var enrollArgs = new ArrayList<Object>();
    enrollArgs.add(schoolId);
    enrollArgs.add(range.from());
    enrollArgs.add(range.to());
    var enrollSql =
        new StringBuilder(
            "select "
                + keyExpr(dimension, "e.created_at::date", "coalesce(e.campus_id,s.campus_id)")
                + " as k,count(*) as v1 from enrollment.enrollment e"
                + " join archive.student s on s.id=e.student_id"
                + " where e.school_id=? and e.created_at::date between ? and ?");
    if (campusId != null) {
      enrollSql.append(" and coalesce(e.campus_id,s.campus_id)=?");
      enrollArgs.add(campusId);
    }
    enrollSql.append(" group by 1");
    accumulate(result, enrollSql.toString(), enrollArgs, "enrolledCount");

    var receiptArgs = new ArrayList<Object>();
    receiptArgs.add(schoolId);
    receiptArgs.add(range.from());
    receiptArgs.add(range.to());
    var receiptSql =
        new StringBuilder(
            "select "
                + keyExpr(dimension, "r.occurred_on", "s.campus_id")
                + " as k,count(*) as v1,coalesce(sum(r.amount),0) as v2"
                + " from funds.receipt r join archive.student s on s.id=r.student_id"
                + " where r.school_id=? and r.occurred_on between ? and ? and r.status='CONFIRMED'");
    if (campusId != null) {
      receiptSql.append(" and s.campus_id=?");
      receiptArgs.add(campusId);
    }
    receiptSql.append(codedValueFilter("r.purpose", amountTypes, receiptArgs));
    receiptSql.append(" group by 1");
    accumulate(result, receiptSql.toString(), receiptArgs, "receiptCount", "receiptAmount");

    var refundArgs = new ArrayList<Object>();
    refundArgs.add(schoolId);
    refundArgs.add(range.from());
    refundArgs.add(range.to());
    var refundSql =
        new StringBuilder(
            "select "
                + keyExpr(dimension, "f.paid_at::date", "s.campus_id")
                + " as k,count(*) as v1,coalesce(sum(f.amount),0) as v2"
                + " from funds.cash_refund f join archive.student s on s.id=f.student_id"
                + " where f.school_id=? and f.status='PAID' and f.paid_at::date between ? and ?");
    if (campusId != null) {
      refundSql.append(" and s.campus_id=?");
      refundArgs.add(campusId);
    }
    refundSql.append(" group by 1");
    accumulate(result, refundSql.toString(), refundArgs, "refundCount", "refundAmount");

    var lessonArgs = new ArrayList<Object>();
    lessonArgs.add(schoolId);
    lessonArgs.add(range.from());
    lessonArgs.add(range.to());
    var lessonFilter = new StringBuilder();
    if (campusId != null) {
      lessonFilter.append(" and rm.campus_id=?");
      lessonArgs.add(campusId);
    }
    accumulate(
        result,
        "select "
            + keyExpr(dimension, "l.lesson_date", "rm.campus_id")
            + " as k,count(*) as v1 from teaching.lesson l"
            + " join teaching.class c on c.id=l.class_id"
            + roomCampus("c")
            + " where c.school_id=? and l.lesson_date between ? and ?"
            + " and l.status not in ('DRAFT','CANCELLED')"
            + lessonFilter
            + " group by 1",
        lessonArgs,
        "lessonCount");

    var consumptionArgs = new ArrayList<Object>();
    consumptionArgs.add(schoolId);
    consumptionArgs.add(range.from());
    consumptionArgs.add(range.to());
    var consumptionFilter = new StringBuilder();
    if (campusId != null) {
      consumptionFilter.append(" and rm.campus_id=?");
      consumptionArgs.add(campusId);
    }
    accumulate(
        result,
        "select "
            + keyExpr(dimension, "l.lesson_date", "rm.campus_id")
            + " as k,coalesce(sum(k.hours),0) as v1,coalesce(sum(k.amount),0) as v2"
            + " from teaching.consumption k join teaching.lesson l on l.id=k.lesson_id"
            + " join teaching.class c on c.id=l.class_id"
            + roomCampus("c")
            + " where c.school_id=? and l.lesson_date between ? and ?"
            + consumptionFilter
            + " group by 1",
        consumptionArgs,
        "consumptionHours",
        "consumptionAmount");

    var attendanceArgs = new ArrayList<Object>();
    attendanceArgs.add(schoolId);
    attendanceArgs.add(range.from());
    attendanceArgs.add(range.to());
    var attendanceFilter = new StringBuilder();
    if (campusId != null) {
      attendanceFilter.append(" and rm.campus_id=?");
      attendanceArgs.add(campusId);
    }
    accumulate(
        result,
        "select "
            + keyExpr(dimension, "l.lesson_date", "rm.campus_id")
            + " as k,count(*) as v1"
            + ",count(*) filter (where a.status='PRESENT') as v2"
            + ",count(*) filter (where a.status='PARTIAL') as v3"
            + ",count(*) filter (where a.status='ABSENT') as v4"
            + ",count(*) filter (where a.status='LEAVE') as v5"
            + " from teaching.attendance a join teaching.lesson l on l.id=a.lesson_id"
            + " join teaching.class c on c.id=l.class_id"
            + roomCampus("c")
            + " where c.school_id=? and l.lesson_date between ? and ?"
            + attendanceFilter
            + " group by 1",
        attendanceArgs,
        "attendanceCount",
        "presentCount",
        "partialCount",
        "absentCount",
        "leaveCount");

    activeStudents(result, schoolId, range, dimension, campusId);
    return result;
  }

  /** 教室名到校区的关联：课次只存教室名，占用学校范围内的同名教室。 */
  private static String roomCampus(String classAlias) {
    return " left join lateral (select r.campus_id from organization.room r where r.school_id="
        + classAlias
        + ".school_id and r.name=l.room_name order by r.active desc,r.id limit 1) rm on true";
  }

  /** 在读学员：按天生成日期序列逐日统计在班人数，非日粒度取统计截止日的快照。 */
  private void activeStudents(
      Map<String, Acc> result, UUID schoolId, Range range, String dimension, UUID campusId) {
    var args = new ArrayList<Object>();
    var sql = new StringBuilder();
    var campusExpression = "coalesce(e.campus_id,s.campus_id)";
    if ("DAY".equals(dimension) || "DAY_CAMPUS".equals(dimension)) {
      sql.append("select " + keyExpr(dimension, "d.d::date", campusExpression) + " as k");
      sql.append(
          ",count(distinct e.student_id) as v1 from generate_series(?::date,?::date,interval '1 day') d");
      sql.append(" join enrollment.enrollment e on e.status='ACTIVE'");
      sql.append(" and coalesce(e.approved_at,e.created_at)::date<=d.d::date");
      sql.append(" join archive.student s on s.id=e.student_id");
      sql.append(" join teaching.enrollment_class ec on ec.enrollment_id=e.id and ec.active");
      sql.append(" join teaching.class c on c.id=ec.class_id");
      sql.append(" where c.school_id=? and (ec.left_on is null or ec.left_on>d.d::date)");
      args.add(range.from());
      args.add(range.to());
      args.add(schoolId);
    } else {
      var key = keyExpr(dimension, "?::date", campusExpression);
      sql.append("select " + key + " as k");
      sql.append(",count(distinct e.student_id) as v1 from enrollment.enrollment e");
      sql.append(" join archive.student s on s.id=e.student_id");
      sql.append(" join teaching.enrollment_class ec on ec.enrollment_id=e.id and ec.active");
      sql.append(" join teaching.class c on c.id=ec.class_id");
      sql.append(" where c.school_id=? and e.status='ACTIVE'");
      sql.append(" and coalesce(e.approved_at,e.created_at)::date<=?");
      sql.append(" and (ec.left_on is null or ec.left_on>?)");
      // 键表达式只在按日/按月分组时占位，学校与校区维度不消耗日期参数。
      if (key.contains("?::date")) args.add(range.to());
      args.add(schoolId);
      args.add(range.to());
      args.add(range.to());
    }
    if (campusId != null) {
      sql.append(" and " + campusExpression + "=?");
      args.add(campusId);
    }
    sql.append(" group by 1");
    accumulate(result, sql.toString(), args, "activeStudentCount");
  }

  private void accumulate(
      Map<String, Acc> result, String sql, List<Object> args, String... metrics) {
    for (var row : app.queryForList(sql, args.toArray())) {
      var acc = result.computeIfAbsent(text(row, "k"), key -> new Acc());
      for (var index = 0; index < metrics.length; index++)
        acc.set(metrics[index], row.get("v" + (index + 1)));
    }
  }

  private static String keyExpr(String dimension, String dateExpr, String campusExpr) {
    var campus = "coalesce((" + campusExpr + ")::text,'')";
    return switch (dimension) {
      case "SCHOOL" -> "''";
      case "DAY" -> "(" + dateExpr + ")::text";
      case "MONTH" -> "to_char(" + dateExpr + ",'YYYY-MM')";
      case "CAMPUS" -> campus;
      case "DAY_CAMPUS" -> "(" + dateExpr + ")::text||'|'||" + campus;
      default -> throw new IllegalArgumentException("不支持的分组维度");
    };
  }

  private static String codedValueFilter(String column, CodedValueScope scope, List<Object> args) {
    if (scope == null || scope.unrestricted()) return "";
    if (scope.itemCodes().isEmpty()) return " and false";
    var text = new StringBuilder(" and " + column + " in (");
    var first = true;
    for (var code : new TreeSet<>(scope.itemCodes())) {
      if (!first) text.append(',');
      text.append('?');
      first = false;
      args.add(code);
    }
    return text.append(')').toString();
  }

  private static Reports.Metrics metrics(Acc acc) {
    return acc == null ? zero() : acc.view();
  }

  private static Reports.Metrics zero() {
    return new Reports.Metrics(0, 0, 0, "0.00", 0, "0.00", 0, "0.00", "0.00", 0, 0, 0, 0, 0, 0);
  }

  private static Acc total(Map<String, Acc> grid) {
    var sum = new Acc();
    for (var acc : grid.values()) sum.merge(acc);
    return sum;
  }

  /** 合计行：按学校维度重取一遍，避免按日分组的在读学员被逐日累加放大。 */
  private Acc snapshotTotals(
      UUID schoolId, Range range, UUID campusId, CodedValueScope amountTypes) {
    return total(grid(schoolId, range, "SCHOOL", campusId, amountTypes));
  }

  /** 指标累加器：一次查询的多列结果按指标名落位，避免反复建临时对象。 */
  private static final class Acc {
    long registered;
    long enrolled;
    long receiptCount;
    long refundCount;
    long lessonCount;
    long attendance;
    long present;
    long partial;
    long absent;
    long leave;
    long activeStudents;
    BigDecimal receiptAmount = BigDecimal.ZERO;
    BigDecimal refundAmount = BigDecimal.ZERO;
    BigDecimal consumptionHours = BigDecimal.ZERO;
    BigDecimal consumptionAmount = BigDecimal.ZERO;

    void set(String metric, Object value) {
      switch (metric) {
        case "registeredCount" -> registered = asLong(value);
        case "enrolledCount" -> enrolled = asLong(value);
        case "receiptCount" -> receiptCount = asLong(value);
        case "receiptAmount" -> receiptAmount = asMoney(value);
        case "refundCount" -> refundCount = asLong(value);
        case "refundAmount" -> refundAmount = asMoney(value);
        case "lessonCount" -> lessonCount = asLong(value);
        case "consumptionHours" -> consumptionHours = asMoney(value);
        case "consumptionAmount" -> consumptionAmount = asMoney(value);
        case "attendanceCount" -> attendance = asLong(value);
        case "presentCount" -> present = asLong(value);
        case "partialCount" -> partial = asLong(value);
        case "absentCount" -> absent = asLong(value);
        case "leaveCount" -> leave = asLong(value);
        case "activeStudentCount" -> activeStudents = asLong(value);
        default -> throw new IllegalArgumentException("未知指标：" + metric);
      }
    }

    void merge(Acc other) {
      registered += other.registered;
      enrolled += other.enrolled;
      receiptCount += other.receiptCount;
      refundCount += other.refundCount;
      lessonCount += other.lessonCount;
      attendance += other.attendance;
      present += other.present;
      partial += other.partial;
      absent += other.absent;
      leave += other.leave;
      activeStudents += other.activeStudents;
      receiptAmount = receiptAmount.add(other.receiptAmount);
      refundAmount = refundAmount.add(other.refundAmount);
      consumptionHours = consumptionHours.add(other.consumptionHours);
      consumptionAmount = consumptionAmount.add(other.consumptionAmount);
    }

    Reports.Metrics view() {
      return new Reports.Metrics(
          registered,
          enrolled,
          receiptCount,
          money(receiptAmount),
          refundCount,
          money(refundAmount),
          lessonCount,
          qty(consumptionHours),
          money(consumptionAmount),
          attendance,
          present,
          partial,
          absent,
          leave,
          activeStudents);
    }
  }

  // endregion

  // region 导出行与下钻
  private List<List<String>> exportRows(
      String key, UUID schoolId, Range range, Params params, CodedValueScope amountTypes) {
    var rows = new ArrayList<List<String>>();
    switch (key) {
      case "DAILY" -> {
        var grid = grid(schoolId, range, "DAY_CAMPUS", params.campusId(), amountTypes);
        var names = campusNames(schoolId);
        for (var entry : grid.entrySet()) {
          var text = entry.getKey();
          var split = text.indexOf('|');
          var day = split < 0 ? text : text.substring(0, split);
          var campus = split < 0 ? "" : text.substring(split + 1);
          var cells = new ArrayList<String>();
          cells.add(day);
          cells.add(campusLabel(names, campus));
          cells.addAll(metricCells(entry.getValue()));
          rows.add(cells);
        }
      }
      case "SUMMARY" -> {
        var dimension = normalizeGroupBy(params.groupBy());
        var grid = grid(schoolId, range, dimension, params.campusId(), amountTypes);
        var names = campusNames(schoolId);
        var name = schoolName(schoolId);
        for (var entry : grid.entrySet()) {
          var cells = new ArrayList<String>();
          cells.add(labelOf(dimension, entry.getKey(), names, name));
          cells.addAll(metricCells(entry.getValue()));
          rows.add(cells);
        }
      }
      case "ACADEMIC" -> {
        var overview =
            academicOverview(
                schoolId, range.from().toString(), range.to().toString(), params.campusId());
        for (var item : overview.classes()) {
          var cells = new ArrayList<String>();
          cells.add(item.className());
          cells.add(item.statusLabel());
          cells.add(item.teacherName());
          cells.add(Long.toString(item.lessonCount()));
          cells.add(item.attendanceRate());
          cells.add(Long.toString(item.studentCount()));
          cells.add(item.totalHours());
          cells.add(item.consumedHours());
          cells.add(item.hoursBalance());
          cells.add(item.totalAmount());
          cells.add(item.consumedAmount());
          cells.add(item.amountBalance());
          rows.add(cells);
        }
      }
      case "ATTENDANCE" -> {
        var report =
            attendance(
                schoolId,
                range.from().toString(),
                range.to().toString(),
                params.asOf(),
                params.campusId(),
                params.classId(),
                params.teacherName());
        for (var item : report.rows()) {
          var cells = new ArrayList<String>();
          cells.add(item.period());
          cells.add(item.className());
          cells.add(item.teacherName());
          cells.add(item.campusName());
          cells.add(Long.toString(item.lessonCount()));
          cells.add(Long.toString(item.enrollmentCount()));
          cells.add(Long.toString(item.presentCount()));
          cells.add(Long.toString(item.partialCount()));
          cells.add(Long.toString(item.absentCount()));
          cells.add(Long.toString(item.leaveCount()));
          cells.add(item.attendanceRate());
          rows.add(cells);
        }
      }
      case "ROOM" -> {
        var schedule = roomSchedule(schoolId, range.from().toString(), range.to().toString(), null);
        for (var day : schedule.days())
          for (var room : day.rooms())
            for (var slot : room.slots()) {
              var cells = new ArrayList<String>();
              cells.add(day.day());
              cells.add(day.campusName());
              cells.add(room.roomName());
              cells.add(slot.startsAt());
              cells.add(slot.endsAt());
              cells.add(slot.className());
              cells.add(slot.teacherName());
              cells.add(slot.topic());
              cells.add(slot.status());
              rows.add(cells);
            }
      }
      default -> throw new IllegalArgumentException("不支持的报表类型");
    }
    return rows;
  }

  private static List<String> metricCells(Acc acc) {
    var cells = new ArrayList<String>();
    cells.add(Long.toString(acc.registered));
    cells.add(Long.toString(acc.enrolled));
    cells.add(Long.toString(acc.receiptCount));
    cells.add(money(acc.receiptAmount));
    cells.add(Long.toString(acc.refundCount));
    cells.add(money(acc.refundAmount));
    cells.add(Long.toString(acc.lessonCount));
    cells.add(qty(acc.consumptionHours));
    cells.add(money(acc.consumptionAmount));
    cells.add(Long.toString(acc.attendance));
    cells.add(Long.toString(acc.present));
    cells.add(Long.toString(acc.partial));
    cells.add(Long.toString(acc.absent));
    cells.add(Long.toString(acc.leave));
    cells.add(Long.toString(acc.activeStudents));
    return cells;
  }

  /** 下钻明细：每个指标一条取数语句，最后统一按分组键过滤并分页。 */
  private DetailQuery detailQuery(
      UUID schoolId,
      Range range,
      String dimension,
      String groupKey,
      String metric,
      CodedValueScope amountTypes) {
    var args = new ArrayList<Object>();
    args.add(schoolId);
    args.add(range.from());
    args.add(range.to());
    var base =
        switch (metric) {
          case "registeredCount" ->
              "select c.created_at::date::text as occurred_on,'' as student_no,c.name as student_name"
                  + ",'' as class_name,'登记' as description,0::numeric as amount,1::bigint as quantity,"
                  + keyExpr(dimension, "c.created_at::date", "null::uuid")
                  + " as k from admissions.customer c where c.school_id=?"
                  + " and c.created_at::date between ? and ?";
          case "enrolledCount" ->
              "select e.created_at::date::text as occurred_on,s.student_no,s.name as student_name"
                  + ",'' as class_name,'报名' as description,e.price as amount,1::bigint as quantity,"
                  + keyExpr(dimension, "e.created_at::date", "coalesce(e.campus_id,s.campus_id)")
                  + " as k from enrollment.enrollment e join archive.student s on s.id=e.student_id"
                  + " where e.school_id=? and e.created_at::date between ? and ?";
          case "receiptCount", "receiptAmount" ->
              "select r.occurred_on::text as occurred_on,s.student_no,s.name as student_name"
                  + ",'' as class_name,'收款' as description,r.amount,1::bigint as quantity,"
                  + keyExpr(dimension, "r.occurred_on", "s.campus_id")
                  + " as k from funds.receipt r join archive.student s on s.id=r.student_id"
                  + " where r.school_id=? and r.occurred_on between ? and ? and r.status='CONFIRMED'";
          case "refundCount", "refundAmount" ->
              "select f.paid_at::date::text as occurred_on,s.student_no,s.name as student_name"
                  + ",'' as class_name,'退费' as description,f.amount,1::bigint as quantity,"
                  + keyExpr(dimension, "f.paid_at::date", "s.campus_id")
                  + " as k from funds.cash_refund f join archive.student s on s.id=f.student_id"
                  + " where f.school_id=? and f.status='PAID' and f.paid_at::date between ? and ?";
          case "lessonCount" ->
              "select l.lesson_date::text as occurred_on,'' as student_no,'' as student_name"
                  + ",c.name as class_name,coalesce(l.topic,'') as description,0::numeric as amount,1::bigint as quantity,"
                  + keyExpr(dimension, "l.lesson_date", "rm.campus_id")
                  + " as k from teaching.lesson l join teaching.class c on c.id=l.class_id"
                  + roomCampus("c")
                  + " where c.school_id=? and l.lesson_date between ? and ?"
                  + " and l.status not in ('DRAFT','CANCELLED')";
          case "consumptionHours", "consumptionAmount" ->
              "select l.lesson_date::text as occurred_on,s.student_no,s.name as student_name"
                  + ",c.name as class_name,k2.hours::text||'课时' as description,k2.amount,1::bigint as quantity,"
                  + keyExpr(dimension, "l.lesson_date", "rm.campus_id")
                  + " as k from teaching.consumption k2 join teaching.lesson l on l.id=k2.lesson_id"
                  + " join teaching.class c on c.id=l.class_id"
                  + " join enrollment.enrollment e on e.id=k2.enrollment_id"
                  + " join archive.student s on s.id=e.student_id"
                  + roomCampus("c")
                  + " where c.school_id=? and l.lesson_date between ? and ?";
          case "attendanceCount", "presentCount", "partialCount", "absentCount", "leaveCount" ->
              "select l.lesson_date::text as occurred_on,s.student_no,s.name as student_name"
                  + ",c.name as class_name,a.status as description,0::numeric as amount,1::bigint as quantity,"
                  + keyExpr(dimension, "l.lesson_date", "rm.campus_id")
                  + " as k from teaching.attendance a join teaching.lesson l on l.id=a.lesson_id"
                  + " join teaching.class c on c.id=l.class_id"
                  + " join enrollment.enrollment e on e.id=a.enrollment_id"
                  + " join archive.student s on s.id=e.student_id"
                  + roomCampus("c")
                  + " where c.school_id=? and l.lesson_date between ? and ?";
          case "activeStudentCount" ->
              "select ?::date::text as occurred_on,s.student_no,s.name as student_name"
                  + ",c.name as class_name,'在读' as description,0::numeric as amount,1::bigint as quantity,"
                  + keyExpr(dimension, "?::date", "coalesce(e.campus_id,s.campus_id)")
                  + " as k from enrollment.enrollment e join archive.student s on s.id=e.student_id"
                  + " join teaching.enrollment_class ec on ec.enrollment_id=e.id and ec.active"
                  + " join teaching.class c on c.id=ec.class_id"
                  + " where c.school_id=? and e.status='ACTIVE'"
                  + " and coalesce(e.approved_at,e.created_at)::date<=?"
                  + " and (ec.left_on is null or ec.left_on>?)";
          default -> throw new IllegalArgumentException("不支持的指标");
        };
    if ("activeStudentCount".equals(metric)) {
      args.clear();
      args.add(range.to());
      args.add(range.to());
      args.add(schoolId);
      args.add(range.to());
      args.add(range.to());
    }
    var filtered = base;
    if ("receiptCount".equals(metric) || "receiptAmount".equals(metric))
      filtered += codedValueFilter("r.purpose", amountTypes, args);
    args.add(groupKey);
    var sql =
        "select t.occurred_on,t.student_no,t.student_name,t.class_name,t.description,t.amount,t.quantity"
            + " from ("
            + filtered
            + ") t where t.k=? order by t.occurred_on desc,t.student_no";
    return new DetailQuery(sql, args);
  }

  private long count(DetailQuery detail) {
    var total =
        app.queryForObject(
            "select count(*) from (" + detail.sql() + ") t", Long.class, detail.args().toArray());
    return total == null ? 0 : total;
  }

  private static Object[] append(List<Object> args, Object... extra) {
    var merged = new ArrayList<Object>(args);
    merged.addAll(List.of(extra));
    return merged.toArray();
  }

  // endregion

  // region 基础设施
  private interface Work<T> {
    T apply(ResourceScope scope, CodedValueScope amountTypes);
  }

  /** 报表读写的统一入口：动作授权 + 学校范围 + 金额类型范围在同一事务内复核。 */
  private <T> T read(String action, UUID schoolId, Work<T> work) {
    return run(action, schoolId, work);
  }

  private <T> T write(String action, UUID schoolId, Work<T> work) {
    return run(action, schoolId, work);
  }

  /** 报表动作白名单：只允许这三个动作进入取数，避免上游传入任意动作码。 */
  private Actor actorOf(String action) {
    return switch (action) {
      case "REPORT_READ" -> actors.requireAction("REPORT_READ");
      case "REPORT_EXPORT" -> actors.requireAction("REPORT_EXPORT");
      case "REPORT_TEMPLATE_MAINTAIN" -> actors.requireAction("REPORT_TEMPLATE_MAINTAIN");
      default -> throw new IllegalArgumentException("不支持的报表动作：" + action);
    };
  }

  private Actor actorAt(String action) {
    return switch (action) {
      case "REPORT_READ" -> actors.requireActionInTransaction("REPORT_READ");
      case "REPORT_EXPORT" -> actors.requireActionInTransaction("REPORT_EXPORT");
      case "REPORT_TEMPLATE_MAINTAIN" ->
          actors.requireActionInTransaction("REPORT_TEMPLATE_MAINTAIN");
      default -> throw new IllegalArgumentException("不支持的报表动作：" + action);
    };
  }

  private <T> T run(String action, UUID schoolId, Work<T> work) {
    var actor = actorOf(action);
    requireSchool(actor, schoolId);
    var scope = actors.requireResourceScope("REPORT");
    return tx.execute(
        actor.tenantId(),
        () -> {
          actorAt(action);
          var inside = actors.requireResourceScopeInTransaction("REPORT");
          requireSchool(inside.reader(), schoolId);
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, action, false);
          return work.apply(inside, amountTypes);
        });
  }

  private static void requireSchool(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的统计报表权限");
  }

  private static Range range(String from, String to, int maxDays) {
    if (from == null || from.isBlank() || to == null || to.isBlank())
      throw new IllegalArgumentException("开始日期与结束日期必填");
    LocalDate start;
    LocalDate end;
    try {
      start = LocalDate.parse(from.trim());
      end = LocalDate.parse(to.trim());
    } catch (RuntimeException error) {
      throw new IllegalArgumentException("日期格式必须为 YYYY-MM-DD");
    }
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(start, end) + 1 > maxDays)
      throw new IllegalArgumentException("日期范围不能超过" + maxDays + "天");
    return new Range(start, end);
  }

  private static LocalDate cutoff(String asOf, Range range) {
    if (asOf == null || asOf.isBlank()) return range.to();
    LocalDate value;
    try {
      value = LocalDate.parse(asOf.trim());
    } catch (RuntimeException error) {
      throw new IllegalArgumentException("统计截止日格式必须为 YYYY-MM-DD");
    }
    if (value.isBefore(range.from())) return range.from();
    if (value.isAfter(range.to())) return range.to();
    return value;
  }

  private void auditQuery(ResourceScope scope, UUID schoolId, String key, long rows, Range range) {
    recordEvent("REPORT_QUERIED", scope, schoolId, key, rows, range);
  }

  private void auditExport(ResourceScope scope, UUID schoolId, String key, long rows, Range range) {
    recordEvent("REPORT_EXPORTED", scope, schoolId, key, rows, range);
  }

  private void recordEvent(
      String action, ResourceScope scope, UUID schoolId, String key, long rows, Range range) {
    app.update(
        "insert into audit.query_event"
            + " (tenant_id,actor_id,school_id,action,domain,row_count,range_from,range_to,trace_id)"
            + " values (?,?,?,?,?,?,?::date::timestamptz,?::date::timestamptz,?)",
        scope.tenantId(),
        scope.accountId(),
        schoolId,
        action,
        key,
        rows,
        range.from().toString(),
        range.to().toString(),
        traceId());
  }

  private void auditTemplate(ResourceScope scope, UUID schoolId, String key, String action) {
    app.update(
        "insert into audit.business_event"
            + " (tenant_id,actor_id,action,resource_id,school_id,old_name,new_name)"
            + " values (?,?,?,uuidv7(),?,null,?)",
        scope.tenantId(),
        scope.accountId(),
        action,
        schoolId,
        REPORT_NAMES.get(key));
  }

  private static UUID traceId() {
    return Optional.ofNullable(RequestTrace.id()).orElseGet(UUID::randomUUID);
  }

  private Map<UUID, String> campusNames(UUID schoolId) {
    var names = new LinkedHashMap<UUID, String>();
    for (var row :
        app.queryForList(
            "select id,name from organization.unit where school_id=? and kind='CAMPUS' order by name",
            schoolId)) names.put((UUID) row.get("id"), text(row, "name"));
    return names;
  }

  private String schoolName(UUID schoolId) {
    var name =
        app.queryForObject(
            "select name from organization.unit where id=? and kind='SCHOOL'",
            String.class,
            schoolId);
    return name == null ? "" : name;
  }

  private static List<String> sortedCampusKeys(Collection<String> keys, Map<UUID, String> names) {
    var sorted = new ArrayList<String>(keys);
    sorted.sort(Comparator.comparing((String key) -> campusLabel(names, key)));
    return sorted;
  }

  /** 校区键可能是空串（未指定校区）；标签统一在这里给出中文名。 */
  private static String campusLabel(Map<UUID, String> names, String campusId) {
    if (campusId == null || campusId.isBlank()) return "未指定校区";
    UUID id;
    try {
      id = UUID.fromString(campusId);
    } catch (RuntimeException error) {
      return "未知校区";
    }
    return names.getOrDefault(id, "未知校区");
  }

  private static String labelOf(
      String dimension, String key, Map<UUID, String> names, String schoolName) {
    return switch (dimension) {
      case "SCHOOL" -> schoolName;
      case "CAMPUS" -> campusLabel(names, key);
      case "DAY_CAMPUS" -> {
        var split = key.indexOf('|');
        yield split < 0
            ? key
            : key.substring(0, split) + " " + campusLabel(names, key.substring(split + 1));
      }
      default -> key;
    };
  }

  private static String normalizeGroupBy(String groupBy) {
    if (groupBy == null || groupBy.isBlank()) return "SCHOOL";
    var value = groupBy.trim().toUpperCase(Locale.ROOT);
    if (!GROUP_BYS.contains(value)) throw new IllegalArgumentException("不支持的分组维度");
    return value;
  }

  private static String normalizeModule(String module) {
    if (module == null || module.isBlank()) return "";
    var value = module.trim().toUpperCase(Locale.ROOT);
    if (!MODULE_METRICS.containsKey(value)) throw new IllegalArgumentException("不支持的报表模块");
    return value;
  }

  private static String classStatusLabel(String status) {
    return switch (status == null ? "" : status) {
      case "DRAFT" -> "草稿";
      case "ACTIVE" -> "招生中";
      case "STARTED" -> "开课中";
      case "CLOSED" -> "已结班";
      case "CANCELED" -> "已取消";
      default -> status;
    };
  }

  private static String lessonStatusLabel(String status) {
    return switch (status == null ? "" : status) {
      case "DRAFT" -> "草稿";
      case "PUBLISHED" -> "已排课";
      case "CONFIRMED" -> "已确认";
      case "CLOSED" -> "已结课";
      case "CANCELLED" -> "已取消";
      default -> status;
    };
  }

  private static String text(Map<String, Object> row, String column) {
    var value = row.get(column);
    return value == null ? "" : String.valueOf(value);
  }

  private static String text(ResultSet rs, int index) {
    try {
      var value = rs.getString(index);
      return value == null ? "" : value;
    } catch (Exception error) {
      throw new IllegalStateException("读取查询结果失败", error);
    }
  }

  private static long number(Map<String, Object> row, String column) {
    return asLong(row.get(column));
  }

  private static long asLong(Object value) {
    if (value == null) return 0;
    if (value instanceof Number number) return number.longValue();
    return Long.parseLong(value.toString());
  }

  private static BigDecimal decimal(Map<String, Object> row, String column) {
    return asMoney(row.get(column));
  }

  private static BigDecimal asMoney(Object value) {
    if (value == null) return BigDecimal.ZERO;
    if (value instanceof BigDecimal decimal) return decimal;
    return new BigDecimal(value.toString());
  }

  private static Instant timestamp(Map<String, Object> row, String column) {
    var value = row.get(column);
    if (value instanceof java.sql.Timestamp stamp) return stamp.toInstant();
    if (value instanceof java.time.OffsetDateTime time) return time.toInstant();
    if (value instanceof Instant instant) return instant;
    return null;
  }

  private static String time(Map<String, Object> row, String column) {
    return time(row.get(column));
  }

  private static String time(Object value) {
    if (value == null) return "";
    var text = String.valueOf(value);
    return text.length() >= 5 ? text.substring(0, 5) : text;
  }

  private static String money(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value)
        .setScale(2, RoundingMode.HALF_UP)
        .toPlainString();
  }

  private static String qty(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value)
        .setScale(2, RoundingMode.HALF_UP)
        .toPlainString();
  }

  private static String rate(long numerator, long denominator) {
    if (denominator <= 0) return "";
    return BigDecimal.valueOf(numerator)
            .multiply(BigDecimal.valueOf(100))
            .divide(BigDecimal.valueOf(denominator), 2, RoundingMode.HALF_UP)
            .toPlainString()
        + "%";
  }

  // endregion

  private record Range(LocalDate from, LocalDate to) {}

  private record StoredTemplate(String columns, Instant updatedAt) {}

  private record DetailQuery(String sql, List<Object> args) {}

  /** 报表查询条件：随导出任务快照保存，重试不丢条件。 */
  record Params(UUID campusId, UUID classId, String teacherName, String asOf, String groupBy) {
    static Params parse(String raw) {
      if (raw == null || raw.isBlank()) return new Params(null, null, "", "", "SCHOOL");
      try {
        var node = JSON.readTree(raw);
        return new Params(
            uuid(node.path("campusId").asText(null)),
            uuid(node.path("classId").asText(null)),
            node.path("teacherName").asText(""),
            node.path("asOf").asText(""),
            node.path("groupBy").asText("SCHOOL"));
      } catch (Exception error) {
        throw new IllegalArgumentException("报表查询条件格式不正确", error);
      }
    }

    static String json(Params params) {
      if (params == null) return "";
      var node = JSON.createObjectNode();
      if (params.campusId() != null) node.put("campusId", params.campusId().toString());
      if (params.classId() != null) node.put("classId", params.classId().toString());
      if (!params.teacherName().isBlank()) node.put("teacherName", params.teacherName());
      if (!params.asOf().isBlank()) node.put("asOf", params.asOf());
      node.put("groupBy", params.groupBy());
      return node.toString();
    }

    private static UUID uuid(String value) {
      if (value == null || value.isBlank()) return null;
      try {
        return UUID.fromString(value.trim());
      } catch (RuntimeException error) {
        throw new IllegalArgumentException("报表查询条件中的标识格式不正确");
      }
    }
  }
}
