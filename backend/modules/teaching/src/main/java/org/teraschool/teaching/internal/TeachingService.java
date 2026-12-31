package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.approval.api.ApprovalGate;
import org.teraschool.archive.api.PortalRecipients;
import org.teraschool.archive.api.PortalRecipients.ReminderBinding;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.AdmissionGate.Checkpoint;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentQueries;
import org.teraschool.finance.api.DifferenceLedger;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.DataDictionaries;
import org.teraschool.organization.api.RoomTeachingAccess;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.product.api.ClassModelAccess;
import org.teraschool.product.api.CurriculumAccess;
import org.teraschool.product.api.PriceAccess;
import org.teraschool.teaching.api.*;

/**
 * * 班级、课次、考勤与课次消费的完整用例。 * *
 *
 * <p>课次生命周期：草稿 → 发布 → 授课确认（含考勤）→ 关闭。关闭是消费与课时的唯一固化点：同一报名×课次只 *
 * 允许一条消费，重复关闭会被状态与唯一索引双重阻止。消费金额按报名冻结的单价与课时计算（模式 1 平均价格）， 不重新读取当前价格。
 */
@Service
public class TeachingService implements TeachingQueries, TeachingCommands, ConsumptionAccess {
  private static final java.util.regex.Pattern HOURS =
      java.util.regex.Pattern.compile("\\d{1,6}(\\.\\d{1,2})?");
  private static final Set<String> ATTENDANCE =
      Set.of("PRESENT", "LATE", "ABSENT", "LEAVE", "PARTIAL");

  /** 考勤来源：DEVICE 只预留枚举，硬件对接前一律拒绝写入。 */
  private static final Set<String> ATTENDANCE_SOURCES = Set.of("ADMIN", "MANUAL", "DEVICE");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final RoomTeachingAccess roomAccess;
  private final DataDictionaries dictionaries;
  private final org.teraschool.enrollment.api.GroupReplacement groupReplacement;
  private final EnrollmentAccess enrollments;
  private final EnrollmentQueries enrollmentQueries;
  private final CurriculumAccess curricula;
  private final ClassModelAccess classModels;
  private final StudentAccess students;
  private final PortalRecipients portalRecipients;
  private final ApprovalGate approvals;
  private final PeriodGate periods;
  private final PriceAccess prices;
  private final DifferenceLedger differences;
  private final TeachingLookups lookups;
  private final TeachingReporting reporting;
  private final TeachingAdmission admission;
  private final LessonExceptions exceptions;
  private final LessonPricing pricing;
  private final TeachingNotices notices;
  private final TeacherCourseEligibility eligibility;
  private final SchedulingConstraints schedulingConstraints;
  private final TeachingClock clock;
  private final ExternalWritebacks writebacks;
  private final org.teraschool.organization.api.Supervision supervision;

  public TeachingService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      RoomTeachingAccess roomAccess,
      DataDictionaries dictionaries,
      org.teraschool.enrollment.api.GroupReplacement groupReplacement,
      EnrollmentAccess enrollments,
      EnrollmentQueries enrollmentQueries,
      CurriculumAccess curricula,
      ClassModelAccess classModels,
      StudentAccess students,
      PortalRecipients portalRecipients,
      ApprovalGate approvals,
      PeriodGate periods,
      PriceAccess prices,
      DifferenceLedger differences,
      TeachingLookups lookups,
      TeachingReporting reporting,
      TeachingAdmission admission,
      LessonExceptions exceptions,
      LessonPricing pricing,
      TeachingNotices notices,
      TeacherCourseEligibility eligibility,
      SchedulingConstraints schedulingConstraints,
      TeachingClock clock,
      ExternalWritebacks writebacks,
      org.teraschool.organization.api.Supervision supervision) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.roomAccess = roomAccess;
    this.dictionaries = dictionaries;
    this.groupReplacement = groupReplacement;
    this.enrollments = enrollments;
    this.enrollmentQueries = enrollmentQueries;
    this.curricula = curricula;
    this.classModels = classModels;
    this.students = students;
    this.portalRecipients = portalRecipients;
    this.approvals = approvals;
    this.periods = periods;
    this.prices = prices;
    this.differences = differences;
    this.lookups = lookups;
    this.reporting = reporting;
    this.admission = admission;
    this.exceptions = exceptions;
    this.pricing = pricing;
    this.notices = notices;
    this.eligibility = eligibility;
    this.schedulingConstraints = schedulingConstraints;
    this.clock = clock;
    this.writebacks = writebacks;
    this.supervision = supervision;
  } // ---------------------------------------------------------------- 查询

  @Override
  public TeachingCapabilities capabilities() {
    if (!actors.permissions().grantedActions().contains("TEACHING_READ")) {
      actors.requireAction("TEACHING_SELF_READ");
      return new TeachingCapabilities(
          false, true, false, false, false, false, false, false, List.of());
    }
    var scope = actors.requireResourceScope("TEACHING");
    var attendanceSchools = schoolsOf("ATTENDANCE_RECORD");
    var closeSchools = schoolsOf("LESSON_CLOSE");
    var reviewSchools = schoolsOf("CLASS_REVIEW");
    var lifecycleSchools = schoolsOf("CLASS_LIFECYCLE");
    var copySchools = schoolsOf("CLASS_COPY");
    if (scope.readableSchoolIds().isEmpty())
      return new TeachingCapabilities(
          true, true, false, false, false, false, false, false, List.of());
    return tx.execute(
        scope.tenantId(),
        () -> {
          var names = schools.names(scope.readableSchoolIds());
          var options =
              scope.readableSchoolIds().stream()
                  .filter(names::containsKey)
                  .sorted(
                      Comparator.comparing((UUID key) -> names.get(key)).thenComparing(key -> key))
                  .map(
                      key ->
                          new TeachingCapabilities.TeachingSchoolOption(
                              key,
                              names.get(key),
                              scope.maintainableSchoolIds().contains(key),
                              attendanceSchools.contains(key),
                              closeSchools.contains(key)))
                  .toList();
          return new TeachingCapabilities(
              true,
              true,
              options.stream().anyMatch(TeachingCapabilities.TeachingSchoolOption::maintainable),
              options.stream()
                  .anyMatch(TeachingCapabilities.TeachingSchoolOption::canRecordAttendance),
              options.stream().anyMatch(TeachingCapabilities.TeachingSchoolOption::canCloseLesson),
              anyReadable(scope, reviewSchools),
              anyReadable(scope, lifecycleSchools),
              anyReadable(scope, copySchools),
              options);
        });
  }

  @Override
  public List<TeacherAchievementRow> myAchievements(String from, String to) {
    return reporting.myAchievements(from, to);
  }

  @Override
  public TeacherWorkbench myWorkbench(String fromText, String toText) {
    return reporting.myWorkbench(fromText, toText);
  }

  @Override
  public TeacherClassWorkbench myClass(UUID classId) {
    return reporting.myClass(classId);
  }

  @Override
  public DailyResourceSchedule dailyResourceSchedule(
      UUID schoolId, String dayText, int page, int pageSize, UUID classId) {
    return reporting.dailyResourceSchedule(schoolId, dayText, page, pageSize, classId);
  }

  @Override
  public java.util.List<TimetableGroupRow> timetableRows(
      UUID schoolId, String fromText, String toText, String view) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
        throw new AccessDeniedException("无该学校的课表读取权限");
      var from = businessDate(fromText, "开始日期");
      var to = businessDate(toText, "结束日期");
      if (to.isBefore(from) || from.plusDays(31).isBefore(to))
        throw new IllegalArgumentException("一次最多查看 31 天");
      var mode =
          view == null || view.isBlank()
              ? "teacher"
              : view.strip().toLowerCase(java.util.Locale.ROOT);
      if (!java.util.Set.of("teacher", "student", "day").contains(mode))
        throw new IllegalArgumentException("视图须为 teacher、student 或 day");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var curriculumScope = curriculumReadScope(schoolId);
            var groups = new java.util.LinkedHashMap<String, java.util.List<TimetableCellView>>();
            var labels = new java.util.LinkedHashMap<String, String>();
            var sublabels = new java.util.LinkedHashMap<String, String>();
            if ("teacher".equals(mode)) {
              var args = TeachingCurriculumScope.baseArguments(schoolId, from, to);
              var curriculumPredicate =
                  TeachingCurriculumScope.classPredicate(curriculumScope, "c", args);
              var rows =
                  sql.fetch(
                      "select l.id,l.class_id,l.lesson_date,l.starts_at,l.ends_at,c.name as class_name,"
                          + "cur.name as curriculum_name,l.teacher_name,l.room_id,l.room_name,l.topic,l.status,"
                          + "l.teacher_id from teaching.lesson l"
                          + " join teaching.class c on c.id=l.class_id"
                          + " left join product.curriculum cur on cur.id=l.curriculum_id"
                          + " where c.school_id=? and l.lesson_date between ? and ?"
                          + curriculumPredicate
                          + " order by l.teacher_name nulls last,l.lesson_date,l.starts_at",
                      args.toArray());
              var visibleRooms =
                  roomAccess.visibleRoomIds(
                      schoolId, rows.map(row -> row.get("room_id", UUID.class)));
              boolean unlinkedNamesVisible = roomAccess.visibleUnlinkedName(schoolId);
              for (var row : rows) {
                var teacherId = row.get("teacher_id", UUID.class);
                var key = teacherId == null ? "unassigned" : teacherId.toString();
                labels.putIfAbsent(
                    key, teacherId == null ? "未排教师" : row.get("teacher_name", String.class));
                sublabels.putIfAbsent(key, "教师");
                groups
                    .computeIfAbsent(key, ignored -> new ArrayList<>())
                    .add(cellView(row, visibleRooms, unlinkedNamesVisible));
              }
            } else if ("student".equals(mode)) {
              var args = TeachingCurriculumScope.baseArguments(schoolId, from, to);
              var curriculumPredicate =
                  TeachingCurriculumScope.classPredicate(curriculumScope, "c", args);
              var rows =
                  sql.fetch(
                      "select l.id,l.class_id,l.lesson_date,l.starts_at,l.ends_at,c.name as class_name,"
                          + "cur.name as curriculum_name,l.teacher_name,l.room_id,l.room_name,l.topic,l.status,"
                          + "s.id as student_id,s.name as student_name"
                          + " from teaching.lesson l"
                          + " join teaching.class c on c.id=l.class_id"
                          + " left join product.curriculum cur on cur.id=l.curriculum_id"
                          + " join teaching.enrollment_class ec on ec.class_id=c.id and ec.active"
                          + " join enrollment.enrollment e on e.id=ec.enrollment_id"
                          + " join archive.student s on s.id=e.student_id"
                          + " where c.school_id=? and l.lesson_date between ? and ?"
                          + curriculumPredicate
                          + " order by s.name,l.lesson_date,l.starts_at",
                      args.toArray());
              var visibleRooms =
                  roomAccess.visibleRoomIds(
                      schoolId, rows.map(row -> row.get("room_id", UUID.class)));
              boolean unlinkedNamesVisible = roomAccess.visibleUnlinkedName(schoolId);
              for (var row : rows) {
                var key = row.get("student_id", UUID.class).toString();
                labels.putIfAbsent(key, row.get("student_name", String.class));
                sublabels.putIfAbsent(key, "学员");
                groups
                    .computeIfAbsent(key, ignored -> new ArrayList<>())
                    .add(cellView(row, visibleRooms, unlinkedNamesVisible));
              }
            } else { // 月视图：按日期聚合成行，前端再铺成 7 列日历。
              var args = TeachingCurriculumScope.baseArguments(schoolId, from, to);
              var curriculumPredicate =
                  TeachingCurriculumScope.classPredicate(curriculumScope, "c", args);
              var rows =
                  sql.fetch(
                      "select l.id,l.class_id,l.lesson_date,l.starts_at,l.ends_at,c.name as class_name,"
                          + "cur.name as curriculum_name,l.teacher_name,l.room_id,l.room_name,l.topic,l.status"
                          + " from teaching.lesson l"
                          + " join teaching.class c on c.id=l.class_id"
                          + " left join product.curriculum cur on cur.id=l.curriculum_id"
                          + " where c.school_id=? and l.lesson_date between ? and ?"
                          + curriculumPredicate
                          + " order by l.lesson_date,l.starts_at",
                      args.toArray());
              var visibleRooms =
                  roomAccess.visibleRoomIds(
                      schoolId, rows.map(row -> row.get("room_id", UUID.class)));
              boolean unlinkedNamesVisible = roomAccess.visibleUnlinkedName(schoolId);
              for (var row : rows) {
                var day = row.get("lesson_date", LocalDate.class);
                var key = day.toString();
                labels.putIfAbsent(key, key);
                sublabels.putIfAbsent(
                    key,
                    day.getDayOfWeek()
                        .getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.CHINA));
                groups
                    .computeIfAbsent(key, ignored -> new ArrayList<>())
                    .add(cellView(row, visibleRooms, unlinkedNamesVisible));
              }
            }
            var result = new ArrayList<TimetableGroupRow>();
            groups.forEach(
                (key, cells) ->
                    result.add(
                        new TimetableGroupRow(key, labels.get(key), sublabels.get(key), cells)));
            return result;
          });
    }
  }

  private TimetableCellView cellView(
      org.jooq.Record row, Set<UUID> visibleRooms, boolean unlinkedNamesVisible) {
    return new TimetableCellView(
        row.get("id", UUID.class),
        row.get("class_id", UUID.class),
        date(row.get("lesson_date", LocalDate.class)),
        time(row.get("starts_at", LocalTime.class)),
        time(row.get("ends_at", LocalTime.class)),
        row.get("class_name", String.class),
        row.get("curriculum_name", String.class),
        row.get("teacher_name", String.class),
        visibleRoomName(
            row.get("room_id", UUID.class),
            row.get("room_name", String.class),
            visibleRooms,
            unlinkedNamesVisible),
        row.get("topic", String.class),
        row.get("status", String.class));
  }

  @Override
  public StudentConsumptionPage studentConsumption(
      UUID schoolId,
      String from,
      String to,
      UUID studentId,
      UUID enrollmentId,
      UUID classId,
      Integer settlementMode,
      int page,
      int size) {
    return reporting.studentConsumption(
        schoolId, from, to, studentId, enrollmentId, classId, settlementMode, page, size);
  }

  @Override
  public StudentConsumptionSummary studentConsumptionSummary(
      UUID schoolId, String from, String to, String groupBy) {
    return reporting.studentConsumptionSummary(schoolId, from, to, groupBy);
  }

  @Override
  public String exportStudentConsumptionCsv(
      UUID schoolId,
      String from,
      String to,
      UUID studentId,
      UUID enrollmentId,
      UUID classId,
      Integer settlementMode) {
    return reporting.exportStudentConsumptionCsv(
        schoolId, from, to, studentId, enrollmentId, classId, settlementMode);
  }

  @Override
  public String exportStudentConsumptionSummaryCsv(
      UUID schoolId, String from, String to, String groupBy) {
    return reporting.exportStudentConsumptionSummaryCsv(schoolId, from, to, groupBy);
  }

  @Override
  public ClassConsumptionReport classConsumptionReport(
      UUID schoolId, String fromText, String toText) {
    return reporting.classConsumptionReport(schoolId, fromText, toText);
  }

  @Override
  public TeacherAchievementReport teacherAchievementReport(
      UUID schoolId, String fromText, String toText, UUID teacherId) {
    return reporting.teacherAchievementReport(schoolId, fromText, toText, teacherId);
  }

  @Override
  public TeacherWorkloadReport teacherWorkloadReport(
      UUID schoolId, String fromText, String toText, UUID teacherId) {
    return reporting.teacherWorkloadReport(schoolId, fromText, toText, teacherId);
  }

  @Override
  public TeacherDailySchedule teacherDailySchedule(
      UUID schoolId,
      String dayText,
      UUID teacherId,
      boolean includeActivity,
      boolean includeLeave) {
    return reporting.teacherDailySchedule(
        schoolId, dayText, teacherId, includeActivity, includeLeave);
  }

  @Override
  public String exportTeacherDailyCsv(
      UUID schoolId,
      String dayText,
      UUID teacherId,
      boolean includeActivity,
      boolean includeLeave) {
    return reporting.exportTeacherDailyCsv(
        schoolId, dayText, teacherId, includeActivity, includeLeave);
  }

  @Override
  public AttendanceReport attendanceReport(
      UUID schoolId, String fromText, String toText, String reasonCode) {
    return reporting.attendanceReport(schoolId, fromText, toText, reasonCode);
  }

  @Override
  public TeachingOverviewReport teachingOverviewReport(
      UUID schoolId, String fromText, String toText) {
    return reporting.teachingOverviewReport(schoolId, fromText, toText);
  }

  @Override
  public List<CalendarEntry> classCalendar(UUID schoolId, String from, String to) {
    var scope = actors.requireResourceScope("TEACHING");
    requireReadable(scope, schoolId);
    return tx.execute(scope.tenantId(), () -> calendarRows(scope, schoolId, from, to));
  }

  @Override
  public String exportCalendarCsv(
      UUID schoolId, String from, String to, UUID campusId, boolean noCampus) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      requireReadable(scope, schoolId);
      return tx.execute(
          scope.tenantId(),
          () -> {
            if (!actors.requireActionInTransaction("LESSONS_EXPORT").schools().contains(schoolId))
              throw new AccessDeniedException("无本校导出权限");
            var rows =
                calendarRows(scope, schoolId, from, to).stream()
                    .filter(
                        e ->
                            noCampus
                                ? e.campusId() == null
                                : campusId == null || campusId.equals(e.campusId()))
                    .toList();
            org.teraschool.platform.api.CsvExport.requireComplete(rows.size());
            var csv =
                new StringBuilder("校区,班级,课程,班级状态,计划开班,计划结班,在班人数,容量,已排课,日期,开始,结束,课题,教师,教室,课次状态")
                    .append(NEWLINE);
            for (var e : rows) {
              var g = e.group();
              csv.append(
                      String.join(
                          ",",
                          cell(e.campusName()),
                          cell(g.name()),
                          cell(g.curriculumName()),
                          cell(g.status()),
                          cell(g.beginsOn()),
                          cell(g.endsOn()),
                          Integer.toString(g.memberCount()),
                          g.capacity() == null ? "" : g.capacity().toString(),
                          e.scheduled() ? "是" : "否",
                          cell(e.day()),
                          cell(e.startsAt()),
                          cell(e.endsAt()),
                          cell(e.topic()),
                          cell(e.teacher()),
                          cell(e.room()),
                          cell(e.status())))
                  .append(NEWLINE);
            }
            auditLessonsExport(scope, schoolId, rows.size());
            return csv.toString();
          });
    }
  }

  private List<CalendarEntry> calendarRows(
      ResourceScope scope, UUID schoolId, String from, String to) {
    var start = businessDate(from, "开始日期");
    var end = businessDate(to, "结束日期");
    if (end.isBefore(start) || end.isAfter(start.plusDays(30)))
      throw new IllegalArgumentException("工作日历范围应为 1 至 31 天");
    var schoolName = schools.require(schoolId).name();
    var curriculumScope = curriculumReadScope(schoolId);
    var args = TeachingCurriculumScope.baseArguments(schoolId);
    var curriculumPredicate = TeachingCurriculumScope.classPredicate(curriculumScope, "c", args);
    var teams = supervision.teamScopes(scope.readableSchoolIds(), scope.accountId());
    var team = teams.stream().filter(t -> schoolId.equals(t.schoolId())).findFirst().orElse(null);
    var reports = new java.util.HashSet<UUID>();
    if (team != null) {
      reports.addAll(team.directAccountIds());
      reports.addAll(team.indirectAccountIds());
    }
    var supervisionPredicate =
        TeachingClassScope.predicate(teams, scope.tenantId(), schoolId, scope.accountId(), args);
    requireReadable(actors.requireResourceScopeInTransaction("TEACHING"), schoolId);
    args.add(start);
    args.add(end);
    var rows =
        sql.fetch(
            "with visible as (select c.*,cur.name as curriculum_name,u.name as campus_name,"
                + "(select count(*) from teaching.enrollment_class m where m.class_id=c.id and m.active) as member_count"
                + " from teaching.class c join product.curriculum cur on cur.id=c.curriculum_id"
                + " left join organization.unit u on u.id=c.campus_id and u.tenant_id=c.tenant_id where c.school_id=?"
                + curriculumPredicate
                + supervisionPredicate
                + "), ranked as (select l.class_id,l.id as lesson_id,l.lesson_date,l.starts_at,l.ends_at,l.topic,l.teacher_name,l.room_id,l.room_name,l.status as lesson_status,l.clash_flags,"
                + "count(*) filter(where l.status<>'CANCELLED') over(partition by l.class_id order by l.lesson_date,l.starts_at,l.id) as seq"
                + " from teaching.lesson l join visible v on v.id=l.class_id)"
                + " select v.*,r.*,exists(select 1 from teaching.lesson t where t.class_id=v.id and t.status<>'CANCELLED') as scheduled"
                + " from visible v left join ranked r on r.class_id=v.id and r.lesson_date between ? and ? order by v.name,v.id,r.lesson_date,r.starts_at,r.lesson_id",
            args.toArray());
    var visibleRooms =
        roomAccess.visibleRoomIds(schoolId, rows.map(row -> row.get("room_id", UUID.class)));
    boolean unlinkedNamesVisible = roomAccess.visibleUnlinkedName(schoolId);
    return rows.map(
        row ->
            new CalendarEntry(
                classView(row, schoolName),
                row.get("campus_name", String.class),
                row.get("campus_id", UUID.class),
                row.get("lesson_id", UUID.class),
                row.get("lesson_date", String.class),
                row.get("starts_at", String.class),
                row.get("ends_at", String.class),
                row.get("topic", String.class),
                row.get("teacher_name", String.class),
                visibleRoomName(
                    row.get("room_id", UUID.class),
                    row.get("room_name", String.class),
                    visibleRooms,
                    unlinkedNamesVisible),
                row.get("lesson_status", String.class),
                row.get("clash_flags", String.class),
                "CANCELLED".equals(row.get("lesson_status", String.class))
                    ? null
                    : row.get("seq", Integer.class),
                Boolean.TRUE.equals(row.get("scheduled", Boolean.class)),
                scope.accountId().equals(row.get("owner_account_id", UUID.class))
                    ? "SELF"
                    : reports.contains(row.get("owner_account_id", UUID.class)) ? "TEAM" : null));
  }

  @Override
  public List<ClassView> classes(UUID schoolId) {
    var scope = actors.requireResourceScope("TEACHING");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var schoolName = schools.require(schoolId).name();
          var curriculumScope = curriculumReadScope(schoolId);
          var args = TeachingCurriculumScope.baseArguments(schoolId);
          var curriculumPredicate =
              TeachingCurriculumScope.classPredicate(curriculumScope, "c", args);
          var supervisionPredicate =
              TeachingClassScope.predicate(
                  supervision.teamScopes(scope.readableSchoolIds(), scope.accountId()),
                  scope.tenantId(),
                  schoolId,
                  scope.accountId(),
                  args);
          args.add(200);
          return sql.fetch(
                  "select c.id,c.school_id,c.curriculum_id,c.name,c.status,c.schedule_locked,c.version,c.group_training,c.capacity,c.class_type,"
                      + "c.begins_on,c.ends_on,cur.name as curriculum_name,"
                      + "(select count(*) from teaching.enrollment_class m where m.class_id=c.id and m.active)"
                      + " as member_count from teaching.class c"
                      + " join product.curriculum cur on cur.id=c.curriculum_id"
                      + " where c.school_id=?"
                      + curriculumPredicate
                      + supervisionPredicate
                      + " order by c.name, c.id limit ?",
                  args.toArray())
              .map(row -> classView(row, schoolName));
        });
  }

  @Override
  public List<ClassCurriculumView> classCurricula(UUID classId) {
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var classRow = requireClass(scope, classId);
          var primary = classRow.get("curriculum_id", UUID.class);
          return sql.fetch(
                  "select cc.curriculum_id,cur.name as curriculum_name,cc.hours,cc.price"
                      + " from teaching.class_curriculum cc"
                      + " join product.curriculum cur on cur.id=cc.curriculum_id"
                      + " where cc.class_id=? order by cur.name, cc.curriculum_id",
                  classId)
              .map(
                  row -> {
                    var curriculumId = row.get("curriculum_id", UUID.class);
                    return new ClassCurriculumView(
                        curriculumId,
                        row.get("curriculum_name", String.class),
                        row.get("hours", BigDecimal.class),
                        row.get("price", BigDecimal.class),
                        curriculumId.equals(primary));
                  });
        });
  }

  @Override
  public List<TeacherOption> teacherOptions(
      UUID classId, String dayText, String startsText, String endsText, UUID curriculumId) {
    var scope = actors.requireResourceScope("TEACHING");
    var day = businessDate(dayText, "课次日期");
    var startsAt = time(startsText, "开始时间");
    var endsAt = time(endsText, "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var classRow =
              sql.fetchOne(
                  "select school_id,curriculum_id from teaching.class where id=?", classId);
          if (classRow == null) throw new AccessDeniedException("班级不存在或不可访问");
          var schoolId = classRow.get("school_id", UUID.class);
          if (!scope.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的教务读取权限");
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          lookups.requireClass(verified, classId);
          var projectScope = curriculumReadScope(schoolId);
          var selectedCurriculum =
              curriculumId == null ? classRow.get("curriculum_id", UUID.class) : curriculumId;
          if (!projectScope.allows(selectedCurriculum)) throw new AccessDeniedException("教学项目不可访问");
          if (!selectedCurriculum.equals(classRow.get("curriculum_id", UUID.class))
              && !sql.fetchExists(
                  sql.selectOne()
                      .from("teaching.class_curriculum")
                      .where("class_id=? and curriculum_id=?", classId, selectedCurriculum)))
            throw new AccessDeniedException("教学项目不属于该班级");
          var policy =
              sql.fetchOne(
                  "select block_teacher_unavailable from teaching.schedule_policy where school_id=?",
                  schoolId);
          boolean block =
              policy == null
                  || Boolean.TRUE.equals(policy.get("block_teacher_unavailable", Boolean.class));
          var busy =
              sql.fetch(
                      "select distinct teacher_id from teaching.occupied_lesson"
                          + " where lesson_date=? and starts_at<? and ends_at>? and teacher_id is not null",
                      day,
                      endsAt,
                      startsAt)
                  .intoSet(row -> row.get("teacher_id", UUID.class));
          var blocked =
              block
                  ? sql.fetch(
                          "select distinct teacher_id from teaching.resource_block"
                              + " where block_date=? and starts_at<? and ends_at>? and revoked_at is null",
                          day,
                          endsAt,
                          startsAt)
                      .intoSet(row -> row.get("teacher_id", UUID.class))
                  : Set.<UUID>of();
          var eligible =
              eligibility.requiredTeachers(
                  schoolId,
                  curriculumId == null ? classRow.get("curriculum_id", UUID.class) : curriculumId);
          // 教师可授时段只作候选提示：有模板但都不覆盖该时段时给出警告，不改 available 与否。
          var weekday = day.getDayOfWeek().getValue();
          var withTemplate =
              sql.fetch(
                      "select distinct teacher_id from teaching.teacher_availability"
                          + " where school_id=? and weekday=? and revoked_at is null"
                          + " and effective_from<=? and (effective_to is null or effective_to>=?)",
                      schoolId,
                      weekday,
                      day,
                      day)
                  .intoSet(row -> row.get("teacher_id", UUID.class));
          var covered =
              sql.fetch(
                      "select distinct teacher_id from teaching.teacher_availability"
                          + " where school_id=? and weekday=? and revoked_at is null"
                          + " and effective_from<=? and (effective_to is null or effective_to>=?)"
                          + " and starts_at<=? and ends_at>=?",
                      schoolId,
                      weekday,
                      day,
                      day,
                      startsAt,
                      endsAt)
                  .intoSet(row -> row.get("teacher_id", UUID.class));
          var rows =
              sql.fetch(
                  "select t.id,t.name from organization.teacher t where t.school_id=? and t.active"
                      // 班级已设置教师候选时，下拉只列候选教师
                      + " and (not exists (select 1 from teaching.class_teacher_candidate c"
                      + " where c.class_id=?) or exists (select 1 from"
                      + " teaching.class_teacher_candidate c where c.class_id=? and c.teacher_id=t.id))"
                      + " order by t.name, t.id limit 200",
                  schoolId,
                  classId,
                  classId);
          var options = new ArrayList<TeacherOption>();
          for (var row : rows) {
            var id = row.get("id", UUID.class);
            if (eligible != null && !eligible.contains(id)) continue;
            boolean unavailable = busy.contains(id) || blocked.contains(id);
            var reason =
                busy.contains(id)
                    ? "该时段已有课"
                    : blocked.contains(id)
                        ? "该时段不可用"
                        : withTemplate.contains(id) && !covered.contains(id) ? "不在教师可授时段" : "";
            options.add(
                new TeacherOption(
                    id,
                    row.get("name", String.class),
                    eligible != null,
                    busy.contains(id) ? 1 : 0,
                    !unavailable,
                    reason));
          }
          return options;
        });
  }

  @Override
  public List<RoomOption> roomOptions(
      UUID classId, String dayText, String startsText, String endsText) {
    var scope = actors.requireResourceScope("TEACHING");
    var day = businessDate(dayText, "课次日期");
    var startsAt = time(startsText, "开始时间");
    var endsAt = time(endsText, "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var classRow =
              sql.fetchOne(
                  "select school_id,campus_id,capacity,curriculum_id from teaching.class where id=?",
                  classId);
          if (classRow == null) throw new AccessDeniedException("班级不存在或不可访问");
          var schoolId = classRow.get("school_id", UUID.class);
          if (!scope.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的教务读取权限");
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          lookups.requireClass(verified, classId);
          var projectScope = curriculumReadScope(schoolId);
          if (!projectScope.allows(classRow.get("curriculum_id", UUID.class)))
            throw new AccessDeniedException("教学项目不可访问");
          var campusId = classRow.get("campus_id", UUID.class);
          var policy =
              sql.fetchOne(
                  "select block_room_unavailable from teaching.schedule_policy where school_id=?",
                  schoolId);
          boolean block =
              policy == null
                  || Boolean.TRUE.equals(policy.get("block_room_unavailable", Boolean.class));
          var busy =
              sql.fetch(
                      "select distinct room_id from teaching.occupied_lesson"
                          + " where lesson_date=? and starts_at<? and ends_at>? and room_id is not null",
                      day,
                      endsAt,
                      startsAt)
                  .intoSet(row -> row.get("room_id", UUID.class));
          var blocked =
              block
                  ? sql.fetch(
                          "select distinct room_id from teaching.resource_block"
                              + " where block_date=? and starts_at<? and ends_at>? and revoked_at is null",
                          day,
                          endsAt,
                          startsAt)
                      .intoSet(row -> row.get("room_id", UUID.class))
                  : Set.<UUID>of();
          var rows = roomAccess.candidates(schoolId, campusId, null, 200, false);
          var members =
              sql.fetchOne(
                      "select count(*) as total from teaching.enrollment_class where class_id=? and active",
                      classId)
                  .get("total", Long.class);
          var options = new ArrayList<RoomOption>();
          for (var row : rows) {
            var id = row.id();
            var capacity = row.capacity();
            // 有效期与启停、容量、临时不可用分开判断；候选仍返回，但原因使用与写入校验相同的业务码文案。
            var availability =
                RoomAvailability.issue(day, row.active(), row.effectiveFrom(), row.effectiveTo());
            var reason =
                availability != null
                    ? slotConflictLabel(availability)
                    : busy.contains(id)
                        ? "该时段已有课"
                        : blocked.contains(id)
                            ? "该时段不可用"
                            : capacity != null && capacity < members ? "教室容量不足" : "";
            options.add(
                new RoomOption(
                    id,
                    row.name(),
                    row.code(),
                    row.campusName(),
                    capacity,
                    busy.contains(id) ? 1 : 0,
                    reason.isEmpty(),
                    reason.isEmpty() && capacity == null ? "教室容量未维护" : reason));
          }
          return options;
        });
  }

  @Override
  public List<ClassMemberView> members(UUID classId) {
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = requireClass(scope, classId);
          var rows =
              sql.fetch(
                  "select enrollment_id,joined_on,active from teaching.enrollment_class"
                      + " where class_id=? order by joined_on, enrollment_id",
                  row.get("id", UUID.class));
          var names =
              students.names(
                  rows.map(
                      item ->
                          enrollments.require(item.get("enrollment_id", UUID.class)).studentId()));
          return rows.map(
              item -> {
                var enrollment = enrollments.require(item.get("enrollment_id", UUID.class));
                return new ClassMemberView(
                    item.get("enrollment_id", UUID.class),
                    names.get(enrollment.studentId()),
                    item.get("joined_on", LocalDate.class).toString(),
                    Boolean.TRUE.equals(item.get("active", Boolean.class)) ? "ACTIVE" : "LEFT");
              });
        });
  }

  @Override
  public List<LessonView> lessons(UUID classId) {
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireClass(scope, classId);
          var rows =
              sql.fetch(
                  "select l.id,l.class_id,l.lesson_date,l.starts_at,l.ends_at,l.teacher_name,"
                      + "l.room_name,l.topic,l.hours,l.status,l.version,l.teacher_id,l.room_id,l.closed_at,l.clash_flags,"
                      + "l.actual_teacher_id,l.actual_room_id,l.actual_teacher_name,l.actual_room_name,l.memo,l.actual_memo,"
                      + "(select count(*) from teaching.attendance a where a.lesson_id=l.id)"
                      + " as attendance_count from teaching.lesson l where l.class_id=?"
                      + " order by l.lesson_date, l.starts_at, l.id limit 200",
                  classId);
          var guests = lookups.makeupGuests(rows.getValues("id", UUID.class));
          return rows.map(row -> lessonView(row, guests));
        });
  }

  @Override
  public List<AttendanceView> attendance(UUID lessonId) {
    var reader = TeachingReporting.workbenchActor(actors::requireAction);
    return tx.execute(
        reader.tenantId(),
        () -> {
          var verified = TeachingReporting.workbenchActor(actors::requireActionInTransaction);
          var scope =
              new ResourceScope(
                  verified.accountId(),
                  verified.tenantId(),
                  verified.schools(),
                  Set.of(),
                  Set.of());
          var lesson = requireLesson(scope, lessonId);
          var schoolId = classSchool(lesson.get("class_id", UUID.class));
          if (!hasSchoolTeachingRead(schoolId)
              && !isAssignedTeacher(verified.accountId(), schoolId, lesson))
            throw new AccessDeniedException("只能查看本人任课的考勤");
          return sql.fetch(
                  "select a.enrollment_id,a.status,a.attended_minutes,a.reason_code,"
                      + "a.reason_label_snapshot,a.source,a.recorded_by,actor.login as recorded_by_login "
                      + "from teaching.effective_attendance a"
                      + " left join identity.account actor"
                      + " on actor.tenant_id=cast(? as uuid) and actor.id=a.recorded_by"
                      + " where a.lesson_id=? order by a.enrollment_id",
                  verified.tenantId(),
                  lessonId)
              .map(
                  row ->
                      new AttendanceView(
                          row.get("enrollment_id", UUID.class),
                          row.get("status", String.class),
                          row.get("attended_minutes", Integer.class),
                          row.get("reason_code", String.class),
                          row.get("reason_label_snapshot", String.class),
                          row.get("source", String.class),
                          row.get("recorded_by", UUID.class),
                          row.get("recorded_by_login", String.class)));
        });
  }

  @Override
  public EnrollmentReconciliation reconciliation(UUID enrollmentId) {
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          var enrollment = enrollments.require(enrollmentId);
          if (!verified.readableSchoolIds().contains(enrollment.schoolId()))
            throw new AccessDeniedException("无该报名的教务读取权限");
          requireEnrollmentCurriculumRead(enrollmentId, curriculumReadScope(enrollment.schoolId()));
          var consumptions =
              sql.fetch(
                      "select c.id,c.enrollment_id,c.lesson_id,l.lesson_date,c.hours,c.amount,"
                          + "c.settlement_mode,c.price_snapshot,c.hours_snapshot,c.source,c.correction_id" // 期初消耗没有课次（lesson_id 为空），必须用左连接，否则会被过滤掉。
                          + " from teaching.consumption c left join teaching.lesson l on l.id=c.lesson_id"
                          + " where c.enrollment_id=? order by l.lesson_date nulls first, c.posted_at,c.id",
                      enrollmentId)
                  .map(
                      row ->
                          new ConsumptionView(
                              row.get("id", UUID.class),
                              row.get("enrollment_id", UUID.class),
                              row.get("lesson_id", UUID.class),
                              date(row.get("lesson_date", LocalDate.class)),
                              hours(row.get("hours", BigDecimal.class)),
                              money(row.get("amount", BigDecimal.class)),
                              row.get("settlement_mode", Integer.class),
                              money(row.get("price_snapshot", BigDecimal.class)),
                              hours(row.get("hours_snapshot", BigDecimal.class)),
                              row.get("source", String.class),
                              row.get("correction_id", UUID.class)));
          var consumedHours =
              consumptions.stream()
                  .map(item -> new BigDecimal(item.hours()))
                  .reduce(BigDecimal.ZERO, BigDecimal::add);
          var consumedAmount =
              consumptions.stream()
                  .map(item -> new BigDecimal(item.amount()))
                  .reduce(BigDecimal.ZERO, BigDecimal::add);
          return new EnrollmentReconciliation(
              enrollmentId,
              enrollment.status(),
              String.valueOf(enrollment.settlementMode()),
              money(enrollment.price()),
              hours(enrollment.hours()),
              hours(consumedHours),
              money(consumedAmount),
              hours(enrollment.cancelledHours()),
              hours(
                  enrollment.hours().subtract(consumedHours).subtract(enrollment.cancelledHours())),
              consumptions);
        });
  }

  @Override
  public PreassignmentPage preassignments(
      UUID classId, UUID enrollmentId, String status, int page, int size) {
    if (status != null && !Set.of("PENDING", "CONFIRMED", "CANCELED").contains(status))
      throw new IllegalArgumentException("无效的预进班状态");
    var scope = actors.requireResourceScope("TEACHING");
    var readable = new ArrayList<>(scope.readableSchoolIds());
    if (readable.isEmpty()) throw new AccessDeniedException("无教务读取权限");
    var pageNo = Math.max(page, 0);
    var pageSize = Math.min(Math.max(size, 1), 200);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var args = new ArrayList<Object>();
          var where = new StringBuilder(" where p.tenant_id=?");
          args.add(scope.tenantId());
          if (classId != null) {
            requireClass(scope, classId);
            where.append(" and p.class_id=?");
            args.add(classId);
          }
          if (enrollmentId != null) {
            var enrollment = enrollments.require(enrollmentId);
            if (!readable.contains(enrollment.schoolId()))
              throw new AccessDeniedException("无该报名的教务读取权限");
            where.append(" and p.enrollment_id=?");
            args.add(enrollmentId);
          }
          if (status != null) {
            where.append(" and p.status=?");
            args.add(status);
          }
          where.append(" and p.school_id in (").append(placeholders(readable.size())).append(")");
          args.addAll(readable);
          var total =
              sql.fetchOne(
                      "select count(*) as total from teaching.class_preassignment p" + where,
                      args.toArray())
                  .get("total", Long.class);
          var listArgs = new ArrayList<>(args);
          listArgs.add(pageSize);
          listArgs.add(pageNo * pageSize);
          var items =
              sql.fetch(
                      "select p.id,p.enrollment_id,s.name as student_name,p.class_id,c.name as class_name,"
                          + "p.note,p.status,p.version,p.created_at,p.confirmed_at,p.canceled_at"
                          + " from teaching.class_preassignment p"
                          + " join teaching.class c on c.id=p.class_id and c.tenant_id=p.tenant_id"
                          + " join enrollment.enrollment e on e.id=p.enrollment_id and e.tenant_id=p.tenant_id"
                          + " left join archive.student s on s.id=e.student_id and s.tenant_id=e.tenant_id"
                          + where
                          + " order by p.created_at desc,p.id desc limit ? offset ?",
                      listArgs.toArray())
                  .map(this::preassignmentView);
          return new PreassignmentPage(items, pageNo, pageSize, total == null ? 0 : total);
        });
  }

  @Override
  public ClassMergePreview mergePreview(UUID sourceClassId, UUID targetClassId) {
    var scope = actors.requireResourceScope("TEACHING");
    if (targetClassId == null) throw new IllegalArgumentException("目标班级必填");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var source = requireClass(scope, sourceClassId);
          var target =
              sourceClassId.equals(targetClassId) ? source : requireClass(scope, targetClassId);
          return buildMergePreview(source, target, targetClassId);
        });
  }

  @Override
  public UnassignedEnrollmentPage unassignedEnrollments(
      UUID schoolId,
      String from,
      String to,
      String paymentStatus,
      String classHint,
      int page,
      int size) {
    var teaching = actors.requireResourceScope("TEACHING");
    var enrollmentActor = actors.requireAction("ENROLLMENT_READ");
    if (!teaching.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务读取权限");
    if (!enrollmentActor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的报名读取权限");
    var start =
        from == null || from.isBlank() ? LocalDate.now().minusDays(30) : businessDate(from, "开始日期");
    var end = to == null || to.isBlank() ? LocalDate.now() : businessDate(to, "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    var payment =
        paymentStatus == null || paymentStatus.isBlank()
            ? null
            : paymentStatus.strip().toUpperCase(Locale.ROOT);
    if (payment != null && !Set.of("PAID", "UNPAID", "PARTIAL").contains(payment))
      throw new IllegalArgumentException("无效的付款状态");
    var pageNo = Math.max(page, 0);
    var pageSize = Math.min(Math.max(size, 1), 100);
    return tx.execute(
        teaching.tenantId(),
        () -> {
          var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
          var verifiedEnrollment = actors.requireActionInTransaction("ENROLLMENT_READ");
          if (!verifiedTeaching.readableSchoolIds().contains(schoolId)
              || !verifiedEnrollment.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的未进班监控权限");
          var args = new ArrayList<Object>();
          var base =
              new StringBuilder(
                  "with base as (select e.id,e.enrollment_no,e.student_id,s.name as student_name,"
                      + "e.campus_id,e.enrolled_on as enrollment_date,e.one_on_one,"
                      + "coalesce((select sum(ch.amount) from enrollment.charge ch where ch.enrollment_id=e.id),0) as due,"
                      + "coalesce((select sum(a.amount) from funds.allocation a"
                      + " join funds.receipt r on r.id=a.receipt_id and r.tenant_id=a.tenant_id"
                      + " where a.enrollment_id=e.id and a.status='ACTIVE' and r.status='CONFIRMED'),0) as received"
                      + " from enrollment.enrollment e"
                      + " join archive.student s on s.id=e.student_id and s.tenant_id=e.tenant_id"
                      + " where e.tenant_id=? and e.school_id=? and e.status='ACTIVE'"
                      + " and e.enrolled_on between ? and ?"
                      + " and exists (select 1 from enrollment.enrollment_course course where course.enrollment_id=e.id)"
                      + " and not exists (select 1 from teaching.enrollment_class ec"
                      + " where ec.enrollment_id=e.id and ec.active)) select * from base where 1=1");
          args.add(teaching.tenantId());
          args.add(schoolId);
          args.add(start);
          args.add(end);
          if (payment != null) {
            base.append(
                switch (payment) {
                  case "PAID" -> " and received >= due";
                  case "UNPAID" -> " and received = 0 and due > 0";
                  default -> " and received > 0 and received < due";
                });
          }
          if (classHint != null && !classHint.isBlank()) {
            base.append(
                " and exists (select 1 from teaching.class hint"
                    + " where hint.school_id=? and hint.status in ('ACTIVE','STARTED') and hint.campus_id is not distinct from base.campus_id"
                    + " and hint.name ilike ? and exists (select 1 from enrollment.enrollment_course hc"
                    + " where hc.enrollment_id=base.id and hc.curriculum_id=hint.curriculum_id))");
            args.add(schoolId);
            args.add("%" + classHint.strip() + "%");
          }
          var countRow =
              sql.fetchOne(
                  "select count(*) as total,"
                      + " count(*) filter (where received >= due) as paid,"
                      + " count(*) filter (where received = 0 and due > 0) as unpaid from ("
                      + base
                      + ") summary",
                  args.toArray());
          var summary =
              new UnassignedSummary(
                  countRow.get("total", Long.class),
                  countRow.get("paid", Long.class),
                  countRow.get("unpaid", Long.class));
          var listArgs = new ArrayList<>(args);
          listArgs.add(pageSize);
          listArgs.add(pageNo * pageSize);
          var items =
              sql.fetch(
                      "select id,enrollment_no,student_id,student_name,enrollment_date,due,received,one_on_one"
                          + " from ("
                          + base
                          + ") rows order by enrollment_date desc,id desc limit ? offset ?",
                      listArgs.toArray())
                  .map(
                      row -> {
                        var enrollmentId = row.get("id", UUID.class);
                        var campus = enrollments.require(enrollmentId).campusId();
                        var suggested =
                            sql.fetch(
                                    "select c.id,c.name,"
                                        + " case when c.capacity is null then null else c.capacity -"
                                        + " (select count(*) from teaching.enrollment_class m where m.class_id=c.id and m.active) end as remaining"
                                        + " from teaching.class c"
                                        + " where c.tenant_id=? and c.school_id=? and c.status in ('ACTIVE','STARTED')"
                                        + " and c.campus_id is not distinct from ?::uuid"
                                        + " and exists (select 1 from enrollment.enrollment_course ec"
                                        + " where ec.enrollment_id=? and ec.curriculum_id=c.curriculum_id)"
                                        + " order by remaining desc nulls last,c.name,c.id limit 3",
                                    teaching.tenantId(),
                                    schoolId,
                                    campus,
                                    enrollmentId)
                                .map(
                                    item ->
                                        new SuggestedClassView(
                                            item.get("id", UUID.class),
                                            item.get("name", String.class),
                                            item.get("remaining", Integer.class)));
                        var due =
                            row.get("due", BigDecimal.class).setScale(2, RoundingMode.HALF_UP);
                        var received =
                            row.get("received", BigDecimal.class).setScale(2, RoundingMode.HALF_UP);
                        return new UnassignedEnrollmentRow(
                            enrollmentId,
                            row.get("enrollment_no", String.class),
                            row.get("student_id", UUID.class),
                            row.get("student_name", String.class),
                            date(row.get("enrollment_date", LocalDate.class)),
                            due,
                            received,
                            due.subtract(received),
                            row.get("one_on_one", Boolean.class) ? "ONE_ON_ONE" : "REGULAR",
                            suggested);
                      });
          return new UnassignedEnrollmentPage(summary, items, pageNo, pageSize, summary.total());
        });
  }

  @Override
  public PreassignmentView createPreassignment(CreatePreassignment command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
      if (command.enrollmentId() == null) throw new IllegalArgumentException("报名必填");
      if (command.classId() == null) throw new IllegalArgumentException("班级必填");
      var actor = actors.requireAction("CLASS_PREASSIGN");
      var teaching = actors.requireResourceScope("TEACHING");
      if (!actor.tenantId().equals(teaching.tenantId())
          || !actor.accountId().equals(teaching.accountId()))
        throw new AccessDeniedException("无预进班维护权限");
      var note = text(command.note(), 200, "备注");
      var requestFingerprint =
          fingerprint(
              "CLASS_PREASSIGNMENT",
              command.enrollmentId().toString(),
              command.classId().toString(),
              note == null ? "" : note);
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("CLASS_PREASSIGN");
            var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
            if (!verified.tenantId().equals(verifiedTeaching.tenantId())
                || !verified.accountId().equals(verifiedTeaching.accountId()))
              throw new AccessDeniedException("无预进班维护权限");
            var previous =
                previousRequest(
                    verifiedTeaching,
                    command.requestId(),
                    "CLASS_PREASSIGNMENT",
                    requestFingerprint);
            if (previous != null) return preassignmentView(previous, verified.tenantId());
            var enrollment = enrollments.require(command.enrollmentId());
            if (!"ACTIVE".equals(enrollment.status()))
              throw new TeachingConflict("ENROLLMENT_NOT_ACTIVE");
            if (enrollment.courses().isEmpty())
              throw new TeachingConflict("ENROLLMENT_HAS_NO_COURSE");
            if (!verified.schools().contains(enrollment.schoolId()))
              throw new AccessDeniedException("无该校区的预进班维护权限");
            var school = schools.require(enrollment.schoolId());
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能登记预进班");
            var target = requireClass(verifiedTeaching, command.classId());
            var classSchool = target.get("school_id", UUID.class);
            if (!classSchool.equals(enrollment.schoolId()))
              throw new AccessDeniedException("报名与目标班级须属于同一学校");
            if (!Set.of("ACTIVE", "STARTED").contains(target.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            if (enrollment.campusId() != null
                && target.get("campus_id", UUID.class) != null
                && !enrollment.campusId().equals(target.get("campus_id", UUID.class)))
              throw new TeachingConflict("CAMPUS_MISMATCH");
            if (enrollment.courses().stream()
                .noneMatch(
                    course ->
                        course.curriculumId().equals(target.get("curriculum_id", UUID.class))))
              throw new TeachingConflict("ENROLLMENT_COURSE_MISMATCH");
            if (sql.fetchOne(
                    "select 1 from teaching.enrollment_class where enrollment_id=? and class_id=? and active",
                    command.enrollmentId(),
                    command.classId())
                != null) throw new ClassOperationConflict("PREASSIGNMENT_ALREADY_ENROLLED");
            if (sql.fetchOne(
                    "select 1 from teaching.class_preassignment"
                        + " where tenant_id=? and enrollment_id=? and status='PENDING'",
                    actor.tenantId(),
                    command.enrollmentId())
                != null) throw new ClassOperationConflict("PREASSIGNMENT_ALREADY_PENDING");
            UUID id;
            try {
              id =
                  sql.fetchOne(
                          "insert into teaching.class_preassignment(tenant_id,school_id,enrollment_id,class_id,note,status,"
                              + "request_id,fingerprint,version,created_by)"
                              + " values (?,?,?,?,?,'PENDING',?,?,0,?) returning id",
                          actor.tenantId(),
                          enrollment.schoolId(),
                          command.enrollmentId(),
                          command.classId(),
                          note,
                          command.requestId(),
                          requestFingerprint,
                          actor.accountId())
                      .get("id", UUID.class);
            } catch (RuntimeException conflict) {
              if (uniqueViolation(conflict))
                throw new ClassOperationConflict("PREASSIGNMENT_ALREADY_PENDING");
              throw conflict;
            }
            rememberRequest(
                verifiedTeaching,
                command.requestId(),
                "CLASS_PREASSIGNMENT",
                id,
                requestFingerprint);
            audit(
                verified,
                "PREASSIGNED",
                id,
                enrollment.schoolId(),
                "enrollment=" + command.enrollmentId() + ";class=" + command.classId());
            return preassignmentView(id, verified.tenantId());
          });
    }
  }

  @Override
  public PreassignmentView cancelPreassignment(UUID id, CancelPreassignment command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
      var expected = expectedVersion(command.expectedVersion());
      var actor = actors.requireAction("CLASS_PREASSIGN");
      var teaching = actors.requireResourceScope("TEACHING");
      if (!actor.tenantId().equals(teaching.tenantId())
          || !actor.accountId().equals(teaching.accountId()))
        throw new AccessDeniedException("无预进班维护权限");
      var requestFingerprint =
          fingerprint("CLASS_PREASSIGNMENT_CANCEL", id.toString(), Long.toString(expected));
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("CLASS_PREASSIGN");
            var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
            if (!verified.tenantId().equals(verifiedTeaching.tenantId())
                || !verified.accountId().equals(verifiedTeaching.accountId()))
              throw new AccessDeniedException("无预进班维护权限");
            var previous =
                previousRequest(
                    verifiedTeaching,
                    command.requestId(),
                    "CLASS_PREASSIGNMENT_CANCEL",
                    requestFingerprint);
            if (previous != null) return preassignmentView(previous, verified.tenantId());
            var row = preassignmentRowForUpdate(id, verified.tenantId());
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该校区的预进班维护权限");
            var status = row.get("status", String.class);
            if ("CANCELED".equals(status)) {
              rememberRequest(
                  verifiedTeaching,
                  command.requestId(),
                  "CLASS_PREASSIGNMENT_CANCEL",
                  id,
                  requestFingerprint);
              return preassignmentView(id, verified.tenantId());
            }
            if (!"PENDING".equals(status))
              throw new ClassOperationConflict("PREASSIGNMENT_NOT_PENDING");
            if (row.get("version", Long.class) != expected)
              throw new TeachingConflict("VERSION_CONFLICT");
            var updated =
                sql.execute(
                    "update teaching.class_preassignment set status='CANCELED',canceled_at=CURRENT_TIMESTAMP,"
                        + "version=version+1 where id=? and version=? and status='PENDING'",
                    id,
                    expected);
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            rememberRequest(
                verifiedTeaching,
                command.requestId(),
                "CLASS_PREASSIGNMENT_CANCEL",
                id,
                requestFingerprint);
            audit(
                verified,
                "PREASSIGNMENT_CANCELED",
                id,
                schoolId,
                "enrollment="
                    + row.get("enrollment_id", UUID.class)
                    + ";class="
                    + row.get("class_id", UUID.class));
            return preassignmentView(id, verified.tenantId());
          });
    }
  }

  @Override
  public PreassignmentView confirmPreassignment(UUID id, ConfirmPreassignment command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
      var expected = expectedVersion(command.expectedVersion());
      var actor = actors.requireAction("CLASS_PREASSIGN");
      var teaching = actors.requireResourceScope("TEACHING");
      if (!actor.tenantId().equals(teaching.tenantId())
          || !actor.accountId().equals(teaching.accountId()))
        throw new AccessDeniedException("无预进班维护权限");
      var requestFingerprint =
          fingerprint("CLASS_PREASSIGNMENT_CONFIRM", id.toString(), Long.toString(expected));
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("CLASS_PREASSIGN");
            var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
            if (!verified.tenantId().equals(verifiedTeaching.tenantId())
                || !verified.accountId().equals(verifiedTeaching.accountId()))
              throw new AccessDeniedException("无预进班维护权限");
            var previous =
                previousRequest(
                    verifiedTeaching,
                    command.requestId(),
                    "CLASS_PREASSIGNMENT_CONFIRM",
                    requestFingerprint);
            if (previous != null) return preassignmentView(previous, verified.tenantId());
            var row = preassignmentRowForUpdate(id, verified.tenantId());
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该校区的预进班维护权限");
            var status = row.get("status", String.class);
            if ("CONFIRMED".equals(status)) {
              rememberRequest(
                  verifiedTeaching,
                  command.requestId(),
                  "CLASS_PREASSIGNMENT_CONFIRM",
                  id,
                  requestFingerprint);
              return preassignmentView(id, verified.tenantId());
            }
            if (!"PENDING".equals(status))
              throw new ClassOperationConflict("PREASSIGNMENT_NOT_PENDING");
            if (row.get("version", Long.class) != expected)
              throw new TeachingConflict("VERSION_CONFLICT");
            var classId = row.get("class_id", UUID.class);
            var enrollmentId = row.get("enrollment_id", UUID.class);
            var target = requireClassForMaintenance(verifiedTeaching, classId);
            if (!target.get("school_id", UUID.class).equals(schoolId))
              throw new AccessDeniedException("预进班与目标班级须属于同一学校");
            if (!Set.of("ACTIVE", "STARTED").contains(target.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            var enrollment = enrollments.require(enrollmentId);
            if (!"ACTIVE".equals(enrollment.status()))
              throw new TeachingConflict("ENROLLMENT_NOT_ACTIVE");
            if (enrollment.courses().isEmpty())
              throw new TeachingConflict("ENROLLMENT_HAS_NO_COURSE");
            if (enrollment.campusId() != null
                && target.get("campus_id", UUID.class) != null
                && !enrollment.campusId().equals(target.get("campus_id", UUID.class)))
              throw new TeachingConflict("CAMPUS_MISMATCH");
            if (enrollment.courses().stream()
                .noneMatch(
                    course ->
                        course.curriculumId().equals(target.get("curriculum_id", UUID.class))))
              throw new TeachingConflict("ENROLLMENT_COURSE_MISMATCH");
            if (sql.fetchOne(
                    "select 1 from teaching.enrollment_class where enrollment_id=? and class_id=? and active",
                    enrollmentId,
                    classId)
                != null) throw new ClassOperationConflict("PREASSIGNMENT_ALREADY_ENROLLED");
            if (enrollment.settlementMode() == 0) {
              var classType = target.get("class_type", String.class);
              var mode = "VIP".equals(classType) || "ONE_ON_ONE".equals(classType) ? 1 : 2;
              enrollments.resolveSettlementMode(enrollmentId, mode);
            }
            admission.requireSeat(enrollment, target.get("class_type", String.class));
            var capacity = target.get("capacity", Integer.class);
            var members = target.get("member_count", Integer.class);
            if (capacity != null && members + admission.reserved(classId, enrollmentId) >= capacity)
              throw new TeachingConflict("CLASS_CAPACITY_REACHED");
            sql.execute(
                "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active)"
                    + " values (?,?,?,CURRENT_DATE,true)"
                    + " on conflict (enrollment_id,class_id) do update set active=true,joined_on=excluded.joined_on",
                verified.tenantId(),
                enrollmentId,
                classId);
            admission.joined(classId, enrollmentId, verified.accountId());
            var updated =
                sql.execute(
                    "update teaching.class_preassignment set status='CONFIRMED',confirmed_at=CURRENT_TIMESTAMP,"
                        + "version=version+1 where id=? and version=? and status='PENDING'",
                    id,
                    expected);
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            rememberRequest(
                verifiedTeaching,
                command.requestId(),
                "CLASS_PREASSIGNMENT_CONFIRM",
                id,
                requestFingerprint);
            audit(
                verified,
                "PREASSIGNMENT_CONFIRMED",
                id,
                schoolId,
                "enrollment=" + enrollmentId + ";class=" + classId);
            return preassignmentView(id, verified.tenantId());
          });
    }
  }

  @Override
  public ClassMergeResult mergeClass(UUID sourceClassId, MergeClass command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
      if (command.targetClassId() == null) throw new IllegalArgumentException("目标班级必填");
      var actor = actors.requireAction("CLASS_MERGE");
      var teaching = actors.requireResourceScope("TEACHING");
      if (!actor.tenantId().equals(teaching.tenantId())
          || !actor.accountId().equals(teaching.accountId()))
        throw new AccessDeniedException("无整班合并权限");
      var requestFingerprint =
          fingerprint("CLASS_MERGE", sourceClassId.toString(), command.targetClassId().toString());
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("CLASS_MERGE");
            var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
            if (!verified.tenantId().equals(verifiedTeaching.tenantId())
                || !verified.accountId().equals(verifiedTeaching.accountId()))
              throw new AccessDeniedException("无整班合并权限");
            var previous =
                previousRequest(
                    verifiedTeaching, command.requestId(), "CLASS_MERGE", requestFingerprint);
            if (previous != null) {
              if (!previous.equals(sourceClassId))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              var source = requireClass(verifiedTeaching, sourceClassId);
              var target = requireClass(verifiedTeaching, command.targetClassId());
              var counts = mergeRecordCounts(verified.tenantId(), command.requestId());
              return new ClassMergeResult(
                  sourceClassId,
                  command.targetClassId(),
                  counts[0],
                  counts[1],
                  source.get("status", String.class),
                  target.get("status", String.class));
            }
            var source = requireClass(verifiedTeaching, sourceClassId);
            var target =
                sourceClassId.equals(command.targetClassId())
                    ? source
                    : requireClass(verifiedTeaching, command.targetClassId());
            var schoolId = source.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该校区的整班合并权限");
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能合并班级");
            var preview = buildMergePreview(source, target, command.targetClassId());
            if (!preview.blockers().isEmpty())
              throw new ClassOperationConflict(preview.blockers().getFirst());
            var tenantId = verified.tenantId();
            var targetId = command.targetClassId();
            var migrated =
                sql.fetch(
                        "select ec.enrollment_id,ec.joined_on from teaching.enrollment_class ec"
                            + " where ec.class_id=? and ec.active"
                            + " and not exists (select 1 from teaching.enrollment_class t"
                            + " where t.class_id=? and t.enrollment_id=ec.enrollment_id and t.active)"
                            + " order by ec.joined_on,ec.enrollment_id",
                        sourceClassId,
                        targetId)
                    .map(
                        row ->
                            new Object[] {
                              row.get("enrollment_id", UUID.class),
                              row.get("joined_on", LocalDate.class)
                            });
            for (var item : migrated) {
              var enrollmentId = (UUID) item[0];
              var joinedOn = (LocalDate) item[1];
              endMembership(enrollmentId, sourceClassId, "MERGED", "整班合并");
              sql.execute(
                  "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active)"
                      + " values (?,?,?,?,true)"
                      + " on conflict (enrollment_id,class_id) do update set active=true,joined_on=excluded.joined_on",
                  tenantId,
                  enrollmentId,
                  targetId,
                  joinedOn);
              admission.joined(targetId, enrollmentId, verified.accountId());
            }
            endClassMemberships(sourceClassId, "MERGED", "整班合并");
            admission.endClassHolds(sourceClassId, verified.accountId());
            var migratedLessons =
                sql.execute(
                    "update teaching.lesson l set class_id=?,version=version+1"
                        + " where l.class_id=? and l.lesson_date>=CURRENT_DATE"
                        + " and l.status in ('DRAFT','PUBLISHED')"
                        + " and not exists (select 1 from teaching.attendance a where a.lesson_id=l.id)"
                        + " and not exists (select 1 from teaching.consumption c where c.lesson_id=l.id)",
                    targetId,
                    sourceClassId);
            var closed =
                sql.execute(
                    "update teaching.class set status='CLOSED',version=version+1"
                        + " where id=? and status in ('ACTIVE','STARTED')",
                    sourceClassId);
            if (closed != 1) throw new ClassOperationConflict("CLASS_MERGE_SOURCE_STATUS");
            sql.execute(
                "insert into teaching.class_merge(tenant_id,school_id,source_class_id,target_class_id,"
                    + "request_id,migrated_members,migrated_lessons,created_by)"
                    + " values (?,?,?,?,?,?,?,?)",
                tenantId,
                schoolId,
                sourceClassId,
                targetId,
                command.requestId(),
                migrated.size(),
                migratedLessons,
                verified.accountId());
            rememberRequest(
                verifiedTeaching,
                command.requestId(),
                "CLASS_MERGE",
                sourceClassId,
                requestFingerprint);
            audit(
                verified,
                "CLASS_MERGED",
                sourceClassId,
                schoolId,
                "members="
                    + migrated.size()
                    + ";lessons="
                    + migratedLessons
                    + ";target="
                    + targetId);
            return new ClassMergeResult(
                sourceClassId,
                targetId,
                migrated.size(),
                migratedLessons,
                "CLOSED",
                target.get("status", String.class));
          });
    }
  }

  @Override
  public Consumed consumed(UUID enrollmentId) {
    return consumed(enrollmentId, null);
  }

  @Override
  public Consumed consumed(UUID enrollmentId, UUID curriculumId) {
    var row =
        sql.fetchOne(
            "select coalesce(sum(hours),0) as hours, coalesce(sum(amount),0) as amount"
                + " from teaching.consumption where enrollment_id=? and (?::uuid is null or curriculum_id=?)",
            enrollmentId,
            curriculumId,
            curriculumId);
    return new Consumed(
        enrollmentId,
        row == null ? BigDecimal.ZERO : row.get("hours", BigDecimal.class),
        row == null ? BigDecimal.ZERO : row.get("amount", BigDecimal.class));
  } // ---------------------------------------------------------------- 班级

  @Override
  public ClassView createClass(CreateClass command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createClassWithTrace(command);
    }
  }

  @Override
  public ClassView closeClass(UUID classId, ClassLifecycleCommand command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      requireLifecycleCommand(classId, command);
      var scope = actors.requireResourceScope("TEACHING");
      var digest =
          fingerprint("CLASS_CLOSE", classId.toString(), command.expectedVersion().toString());
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var row = requireClass(verified, classId);
            var schoolId = row.get("school_id", UUID.class);
            requireClassAction(verified, schoolId, "CLASS_LIFECYCLE", "无班级生命周期权限");
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能结班");
            var previous = previousRequest(scope, command.requestId(), "CLASS_CLOSE", digest);
            if (previous != null) return classView(requireClass(verified, previous), school.name());
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            if (!"STARTED".equals(row.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_STARTED");
            if (sql.fetchExists(
                sql.selectOne()
                    .from("teaching.lesson")
                    .where(
                        "class_id=? and status<>'CLOSED' and (status<>'CANCELLED' or closed_at is null)",
                        classId))) throw new TeachingConflict("CLASS_HAS_OPEN_LESSONS");
            int changed =
                sql.execute(
                    "update teaching.class set status='CLOSED',closed_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status='STARTED'",
                    classId,
                    command.expectedVersion());
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            endClassMemberships(classId, "CLASS_CLOSED", "班级结班");
            admission.endClassHolds(classId, verified.accountId());
            rememberRequest(scope, command.requestId(), "CLASS_CLOSE", classId, digest);
            audit(
                verified,
                "CLASS_CLOSED",
                classId,
                schoolId,
                "status=STARTED->CLOSED;members-ended");
            return classView(requireClass(verified, classId), school.name());
          });
    }
  }

  @Override
  public ClassView updateClassCapacity(UUID classId, UpdateClassCapacity command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (classId == null
          || command == null
          || command.requestId() == null
          || command.expectedVersion() == null) throw new IllegalArgumentException("需要班级、请求身份和版本");
      if (command.capacity() != null && (command.capacity() < 0 || command.capacity() > 100000))
        throw new IllegalArgumentException("班级名额上限须为 0–100000 或不限");
      var reason = text(command.reason(), 200, "修改名额原因");
      if (reason == null) throw new IllegalArgumentException("修改名额原因必填");
      var scope = actors.requireResourceScope("TEACHING");
      var capacityText = Objects.toString(command.capacity(), "UNLIMITED");
      var fingerprint =
          fingerprint(
              "CLASS_CAPACITY",
              classId.toString(),
              command.expectedVersion().toString(),
              capacityText,
              reason);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var current =
                sql.fetchOne(
                    "select c.school_id,c.curriculum_id,c.status,c.version,c.capacity,"
                        + "(select count(*) from teaching.enrollment_class m"
                        + " where m.class_id=c.id and m.active) as member_count"
                        + " from teaching.class c where c.id=? for update",
                    classId);
            if (current == null) throw new AccessDeniedException("班级不存在或不可访问");
            var schoolId = current.get("school_id", UUID.class);
            requireClassForMaintenance(verified, classId);
            if (!verified.maintainableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("无该学校班级维护权限");
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能修改班级名额");
            var previous =
                previousRequest(scope, command.requestId(), "CLASS_CAPACITY", fingerprint);
            if (previous != null) return classView(requireClass(verified, previous), school.name());
            if (!Set.of("ACTIVE", "STARTED").contains(current.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            if (!current.get("version", Long.class).equals(command.expectedVersion()))
              throw new TeachingConflict("VERSION_CONFLICT");
            var members = current.get("member_count", Long.class).intValue();
            if (command.capacity() != null
                && command.capacity() < members + admission.reserved(classId, null))
              throw new TeachingConflict("CAPACITY_BELOW_MEMBER_COUNT");
            if (Objects.equals(command.capacity(), current.get("capacity", Integer.class)))
              throw new TeachingConflict("CLASS_CAPACITY_UNCHANGED");
            int changed =
                sql.execute(
                    "update teaching.class set capacity=?,version=version+1"
                        + " where id=? and version=? and status in ('ACTIVE','STARTED')",
                    command.capacity(),
                    classId,
                    command.expectedVersion());
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            rememberRequest(scope, command.requestId(), "CLASS_CAPACITY", classId, fingerprint);
            audit(
                verified,
                "CLASS_CAPACITY_UPDATED",
                classId,
                schoolId,
                "capacity=" + capacityText + ";reason=" + reason);
            return classView(requireClass(verified, classId), school.name());
          });
    }
  }

  @Override
  public ClassView cancelClass(UUID classId, CancelClass command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (classId == null
          || command == null
          || command.requestId() == null
          || command.expectedVersion() == null) throw new IllegalArgumentException("需要班级、请求身份与版本");
      var reason = text(command.reason(), 200, "取消原因");
      if (reason == null) throw new IllegalArgumentException("取消原因必填");
      var scope = actors.requireResourceScope("TEACHING");
      var fingerprint =
          fingerprint(
              "CLASS_CANCEL", classId.toString(), command.expectedVersion().toString(), reason);
      var kind = "CLASS_CANCEL";
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var current = requireClass(verified, classId);
            var schoolId = current.get("school_id", UUID.class);
            requireClassAction(verified, schoolId, "CLASS_LIFECYCLE", "无班级生命周期权限");
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能取消班级");
            var previous = previousRequest(scope, command.requestId(), kind, fingerprint);
            if (previous != null) return classView(requireClass(verified, previous), school.name());
            if (!current.get("version", Long.class).equals(command.expectedVersion()))
              throw new TeachingConflict("VERSION_CONFLICT");
            if (!Set.of("DRAFT", "ACTIVE").contains(current.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_CANCELABLE");
            int changed =
                sql.execute(
                    "update teaching.class set status='CANCELED',canceled_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status in ('DRAFT','ACTIVE')",
                    classId,
                    command.expectedVersion());
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            endClassMemberships(classId, "CLASS_CANCELED", reason);
            rememberRequest(scope, command.requestId(), kind, classId, fingerprint);
            admission.endClassHolds(classId, verified.accountId());
            audit(verified, "CLASS_CANCELED", classId, schoolId, "reason=" + reason);
            return classView(requireClass(verified, classId), school.name());
          });
    }
  }

  @Override
  public ClassView reviewClass(UUID classId, ClassLifecycleCommand command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      requireLifecycleCommand(classId, command);
      var scope = actors.requireResourceScope("TEACHING");
      var digest =
          fingerprint("CLASS_REVIEW", classId.toString(), command.expectedVersion().toString());
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var row = requireClass(verified, classId);
            var schoolId = row.get("school_id", UUID.class);
            requireClassAction(verified, schoolId, "CLASS_REVIEW", "无班级审核权限");
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能审核班级");
            var previous = previousRequest(scope, command.requestId(), "CLASS_REVIEW", digest);
            if (previous != null) return classView(requireClass(verified, previous), school.name());
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            if (!"DRAFT".equals(row.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_DRAFT");
            int changed =
                sql.execute(
                    "update teaching.class set status='ACTIVE',reviewed_at=CURRENT_TIMESTAMP,"
                        + "reviewed_by=?,version=version+1 where id=? and version=? and status='DRAFT'",
                    verified.accountId(),
                    classId,
                    command.expectedVersion());
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            rememberRequest(scope, command.requestId(), "CLASS_REVIEW", classId, digest);
            audit(verified, "CLASS_REVIEWED", classId, schoolId, "status=DRAFT->ACTIVE");
            return classView(requireClass(verified, classId), school.name());
          });
    }
  }

  @Override
  public ClassView openClass(UUID classId, ClassLifecycleCommand command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      requireLifecycleCommand(classId, command);
      var scope = actors.requireResourceScope("TEACHING");
      var digest =
          fingerprint("CLASS_OPEN", classId.toString(), command.expectedVersion().toString());
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var row = requireClass(verified, classId);
            var schoolId = row.get("school_id", UUID.class);
            requireClassAction(verified, schoolId, "CLASS_LIFECYCLE", "无班级生命周期权限");
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能开班");
            var previous = previousRequest(scope, command.requestId(), "CLASS_OPEN", digest);
            if (previous != null) return classView(requireClass(verified, previous), school.name());
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            if (!"ACTIVE".equals(row.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            var hasMember =
                sql.fetchOne(
                        "select 1 from teaching.enrollment_class where class_id=? and active limit 1",
                        classId)
                    != null;
            var hasPublishedLesson =
                sql.fetchOne(
                        "select 1 from teaching.lesson where class_id=?"
                            + " and status in ('PUBLISHED','CONFIRMED','CLOSED') limit 1",
                        classId)
                    != null;
            if (!hasMember || !hasPublishedLesson)
              throw new TeachingConflict("CLASS_OPEN_REQUIREMENTS_UNMET");
            int changed =
                sql.execute(
                    "update teaching.class set status='STARTED',opened_at=CURRENT_TIMESTAMP,"
                        + "schedule_locked=true,version=version+1"
                        + " where id=? and version=? and status='ACTIVE'",
                    classId,
                    command.expectedVersion());
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            rememberRequest(scope, command.requestId(), "CLASS_OPEN", classId, digest);
            audit(
                verified,
                "CLASS_OPENED",
                classId,
                schoolId,
                "status=ACTIVE->STARTED;schedule_locked=true");
            return classView(requireClass(verified, classId), school.name());
          });
    }
  }

  @Override
  public ClassView unlockClassSchedule(UUID classId, ClassLifecycleCommand command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      requireLifecycleCommand(classId, command);
      var scope = actors.requireResourceScope("TEACHING");
      var digest =
          fingerprint("CLASS_UNLOCK", classId.toString(), command.expectedVersion().toString());
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var row = requireClass(verified, classId);
            var schoolId = row.get("school_id", UUID.class);
            requireClassAction(verified, schoolId, "CLASS_LIFECYCLE", "无班级生命周期权限");
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能解锁排课");
            var previous = previousRequest(scope, command.requestId(), "CLASS_UNLOCK", digest);
            if (previous != null) return classView(requireClass(verified, previous), school.name());
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            if (!"STARTED".equals(row.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_STARTED");
            if (!Boolean.TRUE.equals(row.get("schedule_locked", Boolean.class)))
              throw new TeachingConflict("CLASS_SCHEDULE_NOT_LOCKED");
            int changed =
                sql.execute(
                    "update teaching.class set schedule_locked=false,version=version+1"
                        + " where id=? and version=? and status='STARTED' and schedule_locked",
                    classId,
                    command.expectedVersion());
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            rememberRequest(scope, command.requestId(), "CLASS_UNLOCK", classId, digest);
            audit(
                verified,
                "CLASS_SCHEDULE_UNLOCKED",
                classId,
                schoolId,
                "schedule_locked=true->false");
            return classView(requireClass(verified, classId), school.name());
          });
    }
  }

  @Override
  public ClassView copyClass(UUID classId, CopyClass command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (classId == null || command == null || command.requestId() == null)
        throw new IllegalArgumentException("需要班级与请求身份");
      var requested = text(command.name(), 100, "班级名称");
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var source = requireClass(verified, classId);
            var schoolId = source.get("school_id", UUID.class);
            requireClassAction(verified, schoolId, "CLASS_COPY", "无班级复制权限");
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能复制班级");
            // 缺省名称为“原名-副本”；同校重名时追加序号，保证班级名唯一。
            var base = Objects.toString(requested, source.get("name", String.class) + "-副本");
            var digest = fingerprint("CLASS_COPY", classId.toString(), base);
            var previous = previousRequest(scope, command.requestId(), "CLASS_COPY", digest);
            if (previous != null) return classView(requireClass(verified, previous), school.name());
            var name = base;
            for (int sequence = 2; nameTaken(schoolId, name); sequence++) {
              if (sequence > 100) throw new TeachingConflict("CLASS_NAME_TAKEN");
              name = base + "-" + sequence;
            }
            var newId = UUID.randomUUID();
            sql.execute(
                "insert into teaching.class(id,tenant_id,school_id,school_kind,curriculum_id,name,"
                    + "class_type,group_training,capacity,campus_id,campus_kind,begins_on,ends_on)"
                    + " select ?,tenant_id,school_id,school_kind,curriculum_id,?,class_type,"
                    + "group_training,capacity,campus_id,campus_kind,begins_on,ends_on"
                    + " from teaching.class where id=?",
                newId,
                name,
                classId);
            sql.execute(
                "insert into teaching.class_curriculum(tenant_id,class_id,curriculum_id,hours,price)"
                    + " select tenant_id,?,curriculum_id,hours,price"
                    + " from teaching.class_curriculum where class_id=?",
                newId,
                classId);
            rememberRequest(scope, command.requestId(), "CLASS_COPY", newId, digest);
            audit(verified, "CLASS_COPIED", newId, schoolId, "source=" + classId);
            return classView(requireClass(verified, newId), school.name());
          });
    }
  }

  @Override
  public ClassView updateClassPlanDates(UUID classId, UpdateClassPlanDates command) {
    if (classId == null
        || command == null
        || command.requestId() == null
        || command.expectedVersion() == null) throw new IllegalArgumentException("需要班级、请求身份和班级版本");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var row = requireClassForMaintenance(verified, classId);
            var schoolId = row.get("school_id", UUID.class);
            requireMaintainable(verified, schoolId);
            var school = schools.require(schoolId);
            if (!school.active()) throw new AccessDeniedException("学校已停用，不能修改班级");
            var period =
                ClassSchedulingPeriod.parse(
                    command.beginsOn(), command.endsOn(), row.get("class_type", String.class));
            var digest =
                fingerprint(
                    "CLASS_PLAN_DATES",
                    classId.toString(),
                    command.expectedVersion().toString(),
                    Objects.toString(period.beginsOn(), ""),
                    Objects.toString(period.endsOn(), ""));
            var previous =
                previousRequest(verified, command.requestId(), "CLASS_PLAN_DATES", digest);
            if (previous != null) return classView(row, school.name());
            if (!Set.of("ACTIVE", "STARTED").contains(row.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            if (period.equals(ClassSchedulingPeriod.saved(row)))
              return classView(row, school.name());
            if (sql.fetchOne(
                    "select 1 from teaching.lesson where class_id=? and status in ('DRAFT','PUBLISHED')"
                        + " and (lesson_date < cast(? as date) or lesson_date > cast(? as date)) limit 1",
                    classId,
                    period.beginsOn(),
                    period.endsOn())
                != null) throw new TeachingConflict("CLASS_PLAN_EXCLUDES_PENDING_LESSON");
            var updated =
                sql.execute(
                    "update teaching.class set begins_on=?,ends_on=?,version=version+1 where id=? and version=?",
                    period.beginsOn(),
                    period.endsOn(),
                    classId,
                    command.expectedVersion());
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            rememberRequest(verified, command.requestId(), "CLASS_PLAN_DATES", classId, digest);
            audit(
                verified,
                "CLASS_PLAN_DATES_UPDATED",
                classId,
                schoolId,
                "begins_on=" + period.beginsOn() + ",ends_on=" + period.endsOn());
            return classView(requireClass(verified, classId), school.name());
          });
    }
  }

  private ClassView createClassWithTrace(CreateClass command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    var name = text(command.name(), 100, "班级名称");
    if (name == null) throw new IllegalArgumentException("班级名称必填");
    var classType = classType(command.schoolId(), command.classType());
    var period = ClassSchedulingPeriod.parse(command.beginsOn(), command.endsOn(), classType);
    var requested = command.capacity();
    var capacity = requested == null ? defaultCapacity(command.schoolId(), classType) : requested;
    if (capacity != null && (capacity < 0 || capacity > 100000))
      throw new IllegalArgumentException("班级名额上限须为 0–100000");
    var scope = actors.requireResourceScope("TEACHING");
    requireMaintainable(scope, command.schoolId());
    var baseFingerprint =
        fingerprint(
            "CLASS",
            name,
            String.valueOf(command.curriculumId()),
            classType,
            Boolean.toString(command.groupTraining()),
            Objects.toString(capacity, ""));
    var fingerprint =
        period.beginsOn() == null && period.endsOn() == null
            ? baseFingerprint
            : fingerprint(
                baseFingerprint,
                Objects.toString(command.campusId(), ""),
                Objects.toString(period.beginsOn(), ""),
                Objects.toString(period.endsOn(), ""));
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          requireMaintainable(verified, command.schoolId());
          var school = schools.require(command.schoolId());
          if (!school.active()) throw new AccessDeniedException("学校已停用，不能新建班级");
          var previous = previousRequest(scope, command.requestId(), "CLASS", fingerprint);
          if (previous != null)
            return classView(requireClassForMaintenance(verified, previous), school.name());
          var curriculum = curricula.require(command.curriculumId(), "TEACHING_MAINTAIN", true);
          if (!command.schoolId().equals(curriculum.schoolId()))
            throw new AccessDeniedException("课程不属于该学校");
          if (!curriculum.active()) throw new TeachingConflict("CURRICULUM_INACTIVE");
          var campusId = command.campusId();
          // 新开班必须落在启用校区；校区停用后历史班级仍可读，但不能再用它开新班。
          if (campusId != null) schools.requireCampus(command.schoolId(), campusId);
          var id = UUID.randomUUID();
          try {
            sql.execute(
                "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,class_type,group_training,capacity,campus_id,begins_on,ends_on)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?)",
                id,
                scope.tenantId(),
                command.schoolId(),
                command.curriculumId(),
                name,
                classType,
                command.groupTraining(),
                capacity,
                campusId,
                period.beginsOn(),
                period.endsOn());
          } catch (RuntimeException error) {
            if (uniqueViolation(error)) throw new TeachingConflict("DUPLICATE_CLASS_NAME");
            throw error;
          }
          seedPrimaryCurriculum(scope.tenantId(), id, command.curriculumId());
          rememberRequest(scope, command.requestId(), "CLASS", id, fingerprint);
          audit(scope, "CLASS_CREATED", id, command.schoolId(), "");
          return classView(requireClass(verified, id), school.name());
        });
  }

  /**
   * 新班同步落一条主课程计划行：课时取该课程当前已发布价格版本的课时，计划课次留 0（课时口径与 teaching.class_curriculum.hours 一致，排课与退费继续按它计算）。
   */
  private void seedPrimaryCurriculum(UUID tenantId, UUID classId, UUID curriculumId) {
    var row =
        sql.fetchOne(
            "select pv.hours from product.price_version pv"
                + " join product.product p on p.id=pv.product_id"
                + " where p.tenant_id=? and p.curriculum_id=? and pv.status='PUBLISHED'"
                + " order by pv.effective_from desc, pv.version_no desc limit 1",
            tenantId,
            curriculumId);
    var hours = row == null ? null : row.get("hours", BigDecimal.class);
    sql.execute(
        "insert into teaching.class_curriculum(tenant_id,class_id,curriculum_id,hours)"
            + " values (?,?,?,?)",
        tenantId,
        classId,
        curriculumId,
        hours == null ? BigDecimal.ZERO : hours);
  }

  @Override
  public ClassView createOneOnOneClass(UUID enrollmentId, OneOnOneClass command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createOneOnOneClassWithTrace(enrollmentId, command);
    }
  }

  private ClassView createOneOnOneClassWithTrace(UUID enrollmentId, OneOnOneClass command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名和请求身份");
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          var enrollment = enrollments.require(enrollmentId);
          if (!verified.maintainableSchoolIds().contains(enrollment.schoolId()))
            throw new AccessDeniedException("无班级维护权限");
          if (!"ACTIVE".equals(enrollment.status()))
            throw new TeachingConflict("ENROLLMENT_NOT_ACTIVE");
          if (enrollment.courses().isEmpty())
            throw new TeachingConflict("ENROLLMENT_HAS_NO_COURSE");
          var school = schools.require(enrollment.schoolId());
          var previous =
              previousRequest(
                  scope,
                  command.requestId(),
                  "CLASS",
                  fingerprint("ONE_ON_ONE_CLASS", enrollmentId.toString()));
          if (previous != null)
            return classView(requireClassForMaintenance(verified, previous), school.name());
          if (!school.active()) throw new AccessDeniedException("学校已停用，不能新建班级");
          if (enrollment.campusId() != null)
            schools.requireCampus(enrollment.schoolId(), enrollment.campusId());
          var existing =
              sql.fetchOne(
                  "select c.id from teaching.class c"
                      + " join teaching.enrollment_class ec on ec.class_id=c.id"
                      + " where ec.enrollment_id=? and ec.active and c.class_type='ONE_ON_ONE'"
                      + " limit 1",
                  enrollmentId);
          if (existing != null)
            return classView(
                requireClassForMaintenance(verified, existing.get("id", UUID.class)),
                school.name());
          // 使用报名时的产品快照。历史已成班记录继续按原班级返回。
          if (!enrollment.oneOnOne()) throw new TeachingConflict("ENROLLMENT_NOT_ONE_ON_ONE");
          var course = enrollment.courses().getFirst();
          var curriculum = curricula.require(course.curriculumId(), "TEACHING_MAINTAIN", true);
          var studentName =
              sql.fetchOne("select name from archive.student where id=?", enrollment.studentId())
                  .get("name", String.class);
          var name = text(studentName + " · " + curriculum.name() + "（一对一）", 100, "班级名称");
          if (sql.fetchOne(
                  "select 1 from teaching.class where tenant_id=? and school_id=? and name=?",
                  scope.tenantId(),
                  enrollment.schoolId(),
                  name)
              != null)
            name = text(name + " " + enrollmentId.toString().substring(0, 6), 100, "班级名称");
          var beginsOn =
              command.beginsOn() == null
                  ? LocalDate.now()
                  : businessDate(command.beginsOn(), "开班日期");
          var endsOn =
              command.endsOn() == null
                  ? enrollment.validUntil()
                  : businessDate(command.endsOn(), "结班日期");
          if (endsOn != null && endsOn.isBefore(beginsOn))
            throw new IllegalArgumentException("结班日期不能早于开班日期");
          var id = UUID.randomUUID();
          try {
            sql.execute(
                "insert into teaching.class"
                    + " (id,tenant_id,school_id,curriculum_id,name,class_type,group_training,capacity,campus_id,begins_on,ends_on)"
                    + " values (?,?,?,?,?,'ONE_ON_ONE',?,1,?,?,?)",
                id,
                scope.tenantId(),
                enrollment.schoolId(),
                curriculum.id(),
                name,
                false,
                enrollment.campusId(),
                beginsOn,
                endsOn);
          } catch (RuntimeException error) {
            if (uniqueViolation(error)) throw new TeachingConflict("DUPLICATE_CLASS_NAME");
            throw error;
          }
          sql.execute(
              "insert into teaching.class_curriculum"
                  + " (id,tenant_id,class_id,curriculum_id,hours,price) values (?,?,?,?,?,?)",
              UUID.randomUUID(),
              scope.tenantId(),
              id,
              curriculum.id(),
              course.hours(),
              course.amount());
          sql.execute(
              "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active)"
                  + " values (?,?,?,?,true)",
              scope.tenantId(),
              enrollmentId,
              id,
              beginsOn);
          if (enrollment.settlementMode() == 0) enrollments.resolveSettlementMode(enrollmentId, 1);
          rememberRequest(
              scope,
              command.requestId(),
              "CLASS",
              id,
              fingerprint("ONE_ON_ONE_CLASS", enrollmentId.toString()));
          audit(verified, "CLASS_CREATED", id, enrollment.schoolId(), "one-on-one");
          audit(verified, "CLASS_MEMBER_ADDED", id, enrollment.schoolId(), enrollmentId.toString());
          return classView(requireClass(verified, id), school.name());
        });
  }

  @Override
  public ClassView addMember(UUID classId, AddClassMember command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return addMemberWithTrace(classId, command);
    }
  }

  private ClassView addMemberWithTrace(UUID classId, AddClassMember command) {
    if (classId == null || command == null || command.enrollmentId() == null)
      throw new IllegalArgumentException("需要班级和报名");
    return addMembersWithTrace(new AddClassMembers(command.enrollmentId(), List.of(classId)))
        .getFirst();
  }

  @Override
  public List<ClassView> addMembers(AddClassMembers command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return addMembersWithTrace(command);
    }
  }

  private List<ClassView> addMembersWithTrace(AddClassMembers command) {
    if (command == null || command.enrollmentId() == null || command.classIds().isEmpty())
      throw new IllegalArgumentException("需要报名和目标班级");
    if (command.classIds().size() > 20) throw new TeachingConflict("CLASS_MEMBER_BATCH_TOO_LARGE");
    if (new HashSet<>(command.classIds()).size() != command.classIds().size())
      throw new TeachingConflict("CLASS_MEMBER_BATCH_DUPLICATE_TARGET");
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          var enrollment = enrollments.require(command.enrollmentId());
          if (!"ACTIVE".equals(enrollment.status()))
            throw new TeachingConflict("ENROLLMENT_NOT_ACTIVE");
          if (enrollment.courses().isEmpty())
            throw new TeachingConflict("ENROLLMENT_HAS_NO_COURSE");
          var schoolId = enrollment.schoolId();
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无班级维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能调整班级成员");
          var classes = new ArrayList<Record>();
          for (var classId : command.classIds()) {
            var target = requireClassForMaintenance(verified, classId);
            if (!schoolId.equals(target.get("school_id", UUID.class)))
              throw new AccessDeniedException("报名与目标班级须属于同一学校");
            if (!Set.of("ACTIVE", "STARTED").contains(target.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            var classCampus = target.get("campus_id", UUID.class);
            if (classCampus != null
                && enrollment.campusId() != null
                && !classCampus.equals(enrollment.campusId()))
              throw new TeachingConflict("CAMPUS_MISMATCH");
            var curriculumId = target.get("curriculum_id", UUID.class);
            if (enrollment.courses().stream()
                .noneMatch(course -> curriculumId.equals(course.curriculumId())))
              throw new TeachingConflict("ENROLLMENT_COURSE_MISMATCH");
            classes.add(target);
          }
          if (enrollment.settlementMode() == 0) {
            var resolvedModes =
                classes.stream()
                    .map(
                        target -> {
                          var type = target.get("class_type", String.class);
                          return "VIP".equals(type) || "ONE_ON_ONE".equals(type) ? 1 : 2;
                        })
                    .collect(java.util.stream.Collectors.toSet());
            if (resolvedModes.size() != 1)
              throw new TeachingConflict("AUTO_SETTLEMENT_MODE_CLASS_TYPE_MISMATCH");
            enrollments.resolveSettlementMode(enrollment.id(), resolvedModes.iterator().next());
          }
          var schoolName = schools.require(schoolId).name();
          var result = new ArrayList<ClassView>();
          for (var target : classes) {
            var classId = target.get("id", UUID.class);
            boolean alreadyMember =
                sql.fetchOne(
                        "select 1 from teaching.enrollment_class where enrollment_id=? and class_id=? and active",
                        command.enrollmentId(),
                        classId)
                    != null;
            if (!alreadyMember) {
              admission.requireSeat(enrollment, target.get("class_type", String.class));
              var capacity = target.get("capacity", Integer.class);
              var memberCount = target.get("member_count", Integer.class);
              if (capacity != null
                  && memberCount + admission.reserved(classId, enrollment.id()) >= capacity)
                throw new TeachingConflict("CLASS_CAPACITY_REACHED");
              sql.execute(
                  "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on)"
                      + " values (?,?,?,CURRENT_DATE)",
                  scope.tenantId(),
                  command.enrollmentId(),
                  classId);
              admission.joined(classId, enrollment.id(), verified.accountId());
              audit(scope, "CLASS_MEMBER_ADDED", classId, schoolId, "members");
            }
            result.add(classView(requireClass(verified, classId), schoolName));
          }
          return List.copyOf(result);
        });
  }

  private TransferPlan.TransferPlanView entry(Record r) {
    return new TransferPlan.TransferPlanView(
        r.get("id", UUID.class),
        r.get("enrollment_id", UUID.class),
        r.get("target_id", UUID.class),
        r.get("from_class", UUID.class),
        r.get("to_class", UUID.class),
        r.get("effective_on", LocalDate.class),
        r.get("strategy", String.class),
        r.get("out_hours", BigDecimal.class),
        r.get("in_hours", BigDecimal.class),
        r.get("credit", BigDecimal.class),
        r.get("delta", BigDecimal.class),
        r.get("debt", BigDecimal.class),
        r.get("paid_credit", BigDecimal.class),
        r.get("releasable", BigDecimal.class),
        r.get("internal_amount", BigDecimal.class),
        r.get("independent", Boolean.class),
        r.get("terms", String.class),
        r.get("reason", String.class),
        r.get("state", String.class),
        r.get("transfer_id", UUID.class),
        r.get("applicant", UUID.class),
        r.get("reviewer", UUID.class),
        r.get("reference", String.class),
        r.get("special_id", UUID.class),
        r.get("debt_terms", String.class),
        r.get("settlement", BigDecimal.class),
        r.get("school_id", UUID.class),
        r.get("target_school", UUID.class),
        r.get("approval_id", UUID.class),
        r.get("target_approval", UUID.class));
  }

  private Record planRow(UUID id) {
    var row = sql.fetchOne("select * from teaching.transfer_plan where id=?", id);
    if (row == null) throw new TeachingConflict("TRANSFER_PLAN_NOT_FOUND");
    return row;
  }

  private BigDecimal receivedForTransfer(UUID id) {
    return sql.fetchOne(
            "select coalesce(sum(a.amount),0) total from funds.allocation a join funds.receipt r on r.id=a.receipt_id and r.tenant_id=a.tenant_id where a.enrollment_id=? and a.status='ACTIVE' and r.status='CONFIRMED'",
            id)
        .get("total", BigDecimal.class);
  }

  @Override
  public List<TransferPlan.TransferPlanView> transferPlans(UUID schoolId, boolean finance) {
    String action = finance ? "RECEIPT_REVIEW" : "TEACHING_MAINTAIN";
    var actor = actors.requireAction(action);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var who = actors.requireActionInTransaction(action);
          if (!who.schools().contains(schoolId)) throw new AccessDeniedException("无转班台账权限");
          return sql
              .fetch(
                  "select * from teaching.transfer_plan where school_id=? or target_school=? order by created_at desc",
                  schoolId,
                  schoolId)
              .stream()
              .filter(
                  r ->
                      who.schools().contains(r.get("school_id", UUID.class))
                          && who.schools().contains(r.get("target_school", UUID.class))
                          && (finance || who.accountId().equals(r.get("applicant"))))
              .map(this::entry)
              .toList();
        });
  }

  @Override
  public TransferPlan.TransferPlanView planTransfer(UUID id, TransferPlan plan) {
    if (plan == null
        || plan.transfer() == null
        || plan.effectiveOn() == null
        || plan.strategy() == null) throw new IllegalArgumentException("转班计划不完整");
    runTransfer(id, plan.transfer(), plan, true);
    return ownPlan(plan.transfer().requestId());
  }

  private TransferPlan.TransferPlanView ownPlan(UUID id) {
    var scope = actors.requireAction("TEACHING_MAINTAIN");
    return tx.execute(scope.tenantId(), () -> entry(ownPlanRow(id)));
  }

  private Record ownPlanRow(UUID id) {
    var actor = actors.requireActionInTransaction("TEACHING_MAINTAIN");
    var row = planRow(id);
    if (!actor.accountId().equals(row.get("applicant"))
        || !actor.schools().contains(row.get("school_id", UUID.class))
        || !actor.schools().contains(row.get("target_school", UUID.class)))
      throw new AccessDeniedException("请由原经办人办理");
    return row;
  }

  @Override
  public TransferPlan.TransferPlanView decideTransfer(
      UUID id, TransferPlan.TransferDecision decision) {
    if (decision == null || decision.action() == null) throw new IllegalArgumentException("需要操作");
    if ("EXECUTE".equals(decision.action())) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      var row = tx.execute(actor.tenantId(), () -> ownPlanRow(id));
      var v = entry(row);
      if (v.transferId() != null) return v;
      var c =
          new TransferClassMember(
              id,
              v.fromClass(),
              v.toClass(),
              row.get("price_id", UUID.class),
              row.get("approval_id", UUID.class),
              v.reason());
      runTransfer(
          v.enrollmentId(),
          c,
          new TransferPlan(
              c,
              v.targetEnrollmentId(),
              row.get("target_approval", UUID.class),
              v.effectiveOn(),
              v.strategy(),
              v.outHours(),
              v.independent(),
              v.terms(),
              v.specialApprovalId(),
              v.debtTerms(),
              v.settlement()),
          false);
      return ownPlan(id);
    }
    boolean cancel = "CANCEL".equals(decision.action());
    String action = cancel ? "TEACHING_MAINTAIN" : "RECEIPT_REVIEW";
    var actor = actors.requireAction(action);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var who = actors.requireActionInTransaction(action);
          var r = cancel ? ownPlanRow(id) : planRow(id);
          var v = entry(r);
          if (!who.schools().contains(r.get("school_id", UUID.class))
              || !who.schools().contains(r.get("target_school", UUID.class))
              || (!cancel && who.accountId().equals(v.applicant())))
            throw new AccessDeniedException("需要双方学校独立财务复核");
          if (cancel && Set.of("READY", "REVIEW").contains(v.state()))
            sql.execute("update teaching.transfer_plan set state='REJECTED' where id=?", id);
          else if ("REVIEW".equals(v.state())
              && Set.of("APPROVE", "REJECT").contains(decision.action())) {
            sql.execute(
                "update teaching.transfer_plan set state=?,reviewer=?,reviewed_at=current_timestamp where id=?",
                "APPROVE".equals(decision.action()) ? "READY" : "REJECTED",
                who.accountId(),
                id);
          } else if ("SETTLE".equals(decision.action())
              && v.independent()
              && "POSTED".equals(v.state())) {
            var ref = text(decision.reference(), 200, "结算凭证");
            if (ref == null) throw new IllegalArgumentException("请填写结算凭证");
            sql.execute(
                "update teaching.transfer_plan set state='SETTLED',settled_by=?,settled_at=current_timestamp,reference=? where id=?",
                who.accountId(),
                ref,
                id);
          } else throw new TeachingConflict("TRANSFER_PLAN_STATE");
          return entry(planRow(id));
        });
  }

  @Override
  public ClassView transferMember(UUID enrollmentId, TransferClassMember command) {
    return runTransfer(enrollmentId, command, null, false);
  }

  private record TransferBalance(
      BigDecimal purchased, BigDecimal hours, BigDecimal net, BigDecimal value) {}

  // 与退课一致，累计分摊优惠，尾差随最后一门课程。旧流水不能定位课程时拒绝猜分。
  private TransferBalance transferBalance(
      org.teraschool.enrollment.api.EnrollmentAccess.EnrollmentRef e,
      UUID curriculum,
      boolean repriced) {
    var total = consumed(e.id(), null);
    var cancelled = enrollments.cancelledAmount(e.id());
    if (e.courses().size() <= 1) {
      if (repriced
          && (e.courses().isEmpty()
              || !Objects.equals(curriculum, e.courses().getFirst().curriculumId())))
        throw new TeachingConflict("TRANSFER_COURSE_SCOPE_REQUIRED");
      var net = e.price().subtract(e.discount());
      return new TransferBalance(
          e.hours(),
          e.hours().subtract(e.cancelledHours()).subtract(total.hours()),
          net,
          net.subtract(cancelled).subtract(total.amount()));
    }
    var gross = BigDecimal.ZERO;
    var allocated = BigDecimal.ZERO;
    var unknown = total.hours();
    var unknownMoney = total.amount();
    var unknownCancelled = e.cancelledHours();
    TransferBalance result = null;
    if (e.price().signum() <= 0) throw new TeachingConflict("TRANSFER_COURSE_SCOPE_REQUIRED");
    for (var course : e.courses()) {
      gross = gross.add(course.amount());
      var discount = e.discount().multiply(gross).divide(e.price(), 2, RoundingMode.HALF_UP);
      var part = consumed(e.id(), course.curriculumId());
      unknown = unknown.subtract(part.hours());
      unknownMoney = unknownMoney.subtract(part.amount());
      unknownCancelled = unknownCancelled.subtract(course.cancelledHours());
      cancelled = cancelled.subtract(course.cancelledAmount());
      if (Objects.equals(curriculum, course.curriculumId())) {
        if (result != null) throw new TeachingConflict("TRANSFER_COURSE_SCOPE_REQUIRED");
        var net = course.amount().subtract(discount.subtract(allocated));
        result =
            new TransferBalance(
                course.hours(),
                course.hours().subtract(course.cancelledHours()).subtract(part.hours()),
                net,
                net.subtract(course.cancelledAmount()).subtract(part.amount()));
      }
      allocated = discount;
    }
    if (result == null
        || gross.compareTo(e.price()) != 0
        || unknown.signum() != 0
        || unknownMoney.signum() != 0
        || unknownCancelled.signum() != 0
        || cancelled.signum() != 0) throw new TeachingConflict("TRANSFER_COURSE_SCOPE_REQUIRED");
    return result;
  }

  private ClassView runTransfer(
      UUID enrollmentId, TransferClassMember command, TransferPlan plan, boolean stage) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (enrollmentId == null
          || command == null
          || command.requestId() == null
          || command.expectedFromClassId() == null
          || command.toClassId() == null
          || command.expectedFromClassId().equals(command.toClassId())
              != (plan != null && "REPLACE".equals(plan.strategy())))
        throw new IllegalArgumentException("需要请求身份、原班、新班和报名");
      var reason = text(command.reason(), 200, "转班原因");
      if (reason == null) throw new IllegalArgumentException("转班原因必填");
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      var resourceScope = actors.requireResourceScope("TEACHING");
      if (!scope.tenantId().equals(resourceScope.tenantId())
          || !scope.accountId().equals(resourceScope.accountId()))
        throw new AccessDeniedException("无教务转班权限");
      var requestFingerprint =
          fingerprint(
              "ENROLLMENT_CLASS_TRANSFER",
              enrollmentId.toString(),
              command.expectedFromClassId().toString(),
              command.toClassId().toString(),
              Objects.toString(command.toPriceVersionId(), ""),
              Objects.toString(command.approvalId(), ""),
              reason);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
            var previous =
                previousRequest(
                    verifiedTeaching, command.requestId(), "CLASS_TRANSFER", requestFingerprint);
            if (previous != null) {
              var previousClass = requireClassForMaintenance(verifiedTeaching, previous);
              return classView(
                  previousClass,
                  schools.require(previousClass.get("school_id", UUID.class)).name());
            }
            var source =
                requireClassForMaintenance(verifiedTeaching, command.expectedFromClassId());
            var target = requireClassForMaintenance(verifiedTeaching, command.toClassId());
            var schoolId = source.get("school_id", UUID.class);
            var targetSchoolId = target.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("报名不属于可管理学校");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能转班");
            if (!schoolId.equals(targetSchoolId) && !schools.require(targetSchoolId).active())
              throw new AccessDeniedException("目标学校已停用，不能转班");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能转班");
            if (!Set.of("ACTIVE", "STARTED").contains(source.get("status", String.class))
                || !Set.of("ACTIVE", "STARTED").contains(target.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            var enrollment = enrollments.require(enrollmentId);
            if (!schoolId.equals(enrollment.schoolId()))
              throw new AccessDeniedException("报名不属于该学校");
            if (!"ACTIVE".equals(enrollment.status()))
              throw new TeachingConflict("ENROLLMENT_NOT_ACTIVE");
            var sourceCurriculum = source.get("curriculum_id", UUID.class);
            var targetCurriculum = target.get("curriculum_id", UUID.class);
            boolean replacement = plan != null && "REPLACE".equals(plan.strategy());
            if (replacement
                && (!Boolean.TRUE.equals(source.get("group_training"))
                    || plan.terms() == null
                    || plan.terms().isBlank()))
              throw new TeachingConflict("GROUP_CONTRACT_REQUIRED");
            boolean cross = !schoolId.equals(targetSchoolId);
            if (cross && plan == null)
              throw new TeachingConflict("TRANSFER_INTERSCHOOL_CONFIRMATION_REQUIRED");
            if (!verified.schools().contains(targetSchoolId))
              throw new AccessDeniedException("无转入学校权限");
            boolean repriced =
                replacement
                    || cross
                    || command.toPriceVersionId() != null
                    || !Objects.equals(sourceCurriculum, targetCurriculum);
            boolean ordinary =
                !repriced
                    && enrollment.settlementMode() != 0
                    && Objects.equals(source.get("campus_id"), target.get("campus_id"))
                    && Objects.equals(source.get("class_type"), target.get("class_type"))
                    && Objects.equals(source.get("group_training"), target.get("group_training"));
            var today = sql.fetchOne("select current_date as today").get("today", LocalDate.class);
            var effective = plan == null ? today : plan.effectiveOn();
            if (stage && effective.isBefore(today) || !stage && effective.isAfter(today))
              throw new TeachingConflict("TRANSFER_EFFECTIVE_DATE");
            if (enrollment.validUntil() != null
                && enrollment.validUntil().isBefore(stage ? effective : today))
              throw new TeachingConflict("TRANSFER_ENROLLMENT_EXPIRED");
            if (enrollments.suspensionOn(enrollmentId, stage ? effective : today) != null)
              throw new TeachingConflict("TRANSFER_SUSPENDED");
            var balance = transferBalance(enrollment, sourceCurriculum, repriced);
            var remaining = balance.hours();
            if (remaining.signum() <= 0) throw new TeachingConflict("TRANSFER_NO_REMAINING_HOURS");
            var zero = BigDecimal.ZERO.setScale(2);
            var feeDelta = zero;
            var hoursDelta = zero;
            var credit = zero;
            var outHours = remaining;
            var inHours = remaining;
            var moving = enrollment;
            var debt = zero;
            var paidCredit = zero;
            var releasable = zero;
            var offset = zero;
            String terms = plan == null || plan.terms() == null ? "" : plan.terms().trim();
            if (terms.length() > 500) throw new IllegalArgumentException("专项说明过长");
            if (repriced) {
              if (command.toPriceVersionId() == null)
                throw new TeachingConflict("TRANSFER_PRICE_VERSION_REQUIRED");
              var price =
                  prices.require(command.toPriceVersionId(), target.get("campus_id", UUID.class));
              if (!targetSchoolId.equals(price.schoolId())
                  || !Objects.equals(targetCurriculum, price.curriculumId())
                  || !"PUBLISHED".equals(price.status()))
                throw new TeachingConflict("TRANSFER_PRICE_VERSION_MISMATCH");
              if (command.approvalId() == null)
                throw new org.teraschool.approval.api.ApprovalConflict("APPROVAL_REQUIRED");
              if (plan == null
                  || plan.targetEnrollmentId() == null
                  || plan.targetEnrollmentId().equals(enrollmentId))
                throw new TeachingConflict("TRANSFER_TARGET_ENROLLMENT_REQUIRED");
              if (!actors
                  .requireActionInTransaction("ENROLLMENT_READ")
                  .schools()
                  .containsAll(List.of(schoolId, targetSchoolId)))
                throw new AccessDeniedException("需要双方报名查询权限");
              moving = enrollments.require(plan.targetEnrollmentId());
              if (!moving.schoolId().equals(targetSchoolId)
                  || enrollments.suspensionOn(moving.id(), stage ? effective : today) != null
                  || moving.campusId() != null
                      && target.get("campus_id") != null
                      && !moving.campusId().equals(target.get("campus_id"))
                  || (!cross && (replacement == moving.studentId().equals(enrollment.studentId())))
                  || !"ACTIVE".equals(moving.status())
                  || moving.courses().size() != 1
                  || !targetCurriculum.equals(moving.courses().getFirst().curriculumId())
                  || moving.validUntil() != null
                      && moving.validUntil().isBefore(stage ? effective : today)
                  || moving.cancelledHours().signum() != 0
                  || consumed(moving.id(), null).hours().signum() != 0
                  || receivedForTransfer(moving.id()).signum() != 0
                  || sql.fetchOne(
                          "select 1 from enrollment.enrollment e where e.id=? and e.price_version_id=? and not exists(select 1 from teaching.enrollment_class where enrollment_id=e.id) and not exists(select 1 from teaching.transfer_plan where target_id=e.id and transfer_id is not null)",
                          moving.id(),
                          command.toPriceVersionId())
                      == null) throw new TeachingConflict("TRANSFER_TARGET_UNAVAILABLE");
              if (cross
                  && !moving.studentId().equals(enrollment.studentId())
                  && sql.fetchOne(
                          "select 1 from archive.student a join archive.student b on a.cert_type=b.cert_type and a.cert_code=b.cert_code where a.id=? and b.id=? and nullif(trim(a.cert_code),'') is not null",
                          enrollment.studentId(),
                          moving.studentId())
                      == null) throw new TeachingConflict("TRANSFER_STUDENT_MISMATCH");
              if (cross && plan.targetApprovalId() == null)
                throw new TeachingConflict("TRANSFER_INTERSCHOOL_CONFIRMATION_REQUIRED");
              if ((cross
                      || moving.settlementMode() != enrollment.settlementMode()
                      || moving.discount().signum() > 0)
                  && terms.isBlank()) throw new TeachingConflict("TRANSFER_SPECIAL_TERMS_REQUIRED");
              var net = balance.net();
              var left = balance.value();
              if (plan.hours() != null && plan.hours().stripTrailingZeros().scale() > 2)
                throw new IllegalArgumentException("转出课时最多两位小数");
              outHours =
                  plan.hours() == null
                      ? remaining
                      : plan.hours().setScale(2, RoundingMode.UNNECESSARY);
              if (outHours.signum() <= 0 || outHours.compareTo(remaining) > 0 || left.signum() < 0)
                throw new TeachingConflict("TRANSFER_INVALID_REMAINING_VALUE");
              credit =
                  outHours.compareTo(remaining) == 0
                      ? left
                      : net.multiply(outHours).divide(balance.purchased(), 2, RoundingMode.HALF_UP);
              boolean gift = "GIFT".equals(plan.strategy());
              if (credit.compareTo(left) > 0
                  || (gift ? net.signum() != 0 || credit.signum() != 0 : credit.signum() <= 0))
                throw new TeachingConflict("TRANSFER_INVALID_REMAINING_VALUE");
              var unitPrice = new BigDecimal(price.price());
              var unitHours = new BigDecimal(price.hours());
              if ((!gift && unitPrice.signum() <= 0) || unitHours.signum() <= 0)
                throw new TeachingConflict("TRANSFER_PRICE_VERSION_MISMATCH");
              inHours =
                  switch (plan.strategy()) {
                    case "PACKAGE" -> unitHours;
                    case "HOURS", "GIFT", "REPLACE" -> outHours;
                    case "VALUE" ->
                        credit.multiply(unitHours).divide(unitPrice, 2, RoundingMode.DOWN);
                    default -> throw new IllegalArgumentException("请选择权益折算方式");
                  };
              var targetDue =
                  unitPrice
                      .multiply(inHours)
                      .divide(unitHours, 2, RoundingMode.HALF_UP)
                      .subtract(moving.discount());
              if (gift && targetDue.signum() != 0
                  || inHours.signum() <= 0
                  || moving.hours().compareTo(inHours) != 0
                  || moving.price().subtract(moving.discount()).compareTo(targetDue) != 0
                  || moving.netAmount().compareTo(targetDue) < 0
                  || targetDue.signum() < 0)
                throw new TeachingConflict("TRANSFER_TARGET_PRICE_MISMATCH");
              if (replacement
                  && (outHours.compareTo(remaining) != 0
                      || targetDue.compareTo(credit) != 0
                      || receivedForTransfer(enrollmentId).signum() != 0))
                throw new TeachingConflict("GROUP_REPLACEMENT_AMOUNT_MISMATCH");
              feeDelta = targetDue.subtract(credit);
              hoursDelta = inHours.subtract(outHours);
              debt = enrollment.netAmount().subtract(receivedForTransfer(enrollmentId)).max(zero);
              if (replacement) debt = zero;
              paidCredit = credit.subtract(debt).max(zero);
              releasable = feeDelta.negate().max(zero).min(paidCredit);
              offset = credit.min(targetDue);
              if (cross
                  && debt.signum() > 0
                  && (plan.specialApprovalId() == null
                      || text(plan.debtTerms(), 500, "催收、收款与欠费归属") == null
                      || plan.settlement() == null))
                throw new TeachingConflict("TRANSFER_DEBT_OUTSTANDING");
              if ((gift
                      || moving.settlementMode() != enrollment.settlementMode()
                      || moving.discount().signum() > 0)
                  && (plan.specialApprovalId() == null || terms.isBlank()))
                throw new TeachingConflict("TRANSFER_SPECIAL_TERMS_REQUIRED");
              if (plan.specialApprovalId() != null
                  && (plan.specialApprovalId().equals(command.approvalId())
                      || plan.specialApprovalId().equals(plan.targetApprovalId())))
                throw new TeachingConflict("TRANSFER_SPECIAL_TERMS_REQUIRED");
            } else if (plan != null
                && (!"MOVE".equals(plan.strategy())
                    || plan.targetEnrollmentId() != null
                    || plan.independent()
                    || plan.targetApprovalId() != null))
              throw new TeachingConflict("TRANSFER_PRICE_VERSION_REQUIRED");
            var settlementDirection =
                feeDelta.signum() > 0 ? "CHARGE" : feeDelta.signum() < 0 ? "REFUND" : "NONE";
            var movingId = moving.id();
            var membership =
                sql.fetchOne(
                    "select 1 from teaching.enrollment_class where enrollment_id=? and class_id=?"
                        + " and active for update",
                    enrollmentId,
                    command.expectedFromClassId());
            if (membership == null) throw new TeachingConflict("SOURCE_CLASS_MEMBERSHIP_CHANGED");
            var targetMembership =
                sql.fetchOne(
                    "select 1 from teaching.enrollment_class where enrollment_id=? and class_id=?"
                        + " and active for update",
                    movingId,
                    command.toClassId());
            if (targetMembership != null) throw new TeachingConflict("TARGET_CLASS_ALREADY_ACTIVE");
            var targetCapacity = target.get("capacity", Integer.class);
            var targetMembers = target.get("member_count", Integer.class);
            admission.requireSeat(moving, target.get("class_type", String.class));
            if (targetCapacity != null
                && targetMembers
                        - (replacement ? 1 : 0)
                        + admission.reserved(command.toClassId(), movingId)
                    >= targetCapacity) throw new TeachingConflict("CLASS_CAPACITY_REACHED");
            if (!ordinary && command.approvalId() == null)
              throw new org.teraschool.approval.api.ApprovalConflict("APPROVAL_REQUIRED");
            if (sql.fetchOne(
                    """
                select 1 from teaching.lesson target
                join teaching.lesson other on other.lesson_date=target.lesson_date
                  and other.starts_at<target.ends_at and target.starts_at<other.ends_at
                join teaching.enrollment_class m on m.class_id=other.class_id and m.active
                join enrollment.enrollment e on e.id=m.enrollment_id
                where target.class_id=? and target.lesson_date>=greatest(current_date,?::date)
                  and target.status in ('DRAFT','PUBLISHED') and other.status in ('DRAFT','PUBLISHED')
                  and e.student_id in (?,?) and not(? and m.enrollment_id=? and m.class_id=?)
                limit 1
                """,
                    command.toClassId(),
                    effective,
                    moving.studentId(),
                    enrollment.studentId(),
                    outHours.compareTo(remaining) == 0,
                    enrollmentId,
                    command.expectedFromClassId())
                != null) throw new TeachingConflict("TRANSFER_SCHEDULE_CONFLICT");

            if (plan != null) {
              if (plan.settlement() != null && plan.settlement().stripTrailingZeros().scale() > 2)
                throw new IllegalArgumentException("结算金额最多两位小数");
              var settlement =
                  plan.settlement() == null
                      ? offset
                      : plan.settlement().setScale(2, RoundingMode.UNNECESSARY);
              if (settlement.signum() < 0
                  || (!plan.independent() && settlement.compareTo(offset) != 0)
                  || settlement.compareTo(offset) != 0 && terms.isBlank())
                throw new TeachingConflict("TRANSFER_SETTLEMENT_INVALID");
              if (!repriced && (plan.specialApprovalId() != null || plan.debtTerms() != null))
                throw new TeachingConflict("TRANSFER_PRICE_VERSION_REQUIRED");
              var snapshot =
                  fingerprint(
                      requestFingerprint,
                      replacement
                          ? groupReplacement.replacementSnapshot(
                              command.expectedFromClassId(),
                              enrollmentId,
                              movingId,
                              credit,
                              verified.accountId(),
                              false)
                          : "",
                      schoolId.toString(),
                      targetSchoolId.toString(),
                      source.get("version").toString(),
                      target.get("version").toString(),
                      enrollment.toString(),
                      balance.toString(),
                      moving.toString(),
                      effective.toString(),
                      plan.strategy(),
                      outHours.toPlainString(),
                      inHours.toPlainString(),
                      credit.toPlainString(),
                      feeDelta.toPlainString(),
                      debt.toPlainString(),
                      Objects.toString(plan.targetApprovalId(), ""),
                      Boolean.toString(plan.independent()),
                      Objects.toString(plan.specialApprovalId(), ""),
                      Objects.toString(plan.debtTerms(), ""),
                      settlement.toPlainString(),
                      terms);
              if (stage)
                sql.execute(
                    """
 insert into teaching.transfer_plan(tenant_id,id,school_id,target_school,enrollment_id,target_id,from_class,to_class,price_id,approval_id,target_approval,effective_on,strategy,out_hours,in_hours,credit,delta,debt,paid_credit,releasable,internal_amount,independent,terms,reason,snapshot,applicant,state,special_id,debt_terms,settlement)
 values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) on conflict do nothing
 """,
                    scope.tenantId(),
                    command.requestId(),
                    schoolId,
                    targetSchoolId,
                    enrollmentId,
                    plan.targetEnrollmentId(),
                    command.expectedFromClassId(),
                    command.toClassId(),
                    command.toPriceVersionId(),
                    command.approvalId(),
                    plan.targetApprovalId(),
                    effective,
                    plan.strategy(),
                    outHours,
                    inHours,
                    credit,
                    feeDelta,
                    debt,
                    paidCredit,
                    releasable,
                    offset,
                    plan.independent(),
                    terms,
                    reason,
                    snapshot,
                    scope.accountId(),
                    repriced ? "REVIEW" : "READY",
                    plan.specialApprovalId(),
                    plan.debtTerms(),
                    settlement);
              var row = ownPlanRow(command.requestId());
              if (!snapshot.equals(row.get("snapshot")))
                throw new TeachingConflict("TRANSFER_PLAN_CHANGED");
              if (stage) return classView(target, schools.require(targetSchoolId).name());
              if (!"READY".equals(row.get("state")) || repriced && row.get("reviewer") == null)
                throw new TeachingConflict("TRANSFER_REVIEW_REQUIRED");
            } else if (sql.fetchOne(
                    "select 1 from teaching.transfer_plan where id=?", command.requestId())
                != null) throw new TeachingConflict("TRANSFER_PLAN_STATE");
            resolveAutoMode(moving, command.toClassId());
            approvals.consume(
                "ENROLLMENT_TRANSFER",
                schoolId,
                enrollmentId,
                feeDelta.abs(),
                command.approvalId());
            if (repriced && plan.specialApprovalId() != null)
              approvals.consume(
                  "ENROLLMENT_TRANSFER",
                  schoolId,
                  enrollmentId,
                  cross ? debt : zero,
                  plan.specialApprovalId());
            if (cross)
              approvals.consume(
                  "ENROLLMENT_TRANSFER",
                  targetSchoolId,
                  movingId,
                  feeDelta.abs(),
                  plan.targetApprovalId());
            if (replacement)
              groupReplacement.replacementSnapshot(
                  command.expectedFromClassId(),
                  enrollmentId,
                  movingId,
                  credit,
                  verified.accountId(),
                  true);
            if (repriced)
              enrollments.transferCredit(
                  enrollmentId,
                  movingId,
                  sourceCurriculum,
                  verified.accountId(),
                  command.requestId(),
                  outHours,
                  credit,
                  offset);
            admission.joined(command.toClassId(), movingId, verified.accountId());
            if (outHours.compareTo(remaining) == 0)
              endMembership(enrollmentId, command.expectedFromClassId(), "TRANSFERRED", reason);
            int joined =
                sql.execute(
                    "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on)"
                        + " values (?,?,?,CURRENT_DATE) on conflict (enrollment_id,class_id)"
                        + " do update set active=true,joined_on=excluded.joined_on"
                        + " where not teaching.enrollment_class.active",
                    scope.tenantId(),
                    movingId,
                    command.toClassId());
            if (joined != 1) throw new TeachingConflict("TARGET_CLASS_ALREADY_ACTIVE");
            var transferId = UUID.randomUUID();
            sql.execute(
                "insert into teaching.class_transfer(id,tenant_id,enrollment_id,from_class_id,"
                    + "to_class_id,approval_id,reason,actor_id,from_school_id,to_school_id,"
                    + "from_curriculum_id,to_curriculum_id,to_price_version_id,fee_delta,"
                    + "settlement_direction,approval_amount,group_replacement)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                transferId,
                scope.tenantId(),
                enrollmentId,
                command.expectedFromClassId(),
                command.toClassId(),
                command.approvalId(),
                reason,
                scope.accountId(),
                schoolId,
                targetSchoolId,
                sourceCurriculum,
                targetCurriculum,
                command.toPriceVersionId(),
                feeDelta,
                settlementDirection,
                feeDelta.abs(),
                replacement);
            if (feeDelta.signum() != 0) {
              var differenceId =
                  differences.record(
                      new DifferenceLedger.RecordDifference(
                          schoolId,
                          DifferenceLedger.CLASS_TRANSFER,
                          transferId,
                          enrollmentId,
                          command.toClassId(),
                          null,
                          feeDelta,
                          hoursDelta,
                          "转班差价："
                              + source.get("name", String.class)
                              + "→"
                              + target.get("name", String.class)));
              if (differenceId != null)
                sql.execute(
                    "update teaching.class_transfer set difference_id=? where id=?",
                    differenceId,
                    transferId);
            }
            if (plan != null)
              sql.execute(
                  "update teaching.transfer_plan set transfer_id=?,state='POSTED' where id=?",
                  transferId,
                  command.requestId());
            rememberRequest(
                verifiedTeaching,
                command.requestId(),
                "CLASS_TRANSFER",
                command.toClassId(),
                requestFingerprint);
            audit(
                scope,
                "ENROLLMENT_CLASS_TRANSFERRED",
                enrollmentId,
                schoolId,
                command.expectedFromClassId()
                    + "->"
                    + command.toClassId()
                    + (feeDelta.signum() == 0 ? "" : "；差价" + feeDelta.toPlainString()));
            return classView(
                requireClass(verifiedTeaching, command.toClassId()),
                schools.require(targetSchoolId).name());
          });
    }
  }

  @Override
  public ClassView withdrawMember(UUID enrollmentId, WithdrawClassMember command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (enrollmentId == null
          || command == null
          || command.requestId() == null
          || command.classId() == null) throw new IllegalArgumentException("需要请求身份、班级和报名");
      var reasonCode = text(command.reasonCode(), 64, "退班原因代码");
      if (reasonCode != null && !reasonCode.matches("[A-Z][A-Z0-9_]{0,63}"))
        throw new IllegalArgumentException("退班原因代码无效");
      var reasonText = text(command.reason(), 200, "退班原因");
      if (reasonCode == null && reasonText == null) throw new IllegalArgumentException("退班原因必填");
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      var resourceScope = actors.requireResourceScope("TEACHING");
      if (!scope.tenantId().equals(resourceScope.tenantId())
          || !scope.accountId().equals(resourceScope.accountId()))
        throw new AccessDeniedException("无教务退班权限");
      var requestFingerprint =
          fingerprint(
              "ENROLLMENT_CLASS_WITHDRAWAL",
              enrollmentId.toString(),
              command.classId().toString(),
              Objects.toString(command.approvalId(), ""),
              reasonCode == null ? "TEXT:" + reasonText : "CODE:" + reasonCode);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
            var previous =
                previousRequest(
                    verifiedTeaching, command.requestId(), "CLASS_WITHDRAWAL", requestFingerprint);
            if (previous != null) {
              var previousClass = requireClassForMaintenance(verifiedTeaching, previous);
              return classView(
                  previousClass,
                  schools.require(previousClass.get("school_id", UUID.class)).name());
            }
            var classRow = requireClassForMaintenance(verifiedTeaching, command.classId());
            var schoolId = classRow.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无权维护该校班级");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能退班");
            var reason = enrollmentWithdrawalReason(schoolId, reasonCode, reasonText);
            if (!Set.of("ACTIVE", "STARTED").contains(classRow.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            var enrollment = enrollments.require(enrollmentId);
            if (!schoolId.equals(enrollment.schoolId()))
              throw new AccessDeniedException("报名不属于该学校");
            if (!"ACTIVE".equals(enrollment.status()))
              throw new TeachingConflict("ENROLLMENT_NOT_ACTIVE");
            var membership =
                sql.fetchOne(
                    "select 1 from teaching.enrollment_class where enrollment_id=? and class_id=?"
                        + " and active for update",
                    enrollmentId,
                    command.classId());
            if (membership == null) throw new TeachingConflict("CLASS_MEMBERSHIP_NOT_ACTIVE");
            approvals.consume(
                "ENROLLMENT_WITHDRAWAL",
                schoolId,
                enrollmentId,
                BigDecimal.ZERO,
                command.approvalId());
            int ended = endMembership(enrollmentId, command.classId(), "WITHDRAWN", reason);
            if (ended != 1) throw new TeachingConflict("CLASS_MEMBERSHIP_CHANGED");
            sql.execute(
                "insert into teaching.class_withdrawal(tenant_id,enrollment_id,class_id,approval_id,reason,reason_code,actor_id)"
                    + " values (?,?,?,?,?,?,?)",
                scope.tenantId(),
                enrollmentId,
                command.classId(),
                command.approvalId(),
                reason,
                reasonCode,
                scope.accountId());
            rememberRequest(
                verifiedTeaching,
                command.requestId(),
                "CLASS_WITHDRAWAL",
                command.classId(),
                requestFingerprint);
            audit(
                scope,
                "ENROLLMENT_CLASS_WITHDRAWN",
                enrollmentId,
                schoolId,
                command.classId().toString());
            return classView(classRow, schools.require(schoolId).name());
          });
    }
  } // ---------------------------------------------------------------- 课次

  @Override
  public LessonView createLesson(CreateLesson command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createLessonWithTrace(command);
    }
  }

  private LessonView createLessonWithTrace(CreateLesson command) {
    if (command == null || command.requestId() == null || command.classId() == null)
      throw new IllegalArgumentException("需要请求身份和班级");
    var date = businessDate(command.lessonDate(), "上课日期");
    var startsAt = time(command.startsAt(), "开始时间");
    var endsAt = time(command.endsAt(), "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          var row = requireClassForMaintenance(verified, command.classId());
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无课次维护权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能新建课次");
          if (!Set.of("ACTIVE", "STARTED").contains(row.get("status", String.class)))
            throw new TeachingConflict("CLASS_NOT_ACTIVE");
          // 未显式填写课时时，按学校折算规则由课次时长换算；显式填写则保留（用于特殊课次）。
          var lessonHours =
              command.hours() == null
                  ? lessonHoursFromDuration(startsAt, endsAt, minutesPerHour(schoolId))
                  : positiveHours(command.hours(), "授课课时");
          var fingerprint =
              fingerprint(
                  "LESSON",
                  command.classId().toString(),
                  date.toString(),
                  startsAt.toString(),
                  endsAt.toString(),
                  lessonHours.toPlainString());
          var previous = previousRequest(scope, command.requestId(), "LESSON", fingerprint);
          if (previous != null) return lessonView(requireLesson(verified, previous));
          requireScheduleUnlocked(row);
          admission.requireAppointment(command.classId(), Checkpoint.HOLD, date);
          var teacher = resource(command.teacherId(), "TEACHER", schoolId, command.teacherName());
          eligibility.require(
              schoolId, row.get("curriculum_id", UUID.class), teacher.id(), teacher.name() != null);
          var room =
              resource(
                  command.roomId(),
                  "ROOM",
                  schoolId,
                  command.roomName()); // 单条新建也必须走与改时间/批量建课次相同的时段校验，否则会建出同班/同教师/同教室重叠的课次。
          var slot =
              assertSlotFree(
                  command.classId(),
                  schoolId,
                  date,
                  startsAt,
                  endsAt,
                  teacher.id(),
                  teacher.name(),
                  room.id(),
                  room.name(),
                  null);
          var id = UUID.randomUUID();
          assertCurriculumHoursAvailable(
              command.classId(), row.get("curriculum_id", UUID.class), lessonHours);
          sql.execute(
              "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,"
                  + "teacher_name,room_name,topic,hours,teacher_id,room_id,curriculum_id,clash_flags)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              scope.tenantId(),
              command.classId(),
              date,
              startsAt,
              endsAt,
              slot.teacherName(),
              room.name(),
              text(command.topic(), 100, "课题"),
              lessonHours,
              slot.teacherId(),
              room.id(),
              row.get("curriculum_id", UUID.class),
              slot.clashFlags());
          rememberRequest(scope, command.requestId(), "LESSON", id, fingerprint);
          audit(scope, "LESSON_CREATED", id, schoolId, "");
          return lessonView(requireLesson(verified, id));
        });
  }

  @Override
  public LessonView publishLesson(UUID id, LessonVersion command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return transition(id, command, "PUBLISHED", "LESSON_PUBLISHED", "TEACHING_MAINTAIN");
    }
  }

  @Override
  public LessonView rescheduleLesson(UUID id, RescheduleLesson command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null
          || command == null
          || command.requestId() == null
          || command.expectedVersion() == null) throw new IllegalArgumentException("需要课次、请求身份和版本");
      var date = businessDate(command.lessonDate(), "新上课日期");
      var startsAt = time(command.startsAt(), "新开始时间");
      var endsAt = time(command.endsAt(), "新结束时间");
      if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
      var reason = command.reason() == null ? "" : command.reason().strip();
      if (reason.isEmpty() || reason.length() > 200)
        throw new IllegalArgumentException("调课原因必填且不能超过 200 字");
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      var digest =
          fingerprint(
              id.toString(),
              command.expectedVersion().toString(),
              date.toString(),
              startsAt.toString(),
              endsAt.toString(),
              reason);
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var row = requireLessonForUpdate(id);
            var schoolId = classSchool(row.get("class_id", UUID.class));
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的教务维护权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能调课");
            var previous =
                sql.fetchOne(
                    "select lesson_id,fingerprint from teaching.lesson_reschedule_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!id.equals(previous.get("lesson_id", UUID.class))
                  || !digest.equals(previous.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return lessonView(requireLessonForUpdate(id));
            }
            requireScheduleUnlocked(row.get("class_id", UUID.class));
            if (!"PUBLISHED".equals(row.get("status", String.class)))
              throw new TeachingConflict("LESSON_NOT_RESCHEDULABLE");
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            if (row.get("attendance_count", Integer.class) != 0
                || sql.fetchExists(
                    sql.selectOne().from("teaching.consumption").where("lesson_id=?", id)))
              throw new TeachingConflict("LESSON_HAS_BUSINESS_FACTS");
            var oldDate = row.get("lesson_date", LocalDate.class);
            var oldStartsAt = row.get("starts_at", LocalTime.class);
            var oldEndsAt = row.get("ends_at", LocalTime.class);
            if (oldDate.equals(date) && oldStartsAt.equals(startsAt) && oldEndsAt.equals(endsAt))
              throw new TeachingConflict("RESCHEDULE_NO_CHANGE");
            var slot = ensureLessonSlotAvailable(row, schoolId, date, startsAt, endsAt);
            int updated =
                sql.execute(
                    "update teaching.lesson set lesson_date=?,starts_at=?,ends_at=?,teacher_id=?,"
                        + "teacher_name=?,clash_flags=?,version=version+1"
                        + " where id=? and version=? and status='PUBLISHED'",
                    date,
                    startsAt,
                    endsAt,
                    slot.teacherId(),
                    slot.teacherName(),
                    slot.clashFlags(),
                    id,
                    command.expectedVersion());
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into teaching.lesson_reschedule(id,tenant_id,lesson_id,actor_id,request_id,"
                    + "old_lesson_date,old_starts_at,old_ends_at,new_lesson_date,new_starts_at,new_ends_at,reason)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID(),
                actor.tenantId(),
                id,
                actor.accountId(),
                command.requestId(),
                oldDate,
                oldStartsAt,
                oldEndsAt,
                date,
                startsAt,
                endsAt,
                reason);
            sql.execute(
                "insert into teaching.lesson_reschedule_request(tenant_id,actor_id,request_id,lesson_id,fingerprint)"
                    + " values (?,?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                command.requestId(),
                id,
                digest);
            audit(verified, "LESSON_RESCHEDULED", id, schoolId, "schedule");
            writebacks.recordNotConfigured(
                verified.tenantId(), verified.accountId(), id, "RESCHEDULE");
            var noticeBody = "课次 " + oldDate + " " + oldStartsAt + " 已调整到 " + date + " " + startsAt;
            // 操作人、课次教师与校内教务都该知道课表变了；一次投递按收件人去重。
            notices.sendToSchoolStaff(
                verified,
                schoolId,
                "LESSON_RESCHEDULED",
                "课次调课",
                noticeBody,
                id,
                command.requestId().toString());
            return lessonView(requireLessonForUpdate(id));
          });
    }
  }

  @Override
  public LessonResourceView assignLessonResources(UUID id, AssignLessonResources command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null
          || command == null
          || command.requestId() == null
          || command.expectedVersion() == null) throw new IllegalArgumentException("需要课次、请求身份和版本");
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var row = requireLessonForUpdate(id);
            var classId = row.get("class_id", UUID.class);
            var schoolId = classSchool(classId);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的教务维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能修改课次");
            requireScheduleUnlocked(classId);
            var status = row.get("status", String.class);
            if (!Set.of("DRAFT", "PUBLISHED").contains(status))
              throw new TeachingConflict("LESSON_NOT_ASSIGNABLE");
            var teacher =
                command.teacherId() == null
                    ? null
                    : resource(command.teacherId(), "TEACHER", schoolId, null);
            var room =
                command.roomId() == null
                    ? null
                    : resource(command.roomId(), "ROOM", schoolId, null);
            var primaryCourse =
                sql.fetchOne("select curriculum_id from teaching.class where id=?", classId)
                    .get("curriculum_id", UUID.class);
            if (command.curriculumId() != null
                && !command.curriculumId().equals(primaryCourse)
                && !sql.fetchExists(
                    sql.selectOne()
                        .from("teaching.class_curriculum")
                        .where("class_id=? and curriculum_id=?", classId, command.curriculumId())))
              throw new TeachingConflict("CURRICULUM_NOT_IN_CLASS");
            var teacherId = teacher == null ? null : teacher.id();
            var roomId = room == null ? null : room.id();
            var currentTeacher = row.get("teacher_id", UUID.class);
            var currentRoom = row.get("room_id", UUID.class);
            var currentCurriculum = row.get("curriculum_id", UUID.class);
            if (Objects.equals(teacherId, currentTeacher)
                && Objects.equals(roomId, currentRoom)
                && Objects.equals(command.curriculumId(), currentCurriculum)) {
              return resourceView(id);
            }
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            if ("PUBLISHED".equals(status) && (teacherId == null || command.curriculumId() == null))
              throw new TeachingConflict("PUBLISHED_LESSON_RESOURCES_REQUIRED");
            eligibility.require(
                schoolId,
                command.curriculumId() == null ? primaryCourse : command.curriculumId(),
                teacherId,
                teacherId != null);
            var slot =
                assertSlotFree(
                    classId,
                    schoolId,
                    row.get("lesson_date", LocalDate.class),
                    row.get("starts_at", LocalTime.class),
                    row.get("ends_at", LocalTime.class),
                    teacherId,
                    teacher == null ? null : teacher.name(),
                    roomId,
                    room == null ? null : room.name(),
                    id);
            int updated =
                sql.execute(
                    "update teaching.lesson set teacher_id=?,teacher_name=?,room_id=?,room_name=?,"
                        + "curriculum_id=?,clash_flags=?,version=version+1 where id=? and version=?",
                    slot.teacherId(),
                    slot.teacherName(),
                    roomId,
                    room == null ? null : room.name(),
                    command.curriculumId(),
                    slot.clashFlags(),
                    id,
                    command.expectedVersion());
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            audit(verified, "LESSON_RESOURCES_ASSIGNED", id, schoolId, "schedule");
            // 只有教室真的变了才算换教室；教师/课程调整不触发外部课表回写。
            if (!java.util.Objects.equals(currentRoom, roomId))
              writebacks.recordNotConfigured(
                  verified.tenantId(), verified.accountId(), id, "ROOM_CHANGE");
            return resourceView(id);
          });
    }
  }

  private LessonResourceView resourceView(UUID id) {
    var row =
        sql.fetchOne(
            "select l.id,l.class_id,l.curriculum_id,cur.name as curriculum_name,l.teacher_id,l.teacher_name,"
                + "l.room_id,l.room_name,l.version from teaching.lesson l"
                + " left join product.curriculum cur on cur.id=l.curriculum_id where l.id=?",
            id);
    if (row == null) throw new AccessDeniedException("课次不存在或不可访问");
    var schoolId = classSchool(row.get("class_id", UUID.class));
    var roomId = row.get("room_id", UUID.class);
    var roomName = row.get("room_name", String.class);
    var visibleRooms =
        roomAccess.visibleRoomIds(schoolId, roomId == null ? List.of() : List.of(roomId));
    boolean roomVisible =
        roomId == null
            ? roomName == null || roomAccess.visibleUnlinkedName(schoolId)
            : visibleRooms.contains(roomId);
    return new LessonResourceView(
        row.get("id", UUID.class),
        row.get("curriculum_id", UUID.class),
        row.get("curriculum_name", String.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        roomVisible ? roomId : null,
        roomVisible ? roomName : null,
        row.get("version", Long.class));
  }

  @Override
  public BatchLessonResult createLessons(BatchLessons command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createLessonsWithTrace(command);
    }
  }

  private BatchLessonResult createLessonsWithTrace(BatchLessons command) {
    if (command == null || command.classId() == null) throw new IllegalArgumentException("需要班级");
    var start = businessDate(command.startText(), "起始日期");
    var end = businessDate(command.endText(), "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于起始日期");
    if (start.plusDays(90).isBefore(end)) throw new IllegalArgumentException("一次最多生成 90 天");
    var startsAt = time(command.startsAt(), "开始时间");
    var endsAt = time(command.endsAt(), "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    var weekdays =
        command.weekdays() == null ? new HashSet<Integer>() : new HashSet<>(command.weekdays());
    if (weekdays.isEmpty() || weekdays.stream().anyMatch(day -> day == null || day < 1 || day > 7))
      throw new IllegalArgumentException("请选择周几（1=周一 … 7=周日）");
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          var row = requireClassForMaintenance(verified, command.classId());
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无课次维护权限");
          if (!Set.of("ACTIVE", "STARTED").contains(row.get("status", String.class)))
            throw new TeachingConflict("CLASS_NOT_ACTIVE");
          requireScheduleUnlocked(row);
          var curriculumId = command.curriculumId();
          if (curriculumId == null) curriculumId = row.get("curriculum_id", UUID.class);
          else if (sql.fetchOne(
                  "select 1 from teaching.class_curriculum where class_id=? and curriculum_id=?",
                  command.classId(),
                  curriculumId)
              == null) throw new TeachingConflict("CURRICULUM_NOT_IN_CLASS");
          var hours = lessonHoursFromDuration(startsAt, endsAt, minutesPerHour(schoolId));
          var teacher = resource(command.teacherId(), "TEACHER", schoolId, null);
          eligibility.require(schoolId, curriculumId, teacher.id(), teacher.id() != null);
          var room = resource(command.roomId(), "ROOM", schoolId, null);
          var created = new ArrayList<UUID>();
          var skipped = new ArrayList<String>();
          for (var date = start; !date.isAfter(end); date = date.plusDays(1)) {
            if (!weekdays.contains(date.getDayOfWeek().getValue())) continue;
            if (sql.fetchOne(
                    "select 1 from teaching.occupied_lesson where class_id=? and lesson_date=?"
                        + " and starts_at<? and ends_at>?",
                    command.classId(),
                    date,
                    endsAt,
                    startsAt)
                != null) {
              skipped.add(date + "（本班该时段已有课次）");
              continue;
            }
            SlotPlan slot;
            try {
              admission.requireAppointment(command.classId(), Checkpoint.HOLD, date);
              slot =
                  assertSlotFree(
                      command.classId(),
                      schoolId,
                      date,
                      startsAt,
                      endsAt,
                      teacher.id(),
                      teacher.name(),
                      room.id(),
                      room.name(),
                      null);
            } catch (TeachingConflict conflict) {
              skipped.add(date + "（" + slotConflictLabel(conflict.code()) + "）");
              continue;
            }
            var id = UUID.randomUUID();
            assertCurriculumHoursAvailable(command.classId(), curriculumId, hours);
            sql.execute(
                "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,"
                    + "teacher_name,room_name,topic,hours,teacher_id,room_id,curriculum_id,clash_flags)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                scope.tenantId(),
                command.classId(),
                date,
                startsAt,
                endsAt,
                slot.teacherName(),
                room.name(),
                text(command.topic(), 100, "课题"),
                hours,
                slot.teacherId(),
                room.id(),
                curriculumId,
                slot.clashFlags());
            created.add(id);
          }
          if (!created.isEmpty())
            audit(
                verified,
                "LESSONS_BATCH_CREATED",
                command.classId(),
                schoolId,
                "lessons=" + created.size());
          return new BatchLessonResult(created.size(), created, skipped);
        });
  }

  @Override
  public BatchLessonOutcome shiftLessons(UUID classId, ShiftLessons command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.requestId() == null)
        throw new IllegalArgumentException("需要请求号");
      if (classId == null) throw new IllegalArgumentException("需要班级");
      if (command.minutes() == 0) throw new IllegalArgumentException("平移分钟不能为 0");
      if (Math.abs(command.minutes()) > 720) throw new IllegalArgumentException("一次平移不能超过 12 小时");
      var from = businessDate(command.fromDate(), "起始日期");
      var to = businessDate(command.toDate(), "结束日期");
      if (to.isBefore(from)) throw new IllegalArgumentException("结束日期不能早于起始日期");
      if (from.plusDays(31).isBefore(to)) throw new IllegalArgumentException("一次最多平移 31 天");
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var row = requireClassForMaintenance(verified, classId);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.maintainableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("无课次维护权限");
            requireScheduleUnlocked(row);
            var today = LocalDate.now();
            var done = new ArrayList<UUID>();
            var skipped = new ArrayList<BatchLessonOutcome.Skipped>();
            for (var lesson :
                sql.fetch(
                    "select id,status,version,lesson_date,starts_at,ends_at,teacher_id,teacher_name,"
                        + "room_id,room_name from teaching.lesson where class_id=?"
                        + " and lesson_date>=? and lesson_date<=? order by lesson_date,starts_at",
                    classId,
                    from,
                    to)) {
              var id = lesson.get("id", UUID.class);
              var status = lesson.get("status", String.class);
              if (!"DRAFT".equals(status) && !"PUBLISHED".equals(status)) {
                skipped.add(new BatchLessonOutcome.Skipped(id, "LESSON_NOT_RESCHEDULABLE"));
                continue;
              }
              var date = lesson.get("lesson_date", LocalDate.class);
              if (date.isBefore(today)) {
                skipped.add(new BatchLessonOutcome.Skipped(id, "LESSON_IN_PAST"));
                continue;
              }
              var startMinute = lesson.get("starts_at", LocalTime.class).toSecondOfDay() / 60;
              var endMinute = lesson.get("ends_at", LocalTime.class).toSecondOfDay() / 60;
              var newStartMinute = startMinute + command.minutes();
              var newEndMinute = endMinute + command.minutes();
              if (newStartMinute < 0 || newEndMinute > 1439) {
                skipped.add(new BatchLessonOutcome.Skipped(id, "LESSON_TIME_OUT_OF_RANGE"));
                continue;
              }
              var newStart = LocalTime.of(newStartMinute / 60, newStartMinute % 60);
              var newEnd = LocalTime.of(newEndMinute / 60, newEndMinute % 60);
              SlotPlan slot;
              try {
                admission.requireAppointment(classId, Checkpoint.HOLD, date);
                slot =
                    assertSlotFree(
                        classId,
                        schoolId,
                        date,
                        newStart,
                        newEnd,
                        lesson.get("teacher_id", UUID.class),
                        lesson.get("teacher_name", String.class),
                        lesson.get("room_id", UUID.class),
                        lesson.get("room_name", String.class),
                        id);
              } catch (TeachingConflict conflict) {
                skipped.add(new BatchLessonOutcome.Skipped(id, conflict.code()));
                continue;
              }
              var changed =
                  sql.execute(
                      "update teaching.lesson set starts_at=?,ends_at=?,teacher_id=?,teacher_name=?,"
                          + "clash_flags=?,version=version+1"
                          + " where id=? and version=? and status in ('DRAFT','PUBLISHED')",
                      newStart,
                      newEnd,
                      slot.teacherId(),
                      slot.teacherName(),
                      slot.clashFlags(),
                      id,
                      lesson.get("version", Long.class));
              if (changed != 1) {
                skipped.add(new BatchLessonOutcome.Skipped(id, "VERSION_CONFLICT"));
                continue;
              }
              audit(
                  verified, "LESSON_RESCHEDULED", id, schoolId, "shift=" + command.minutes() + "m");
              done.add(id);
            }
            return new BatchLessonOutcome(done.size(), List.copyOf(done), List.copyOf(skipped));
          });
    }
  }

  @Override
  public BatchLessonResult copyWeek(UUID classId, CopyWeek command) {
    if (command == null || command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    if (classId == null) throw new IllegalArgumentException("需要班级");
    var source = businessDate(command.sourceWeekStart(), "起始周");
    var sourceEnd = source.plusDays(6);
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          var row = requireClassForMaintenance(verified, classId);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无课次维护权限");
          requireScheduleUnlocked(row);
          var bounds =
              sql.fetchOne("select begins_on,ends_on from teaching.class where id=?", classId);
          var beginsOn = bounds == null ? null : bounds.get("begins_on", LocalDate.class);
          var endsOn = bounds == null ? null : bounds.get("ends_on", LocalDate.class);
          var today = LocalDate.now();
          var created = new ArrayList<UUID>();
          var skipped = new ArrayList<String>();
          for (var lesson :
              sql.fetch(
                  "select lesson_date,starts_at,ends_at,teacher_id,teacher_name,room_id,room_name,"
                      + "topic,hours,curriculum_id from teaching.occupied_lesson where class_id=?"
                      + " and lesson_date>=? and lesson_date<=? order by lesson_date,starts_at",
                  classId,
                  source,
                  sourceEnd)) {
            var date = lesson.get("lesson_date", LocalDate.class).plusDays(7);
            var startsAt = lesson.get("starts_at", LocalTime.class);
            var endsAt = lesson.get("ends_at", LocalTime.class);
            if (date.isBefore(today)) {
              skipped.add(date + "（已过去）");
              continue;
            }
            if ((beginsOn != null && date.isBefore(beginsOn))
                || (endsOn != null && date.isAfter(endsOn))) {
              skipped.add(date + "（超出班级起止日期）");
              continue;
            }
            if (sql.fetchOne(
                    "select 1 from teaching.occupied_lesson where class_id=? and lesson_date=?"
                        + " and starts_at<? and ends_at>?",
                    classId,
                    date,
                    endsAt,
                    startsAt)
                != null) {
              skipped.add(date + "（本班该时段已有课次）");
              continue;
            }
            SlotPlan slot;
            try {
              var course = lesson.get("curriculum_id", UUID.class);
              eligibility.require(
                  schoolId,
                  course == null ? row.get("curriculum_id", UUID.class) : course,
                  lesson.get("teacher_id", UUID.class),
                  lesson.get("teacher_id", UUID.class) != null
                      || lesson.get("teacher_name", String.class) != null);
              slot =
                  assertSlotFree(
                      classId,
                      schoolId,
                      date,
                      startsAt,
                      endsAt,
                      lesson.get("teacher_id", UUID.class),
                      lesson.get("teacher_name", String.class),
                      lesson.get("room_id", UUID.class),
                      lesson.get("room_name", String.class),
                      null);
            } catch (TeachingConflict conflict) {
              skipped.add(date + "（" + slotConflictLabel(conflict.code()) + "）");
              continue;
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,"
                    + "teacher_name,room_name,topic,hours,teacher_id,room_id,curriculum_id,clash_flags)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                scope.tenantId(),
                classId,
                date,
                startsAt,
                endsAt,
                slot.teacherName(),
                lesson.get("room_name", String.class),
                lesson.get("topic", String.class),
                lesson.get("hours", BigDecimal.class),
                slot.teacherId(),
                lesson.get("room_id", UUID.class),
                lesson.get("curriculum_id", UUID.class),
                slot.clashFlags());
            created.add(id);
          }
          if (!created.isEmpty())
            audit(
                verified,
                "LESSONS_BATCH_CREATED",
                classId,
                schoolId,
                "copy-week=" + created.size());
          return new BatchLessonResult(created.size(), List.copyOf(created), List.copyOf(skipped));
        });
  }

  /** 约束判定文案：通勤类冲突补上“需要 N 分钟，可用 M 分钟”。 */
  private static String issueMessage(SchedulingConstraints.Issue issue) {
    var label = slotConflictLabel(issue.code());
    if (issue.neededMinutes() == null || issue.availableMinutes() == null) return label;
    return label + "（需要 " + issue.neededMinutes() + " 分钟，可用 " + issue.availableMinutes() + " 分钟）";
  }

  private static String slotConflictLabel(String code) {
    return switch (code) {
      case "TEACHER_CLASH" -> "教师已有课";
      case "ROOM_CLASH" -> "教室已被占用";
      case "TEACHER_MIN_GAP" -> "与该教师上一节课间隔不足";
      case "SCHOOL_CLOSED" -> "学校停课日";
      case "LESSON_OUTSIDE_CLASS_PLAN" -> "超出班级计划日期";
      case "STUDENT_CLASH" -> "学员同一时段已有其他课次";
      case "STUDENT_DISTANCE_CLASH" -> "学员跨校区通勤时间不足";
      case "CAMPUS_DISTANCE_UNSET" -> "校区之间的通勤时间尚未维护";
      case "ROOM_SEAT_NOT_ENOUGH" -> "教室容量不足";
      case "ROOM_CAPACITY_UNSET" -> "教室容量未维护";
      case "TEACHER_UNAVAILABLE" -> "教师该时段不可用";
      case "TEACHER_DISTANCE_CLASH" -> "与上一节课跨校区的通勤时间不足";
      case "ROOM_UNAVAILABLE" -> "教室该时段不可用";
      case "ROOM_BOOKED" -> "该教室该时段已被预订";
      case "ROOM_OUTSIDE_EFFECTIVE_PERIOD" -> "教室不在有效期内";
      case "RESOURCE_INACTIVE" -> "教室已停用";
      case "CLASS_REST_DAY_CONFLICT" -> "班级休息日";
      case "TEACHER_AVAILABILITY" -> "不在教师可授时段";
      default -> "时段冲突";
    };
  }

  @Override
  public void deleteLesson(UUID id, long expectedVersion) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null) throw new IllegalArgumentException("需要课次");
      var scope = actors.requireResourceScope("TEACHING");
      tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var row = requireLessonForUpdate(id);
            var schoolId = classSchool(row.get("class_id", UUID.class));
            if (!verified.maintainableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("无课次维护权限");
            requireScheduleUnlocked(row.get("class_id", UUID.class));
            if (!"DRAFT".equals(row.get("status", String.class)))
              throw new TeachingConflict("LESSON_NOT_DRAFT");
            // 待调整关联是历史事实：OPEN 记录未处理、RESOLVED 记录已处理，都不能随草稿删除消失。
            // 先做显式检查返回稳定业务码，数据库外键限制作为并发兜底，避免调用方只收到约束异常。
            if (sql.fetchExists(
                sql.selectOne().from("teaching.lesson_adjustment").where("lesson_id=?", id)))
              throw new TeachingConflict("LESSON_HAS_ADJUSTMENT_HISTORY");
            var changed =
                sql.execute(
                    "delete from teaching.lesson where id=? and version=? and status='DRAFT'",
                    id,
                    expectedVersion);
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            audit(verified, "LESSON_DELETED", id, schoolId, "");
            return null;
          });
    }
  }

  @Override
  public List<LessonConflict> lessonConflicts(UUID lessonId) {
    var scope = actors.requireResourceScope("TEACHING");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = requireLesson(scope, lessonId);
          var classId = row.get("class_id", UUID.class);
          var schoolId = classSchool(classId);
          requireReadable(scope, schoolId);
          var date = row.get("lesson_date", LocalDate.class);
          var startsAt = row.get("starts_at", LocalTime.class);
          var endsAt = row.get("ends_at", LocalTime.class);
          var teacherId = row.get("teacher_id", UUID.class);
          var roomId = row.get("room_id", UUID.class);
          var out = new ArrayList<LessonConflict>();
          for (var other :
              sql.fetch(
                  "select l.id,c.name as class_name,l.lesson_date,l.starts_at from teaching.occupied_lesson l"
                      + " join teaching.class c on c.id=l.class_id"
                      + " where l.class_id=? and l.id<>? and l.lesson_date=?"
                      + " and l.starts_at<? and l.ends_at>? order by l.starts_at",
                  classId,
                  lessonId,
                  date,
                  endsAt,
                  startsAt)) {
            out.add(conflict("CLASS_OVERLAP", "本班同一时段还有一节课", other));
          }
          if (teacherId != null) {
            for (var other :
                sql.fetch(
                    "select l.id,c.name as class_name,c.school_id,l.lesson_date,l.starts_at from teaching.occupied_lesson l"
                        + " join teaching.class c on c.id=l.class_id"
                        + " where l.teacher_id=? and l.id<>? and l.lesson_date=?"
                        + " and l.starts_at<? and l.ends_at>? order by l.starts_at",
                    teacherId,
                    lessonId,
                    date,
                    endsAt,
                    startsAt)) {
              if (schoolId.equals(other.get("school_id", UUID.class))) {
                out.add(conflict("TEACHER_CLASH", "该教师在同一时段已有课", other));
              } else {
                // 跨校共享只需要说明资源被占用，不向目标学校泄露对方课次和班级身份。
                out.add(
                    new LessonConflict(
                        "TEACHER_CLASH", "该教师在另一所学校同一时段已有课", null, null, null, null));
              }
            }
          }
          if (roomId != null) {
            for (var other :
                sql.fetch(
                    "select l.id,c.name as class_name,l.lesson_date,l.starts_at from teaching.occupied_lesson l"
                        + " join teaching.class c on c.id=l.class_id"
                        + " where l.room_id=? and l.id<>? and l.lesson_date=?"
                        + " and l.starts_at<? and l.ends_at>? order by l.starts_at",
                    roomId,
                    lessonId,
                    date,
                    endsAt,
                    startsAt)) {
              out.add(conflict("ROOM_CLASH", "该教室在同一时段已被占用", other));
            }
          }
          if (lookups.schoolClosed(schoolId, date))
            out.add(new LessonConflict("SCHOOL_CLOSED", "该日期学校已停课", null, null, null, null));
          // 已排课次不自动删除：休息日只作为提示标注出来。
          if (lookups.classRestDay(classId, date))
            out.add(
                new LessonConflict(
                    "CLASS_REST_DAY_CONFLICT", "该日期班级休息", null, null, null, null, true));
          var issue =
              schedulingConstraints
                  .load(classId, date, date)
                  .issue(date, startsAt, endsAt, teacherId, lessonId, List.of());
          if (issue != null) {
            var peer = issue.peer();
            out.add(
                new LessonConflict(
                    issue.code(),
                    issueMessage(issue) + (issue.warning() ? "（提示）" : ""),
                    peer == null ? null : peer.id(),
                    peer == null ? null : peer.className(),
                    peer == null ? null : peer.date().toString(),
                    peer == null ? null : peer.start().toString(),
                    issue.warning()));
          }
          if (roomId != null) {
            // 只读冲突列表也复用同一日期规则；已有课次仍可读取，只标出当前教室事实不再放行。
            var roomAvailability = roomAvailabilityIssue(roomId, schoolId, date);
            if (roomAvailability != null)
              out.add(
                  new LessonConflict(
                      roomAvailability,
                      slotConflictLabel(roomAvailability),
                      null,
                      null,
                      null,
                      null,
                      false));
            var roomCapacityIssue = roomCapacityIssue(classId, schoolId, roomId);
            if (roomCapacityIssue != null)
              out.add(
                  new LessonConflict(
                      roomCapacityIssue,
                      slotConflictLabel(roomCapacityIssue),
                      null,
                      null,
                      null,
                      null,
                      "ROOM_CAPACITY_UNSET".equals(roomCapacityIssue)));
          }
          var policy =
              sql.fetchOne(
                  "select block_teacher_unavailable,block_room_unavailable from teaching.schedule_policy where school_id=?",
                  schoolId);
          if (teacherId != null
              && sql.fetchOne(
                      "select 1 from teaching.resource_block where teacher_id=? and block_date=?"
                          + " and starts_at<? and ends_at>? and revoked_at is null",
                      teacherId,
                      date,
                      endsAt,
                      startsAt)
                  != null)
            out.add(
                new LessonConflict(
                    "TEACHER_UNAVAILABLE",
                    "该教师此时间段被设为不可用",
                    null,
                    null,
                    null,
                    null,
                    policy != null && !policy.get("block_teacher_unavailable", Boolean.class)));
          if (teacherId != null && !teacherAvailabilityAllows(teacherId, date, startsAt, endsAt))
            out.add(
                new LessonConflict(
                    "TEACHER_AVAILABILITY", "不在教师可授时段", null, null, null, null, true));
          if (roomId != null
              && sql.fetchOne(
                      "select 1 from teaching.resource_block where room_id=? and block_date=?"
                          + " and starts_at<? and ends_at>? and revoked_at is null",
                      roomId,
                      date,
                      endsAt,
                      startsAt)
                  != null)
            out.add(
                new LessonConflict(
                    "ROOM_UNAVAILABLE",
                    "该教室此时间段被设为不可用",
                    null,
                    null,
                    null,
                    null,
                    policy != null && !policy.get("block_room_unavailable", Boolean.class)));
          return out;
        });
  }

  /** 教师可授时段只作候选提示：有模板但都不完整覆盖该时段时返回 false；没有模板时视为不约束。 */
  private boolean teacherAvailabilityAllows(
      UUID teacherId, LocalDate date, LocalTime startsAt, LocalTime endsAt) {
    var rows =
        sql.fetch(
            "select starts_at,ends_at from teaching.teacher_availability"
                + " where teacher_id=? and weekday=? and revoked_at is null"
                + " and effective_from<=? and (effective_to is null or effective_to>=?)",
            teacherId,
            date.getDayOfWeek().getValue(),
            date,
            date);
    if (rows.isEmpty()) return true;
    for (var row : rows)
      if (!row.get("starts_at", LocalTime.class).isAfter(startsAt)
          && !row.get("ends_at", LocalTime.class).isBefore(endsAt)) return true;
    return false;
  }

  private static LessonConflict conflict(String type, String message, Record other) {
    return new LessonConflict(
        type,
        message,
        other.get("id", UUID.class),
        other.get("class_name", String.class),
        String.valueOf(other.get("lesson_date", LocalDate.class)),
        String.valueOf(other.get("starts_at", LocalTime.class)));
  }

  @Override
  public List<SchoolConflict> schoolConflicts(
      UUID schoolId,
      String from,
      String to,
      String type,
      UUID classId,
      UUID teacherId,
      UUID roomId,
      UUID campusId) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var begin = businessDate(from, "开始日期");
    var end = businessDate(to, "结束日期");
    if (end.isBefore(begin)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(begin, end) > 61) throw new IllegalArgumentException("一次最多查看 62 天");
    var filter = type == null ? "" : type.strip().toUpperCase(Locale.ROOT);
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, schoolId);
          var curriculumScope = curriculumReadScope(schoolId);
          var out = new ArrayList<SchoolConflict>();
          var seen = new HashSet<String>(); // 两两重叠：同班、同教师、同教室
          var conflictRoomIds = new HashMap<UUID, UUID>();
          // 筛选条件拼在课程可见范围之后：先保证看不到的课程不参与，再按班级/教师/教室/校区收窄。
          var pairFilter = new StringBuilder();
          var pairFilterArgs = new ArrayList<Object>();
          var singleFilter = new StringBuilder();
          var singleFilterArgs = new ArrayList<Object>();
          if (classId != null) {
            pairFilter.append(" and (a.class_id=? or b.class_id=?)");
            pairFilterArgs.add(classId);
            pairFilterArgs.add(classId);
            singleFilter.append(" and l.class_id=?");
            singleFilterArgs.add(classId);
          }
          if (teacherId != null) {
            pairFilter.append(" and (a.teacher_id=? or b.teacher_id=?)");
            pairFilterArgs.add(teacherId);
            pairFilterArgs.add(teacherId);
            singleFilter.append(" and l.teacher_id=?");
            singleFilterArgs.add(teacherId);
          }
          if (roomId != null) {
            pairFilter.append(" and (a.room_id=? or b.room_id=?)");
            pairFilterArgs.add(roomId);
            pairFilterArgs.add(roomId);
            singleFilter.append(" and l.room_id=?");
            singleFilterArgs.add(roomId);
          }
          if (campusId != null) {
            pairFilter.append(" and (ac.campus_id=? or bc.campus_id=?)");
            pairFilterArgs.add(campusId);
            pairFilterArgs.add(campusId);
            singleFilter.append(" and c.campus_id=?");
            singleFilterArgs.add(campusId);
          }
          var pairArgs = TeachingCurriculumScope.baseArguments(schoolId, begin, end);
          var pairPredicate =
              TeachingCurriculumScope.classPredicate(curriculumScope, "ac", pairArgs)
                  + TeachingCurriculumScope.classPredicate(curriculumScope, "bc", pairArgs);
          pairArgs.addAll(pairFilterArgs);
          for (var row :
              sql.fetch(
                  "select a.id aid,a.class_id aclass,a.teacher_id ateacher,a.room_id aroom,"
                      + " a.teacher_name atname,a.room_name arname,a.lesson_date adate,"
                      + " a.starts_at astart,a.ends_at aend,ac.name aname,"
                      + " b.id bid,b.class_id bclass,b.lesson_date bdate,b.starts_at bstart,"
                      + " b.teacher_id bteacher,b.room_id broom,bc.name bname,"
                      + " (bc.school_id<>ac.school_id) b_cross_school"
                      + " from teaching.occupied_lesson a"
                      + " join teaching.class ac on ac.id=a.class_id"
                      + " join teaching.occupied_lesson b on b.id<>a.id and b.lesson_date=a.lesson_date"
                      + "   and b.starts_at<a.ends_at and b.ends_at>a.starts_at"
                      + " join teaching.class bc on bc.id=b.class_id"
                      + " where ac.school_id=? and a.lesson_date between ? and ?"
                      + pairPredicate
                      + pairFilter
                      + " order by a.lesson_date,a.starts_at,a.id limit 5000",
                  pairArgs.toArray())) {
            rememberConflictRoom(conflictRoomIds, row);
            var aclass = row.get("aclass", UUID.class);
            var ateacher = row.get("ateacher", UUID.class);
            var aroom = row.get("aroom", UUID.class);
            if (aclass.equals(row.get("bclass", UUID.class)))
              addPairConflict(out, seen, "CLASS_OVERLAP", "本班同一时段还有一节课", row);
            if (ateacher != null && ateacher.equals(row.get("bteacher", UUID.class)))
              addPairConflict(out, seen, "TEACHER_CLASH", "该教师在同一时段已有课", row);
            if (aroom != null && aroom.equals(row.get("broom", UUID.class)))
              addPairConflict(out, seen, "ROOM_CLASH", "该教室在同一时段已被占用", row);
          } // 学员跨班重叠
          var studentPairArgs = TeachingCurriculumScope.baseArguments(schoolId, begin, end);
          var studentPairPredicate =
              TeachingCurriculumScope.classPredicate(curriculumScope, "ac", studentPairArgs)
                  + TeachingCurriculumScope.classPredicate(curriculumScope, "bc", studentPairArgs);
          studentPairArgs.addAll(pairFilterArgs);
          for (var row :
              sql.fetch(
                  "select a.id aid,a.class_id aclass,a.room_id aroom,a.teacher_name atname,a.room_name arname,"
                      + " a.lesson_date adate,a.starts_at astart,a.ends_at aend,ac.name aname,"
                      + " b.id bid,b.class_id bclass,b.lesson_date bdate,b.starts_at bstart,"
                      + " bc.name bname,s.name student_name,false as b_cross_school"
                      + " from teaching.occupied_lesson a"
                      + " join teaching.class ac on ac.id=a.class_id"
                      + " join teaching.enrollment_class ea on ea.class_id=a.class_id and ea.active"
                      + " join teaching.enrollment_class eb on eb.enrollment_id=ea.enrollment_id"
                      + "   and eb.active and eb.class_id<>a.class_id"
                      + " join teaching.occupied_lesson b on b.class_id=eb.class_id and b.lesson_date=a.lesson_date"
                      + "   and b.starts_at<a.ends_at and b.ends_at>a.starts_at"
                      + " join teaching.class bc on bc.id=b.class_id"
                      + " join enrollment.enrollment en on en.id=ea.enrollment_id"
                      + " join archive.student s on s.id=en.student_id"
                      + " where ac.school_id=? and a.lesson_date between ? and ?"
                      + studentPairPredicate
                      + pairFilter
                      + " order by a.lesson_date,a.starts_at limit 2000",
                  studentPairArgs.toArray())) {
            rememberConflictRoom(conflictRoomIds, row);
            addPairConflict(
                out,
                seen,
                "STUDENT_CLASH",
                "有学员在另一班同一时段有课：" + row.get("student_name", String.class),
                row);
          } // 跨校共享教师的通勤时间不足：不阻断保存，单列为提示
          var travelPairArgs = TeachingCurriculumScope.baseArguments(schoolId, begin, end);
          var travelPredicate =
              TeachingCurriculumScope.classPredicate(curriculumScope, "ac", travelPairArgs)
                  + TeachingCurriculumScope.classPredicate(curriculumScope, "bc", travelPairArgs);
          travelPairArgs.addAll(pairFilterArgs);
          for (var row :
              sql.fetch(
                  "select a.id aid,a.class_id aclass,a.room_id aroom,a.teacher_name atname,a.room_name arname,"
                      + " a.lesson_date adate,a.starts_at astart,a.ends_at aend,ac.name aname,"
                      + " b.id bid,b.class_id bclass,b.lesson_date bdate,b.starts_at bstart,"
                      + " bc.name bname,true as b_cross_school,cd.minutes as required_minutes,"
                      + " (extract(epoch from (greatest(b.starts_at,a.starts_at)-least(b.ends_at,a.ends_at)))/60)::int"
                      + " as gap_minutes"
                      + " from teaching.occupied_lesson a"
                      + " join teaching.class ac on ac.id=a.class_id"
                      + " join teaching.occupied_lesson b on b.id<>a.id and b.lesson_date=a.lesson_date"
                      + "   and b.teacher_id=a.teacher_id and b.teacher_id is not null"
                      + " join teaching.class bc on bc.id=b.class_id and bc.school_id<>ac.school_id"
                      + " join organization.campus_distance cd"
                      + "   on (cd.from_campus_id=ac.campus_id and cd.to_campus_id=bc.campus_id)"
                      + "   or (cd.from_campus_id=bc.campus_id and cd.to_campus_id=ac.campus_id)"
                      + " where ac.school_id=? and a.lesson_date between ? and ?"
                      + " and ac.campus_id is not null and bc.campus_id is not null"
                      + " and (a.ends_at<=b.starts_at or b.ends_at<=a.starts_at)"
                      + " and (extract(epoch from (greatest(b.starts_at,a.starts_at)-least(b.ends_at,a.ends_at)))/60)"
                      + " < cd.minutes"
                      + travelPredicate
                      + pairFilter
                      + " order by a.lesson_date,a.starts_at limit 2000",
                  travelPairArgs.toArray())) {
            rememberConflictRoom(conflictRoomIds, row);
            addPairConflict(
                out,
                seen,
                "TRAVEL_TOO_SHORT",
                "跨校区教师通勤时间不足：需要 "
                    + row.get("required_minutes", Integer.class)
                    + " 分钟，可用 "
                    + row.get("gap_minutes", Integer.class)
                    + " 分钟",
                row);
          } // 停课日
          var closureArgs = TeachingCurriculumScope.baseArguments(schoolId, begin, end);
          var closurePredicate =
              TeachingCurriculumScope.classPredicate(curriculumScope, "c", closureArgs);
          closureArgs.addAll(singleFilterArgs);
          for (var row :
              sql.fetch(
                  "select l.id aid,l.class_id aclass,l.room_id aroom,l.teacher_name atname,l.room_name arname,"
                      + " l.lesson_date adate,l.starts_at astart,l.ends_at aend,c.name aname,sc.reason,sc.closed_on"
                      + " from teaching.occupied_lesson l"
                      + " join teaching.class c on c.id=l.class_id"
                      + " left join teaching.school_closure sc"
                      + "   on sc.school_id=c.school_id and sc.closed_on=l.lesson_date and sc.active"
                      + " left join teaching.class_rest_day rd"
                      + "   on rd.class_id=l.class_id and rd.rest_date=l.lesson_date"
                      + " where c.school_id=? and l.lesson_date between ? and ?"
                      + " and l.status in ('DRAFT','PUBLISHED')"
                      + " and (sc.closed_on is not null or rd.id is not null)"
                      + closurePredicate
                      + singleFilter
                      + " order by l.lesson_date,l.starts_at,l.id limit 2000",
                  closureArgs.toArray())) {
            rememberConflictRoom(conflictRoomIds, row);
            if (row.get("closed_on", LocalDate.class) != null) {
              addSingleConflict(
                  out, seen, "SCHOOL_CLOSED", "该日期学校已停课：" + row.get("reason", String.class), row);
            } else {
              addSingleConflict(out, seen, "CLASS_REST_DAY_CONFLICT", "该日期班级休息，已排课次保留，请核对安排", row);
            }
          } // 教师/教室被设为不可用
          var unavailableArgs = TeachingCurriculumScope.baseArguments(schoolId, begin, end);
          var unavailablePredicate =
              TeachingCurriculumScope.classPredicate(curriculumScope, "c", unavailableArgs);
          unavailableArgs.addAll(singleFilterArgs);
          for (var row :
              sql.fetch(
                  "select l.id aid,l.class_id aclass,l.room_id aroom,l.teacher_name atname,l.room_name arname,"
                      + " l.lesson_date adate,l.starts_at astart,l.ends_at aend,c.name aname,rb.reason,"
                      + " case when rb.teacher_id is not null then 'TEACHER_UNAVAILABLE'"
                      + "      else 'ROOM_UNAVAILABLE' end as type"
                      + " from teaching.occupied_lesson l"
                      + " join teaching.class c on c.id=l.class_id"
                      + " join teaching.resource_block rb on rb.block_date=l.lesson_date"
                      + "   and rb.revoked_at is null"
                      + "   and rb.starts_at<l.ends_at and rb.ends_at>l.starts_at"
                      + "   and (rb.teacher_id=l.teacher_id or rb.room_id=l.room_id)"
                      + " where c.school_id=? and l.lesson_date between ? and ?"
                      + unavailablePredicate
                      + singleFilter
                      + " order by l.lesson_date,l.starts_at limit 2000",
                  unavailableArgs.toArray())) {
            rememberConflictRoom(conflictRoomIds, row);
            var kind = row.get("type", String.class);
            addSingleConflict(
                out,
                seen,
                kind,
                ("TEACHER_UNAVAILABLE".equals(kind) ? "该教师此时间段被设为不可用：" : "该教室此时间段被设为不可用：")
                    + row.get("reason", String.class),
                row);
          }
          var selected =
              filter.isEmpty()
                  ? out
                  : out.stream().filter(item -> filter.equals(item.type())).toList();
          var scoped = scopeSchoolConflicts(schoolId, selected, conflictRoomIds);
          // 一次最多返回 500 行：冲突中心是排查入口，超出部分请收窄日期或筛选条件。
          return scoped.size() <= 500 ? scoped : List.copyOf(scoped.subList(0, 500));
        });
  }

  @Override
  public List<TeacherBrief> teachers(UUID schoolId) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, schoolId);
          return sql.fetch(
                  "select t.id,t.name from organization.teacher t where t.active and"
                      + " (t.school_id=? or exists (select 1 from organization.teacher_school_share s"
                      + " where s.teacher_id=t.id and s.target_school_id=?))"
                      + " order by t.name,t.id limit 200",
                  schoolId,
                  schoolId)
              .map(r -> new TeacherBrief(r.get("id", UUID.class), r.get("name", String.class)));
        });
  }

  @Override
  public List<CampusBrief> campuses(UUID schoolId) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, schoolId);
          return sql.fetch(
                  "select id,name from organization.unit"
                      + " where tenant_id=? and school_id=? and kind='CAMPUS' order by name limit 200",
                  scope.tenantId(),
                  schoolId)
              .map(r -> new CampusBrief(r.get("id", UUID.class), r.get("name", String.class)));
        });
  }

  @Override
  public List<StudentProgressView> studentProgress(UUID schoolId, String keyword) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var term = keyword == null ? "" : keyword.strip();
    var filter = term.isEmpty() ? "" : " and (s.name ilike ? or s.student_no ilike ?)";
    var base =
        "select s.id student_id,s.name student_name,s.student_no,"
            + " e.id enrollment_id,e.product_name,"
            + " ec.curriculum_id,cur.name curriculum_name,ec.hours total_hours,"
            + " coalesce(sum(cs.hours),0) consumed_hours,"
            + " (select count(*) from teaching.effective_attendance a"
            + "   where a.enrollment_id=e.id and a.status in ('PRESENT','LATE')"
            + "     and a.lesson_id in (select l.id from teaching.lesson l"
            + "       join teaching.enrollment_class x on x.class_id=l.class_id"
            + "       where x.enrollment_id=e.id and x.active"
            + "         and l.curriculum_id=ec.curriculum_id)) attended_lessons,"
            + " (select count(*) from teaching.lesson l"
            + "   join teaching.enrollment_class x on x.class_id=l.class_id"
            + "   where x.enrollment_id=e.id and x.active"
            + "     and l.curriculum_id=ec.curriculum_id"
            + "     and l.status in ('PUBLISHED','CONFIRMED','CLOSED')) total_lessons,"
            + " (select min(l.lesson_date) from teaching.lesson l"
            + "   join teaching.enrollment_class x on x.class_id=l.class_id"
            + "   where x.enrollment_id=e.id and x.active"
            + "     and l.curriculum_id=ec.curriculum_id"
            + "     and l.status='PUBLISHED' and l.lesson_date>=current_date) next_date,"
            + " (select to_char(l.starts_at,'HH24:MI') from teaching.lesson l"
            + "   join teaching.enrollment_class x on x.class_id=l.class_id"
            + "   where x.enrollment_id=e.id and x.active"
            + "     and l.curriculum_id=ec.curriculum_id"
            + "     and l.status='PUBLISHED' and l.lesson_date>=current_date"
            + "   order by l.lesson_date,l.starts_at limit 1) next_starts"
            + " from enrollment.enrollment e"
            + " join archive.student s on s.id=e.student_id"
            + " join enrollment.enrollment_course ec on ec.enrollment_id=e.id"
            + " left join product.curriculum cur on cur.id=ec.curriculum_id"
            + " left join teaching.consumption cs"
            + "   on cs.enrollment_id=e.id and cs.curriculum_id=ec.curriculum_id"
            + " where e.school_id=? and e.status='ACTIVE'";
    var tail =
        " group by s.id,s.name,s.student_no,e.id,e.product_name,ec.curriculum_id,cur.name,ec.hours"
            + " order by s.name,e.created_at,cur.name limit 200";
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, schoolId);
          var curriculumScope = curriculumReadScope(schoolId);
          var args = TeachingCurriculumScope.baseArguments(schoolId);
          var curriculumPredicate =
              TeachingCurriculumScope.predicate(curriculumScope, "ec.curriculum_id", args);
          if (!term.isEmpty()) {
            args.add("%" + term + "%");
            args.add("%" + term + "%");
          }
          var rows =
              term.isEmpty()
                  ? sql.fetch(base + curriculumPredicate + tail, args.toArray())
                  : sql.fetch(base + curriculumPredicate + filter + tail, args.toArray());
          return rows.stream()
              .map(
                  r -> {
                    var total = r.get("total_hours", BigDecimal.class);
                    var consumed = r.get("consumed_hours", BigDecimal.class);
                    var remaining = total.subtract(consumed);
                    var nextDate = r.get("next_date", LocalDate.class);
                    return new StudentProgressView(
                        r.get("student_id", UUID.class),
                        r.get("student_name", String.class),
                        r.get("student_no", String.class),
                        r.get("enrollment_id", UUID.class),
                        r.get("product_name", String.class),
                        r.get("curriculum_id", UUID.class),
                        r.get("curriculum_name", String.class),
                        hours(total),
                        hours(consumed),
                        hours(remaining),
                        r.get("attended_lessons", Integer.class),
                        r.get("total_lessons", Integer.class),
                        nextDate == null ? 0 : r.get("attended_lessons", Integer.class) + 1,
                        nextDate == null ? null : nextDate.toString(),
                        r.get("next_starts", String.class));
                  })
              .toList();
        });
  }

  @Override
  public List<RevenueRow> revenue(UUID schoolId, String from, String to) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var begin = businessDate(from, "开始日期");
    var end = businessDate(to, "结束日期");
    if (end.isBefore(begin)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(begin, end) > 31) throw new IllegalArgumentException("一次最多查看 31 天");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, schoolId);
          var args = TeachingCurriculumScope.baseArguments(schoolId, begin, end);
          var curriculumPredicate =
              TeachingCurriculumScope.predicate(
                  curriculumReadScope(schoolId), "cs.curriculum_id", args);
          return sql.fetch(
                  "select c.id class_id,c.name class_name,cur.id curriculum_id,cur.name curriculum_name,"
                      + " count(*) filter (where cs.hours>0) lessons,coalesce(sum(cs.hours),0) hours,coalesce(sum(cs.amount),0) amount"
                      + " from (select lesson_id,enrollment_id,curriculum_id,sum(hours) as hours,sum(amount) as amount"
                      + " from teaching.consumption where lesson_id is not null group by lesson_id,enrollment_id,curriculum_id) cs"
                      + " join teaching.lesson l on l.id=cs.lesson_id"
                      + " join teaching.class c on c.id=l.class_id"
                      + " left join product.curriculum cur on cur.id=cs.curriculum_id"
                      + " where c.school_id=? and l.lesson_date between ? and ?"
                      + curriculumPredicate
                      + " group by c.id,c.name,cur.id,cur.name"
                      + " order by amount desc,c.name limit 200",
                  args.toArray())
              .map(
                  r ->
                      new RevenueRow(
                          r.get("class_id", UUID.class),
                          r.get("class_name", String.class),
                          r.get("curriculum_id", UUID.class),
                          r.get("curriculum_name", String.class),
                          r.get("lessons", Integer.class),
                          r.get("hours", BigDecimal.class),
                          r.get("amount", BigDecimal.class)));
        });
  }

  @Override
  public List<RevenueDetail> revenueDetails(UUID schoolId, UUID classId, String from, String to) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null || classId == null) throw new IllegalArgumentException("需要学校和班级");
    var begin = businessDate(from, "开始日期");
    var end = businessDate(to, "结束日期");
    if (end.isBefore(begin)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(begin, end) > 31) throw new IllegalArgumentException("一次最多查看 31 天");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, schoolId);
          var classRow = requireClass(scope, classId);
          if (!schoolId.equals(classRow.get("school_id", UUID.class)))
            throw new AccessDeniedException("班级不存在或不可访问");
          var args = TeachingCurriculumScope.baseArguments(schoolId, classId, begin, end);
          var curriculumPredicate =
              TeachingCurriculumScope.predicate(
                  curriculumReadScope(schoolId), "cs.curriculum_id", args);
          return sql.fetch(
                  "select cs.lesson_id,l.lesson_date,c.name class_name,s.name student_name,"
                      + " cur.name curriculum_name,cs.hours,cs.amount,cs.source,cs.id as consumption_id"
                      + " from teaching.consumption cs"
                      + " join teaching.lesson l on l.id=cs.lesson_id"
                      + " join teaching.class c on c.id=l.class_id"
                      + " join enrollment.enrollment e on e.id=cs.enrollment_id"
                      + " join archive.student s on s.id=e.student_id"
                      + " left join product.curriculum cur on cur.id=cs.curriculum_id"
                      + " where c.school_id=? and c.id=? and l.lesson_date between ? and ?"
                      + curriculumPredicate
                      + " order by l.lesson_date,l.starts_at,s.name,cs.posted_at,cs.id limit 500",
                  args.toArray())
              .map(
                  r ->
                      new RevenueDetail(
                          r.get("lesson_id", UUID.class),
                          String.valueOf(r.get("lesson_date", LocalDate.class)),
                          r.get("class_name", String.class),
                          r.get("student_name", String.class),
                          r.get("curriculum_name", String.class),
                          r.get("hours", BigDecimal.class),
                          r.get("amount", BigDecimal.class),
                          r.get("source", String.class),
                          r.get("consumption_id", UUID.class)));
        });
  }

  // 上课提醒只在原学员绑定仍有效时可读。列表与按编号已读共用约束。
  private static final String NOTICE_SOURCE =
      " from teaching.notification n left join teaching.lesson_reminder lr"
          + " on n.kind='LESSON_REMINDER' and lr.tenant_id=n.tenant_id and lr.school_id=n.school_id"
          + " and lr.event_key=n.event_key and lr.recipient_account_id=n.recipient_account_id"
          + " where (n.kind<>'LESSON_REMINDER' or (n.recipient_account_id=? and exists ("
          + " select 1 from unnest(?::uuid[],?::uuid[],?::uuid[]) b(school_id,student_id,guardian_id)"
          + " where b.school_id=n.school_id and b.student_id=lr.student_id and ("
          + " (lr.target_kind='STUDENT' and b.guardian_id is null)"
          + " or (lr.target_kind='GUARDIAN' and b.guardian_id=lr.guardian_id)))))";

  // 三列按相同顺序展开，不允许同一账号不同学员的监护关系互相匹配。
  private Object[] noticeArgs(UUID tenantId, UUID accountId, Object... tail) {
    var bindings = portalRecipients.reminderBindings(tenantId, accountId);
    var args = new Object[4 + tail.length];
    args[0] = accountId;
    args[1] = bindings.stream().map(ReminderBinding::schoolId).toArray(UUID[]::new);
    args[2] = bindings.stream().map(ReminderBinding::studentId).toArray(UUID[]::new);
    args[3] = bindings.stream().map(ReminderBinding::guardianId).toArray(UUID[]::new);
    System.arraycopy(tail, 0, args, 4, tail.length);
    return args;
  }

  @Override
  public List<NotificationView> notifications(UUID schoolId, boolean unreadOnly) {
    var session = actors.sessionContext();
    var legacySchools = new LinkedHashSet<UUID>();
    if (schoolId != null) {
      try {
        if (actors.requireResourceScope("TEACHING").readableSchoolIds().contains(schoolId))
          legacySchools.add(schoolId);
      } catch (AccessDeniedException ignored) {
        // 新消息按账号授权读取；只有旧学校广播需要 TEACHING 查看范围。
      }
    } else {
      try {
        legacySchools.addAll(actors.requireResourceScope("TEACHING").readableSchoolIds());
      } catch (AccessDeniedException ignored) {
        // 不具备教务查看范围的账号仍可读取分配给自己的审批与回访消息。
      }
    }
    var legacySchoolIds = List.copyOf(legacySchools);
    return tx.execute(
        session.tenantId(),
        () -> {
          var actor = actors.requireIdentityInTransaction();
          var authorizedLegacySchools = legacySchoolIds;
          if (!authorizedLegacySchools.isEmpty()) {
            var scope = actors.requireResourceScopeInTransaction("TEACHING");
            authorizedLegacySchools =
                authorizedLegacySchools.stream()
                    .filter(scope.readableSchoolIds()::contains)
                    .toList();
          }
          var rows =
              sql.fetch(
                  "select n.id,n.kind,n.title,n.body,n.created_at,n.read_at,n.business_url,n.todo_status,lr.student_id"
                      + NOTICE_SOURCE
                      + " and (?::uuid is null or n.school_id=?)"
                      + " and (n.recipient_account_id=? or (n.recipient_account_id is null"
                      + " and n.school_id=any(cast(? as uuid[]))))"
                      + (unreadOnly ? " and n.read_at is null" : "")
                      + " order by n.created_at desc,n.id desc limit 100",
                  noticeArgs(
                      session.tenantId(),
                      actor.accountId(),
                      schoolId,
                      schoolId,
                      actor.accountId(),
                      authorizedLegacySchools.toArray(UUID[]::new)));
          return rows.stream()
              .map(
                  r ->
                      new NotificationView(
                          r.get("id", UUID.class),
                          r.get("kind", String.class),
                          r.get("title", String.class),
                          r.get("body", String.class),
                          String.valueOf(r.get("created_at", java.time.OffsetDateTime.class)),
                          r.get("read_at", java.time.OffsetDateTime.class) != null,
                          r.get("business_url", String.class),
                          r.get("todo_status", String.class),
                          r.get("student_id", UUID.class)))
              .toList();
        });
  }

  @Override
  public void markNotificationRead(UUID id) {
    var session = actors.sessionContext();
    if (id == null) throw new IllegalArgumentException("需要通知");
    tx.execute(
        session.tenantId(),
        () -> {
          var actor = actors.requireIdentityInTransaction();
          var notice =
              sql.fetchOne(
                  "select n.school_id,n.recipient_account_id" + NOTICE_SOURCE + " and n.id=?",
                  noticeArgs(session.tenantId(), actor.accountId(), id));
          if (notice == null) throw new TeachingConflict("NOTIFICATION_NOT_FOUND");
          var recipient = notice.get("recipient_account_id", UUID.class);
          if (recipient == null) {
            var scope = actors.requireResourceScopeInTransaction("TEACHING");
            if (!scope.readableSchoolIds().contains(notice.get("school_id", UUID.class)))
              throw new AccessDeniedException("无权读取该通知");
          } else if (!recipient.equals(actor.accountId())) {
            throw new AccessDeniedException("无权读取该通知");
          }
          var changed =
              recipient == null
                  ? sql.execute(
                      "update teaching.notification set read_at=coalesce(read_at,now()) where id=?",
                      id)
                  : sql.execute(
                      "update teaching.notification set read_at=coalesce(read_at,now())"
                          + " where id=? and recipient_account_id=?",
                      id,
                      actor.accountId());
          if (changed != 1) throw new TeachingConflict("NOTIFICATION_NOT_FOUND");
          return null;
        });
  }

  @Override
  public BatchLessonOutcome reassignTeacher(UUID teacherId, ReassignTeacher command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (teacherId == null
          || command == null
          || command.requestId() == null
          || command.newTeacherId() == null) throw new IllegalArgumentException("需要教师、新教师和请求身份");
      var begin = businessDate(command.from(), "开始日期");
      var end = businessDate(command.to(), "结束日期");
      if (end.isBefore(begin)) throw new IllegalArgumentException("结束日期不能早于开始日期");
      if (ChronoUnit.DAYS.between(begin, end) > 31)
        throw new IllegalArgumentException("一次最多改派 31 天");
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var school =
                sql.fetchOne("select school_id from organization.teacher where id=?", teacherId)
                    .get("school_id", UUID.class);
            if (!verified.schools().contains(school))
              throw new AccessDeniedException("无该学校的教务维护权限");
            var target = resource(command.newTeacherId(), "TEACHER", school, null);
            var locked =
                sql.fetchOne(
                    "select 1 from teaching.lesson l join teaching.class c on c.id=l.class_id"
                        + " where l.teacher_id=? and l.lesson_date between ? and ? and c.school_id=?"
                        + " and c.schedule_locked limit 1",
                    teacherId,
                    begin,
                    end,
                    school);
            if (locked != null) throw new TeachingConflict("CLASS_SCHEDULE_LOCKED");
            var done = new ArrayList<UUID>();
            var skipped = new ArrayList<BatchLessonOutcome.Skipped>();
            var warnings = new ArrayList<BatchLessonOutcome.Warning>();
            for (var row :
                sql.fetch(
                    "select l.id,l.status,l.version,l.lesson_date,l.starts_at,l.ends_at,"
                        + " l.room_id,l.room_name,l.curriculum_id,c.curriculum_id as primary_course"
                        + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                        + " where l.teacher_id=? and l.lesson_date between ? and ? and c.school_id=?"
                        + " order by l.lesson_date,l.starts_at limit 200",
                    teacherId,
                    begin,
                    end,
                    school)) {
              var id = row.get("id", UUID.class);
              var status = row.get("status", String.class);
              if (!Set.of("DRAFT", "PUBLISHED").contains(status)) {
                skipped.add(new BatchLessonOutcome.Skipped(id, "LESSON_NOT_RESCHEDULABLE"));
                continue;
              }
              SlotPlan slot;
              try {
                var course = row.get("curriculum_id", UUID.class);
                eligibility.require(
                    school,
                    course == null ? row.get("primary_course", UUID.class) : course,
                    target.id(),
                    true);
                slot =
                    assertSlotFree(
                        sql.fetchOne("select class_id from teaching.lesson where id=?", id)
                            .get("class_id", UUID.class),
                        school,
                        row.get("lesson_date", LocalDate.class),
                        row.get("starts_at", LocalTime.class),
                        row.get("ends_at", LocalTime.class),
                        target.id(),
                        target.name(),
                        row.get("room_id", UUID.class),
                        row.get("room_name", String.class),
                        id);
              } catch (TeachingConflict conflict) {
                skipped.add(new BatchLessonOutcome.Skipped(id, conflict.code()));
                continue;
              }
              var changed =
                  sql.execute(
                      "update teaching.lesson set teacher_id=?,teacher_name=?,clash_flags=?,"
                          + "version=version+1"
                          + " where id=? and version=? and status in ('DRAFT','PUBLISHED')",
                      slot.teacherId(),
                      slot.teacherName(),
                      slot.clashFlags(),
                      id,
                      row.get("version", Long.class));
              if (changed != 1) {
                skipped.add(new BatchLessonOutcome.Skipped(id, "VERSION_CONFLICT"));
                continue;
              }
              // 通勤不足时教师被剥离，课次照样保存，但要作为警告单独回执给前端。
              if (slot.teacherId() == null)
                warnings.add(
                    new BatchLessonOutcome.Warning(
                        id, "TRAVEL_TOO_SHORT_NO_TEACHER", "跨校区通勤时间不足，已保存为无教师"));
              auditLessonsReassigned(verified, id, school, target.name());
              done.add(id);
            }
            var skippedCodes =
                skipped.stream().map(BatchLessonOutcome.Skipped::code).distinct().toList();
            var summary =
                "成功 "
                    + done.size()
                    + " 节，跳过 "
                    + skipped.size()
                    + " 节"
                    + (skippedCodes.isEmpty() ? "" : "（" + String.join("、", skippedCodes) + "）")
                    + "，警告 "
                    + warnings.size()
                    + " 节（通勤不足已留空教师）";
            if (!done.isEmpty()) {
              notices.sendToSchoolStaff(
                  verified,
                  school,
                  "TEACHER_REASSIGNED",
                  "教师课次改派",
                  summary + "，改派给 " + target.name(),
                  done.get(0),
                  command.requestId().toString(),
                  teacherId);
            }
            return new BatchLessonOutcome(
                done.size(),
                List.copyOf(done),
                List.copyOf(skipped),
                List.copyOf(warnings),
                warnings.size());
          });
    }
  }

  private void auditLessonsReassigned(
      Actor actor, UUID lessonId, UUID schoolId, String teacherName) {
    audit(actor, "LESSONS_REASSIGNED", lessonId, schoolId, "teacher=" + teacherName);
  }

  private void rememberConflictRoom(Map<UUID, UUID> roomIds, Record row) {
    roomIds.put(row.get("aid", UUID.class), row.get("aroom", UUID.class));
  }

  private List<SchoolConflict> scopeSchoolConflicts(
      UUID schoolId, List<SchoolConflict> conflicts, Map<UUID, UUID> conflictRoomIds) {
    var ids = conflictRoomIds.values().stream().filter(Objects::nonNull).distinct().toList();
    var visibleRooms = new HashSet<UUID>();
    for (int from = 0; from < ids.size(); from += 5000)
      visibleRooms.addAll(
          roomAccess.visibleRoomIds(
              schoolId, ids.subList(from, Math.min(from + 5000, ids.size()))));
    boolean unlinkedNamesVisible = roomAccess.visibleUnlinkedName(schoolId);
    var scoped = new ArrayList<SchoolConflict>();
    for (var conflict : conflicts) {
      var roomId = conflictRoomIds.get(conflict.lessonId());
      boolean visible =
          conflictRoomIds.containsKey(conflict.lessonId())
              && (roomId == null ? unlinkedNamesVisible : visibleRooms.contains(roomId));
      if (conflict.type().startsWith("ROOM_") && !visible) continue;
      scoped.add(
          visible
              ? conflict
              : new SchoolConflict(
                  conflict.lessonId(),
                  conflict.className(),
                  conflict.lessonDate(),
                  conflict.startsAt(),
                  conflict.endsAt(),
                  conflict.teacherName(),
                  null,
                  conflict.type(),
                  conflict.message(),
                  conflict.otherLessonId(),
                  conflict.otherClassName(),
                  conflict.otherLessonDate(),
                  conflict.otherStartsAt(),
                  conflict.severity()));
    }
    return List.copyOf(scoped);
  }

  /** 冲突严重度：只有跨校通勤不足是提示（不阻断保存），其余都是阻断型冲突。 */
  private static String conflictSeverity(String type) {
    return "TRAVEL_TOO_SHORT".equals(type) || "CLASS_REST_DAY_CONFLICT".equals(type)
        ? "WARN"
        : "ERROR";
  }

  /** 冲突中心按“类型 + 课次对”去重；两节课的先后不影响去重键。 */
  private static void addPairConflict(
      List<SchoolConflict> out, Set<String> seen, String type, String message, Record row) {
    var lessonId = row.get("aid", UUID.class);
    var otherId = row.get("bid", UUID.class);
    var first = lessonId.toString().compareTo(otherId.toString()) < 0 ? lessonId : otherId;
    var second = first.equals(lessonId) ? otherId : lessonId;
    if (!seen.add(type + "|" + first + "|" + second)) return;
    boolean crossSchool = Boolean.TRUE.equals(row.get("b_cross_school", Boolean.class));
    var resolvedMessage =
        crossSchool
            ? switch (type) {
              case "TEACHER_CLASH" -> "教师在另一所学校同一时段已有课";
              case "TRAVEL_TOO_SHORT" -> message; // 通勤不足要带上分钟数，不能换成笼统话术
              default -> "另一所学校同一时段存在资源占用";
            }
            : message;
    out.add(
        new SchoolConflict(
            lessonId,
            row.get("aname", String.class),
            String.valueOf(row.get("adate", LocalDate.class)),
            String.valueOf(row.get("astart", LocalTime.class)),
            String.valueOf(row.get("aend", LocalTime.class)),
            row.get("atname", String.class),
            row.get("arname", String.class),
            type,
            resolvedMessage,
            crossSchool ? null : otherId,
            crossSchool ? null : row.get("bname", String.class),
            crossSchool ? null : String.valueOf(row.get("bdate", LocalDate.class)),
            crossSchool ? null : String.valueOf(row.get("bstart", LocalTime.class)),
            conflictSeverity(type)));
  }

  /** 单课次冲突（停课、教师/教室不可用），没有对照课次。 */
  private static void addSingleConflict(
      List<SchoolConflict> out, Set<String> seen, String type, String message, Record row) {
    var lessonId = row.get("aid", UUID.class);
    if (!seen.add(type + "|" + lessonId)) return;
    out.add(
        new SchoolConflict(
            lessonId,
            row.get("aname", String.class),
            String.valueOf(row.get("adate", LocalDate.class)),
            String.valueOf(row.get("astart", LocalTime.class)),
            String.valueOf(row.get("aend", LocalTime.class)),
            row.get("atname", String.class),
            row.get("arname", String.class),
            type,
            message,
            null,
            null,
            null,
            null,
            conflictSeverity(type)));
  }

  @Override
  public MoveScheme moveScheme(UUID lessonId, MoveSchemeQuery query) {
    var scope = actors.requireResourceScope("TEACHING");
    var start = businessDate(query == null ? null : query.startDate(), "开始日期");
    var end = businessDate(query == null ? null : query.endDate(), "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (java.time.temporal.ChronoUnit.DAYS.between(start, end) > 30)
      throw new IllegalArgumentException("一次最多查看 31 天");
    var formatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var facts = loadSlotFacts(scope, lessonId, start, end);
          var days = new ArrayList<MoveScheme.Day>();
          for (var date = start; !date.isAfter(end); date = date.plusDays(1)) {
            var cells = new ArrayList<MoveScheme.Cell>();
            for (var space : facts.spaces()) {
              var begin = LocalTime.of(space[0] / 60, space[0] % 60);
              var spaceFinish = LocalTime.of(space[1] / 60, space[1] % 60);
              var targetFinish = begin.plusMinutes(facts.duration());
              var verdict = judgeSlot(facts, date, begin, targetFinish, spaceFinish);
              cells.add(
                  new MoveScheme.Cell(
                      begin.format(formatter),
                      targetFinish.format(formatter),
                      verdict.status(),
                      verdict.message()));
            }
            days.add(new MoveScheme.Day(date.toString(), cells));
          }
          return new MoveScheme(lessonId, days);
        });
  }

  @Override
  public List<MoveOption> lessonMoveOptions(
      UUID lessonId, String from, String to, Integer stepMinutes) {
    var scope = actors.requireResourceScope("TEACHING");
    var start = businessDate(from, "开始日期");
    var end = businessDate(to, "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (java.time.temporal.ChronoUnit.DAYS.between(start, end) > 30)
      throw new IllegalArgumentException("一次最多查看 31 天");
    int step = stepMinutes == null ? 30 : stepMinutes;
    if (step < 5 || step > 120) throw new IllegalArgumentException("候选间隔需在 5 到 120 分钟之间");
    var formatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var facts = loadSlotFacts(scope, lessonId, start, end);
          var options = new ArrayList<MoveOption>();
          for (var date = start;
              !date.isAfter(end) && options.size() < 2000;
              date = date.plusDays(1)) {
            int daily = 0;
            for (var space : facts.spaces()) {
              if (daily >= 60 || options.size() >= 2000) break;
              var spaceFinish = LocalTime.of(space[1] / 60, space[1] % 60);
              for (int minute = space[0];
                  minute + facts.duration() <= space[1] && daily < 60 && options.size() < 2000;
                  minute += step) {
                var begin = LocalTime.of(minute / 60, minute % 60);
                var targetFinish = begin.plusMinutes(facts.duration());
                var verdict = judgeSlot(facts, date, begin, targetFinish, spaceFinish);
                options.add(
                    new MoveOption(
                        date.toString(),
                        begin.format(formatter),
                        targetFinish.format(formatter),
                        verdict.free(),
                        verdict.code(),
                        verdict.severity(),
                        verdict.message()));
                daily++;
              }
            }
          }
          return options;
        });
  }

  @Override
  public List<LessonTimelineEntry> lessonTimeline(UUID lessonId, Integer limit) {
    var scope = actors.requireResourceScope("TEACHING");
    if (lessonId == null) throw new IllegalArgumentException("需要课次");
    int take = limit == null ? 50 : limit;
    if (take < 1 || take > 200) throw new IllegalArgumentException("每次最多查看 200 条处理轨迹");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var lesson = requireLesson(scope, lessonId);
          var schoolId = classSchool(lesson.get("class_id", UUID.class));
          requireReadable(scope, schoolId);
          var business = new ArrayList<TimelineStamp>();
          // 课次重排记录：调课、互换与链式调课都写这张历史表，是最准的时间改动来源。
          for (var record :
              sql.fetch(
                  "select r.created_at at,r.old_lesson_date,r.old_starts_at,r.old_ends_at,"
                      + " r.new_lesson_date,r.new_starts_at,r.new_ends_at,r.reason,"
                      + " coalesce((select pr.name from identity.account_role ar"
                      + "   join identity.permission_role pr on pr.id=ar.role_id and pr.tenant_id=ar.tenant_id"
                      + "   where ar.account_id=r.actor_id and ar.tenant_id=r.tenant_id limit 1),"
                      + " a.login,'系统') as actor_name"
                      + " from teaching.lesson_reschedule r"
                      + " left join identity.account a on a.tenant_id=r.tenant_id and a.id=r.actor_id"
                      + " where r.tenant_id=? and r.lesson_id=? order by r.created_at desc limit ?",
                  scope.tenantId(),
                  lessonId,
                  take)) {
            business.add(
                new TimelineStamp(
                    record.get("at", java.time.OffsetDateTime.class),
                    "LESSON_RESCHEDULED",
                    new LessonTimelineEntry(
                        null,
                        teachingActionLabel("LESSON_RESCHEDULED"),
                        record.get("actor_name", String.class),
                        "从 "
                            + record.get("old_lesson_date", LocalDate.class)
                            + " "
                            + record.get("old_starts_at", LocalTime.class)
                            + " 调整到 "
                            + record.get("new_lesson_date", LocalDate.class)
                            + " "
                            + record.get("new_starts_at", LocalTime.class)
                            + "（原因："
                            + record.get("reason", String.class)
                            + "）")));
          }
          // 考勤记录：谁在哪一天被记成什么状态。
          for (var record :
              sql.fetch(
                  "select at.recorded_at at,at.status,s.name student_name"
                      + " from teaching.attendance at"
                      + " left join enrollment.enrollment en on en.id=at.enrollment_id"
                      + " left join archive.student s on s.id=en.student_id"
                      + " where at.tenant_id=? and at.lesson_id=? order by at.recorded_at desc limit ?",
                  scope.tenantId(),
                  lessonId,
                  take)) {
            var student = record.get("student_name", String.class);
            business.add(
                new TimelineStamp(
                    record.get("at", java.time.OffsetDateTime.class),
                    "ATTENDANCE",
                    new LessonTimelineEntry(
                        null,
                        teachingActionLabel("ATTENDANCE"),
                        null,
                        (student == null ? "学员" : student)
                            + " 记为 "
                            + attendanceStatusLabel(record.get("status", String.class)))));
          }
          // 课次消费：结算课时与金额。
          for (var record :
              sql.fetch(
                  "select c.posted_at at,c.hours,c.amount from teaching.consumption c"
                      + " where c.tenant_id=? and c.lesson_id=? order by c.posted_at desc limit ?",
                  scope.tenantId(),
                  lessonId,
                  take)) {
            business.add(
                new TimelineStamp(
                    record.get("at", java.time.OffsetDateTime.class),
                    "CONSUMPTION",
                    new LessonTimelineEntry(
                        null,
                        teachingActionLabel("CONSUMPTION"),
                        null,
                        "结算 "
                            + record.get("hours", BigDecimal.class)
                            + " 课时，金额 "
                            + record.get("amount", BigDecimal.class))));
          }
          // 课时更正：提交、审核结论与原因。
          for (var record :
              sql.fetch(
                  "select lc.submitted_at at,lc.status,lc.request_reason,"
                      + " coalesce((select pr.name from identity.account_role ar"
                      + "   join identity.permission_role pr on pr.id=ar.role_id and pr.tenant_id=ar.tenant_id"
                      + "   where ar.account_id=lc.requested_by and ar.tenant_id=lc.tenant_id limit 1),"
                      + " a.login,'系统') as actor_name"
                      + " from teaching.lesson_correction lc"
                      + " left join identity.account a on a.tenant_id=lc.tenant_id and a.id=lc.requested_by"
                      + " where lc.tenant_id=? and lc.lesson_id=? order by lc.submitted_at desc limit ?",
                  scope.tenantId(),
                  lessonId,
                  take)) {
            business.add(
                new TimelineStamp(
                    record.get("at", java.time.OffsetDateTime.class),
                    "CORRECTION",
                    new LessonTimelineEntry(
                        null,
                        teachingActionLabel("CORRECTION"),
                        record.get("actor_name", String.class),
                        correctionStatusLabel(record.get("status", String.class))
                            + "："
                            + record.get("request_reason", String.class))));
          }
          // 审计动作：创建、发布、改派、关闭、班级级变更等只在审计表留痕；读不到时不影响其余轨迹。
          var audit = new ArrayList<TimelineStamp>();
          try {
            for (var record :
                sql.fetch(
                    "select e.happened_at at,e.action,e.changed_fields,"
                        + " coalesce((select pr.name from identity.account_role ar"
                        + "   join identity.permission_role pr on pr.id=ar.role_id and pr.tenant_id=ar.tenant_id"
                        + "   where ar.account_id=e.actor_id and ar.tenant_id=e.tenant_id limit 1),"
                        + " a.login,'系统') as actor_name"
                        + " from audit.teaching_event e"
                        + " left join identity.account a on a.tenant_id=e.tenant_id and a.id=e.actor_id"
                        + " where e.tenant_id=?"
                        + "   and ((e.resource_id=? and e.action = any("
                        + LESSON_AUDIT_ACTION_ARRAY
                        + "))"
                        + "     or (e.resource_id=? and left(e.action,6)='CLASS_'))"
                        + " order by e.happened_at desc limit ?",
                    scope.tenantId(),
                    lessonId,
                    lesson.get("class_id", UUID.class),
                    take)) {
              var code = record.get("action", String.class);
              var fields = record.get("changed_fields", String.class);
              audit.add(
                  new TimelineStamp(
                      record.get("at", java.time.OffsetDateTime.class),
                      teachingActionDedupeCode(code),
                      new LessonTimelineEntry(
                          null,
                          teachingActionLabel(code),
                          record.get("actor_name", String.class),
                          auditDetail(code, fields))));
            }
          } catch (org.jooq.exception.DataAccessException
              | org.springframework.dao.DataAccessException unavailable) {
            // 审计表未授权或不可读时跳过审计来源，业务表轨迹照常返回。
          }
          // 业务表与审计表可能记录同一次操作：同一动作且时间相差 5 秒内只保留业务表那条。
          var stamps = new ArrayList<>(business);
          for (var stamp : audit) {
            boolean duplicated =
                business.stream()
                    .anyMatch(
                        row ->
                            row.code().equals(stamp.code())
                                && Math.abs(
                                        java.time.Duration.between(row.at(), stamp.at())
                                            .toSeconds())
                                    <= 5);
            if (!duplicated) stamps.add(stamp);
          }
          stamps.sort(java.util.Comparator.comparing(TimelineStamp::at).reversed());
          var out = new ArrayList<LessonTimelineEntry>();
          for (var stamp : stamps) {
            if (out.size() >= take) break;
            out.add(
                new LessonTimelineEntry(
                    String.valueOf(stamp.at()),
                    stamp.entry().action(),
                    stamp.entry().actor(),
                    stamp.entry().detail()));
          }
          return List.copyOf(out);
        });
  }

  /** 处理轨迹的一条记录：时间戳、去重用动作码与展示条目。 */
  private record TimelineStamp(
      java.time.OffsetDateTime at, String code, LessonTimelineEntry entry) {}

  /** 课次级审计动作白名单：只把和课次本身相关的动作并进轨迹。 */
  private static final List<String> LESSON_AUDIT_ACTIONS =
      List.of(
          "LESSON_CREATED",
          "LESSON_PUBLISHED",
          "LESSON_RESCHEDULED",
          "LESSON_SWAPPED",
          "SWAP_SCHEME_EXECUTED",
          "LESSONS_REASSIGNED",
          "TEACHER_REASSIGNED",
          "LESSON_RESOURCES_ASSIGNED",
          "LESSON_NOTE_UPDATED",
          "LESSON_DELETED",
          "LESSON_CLOSED",
          "ATTENDANCE_CONFIRMED",
          "ATTENDANCE_SAVED");

  /** 同一份动作清单拼成 SQL 数组字面量：取值全部来自代码常量，不拼用户输入。 */
  private static final String LESSON_AUDIT_ACTION_ARRAY =
      "array["
          + String.join(",", LESSON_AUDIT_ACTIONS.stream().map(code -> "'" + code + "'").toList())
          + "]";

  /** 轨迹动作的中文标签；表格里直接展示这一列。 */
  private static String teachingActionLabel(String code) {
    return switch (code == null ? "" : code) {
      case "LESSON_CREATED" -> "创建课次";
      case "LESSON_PUBLISHED" -> "发布课次";
      case "LESSON_RESCHEDULED" -> "调整课次时间";
      case "LESSON_SWAPPED" -> "互换课次";
      case "SWAP_SCHEME_EXECUTED" -> "链式调课";
      case "LESSONS_REASSIGNED", "TEACHER_REASSIGNED" -> "改派教师";
      case "LESSON_RESOURCES_ASSIGNED" -> "调整上课资源";
      case "LESSON_NOTE_UPDATED" -> "更新课次备注";
      case "LESSON_DELETED" -> "删除课次";
      case "LESSON_CLOSED" -> "关闭课次";
      case "LESSON_MAKEUP_CREATED" -> "创建补课";
      case "ATTENDANCE_CONFIRMED" -> "确认上课";
      case "ATTENDANCE_SAVED", "ATTENDANCE" -> "登记考勤";
      case "CONSUMPTION" -> "结算课时";
      case "CORRECTION" -> "课时更正";
      case "CLASS_CREATED" -> "创建班级";
      case "CLASS_MEMBER_ADDED" -> "添加学员";
      case "CLASS_CLOSED" -> "班级结课";
      case "CLASS_CANCELED" -> "取消班级";
      case "CLASS_REVIEWED" -> "审核班级";
      case "CLASS_COPIED" -> "复制班级";
      case "CLASS_SETTINGS_UPDATED" -> "更新班级设置";
      case "CLASS_PLAN_EXTENDED" -> "延长班级计划";
      case "CLASS_CURRICULUM_UPDATED" -> "调整班级课程";
      case "CLASS_TEACHER_CANDIDATES_UPDATED" -> "更新班级教师候选";
      case "CLASS_REOPENED" -> "恢复班级";
      default -> code == null ? "" : code;
    };
  }

  /** 去重用动作码：业务表登记考勤与审计表保存考勤是同一次操作，折算成同一个码。 */
  private static String teachingActionDedupeCode(String code) {
    return "ATTENDANCE_SAVED".equals(code) ? "ATTENDANCE" : code;
  }

  /** 审计记录的说明：把常见动作的机器字段翻成人话，其余原样展示。 */
  private static String auditDetail(String code, String fields) {
    if (fields == null || fields.isBlank()) return "审计记录";
    if (code != null
        && ("LESSONS_REASSIGNED".equals(code) || "TEACHER_REASSIGNED".equals(code))
        && fields.startsWith("teacher=")) {
      return "改派给 " + fields.substring("teacher=".length());
    }
    if ("LESSON_CLOSED".equals(code)) {
      int slash = fields.indexOf('/');
      if (slash > 0) {
        return "课次 " + fields.substring(0, slash) + "，课时 " + fields.substring(slash + 1);
      }
    }
    return fields;
  }

  private static String attendanceStatusLabel(String status) {
    return switch (status == null ? "" : status) {
      case "PRESENT" -> "出勤";
      case "LATE" -> "迟到";
      case "ABSENT" -> "缺勤";
      case "LEAVE" -> "请假";
      case "PARTIAL" -> "部分出勤";
      default -> status;
    };
  }

  private static String correctionStatusLabel(String status) {
    return switch (status == null ? "" : status) {
      case "PENDING" -> "待审核";
      case "APPLIED" -> "已通过";
      case "REJECTED" -> "已驳回";
      default -> status;
    };
  }

  /** 落点判定结果：status 沿用 MoveScheme 的状态集合，code 为原因码（可空），message 为中文说明。 */
  private record SlotVerdict(String status, String code, String message) {
    boolean free() {
      return "FREE".equals(status);
    }

    /** OK=可放；WARN=可放但有提示（例如通勤时间不足）；ERROR=不可放。 */
    String severity() {
      return free() ? (code == null ? "OK" : "WARN") : "ERROR";
    }
  }

  /** 排课落点用到的全部事实快照：拖动预览、链式搜索与单点校验共用一份，保证口径一致。 */
  private record SlotFacts(
      UUID lessonId,
      UUID classId,
      UUID schoolId,
      UUID teacherId,
      UUID roomId,
      int duration,
      List<int[]> spaces,
      int gap,
      boolean blockTeacher,
      boolean blockRoom,
      String capacityIssue,
      Boolean roomActive,
      LocalDate roomEffectiveFrom,
      LocalDate roomEffectiveTo,
      Set<LocalDate> closures,
      Map<LocalDate, List<LocalTime[]>> own,
      Map<LocalDate, List<LocalTime[]>> teacherBusy,
      Map<LocalDate, List<LocalTime[]>> roomBusy,
      Map<LocalDate, List<LocalTime[]>> blockedTeachers,
      Map<LocalDate, List<LocalTime[]>> blockedRooms,
      SchedulingConstraints.Context constraints,
      LocalDate today) {}

  /** 读取课次及其班级的排课事实：时段、政策、停课、占用、不可用、校区约束。 */
  private SlotFacts loadSlotFacts(
      org.teraschool.identity.api.ResourceScope scope,
      UUID lessonId,
      LocalDate start,
      LocalDate end) {
    var source = requireLesson(scope, lessonId);
    var classId = source.get("class_id", UUID.class);
    var schoolId = classSchool(classId);
    requireReadable(scope, schoolId);
    var teacherId = source.get("teacher_id", UUID.class);
    var roomId = source.get("room_id", UUID.class);
    var duration =
        (int)
            java.time.Duration.between(
                    source.get("starts_at", LocalTime.class),
                    source.get("ends_at", LocalTime.class))
                .toMinutes();
    var spaces = new ArrayList<int[]>();
    for (var row :
        sql.fetch(
            "select begin_minute,end_minute from teaching.school_minute_space"
                + " where school_id=? order by begin_minute",
            schoolId)) {
      spaces.add(
          new int[] {row.get("begin_minute", Integer.class), row.get("end_minute", Integer.class)});
    }
    if (spaces.isEmpty()) {
      for (int b = 480; b + duration <= 1260 && spaces.size() < 12; b += duration) {
        spaces.add(new int[] {b, b + duration});
      }
    }
    var policy =
        sql.fetchOne(
            "select min_gap_minutes,block_teacher_unavailable,block_room_unavailable"
                + " from teaching.schedule_policy where school_id=?",
            schoolId);
    var gap = policy == null ? 0 : policy.get("min_gap_minutes", Integer.class);
    var blockTeacher = policy == null || policy.get("block_teacher_unavailable", Boolean.class);
    var blockRoom = policy == null || policy.get("block_room_unavailable", Boolean.class);
    var capacityIssue = roomId == null ? null : roomCapacityIssue(classId, schoolId, roomId);
    var roomState =
        roomId == null
            ? null
            : sql.fetchOne(
                "select active,effective_from,effective_to from organization.room"
                    + " where id=? and school_id=?",
                roomId,
                schoolId);
    var closures = new HashSet<LocalDate>();
    for (var row :
        sql.fetch(
            "select closed_on from teaching.school_closure"
                + " where school_id=? and active and closed_on between ? and ?",
            schoolId,
            start,
            end)) {
      closures.add(row.get("closed_on", LocalDate.class));
    }
    var own = new HashMap<LocalDate, List<LocalTime[]>>();
    for (var row :
        sql.fetch(
            "select lesson_date,starts_at,ends_at from teaching.occupied_lesson"
                + " where class_id=? and id<>? and lesson_date between ? and ?",
            classId,
            lessonId,
            start,
            end)) {
      own.computeIfAbsent(row.get("lesson_date", LocalDate.class), k -> new ArrayList<>())
          .add(
              new LocalTime[] {
                row.get("starts_at", LocalTime.class), row.get("ends_at", LocalTime.class)
              });
    }
    var teacherBusy =
        teacherId == null
            ? Map.<LocalDate, List<LocalTime[]>>of()
            : busyByDate(
                "select lesson_date,starts_at,ends_at from teaching.occupied_lesson"
                    + " where teacher_id=? and id<>? and lesson_date between ? and ?",
                teacherId,
                lessonId,
                start,
                end);
    var roomBusy =
        roomId == null
            ? Map.<LocalDate, List<LocalTime[]>>of()
            : busyByDate(
                // 教室预订与在用课次占用同一份教室事实，预览判空闲时必须一并计入。
                "select lesson_date,starts_at,ends_at from teaching.occupied_lesson"
                    + " where room_id=? and id<>? and lesson_date between ? and ?"
                    + " union all select book_date as lesson_date,starts_at,ends_at"
                    + " from teaching.room_booking where room_id=? and status='ACTIVE'"
                    + " and book_date between ? and ?",
                roomId,
                lessonId,
                start,
                end,
                roomId,
                start,
                end);
    var blockedTeachers =
        teacherId == null
            ? Map.<LocalDate, List<LocalTime[]>>of()
            : busyByDate(
                "select block_date as lesson_date,starts_at,ends_at from teaching.resource_block"
                    + " where teacher_id=? and block_date between ? and ? and revoked_at is null",
                teacherId,
                start,
                end);
    var blockedRooms =
        roomId == null
            ? Map.<LocalDate, List<LocalTime[]>>of()
            : busyByDate(
                "select block_date as lesson_date,starts_at,ends_at from teaching.resource_block"
                    + " where room_id=? and block_date between ? and ? and revoked_at is null",
                roomId,
                start,
                end);
    var constraints = schedulingConstraints.load(classId, start, end);
    return new SlotFacts(
        lessonId,
        classId,
        schoolId,
        teacherId,
        roomId,
        duration,
        List.copyOf(spaces),
        gap,
        blockTeacher,
        blockRoom,
        capacityIssue,
        roomState == null ? null : roomState.get("active", Boolean.class),
        roomState == null ? null : roomState.get("effective_from", LocalDate.class),
        roomState == null ? null : roomState.get("effective_to", LocalDate.class),
        Set.copyOf(closures),
        Map.copyOf(own),
        teacherBusy,
        roomBusy,
        blockedTeachers,
        blockedRooms,
        constraints,
        LocalDate.now());
  }

  /** 单个落点的判定：顺序与发布闸门 assertSlotFree 对齐（停课、休息日、计划、时段、本班、教师、教室、不可用、 校区约束），只在约束类提示上区分硬冲突与警告。 */
  private SlotVerdict judgeSlot(
      SlotFacts facts,
      LocalDate date,
      LocalTime begin,
      LocalTime targetFinish,
      LocalTime spaceFinish) {
    if (date.isBefore(facts.today())) return new SlotVerdict("OTHER", null, "历史日期不可排");
    if (facts.closures().contains(date))
      return new SlotVerdict("OTHER", "SCHOOL_CLOSED", slotConflictLabel("SCHOOL_CLOSED"));
    if (lookups.classRestDay(facts.classId(), date))
      return new SlotVerdict(
          "OTHER", "CLASS_REST_DAY_CONFLICT", slotConflictLabel("CLASS_REST_DAY_CONFLICT"));
    if (!facts.constraints().period().contains(date))
      return new SlotVerdict(
          "OTHER", "LESSON_OUTSIDE_CLASS_PLAN", slotConflictLabel("LESSON_OUTSIDE_CLASS_PLAN"));
    if (targetFinish.isAfter(spaceFinish)) return new SlotVerdict("OTHER", null, "课次时长超过该时段");
    if (overlaps(facts.own().get(date), begin, targetFinish, 0))
      return new SlotVerdict("CLASS_OCCUPIED", "CLASS_OCCUPIED", "本班该时段已有课次");
    if (overlaps(facts.teacherBusy().get(date), begin, targetFinish, facts.gap()))
      return new SlotVerdict("TEACHER_CLASH", "TEACHER_CLASH", "该教师同一时段已有课");
    var roomIssue =
        facts.roomActive() == null
            ? null
            : RoomAvailability.issue(
                date,
                Boolean.TRUE.equals(facts.roomActive()),
                facts.roomEffectiveFrom(),
                facts.roomEffectiveTo());
    if (roomIssue != null)
      return new SlotVerdict("ROOM_CLASH", roomIssue, slotConflictLabel(roomIssue));
    if (overlaps(facts.roomBusy().get(date), begin, targetFinish, 0))
      return new SlotVerdict("ROOM_CLASH", "ROOM_CLASH", "该教室同一时段已被占用");
    if ("ROOM_SEAT_NOT_ENOUGH".equals(facts.capacityIssue()))
      return new SlotVerdict(
          "ROOM_CLASH", facts.capacityIssue(), slotConflictLabel(facts.capacityIssue()));
    if (facts.blockTeacher() && overlaps(facts.blockedTeachers().get(date), begin, targetFinish, 0))
      return new SlotVerdict(
          "TEACHER_CLASH", "TEACHER_UNAVAILABLE", slotConflictLabel("TEACHER_UNAVAILABLE"));
    if (facts.blockRoom() && overlaps(facts.blockedRooms().get(date), begin, targetFinish, 0))
      return new SlotVerdict(
          "ROOM_CLASH", "ROOM_UNAVAILABLE", slotConflictLabel("ROOM_UNAVAILABLE"));
    var issue =
        facts
            .constraints()
            .issue(date, begin, targetFinish, facts.teacherId(), facts.lessonId(), List.of());
    if (issue != null) {
      var message = issueMessage(issue);
      if (!issue.warning()) {
        var status =
            switch (issue.code()) {
              case "TEACHER_DISTANCE_CLASH" -> "TEACHER_CLASH";
              case "STUDENT_CLASH", "STUDENT_DISTANCE_CLASH" -> "STUDENT_CLASH";
              default -> "OTHER";
            };
        return new SlotVerdict(status, issue.code(), message);
      }
      return new SlotVerdict("FREE", issue.code(), message);
    }
    if (overlaps(facts.blockedTeachers().get(date), begin, targetFinish, 0))
      return new SlotVerdict(
          "FREE", "TEACHER_UNAVAILABLE", slotConflictLabel("TEACHER_UNAVAILABLE"));
    if (overlaps(facts.blockedRooms().get(date), begin, targetFinish, 0))
      return new SlotVerdict("FREE", "ROOM_UNAVAILABLE", slotConflictLabel("ROOM_UNAVAILABLE"));
    if (facts.capacityIssue() != null)
      return new SlotVerdict(
          "FREE", facts.capacityIssue(), slotConflictLabel(facts.capacityIssue()));
    return new SlotVerdict("FREE", null, null);
  }

  @Override
  public List<SwapSchemePlan> swapSchemes(UUID lessonId, SwapSchemeQuery query) {
    var scope = actors.requireResourceScope("TEACHING");
    var start = businessDate(query == null ? null : query.startDate(), "搜索起始日期");
    var end = businessDate(query == null ? null : query.endDate(), "搜索结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (java.time.temporal.ChronoUnit.DAYS.between(start, end) > 30)
      throw new IllegalArgumentException("一次最多查看 31 天");
    var deadline = System.nanoTime() + SwapSchemeQuery.SEARCH_BUDGET.toNanos();
    try {
      return tx.execute(
          scope.tenantId(),
          () -> {
            sql.fetchOne(
                "select set_config('statement_timeout', ?, true)",
                Long.toString(SwapSchemeQuery.SEARCH_BUDGET.toMillis()));
            var source = requireLesson(scope, lessonId);
            var classId = source.get("class_id", UUID.class);
            var schoolId = classSchool(classId);
            requireReadable(scope, schoolId);
            var duration =
                (int)
                    java.time.Duration.between(
                            source.get("starts_at", LocalTime.class),
                            source.get("ends_at", LocalTime.class))
                        .toMinutes();
            var spaces = new ArrayList<int[]>();
            for (var row :
                sql.fetch(
                    "select begin_minute,end_minute from teaching.school_minute_space"
                        + " where school_id=? order by begin_minute",
                    schoolId)) {
              spaces.add(
                  new int[] {
                    row.get("begin_minute", Integer.class), row.get("end_minute", Integer.class)
                  });
            }
            if (spaces.isEmpty()) {
              for (int b = 480; b + duration <= 1260 && spaces.size() < 12; b += duration) {
                spaces.add(new int[] {b, b + duration});
              }
            }
            var gapRow =
                sql.fetchOne(
                    "select min_gap_minutes from teaching.schedule_policy where school_id=?",
                    schoolId);
            var gap = gapRow == null ? 0 : gapRow.get("min_gap_minutes", Integer.class);
            var closures = new HashSet<LocalDate>();
            for (var row :
                sql.fetch(
                    "select closed_on from teaching.school_closure"
                        + " where school_id=? and active and closed_on between ? and ?",
                    schoolId,
                    start,
                    end)) {
              closures.add(row.get("closed_on", LocalDate.class));
            }
            var movable = new HashSet<UUID>();
            var state = new ArrayList<LessonSlot>();
            for (var row :
                sql.fetch(
                    "select l.id,l.class_id,c.name as class_name,l.teacher_id,l.room_id,"
                        + "l.lesson_date,l.starts_at,l.ends_at,c.campus_id, (l.status='PUBLISHED' and not c.schedule_locked"
                        + " and not exists(select 1 from teaching.attendance a where a.lesson_id=l.id)"
                        + " and not exists(select 1 from teaching.consumption x where x.lesson_id=l.id)) as movable"
                        + " from teaching.occupied_lesson l join teaching.class c on c.id=l.class_id"
                        + " where c.school_id=? and (l.id=? or l.lesson_date between ? and ?)",
                    schoolId,
                    lessonId,
                    start,
                    end)) {
              if (row.get("movable", Boolean.class)) movable.add(row.get("id", UUID.class));
              state.add(
                  new LessonSlot(
                      row.get("id", UUID.class),
                      row.get("class_id", UUID.class),
                      row.get("class_name", String.class),
                      row.get("teacher_id", UUID.class),
                      row.get("room_id", UUID.class),
                      row.get("lesson_date", LocalDate.class),
                      row.get("starts_at", LocalTime.class),
                      row.get("ends_at", LocalTime.class),
                      row.get("campus_id", UUID.class)));
            }
            var root =
                state.stream()
                    .filter(item -> item.lessonId().equals(lessonId))
                    .findFirst()
                    .orElseThrow(() -> new TeachingConflict("LESSON_NOT_FOUND"));
            var checksByClass = new HashMap<UUID, SchedulingConstraints.Context>();
            var search =
                new SwapSearch(
                    state,
                    spaces,
                    start,
                    end,
                    LocalDate.now(),
                    closures,
                    gap,
                    movable,
                    id ->
                        checksByClass.computeIfAbsent(
                            id, key -> schedulingConstraints.load(key, start, end)),
                    deadline);
            var formatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm");
            var plans = new ArrayList<SwapSchemePlan>();
            int index = 1;
            int singles = 0;
            var found = search.run(root);
            for (var item : found) { // 简单方案最多列 10 个；剩下的名额留给链式方案，避免“一眼全是 1 步”把链式挤掉。
              var chain = item.chain();
              if (chain.size() == 1 && singles >= 10) continue;
              if (plans.size() >= 20) break;
              var moves = new ArrayList<SwapSchemePlan.Move>();
              for (var move : chain) {
                var before =
                    state.stream()
                        .filter(candidate -> candidate.lessonId().equals(move.lessonId()))
                        .findFirst()
                        .orElse(move);
                moves.add(
                    new SwapSchemePlan.Move(
                        move.lessonId(),
                        move.className(),
                        null,
                        before.date().toString(),
                        before.start().format(formatter),
                        before.end().format(formatter),
                        move.date().toString(),
                        move.start().format(formatter),
                        move.end().format(formatter)));
              }
              if (chain.size() == 1) singles++;
              plans.add(
                  new SwapSchemePlan(
                      "方案" + index,
                      index,
                      swapSchemeScore(chain, start),
                      moves.size(),
                      moves,
                      item.notes()));
              index++;
            }
            return plans;
          });
    } catch (org.jooq.exception.DataAccessException
        | org.springframework.dao.DataAccessException problem) {
      for (Throwable cause = problem; cause != null; cause = cause.getCause()) {
        if (cause instanceof java.sql.SQLException sqlFailure
            && "57014".equals(sqlFailure.getSQLState()))
          throw new TeachingConflict("SWAP_SEARCH_TIMEOUT");
      }
      throw problem;
    }
  }

  /** 方案评分：越小越优，步数是第一权重，其次是最早日期、方案内日期跨度。 */
  private static int swapSchemeScore(List<LessonSlot> chain, LocalDate windowStart) {
    var first = chain.get(0).date();
    var last = first;
    for (var item : chain) {
      if (item.date().isBefore(first)) first = item.date();
      if (item.date().isAfter(last)) last = item.date();
    }
    var span = (int) java.time.temporal.ChronoUnit.DAYS.between(first, last);
    var offset = (int) java.time.temporal.ChronoUnit.DAYS.between(windowStart, first);
    return chain.size() * 1000 + span * 10 + Math.max(offset, 0);
  }

  /** 搜索用的课次占用快照。 */
  private record LessonSlot(
      UUID lessonId,
      UUID classId,
      String className,
      UUID teacherId,
      UUID roomId,
      LocalDate date,
      LocalTime start,
      LocalTime end,
      UUID campusId) {}

  /**
   * * 链式调课搜索：从源头课次出发，优先找空闲落点；落点被别的课次挡住时，先把挡路的课次挪走（再挡再挪）， * 深度上限 5、方案上限 20，与旧系统 SwapProcessor 的上限一致。
   */
  private static final class SwapSearch {
    /** 一条搜索出的方案：执行顺序的课次快照，以及每一步为什么要挪动的说明。 */
    private record Found(List<LessonSlot> chain, List<String> notes) {}

    /** 挡住落位的课次与原因码。 */
    private record Blocker(LessonSlot slot, String code) {}

    private static final java.time.format.DateTimeFormatter CLOCK =
        java.time.format.DateTimeFormatter.ofPattern("HH:mm");

    private final List<LessonSlot> base;
    private final List<int[]> spaces;
    private final LocalDate start;
    private final LocalDate end;
    private final LocalDate today;
    private final Set<LocalDate> closures;
    private final int gap;
    private final Set<UUID> movable;
    private final java.util.function.Function<UUID, SchedulingConstraints.Context> checksForClass;
    private final long deadline;
    private final List<Found> found = new ArrayList<>();
    private final Set<String> signatures = new HashSet<>();

    SwapSearch(
        List<LessonSlot> base,
        List<int[]> spaces,
        LocalDate start,
        LocalDate end,
        LocalDate today,
        Set<LocalDate> closures,
        int gap,
        Set<UUID> movable,
        java.util.function.Function<UUID, SchedulingConstraints.Context> checksForClass,
        long deadline) {
      this.base = base;
      this.spaces = spaces;
      this.start = start;
      this.end = end;
      this.today = today;
      this.closures = closures;
      this.gap = gap;
      this.movable = movable;
      this.checksForClass = checksForClass;
      this.deadline = deadline;
    }

    List<Found> run(LessonSlot root) {
      var visited = new HashSet<UUID>();
      visited.add(root.lessonId());
      collect(root, 1, base, visited, List.of(), List.of());
      found.sort(
          (left, right) -> {
            var a = left.chain();
            var b = right.chain();
            int bySteps = Integer.compare(a.size(), b.size());
            if (bySteps != 0) return bySteps;
            int byStart = firstDate(a).compareTo(firstDate(b));
            if (byStart != 0) return byStart;
            return Integer.compare(spanDays(a), spanDays(b));
          });
      return found;
    }

    private void collect(
        LessonSlot lesson,
        int depth,
        List<LessonSlot> state,
        Set<UUID> visited,
        List<LessonSlot> parents,
        List<String> notes) {
      requireTime();
      for (var placed : targets(lesson)) {
        requireTime();
        if (found.size() >= 200) return;
        if (placed.date().equals(lesson.date()) && placed.start().equals(lesson.start())) continue;
        var blockers = blockers(placed, state);
        var chain = new ArrayList<>(parents);
        chain.addFirst(placed);
        if (blockers.isEmpty()) {
          // 仅返回含源课次的完整方案，执行时先移动挡住目标的课次。
          emit(chain, notes);
          continue;
        }
        if (depth >= 5 || blockers.size() != 1) continue;
        var blocker = blockers.getFirst();
        var id = blocker.slot().lessonId();
        if (!movable.contains(id) || !visited.add(id)) continue;
        // 每条分支单独预占父步骤的新位置，不能把互斥的候选方案叠加到同一张课表。
        var next = new ArrayList<>(state);
        next.removeIf(item -> item.lessonId().equals(lesson.lessonId()));
        next.add(placed);
        var reasons = new ArrayList<>(notes);
        reasons.add(
            "第"
                + depth
                + "步："
                + placed.className()
                + " "
                + placed.date()
                + " "
                + placed.start().format(CLOCK)
                + " 与 "
                + blocker.slot().className()
                + " "
                + blocker.slot().start().format(CLOCK)
                + " 冲突（"
                + slotConflictLabel(blocker.code())
                + "）");
        collect(blocker.slot(), depth + 1, next, visited, chain, reasons);
        visited.remove(id);
      }
    }

    private void emit(List<LessonSlot> chain, List<String> notes) {
      var signature =
          chain.stream()
              .map(item -> item.lessonId() + "@" + item.date() + "T" + item.start())
              .sorted()
              .reduce("", (left, right) -> left + "|" + right);
      if (!signatures.add(signature)) return;
      found.add(new Found(List.copyOf(chain), List.copyOf(notes)));
    }

    private static LocalDate firstDate(List<LessonSlot> chain) {
      var first = chain.get(0).date();
      for (var item : chain) if (item.date().isBefore(first)) first = item.date();
      return first;
    }

    private static int spanDays(List<LessonSlot> chain) {
      var first = firstDate(chain);
      var last = first;
      for (var item : chain) if (item.date().isAfter(last)) last = item.date();
      return (int) java.time.temporal.ChronoUnit.DAYS.between(first, last);
    }

    private List<LocalDate> dates() {
      var out = new ArrayList<LocalDate>();
      for (var date = start; !date.isAfter(end); date = date.plusDays(1)) out.add(date);
      return out;
    }

    private List<LessonSlot> targets(LessonSlot lesson) {
      var out = new ArrayList<LessonSlot>();
      var duration = java.time.Duration.between(lesson.start(), lesson.end()).toMinutes();
      var period = checksForClass.apply(lesson.classId()).period();
      for (var date : dates()) {
        if (date.isBefore(today) || closures.contains(date) || !period.contains(date)) continue;
        for (var space : spaces) {
          if (space[1] - space[0] < duration) continue;
          var begin = LocalTime.of(space[0] / 60, space[0] % 60);
          var finish = begin.plusMinutes(duration);
          out.add(
              new LessonSlot(
                  lesson.lessonId(),
                  lesson.classId(),
                  lesson.className(),
                  lesson.teacherId(),
                  lesson.roomId(),
                  date,
                  begin,
                  finish,
                  lesson.campusId()));
        }
      }
      return out;
    }

    /** 目标落位被谁挡住：同班、同教师、同教室或学员/通勤硬冲突，附带原因码。 */
    private List<Blocker> blockers(LessonSlot placed, List<LessonSlot> state) {
      var out = new LinkedHashMap<UUID, Blocker>();
      var checks = checksForClass.apply(placed.classId());
      for (var other : state) {
        requireTime();
        if (other.lessonId().equals(placed.lessonId())) continue;
        if (!other.date().equals(placed.date())) continue;
        boolean hitsClass =
            other.classId().equals(placed.classId())
                && overlaps(other.start(), other.end(), placed.start(), placed.end(), 0);
        boolean hitsTeacher =
            placed.teacherId() != null
                && placed.teacherId().equals(other.teacherId())
                && overlaps(other.start(), other.end(), placed.start(), placed.end(), gap);
        boolean hitsRoom =
            placed.roomId() != null
                && placed.roomId().equals(other.roomId())
                && overlaps(other.start(), other.end(), placed.start(), placed.end(), 0);
        var peer =
            new SchedulingConstraints.Peer(
                other.lessonId(),
                other.classId(),
                other.className(),
                other.campusId(),
                other.date(),
                other.start(),
                other.end(),
                other.teacherId());
        var issue = checks.compare(peer, placed.start(), placed.end(), placed.teacherId());
        String code = null;
        if (hitsClass) code = "CLASS_OCCUPIED";
        else if (hitsTeacher) code = "TEACHER_CLASH";
        else if (hitsRoom) code = "ROOM_CLASH";
        else if (issue != null && !issue.warning()) code = issue.code();
        if (code != null) out.putIfAbsent(other.lessonId(), new Blocker(other, code));
      }
      return new ArrayList<>(out.values());
    }

    private void requireTime() {
      if (Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0)
        throw new TeachingConflict("SWAP_SEARCH_TIMEOUT");
    }

    private static boolean overlaps(
        LocalTime otherStart,
        LocalTime otherEnd,
        LocalTime begin,
        LocalTime ifEnd,
        int gapMinutes) {
      var paddedStart = begin.minusMinutes(gapMinutes);
      var paddedEnd = ifEnd.plusMinutes(gapMinutes);
      return otherStart.isBefore(paddedEnd) && otherEnd.isAfter(paddedStart);
    }
  }

  @Override
  public List<UUID> executeSwapScheme(UUID lessonId, ExecuteSwapScheme command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (lessonId == null
          || command == null
          || command.requestId() == null
          || command.moves() == null
          || command.moves().isEmpty()
          || command.moves().size() > 5)
        throw new IllegalArgumentException("需要源头课次、步骤（1–5 步）和请求身份");
      var reason = command.reason() == null ? "" : command.reason().strip();
      if (reason.isEmpty() || reason.length() > 200)
        throw new IllegalArgumentException("调课原因必填且不能超过 200 字");
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      if (!lessonId.equals(command.moves().getLast().lessonId())
          || command.moves().stream().map(SwapSchemePlan.Move::lessonId).distinct().count()
              != command.moves().size()) throw new TeachingConflict("SWAP_SCHEME_INVALID");
      var digestBuilder = new StringBuilder("SWAP-SCHEME");
      for (var move : command.moves()) {
        digestBuilder
            .append('|')
            .append(move.lessonId())
            .append('@')
            .append(move.newLessonDate())
            .append('T')
            .append(move.newStartsAt())
            .append('/')
            .append(move.newEndsAt())
            .append('/')
            .append(move.lessonDate())
            .append('/')
            .append(move.startsAt())
            .append('/')
            .append(move.endsAt());
      }
      var digest = fingerprint(digestBuilder.toString(), reason);
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var previous =
                sql.fetchOne(
                    "select lesson_id,fingerprint from teaching.lesson_reschedule_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!lessonId.equals(previous.get("lesson_id", UUID.class))
                  || !digest.equals(previous.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return command.moves().stream().map(SwapSchemePlan.Move::lessonId).toList();
            }
            var moved = new ArrayList<UUID>();
            UUID schoolId = null;
            for (var move : command.moves()) {
              var row = requireLessonForUpdate(move.lessonId());
              var moveClassId = row.get("class_id", UUID.class);
              var moveSchoolId = classSchool(moveClassId);
              if (!moveSchoolId.equals(schoolId) && schoolId != null)
                throw new TeachingConflict("SWAP_CLASS_MISMATCH");
              schoolId = moveSchoolId;
              if (!verified.schools().contains(schoolId))
                throw new AccessDeniedException("无该学校的教务维护权限");
              if (!schools.require(schoolId).active())
                throw new AccessDeniedException("学校已停用，不能调课");
              requireScheduleUnlocked(row.get("class_id", UUID.class));
              if (!"PUBLISHED".equals(row.get("status", String.class)))
                throw new TeachingConflict("LESSON_NOT_RESCHEDULABLE");
              if (row.get("attendance_count", Integer.class) != 0
                  || sql.fetchExists(
                      sql.selectOne()
                          .from("teaching.consumption")
                          .where("lesson_id=?", move.lessonId())))
                throw new TeachingConflict("LESSON_HAS_BUSINESS_FACTS");
              var date = businessDate(move.newLessonDate(), "目标日期");
              var startsAt = time(move.newStartsAt(), "目标开始时间");
              var endsAt = time(move.newEndsAt(), "目标结束时间");
              var oldStart = row.get("starts_at", LocalTime.class);
              var oldEnd = row.get("ends_at", LocalTime.class);
              if (!row.get("lesson_date", LocalDate.class).toString().equals(move.lessonDate())
                  || !oldStart.equals(time(move.startsAt(), "原开始时间"))
                  || !oldEnd.equals(time(move.endsAt(), "原结束时间")))
                throw new TeachingConflict("VERSION_CONFLICT");
              if (!java.time.Duration.between(oldStart, oldEnd)
                  .equals(java.time.Duration.between(startsAt, endsAt)))
                throw new TeachingConflict("SWAP_SCHEME_INVALID");
              int updated =
                  sql.execute(
                      "update teaching.lesson set lesson_date=?,starts_at=?,ends_at=?,version=version+1"
                          + " where id=? and version=? and status='PUBLISHED'",
                      date,
                      startsAt,
                      endsAt,
                      move.lessonId(),
                      row.get("version", Long.class));
              if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
              sql.execute(
                  "insert into teaching.lesson_reschedule(id,tenant_id,lesson_id,actor_id,request_id,"
                      + "old_lesson_date,old_starts_at,old_ends_at,new_lesson_date,new_starts_at,new_ends_at,reason)"
                      + " values (?,?,?,?,?,?,?,?,?,?,?,?)",
                  UUID.randomUUID(),
                  actor.tenantId(),
                  move.lessonId(),
                  actor.accountId(),
                  command.requestId(),
                  row.get("lesson_date", LocalDate.class),
                  row.get("starts_at", LocalTime.class),
                  row.get("ends_at", LocalTime.class),
                  date,
                  startsAt,
                  endsAt,
                  reason);
              audit(verified, "LESSON_RESCHEDULED", move.lessonId(), schoolId, "swap-scheme");
              moved.add(move.lessonId());
            }
            for (var move : command.moves()) {
              var row = requireLessonForUpdate(move.lessonId());
              var slot =
                  ensureLessonSlotAvailable(
                      row,
                      schoolId,
                      row.get("lesson_date", LocalDate.class),
                      row.get("starts_at", LocalTime.class),
                      row.get("ends_at", LocalTime.class));
              applyClashFlags(move.lessonId(), slot);
            }
            sql.execute(
                "insert into teaching.lesson_reschedule_request(tenant_id,actor_id,request_id,lesson_id,fingerprint)"
                    + " values (?,?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                command.requestId(),
                lessonId,
                digest);
            audit(verified, "SWAP_SCHEME_EXECUTED", lessonId, schoolId, "steps=" + moved.size());
            notices.sendToSchoolStaff(
                verified,
                schoolId,
                "SWAP_SCHEME_EXECUTED",
                "链式调课完成",
                "链式调课共 " + moved.size() + " 步，课次时间已重排",
                lessonId,
                command.requestId().toString());
            return moved;
          });
    }
  }

  private Map<LocalDate, List<LocalTime[]>> busyByDate(String sqlText, Object... args) {
    var out = new HashMap<LocalDate, List<LocalTime[]>>();
    for (var row : sql.fetch(sqlText, args)) {
      out.computeIfAbsent(row.get("lesson_date", LocalDate.class), k -> new ArrayList<>())
          .add(
              new LocalTime[] {
                row.get("starts_at", LocalTime.class), row.get("ends_at", LocalTime.class)
              });
    }
    return out;
  }

  private static boolean overlaps(
      List<LocalTime[]> busy, LocalTime begin, LocalTime end, int gapMinutes) {
    if (busy == null) return false;
    var paddedStart = begin.minusMinutes(gapMinutes);
    var paddedEnd = end.plusMinutes(gapMinutes);
    for (var slot : busy) {
      if (slot[0].isBefore(paddedEnd) && slot[1].isAfter(paddedStart)) return true;
    }
    return false;
  }

  @Override
  public LessonView swapLessons(UUID id, SwapLessons command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null
          || command == null
          || command.requestId() == null
          || command.otherLessonId() == null
          || command.expectedVersion() == null
          || command.expectedOtherVersion() == null
          || id.equals(command.otherLessonId()))
        throw new IllegalArgumentException("需要两个不同课次、版本和请求身份");
      var reason = command.reason() == null ? "" : command.reason().strip();
      if (reason.isEmpty() || reason.length() > 200)
        throw new IllegalArgumentException("换课原因必填且不能超过 200 字");
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      var digest =
          fingerprint(
              "SWAP",
              id.toString(),
              command.otherLessonId().toString(),
              command.expectedVersion().toString(),
              command.expectedOtherVersion().toString(),
              reason);
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var previous =
                sql.fetchOne(
                    "select lesson_id,fingerprint from teaching.lesson_reschedule_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!id.equals(previous.get("lesson_id", UUID.class))
                  || !digest.equals(previous.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return lessonView(requireLessonForUpdate(id));
            }
            var first = requireLessonForUpdate(id);
            var second = requireLessonForUpdate(command.otherLessonId());
            var classId = first.get("class_id", UUID.class);
            var schoolId = classSchool(classId);
            if (!classId.equals(second.get("class_id", UUID.class)))
              throw new TeachingConflict("SWAP_CLASS_MISMATCH");
            requireScheduleUnlocked(classId);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的教务维护权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能换课");
            if (!"PUBLISHED".equals(first.get("status", String.class))
                || !"PUBLISHED".equals(second.get("status", String.class)))
              throw new TeachingConflict("LESSON_NOT_RESCHEDULABLE");
            if (!command.expectedVersion().equals(first.get("version", Long.class))
                || !command.expectedOtherVersion().equals(second.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            for (var row : List.of(first, second)) {
              if (row.get("attendance_count", Integer.class) != 0
                  || sql.fetchExists(
                      sql.selectOne()
                          .from("teaching.consumption")
                          .where("lesson_id=?", row.get("id", UUID.class))))
                throw new TeachingConflict("LESSON_HAS_BUSINESS_FACTS");
            }
            var firstDate = first.get("lesson_date", LocalDate.class);
            var firstStarts = first.get("starts_at", LocalTime.class);
            var firstEnds = first.get("ends_at", LocalTime.class);
            var secondDate = second.get("lesson_date", LocalDate.class);
            var secondStarts = second.get("starts_at", LocalTime.class);
            var secondEnds = second.get("ends_at", LocalTime.class);
            sql.execute(
                "update teaching.lesson set lesson_date=case id when cast(? as uuid) then cast(? as date)"
                    + " when cast(? as uuid) then cast(? as date) end,"
                    + "starts_at=case id when cast(? as uuid) then cast(? as time)"
                    + " when cast(? as uuid) then cast(? as time) end,"
                    + "ends_at=case id when cast(? as uuid) then cast(? as time)"
                    + " when cast(? as uuid) then cast(? as time) end,version=version+1"
                    + " where id in (?,?)",
                id,
                secondDate,
                command.otherLessonId(),
                firstDate,
                id,
                secondStarts,
                command.otherLessonId(),
                firstStarts,
                id,
                secondEnds,
                command.otherLessonId(),
                firstEnds,
                id,
                command.otherLessonId());
            var firstSlot =
                ensureLessonSlotAvailable(
                    requireLessonForUpdate(id), schoolId, secondDate, secondStarts, secondEnds);
            var secondSlot =
                ensureLessonSlotAvailable(
                    requireLessonForUpdate(command.otherLessonId()),
                    schoolId,
                    firstDate,
                    firstStarts,
                    firstEnds);
            applySlotPlan(id, firstSlot);
            applySlotPlan(command.otherLessonId(), secondSlot);
            var requestRow = UUID.randomUUID();
            sql.execute(
                "insert into teaching.lesson_reschedule(id,tenant_id,lesson_id,actor_id,request_id,"
                    + "old_lesson_date,old_starts_at,old_ends_at,new_lesson_date,new_starts_at,new_ends_at,reason)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?)",
                requestRow,
                actor.tenantId(),
                id,
                actor.accountId(),
                command.requestId(),
                firstDate,
                firstStarts,
                firstEnds,
                secondDate,
                secondStarts,
                secondEnds,
                reason);
            sql.execute(
                "insert into teaching.lesson_reschedule(id,tenant_id,lesson_id,actor_id,request_id,"
                    + "old_lesson_date,old_starts_at,old_ends_at,new_lesson_date,new_starts_at,new_ends_at,reason)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID(),
                actor.tenantId(),
                command.otherLessonId(),
                actor.accountId(),
                command.requestId(),
                secondDate,
                secondStarts,
                secondEnds,
                firstDate,
                firstStarts,
                firstEnds,
                reason);
            sql.execute(
                "insert into teaching.lesson_reschedule_request(tenant_id,actor_id,request_id,lesson_id,fingerprint)"
                    + " values (?,?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                command.requestId(),
                id,
                digest);
            audit(verified, "LESSON_SWAPPED", id, schoolId, "schedule");
            audit(verified, "LESSON_SWAPPED", command.otherLessonId(), schoolId, "schedule");
            notices.sendToSchoolStaff(
                verified,
                schoolId,
                "LESSON_SWAPPED",
                "课次互换",
                "课次 "
                    + firstDate
                    + " "
                    + firstStarts
                    + " 与 "
                    + secondDate
                    + " "
                    + secondStarts
                    + " 已互换上课时间",
                id,
                command.requestId().toString());
            return lessonView(requireLessonForUpdate(id));
          });
    }
  }

  @Override
  public LessonView createMakeupLesson(UUID sourceLessonId, CreateMakeupLesson command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (sourceLessonId == null || command == null || command.requestId() == null)
        throw new IllegalArgumentException("需要原课次和请求身份");
      var date = businessDate(command.lessonDate(), "补课日期");
      var startsAt = time(command.startsAt(), "补课开始时间");
      var endsAt = time(command.endsAt(), "补课结束时间");
      if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
      var reason = command.reason() == null ? "" : command.reason().strip();
      if (reason.isEmpty() || reason.length() > 200)
        throw new IllegalArgumentException("补课原因必填且不能超过 200 字");
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      var digest =
          fingerprint(
              sourceLessonId.toString(),
              date.toString(),
              startsAt.toString(),
              endsAt.toString(),
              reason);
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var previous =
                sql.fetchOne(
                    "select source_lesson_id,makeup_lesson_id,fingerprint from teaching.lesson_makeup"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!sourceLessonId.equals(previous.get("source_lesson_id", UUID.class))
                  || !digest.equals(previous.get("fingerprint", String.class))) {
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              }
              return lessonView(
                  requireLessonForUpdate(previous.get("makeup_lesson_id", UUID.class)));
            }
            var source = requireLessonForUpdate(sourceLessonId);
            var classId = source.get("class_id", UUID.class);
            var schoolId = classSchool(classId);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的教务维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能安排补课");
            if (!"CLOSED".equals(source.get("status", String.class))
                && !("CANCELLED".equals(source.get("status", String.class))
                    && source.get("closed_at") != null))
              throw new TeachingConflict("MAKEUP_SOURCE_NOT_CLOSED");
            if (!date.isAfter(source.get("lesson_date", LocalDate.class)))
              throw new TeachingConflict("MAKEUP_DATE_MUST_FOLLOW_SOURCE");
            if (sql.fetchOne(
                    "select 1 from teaching.lesson_makeup where makeup_lesson_id=?", sourceLessonId)
                != null) throw new TeachingConflict("MAKEUP_USE_ORIGINAL_LESSON");
            if (lookups.makeupEligible(sourceLessonId, null).isEmpty())
              throw new TeachingConflict("MAKEUP_REQUIRES_ABSENCE");
            var classRow =
                sql.fetchOne(
                    "select status,schedule_locked from teaching.class where id=?", classId);
            if (classRow == null
                || !Set.of("ACTIVE", "STARTED").contains(classRow.get("status", String.class)))
              throw new TeachingConflict("CLASS_NOT_ACTIVE");
            requireScheduleUnlocked(classRow);
            admission.requireAppointment(classId, Checkpoint.HOLD, date);
            eligibility.require(
                schoolId,
                source.get("curriculum_id", UUID.class),
                source.get("teacher_id", UUID.class),
                source.get("teacher_id", UUID.class) != null
                    || source.get("teacher_name", String.class) != null);
            var slot = ensureLessonSlotAvailable(source, schoolId, date, startsAt, endsAt);
            var makeupId = UUID.randomUUID();
            var sourceTopic = source.get("topic", String.class);
            var topic = sourceTopic == null || sourceTopic.isBlank() ? "补课" : sourceTopic + "（补课）";
            if (topic.length() > 100) topic = topic.substring(0, 100);
            sql.execute(
                "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,"
                    + "teacher_name,room_name,topic,hours,teacher_id,room_id,curriculum_id,clash_flags)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                makeupId,
                actor.tenantId(),
                classId,
                date,
                startsAt,
                endsAt,
                slot.teacherName(),
                source.get("room_name", String.class),
                topic,
                source.get("hours", BigDecimal.class),
                slot.teacherId(),
                source.get("room_id", UUID.class),
                source.get("curriculum_id", UUID.class),
                slot.clashFlags());
            sql.execute(
                "insert into teaching.lesson_makeup(tenant_id,source_lesson_id,makeup_lesson_id,actor_id,request_id,fingerprint,reason)"
                    + " values (?,?,?,?,?,?,?)",
                actor.tenantId(),
                sourceLessonId,
                makeupId,
                actor.accountId(),
                command.requestId(),
                digest,
                reason);
            audit(verified, "LESSON_MAKEUP_CREATED", makeupId, schoolId, sourceLessonId.toString());
            return lessonView(requireLessonForUpdate(makeupId));
          });
    }
  }

  /**
   * 发布闸门：学校打开 require_campus_distance 时，跨校区通勤不足不允许发布（DEC-030）。
   *
   * <p>按当下数据重算而不看留痕列——通勤时间可能在保存后才维护，留痕只用于标红追溯。
   */
  private String distanceClashBlock(Record lesson) {
    var schoolId = classSchool(lesson.get("class_id", UUID.class));
    var policy =
        sql.fetchOne(
            "select require_campus_distance from teaching.schedule_policy where school_id=?",
            schoolId);
    if (policy == null
        || !Boolean.TRUE.equals(policy.get("require_campus_distance", Boolean.class))) return null;
    var date = lesson.get("lesson_date", LocalDate.class);
    var clashes =
        schedulingConstraints
            .load(lesson.get("class_id", UUID.class), date, date)
            .distanceClashes(
                date,
                lesson.get("starts_at", LocalTime.class),
                lesson.get("ends_at", LocalTime.class),
                lesson.get("teacher_id", UUID.class),
                lesson.get("id", UUID.class));
    String studentClash = null;
    for (var issue : clashes) {
      if ("TEACHER_DISTANCE_CLASH".equals(issue.code())) return issue.code();
      studentClash = issue.code();
    }
    return studentClash;
  }

  /** 把时段校验的剥离结果与冲突留痕落到课次上（DEC-030）。 */
  private void applySlotPlan(UUID lessonId, SlotPlan slot) {
    sql.execute(
        "update teaching.lesson set teacher_id=?,teacher_name=?,clash_flags=? where id=?",
        slot.teacherId(),
        slot.teacherName(),
        slot.clashFlags(),
        lessonId);
  }

  /** 发布/链式调课只更新冲突留痕，不改写既有教师、教室和时间。 */
  private void applyClashFlags(UUID lessonId, SlotPlan slot) {
    sql.execute("update teaching.lesson set clash_flags=? where id=?", slot.clashFlags(), lessonId);
  }

  private SlotPlan ensureLessonSlotAvailable(
      Record lesson, UUID schoolId, LocalDate date, LocalTime startsAt, LocalTime endsAt) {
    return assertSlotFree(
        lesson.get("class_id", UUID.class),
        schoolId,
        date,
        startsAt,
        endsAt,
        lesson.get("teacher_id", UUID.class),
        lesson.get("teacher_name", String.class),
        lesson.get("room_id", UUID.class),
        lesson.get("room_name", String.class),
        lesson.get("id", UUID.class));
  }

  /**
   * * 班课程计划课时上限：class_curriculum.hours 为 0 表示不限制。 * *
   *
   * <p>建课次时校验，避免把超额课时留到关课才失败。已排课时按班+课程汇总（含草稿与已确认）。
   */
  private void assertCurriculumHoursAvailable(UUID classId, UUID curriculumId, BigDecimal adding) {
    if (curriculumId == null) return;
    var plan =
        sql.fetchOne(
            "select hours from teaching.class_curriculum where class_id=? and curriculum_id=?",
            classId,
            curriculumId);
    if (plan == null) return;
    var planned = plan.get("hours", BigDecimal.class);
    if (planned == null || planned.signum() <= 0) return;
    var used =
        sql.fetchOne(
                "select coalesce(sum(hours),0) as total from teaching.occupied_lesson"
                    + " where class_id=? and curriculum_id=?",
                classId,
                curriculumId)
            .get("total", BigDecimal.class);
    if (used.add(adding).compareTo(planned) > 0)
      throw new TeachingConflict("CURRICULUM_HOURS_EXCEEDED");
  }

  /**
   * 时段校验结果。
   *
   * <p>DEC-030：跨校区通勤冲突不阻断保存，按旧系统客户端口径剥离冲突的教师，并把冲突码留给课次留痕。
   *
   * @param teacherId 最终落库的教师，冲突时为 null（已剥离）
   * @param clashFlags 分号分隔的冲突码，null 表示无冲突
   */
  private record SlotPlan(UUID teacherId, String teacherName, String clashFlags) {}

  /** 学校上课时段模板非空时校验课次被单段模板完整包含；模板为空直接放行。 */
  private void requireInsideMinuteSpace(UUID schoolId, LocalTime startsAt, LocalTime endsAt) {
    var spaces =
        sql.fetch(
            "select begin_minute,end_minute from teaching.school_minute_space where school_id=?",
            schoolId);
    if (spaces.isEmpty()) return;
    var start = startsAt.toSecondOfDay();
    var end = endsAt.toSecondOfDay();
    for (var row : spaces) {
      var begin = row.get("begin_minute", Short.class).intValue() * 60;
      var finish = row.get("end_minute", Short.class).intValue() * 60;
      if (start >= begin && end <= finish) return;
    }
    throw new TeachingConflict("LESSON_OUTSIDE_MINUTE_SPACE");
  }

  /** 同一套时段校验供"改时间"和"批量建课次"共用；excludeLessonId 为空表示新建。 */
  private SlotPlan assertSlotFree(
      UUID classId,
      UUID schoolId,
      LocalDate date,
      LocalTime startsAt,
      LocalTime endsAt,
      UUID teacherId,
      String teacherName,
      UUID roomId,
      String roomName,
      UUID excludeLessonId) {
    requireRoomReference(schoolId, roomId, roomName);
    // 所有手工建课、批量建课、调课、换教室和发布都经过这里；校区停用后不能再用旧校区排新课。
    var campus = sql.fetchOne("select campus_id from teaching.class where id=?", classId);
    if (campus != null && campus.get("campus_id", UUID.class) != null)
      schools.requireCampus(schoolId, campus.get("campus_id", UUID.class));
    if (lookups.schoolClosed(schoolId, date)) throw new TeachingConflict("SCHOOL_CLOSED");
    // 班级休息日与学校停课叠加：单班休息日同样拒绝新增、调课、换资源和补课写入。
    if (lookups.classRestDay(classId, date)) throw new TeachingConflict("CLASS_REST_DAY_CONFLICT");
    // 学校维护了上课时段模板后，课次必须整段落在某一段模板内；模板为空表示不限制，行为保持不变。
    requireInsideMinuteSpace(schoolId, startsAt, endsAt);
    var self =
        excludeLessonId == null
            ? UUID.fromString("00000000-0000-0000-0000-000000000000")
            : excludeLessonId;
    if (roomId != null) {
      // 实体教室的启停与有效期是当前事实，晚于草稿保存也必须在这类写入/发布入口重新阻断；
      // 只有教室名称的存量文本课次没有实体可核，继续沿用原来的名称口径。
      var availability = roomAvailabilityIssue(roomId, schoolId, date);
      if (availability != null) throw new TeachingConflict(availability);
    }
    if (roomId != null
        && "ROOM_SEAT_NOT_ENOUGH".equals(roomCapacityIssue(classId, schoolId, roomId)))
      throw new TeachingConflict("ROOM_SEAT_NOT_ENOUGH");
    if (sql.fetchExists(
        sql.selectOne()
            .from("teaching.occupied_lesson")
            .where(
                "class_id=? and id<>? and lesson_date=? and starts_at<? and ends_at>?",
                classId,
                self,
                date,
                endsAt,
                startsAt))) throw new TeachingConflict("LESSON_OVERLAP");
    var policy =
        sql.fetchOne(
            "select block_teacher_unavailable,block_room_unavailable,min_gap_minutes"
                + " from teaching.schedule_policy where school_id=?",
            schoolId);
    boolean blockTeacher = policy == null || policy.get("block_teacher_unavailable", Boolean.class);
    boolean blockRoom = policy == null || policy.get("block_room_unavailable", Boolean.class);
    int minGap = policy == null ? 0 : policy.get("min_gap_minutes", Integer.class);
    var codes = new java.util.LinkedHashSet<String>();
    if (teacherId != null || teacherName != null) {
      var clash =
          sql.fetchExists(
              sql.selectOne()
                  .from("teaching.occupied_lesson")
                  .where(
                      "id<>? and lesson_date=? and starts_at<? and ends_at>? and (teacher_id=? or teacher_name=?)",
                      self,
                      date,
                      endsAt,
                      startsAt,
                      teacherId,
                      teacherName));
      if (clash) throw new TeachingConflict("TEACHER_CLASH");
      if (minGap > 0) {
        var gapClash =
            sql.fetchExists(
                sql.selectOne()
                    .from("teaching.occupied_lesson")
                    .where(
                        "id<>? and lesson_date=? and (teacher_id=? or teacher_name=?) and ends_at>? and starts_at<?",
                        self,
                        date,
                        teacherId,
                        teacherName,
                        startsAt.minusMinutes(minGap),
                        endsAt.plusMinutes(minGap)));
        if (gapClash) throw new TeachingConflict("TEACHER_MIN_GAP");
      }
      boolean teacherUnavailable =
          sql.fetchExists(
              sql.selectOne()
                  .from("teaching.resource_block")
                  .where(
                      "teacher_id=? and block_date=? and starts_at<? and ends_at>? and revoked_at is null",
                      teacherId,
                      date,
                      endsAt,
                      startsAt));
      if (blockTeacher && teacherUnavailable) throw new TeachingConflict("TEACHER_UNAVAILABLE");
      if (!blockTeacher && teacherUnavailable) codes.add("TEACHER_UNAVAILABLE");
    }
    if (roomId != null || roomName != null) {
      // 教室身份与自动排课共用 RoomIdentity：实体 ID 优先，存量文本课次才按名称比较。
      var roomClash =
          sql.fetchExists(
              sql.selectOne()
                  .from("teaching.occupied_lesson")
                  .where(
                      "id<>? and lesson_date=? and starts_at<? and ends_at>?",
                      self,
                      date,
                      endsAt,
                      startsAt)
                  .and(RoomIdentity.matches(roomId, roomName)));
      if (roomClash) throw new TeachingConflict("ROOM_CLASH");
      boolean roomUnavailable =
          sql.fetchExists(
              sql.selectOne()
                  .from("teaching.resource_block")
                  .where(
                      "room_id=? and block_date=? and starts_at<? and ends_at>? and revoked_at is null",
                      roomId,
                      date,
                      endsAt,
                      startsAt));
      if (blockRoom && roomUnavailable) throw new TeachingConflict("ROOM_UNAVAILABLE");
      if (!blockRoom && roomUnavailable) codes.add("ROOM_UNAVAILABLE");
      boolean roomBooked =
          sql.fetchExists(
              sql.selectOne()
                  .from("teaching.room_booking")
                  .where(
                      "room_id=? and book_date=? and starts_at<? and ends_at>? and status='ACTIVE'",
                      roomId,
                      date,
                      endsAt,
                      startsAt));
      // 行政预订是硬占用：要排课得先撤销预订，不能靠提示放过。
      if (roomBooked) throw new TeachingConflict("ROOM_BOOKED");
    }
    var constraints = schedulingConstraints.load(classId, date, date);
    // 硬冲突（超计划日期、学员撞课等）照旧阻断；只有通勤类降级为提示 + 留痕（DEC-030）。
    var hard = constraints.issue(date, startsAt, endsAt, teacherId, self, java.util.List.of());
    if (hard != null && !hard.warning()) throw new TeachingConflict(hard.code());
    var plannedTeacherId = teacherId;
    var plannedTeacherName = teacherName;
    for (var clash : constraints.distanceClashes(date, startsAt, endsAt, teacherId, self)) {
      codes.add(clash.code());
      if ("TEACHER_DISTANCE_CLASH".equals(clash.code())) {
        // 与旧系统一致：冲突的教师不绑定，课次照常保存；名称一并清空，避免课时归属到未授课的教师。
        plannedTeacherId = null;
        plannedTeacherName = null;
      }
    }
    return new SlotPlan(
        plannedTeacherId, plannedTeacherName, codes.isEmpty() ? null : String.join(";", codes));
  }

  /** 读取实体教室并交给共用日期规则判断；没有实体（旧文本教室）或不属于本校时返回 null，保持原口径。 */
  private String roomAvailabilityIssue(UUID roomId, UUID schoolId, LocalDate date) {
    var row =
        sql.fetchOne(
            "select active,effective_from,effective_to from organization.room"
                + " where id=? and school_id=?",
            roomId,
            schoolId);
    if (row == null) return null;
    return RoomAvailability.issue(
        date,
        Boolean.TRUE.equals(row.get("active", Boolean.class)),
        row.get("effective_from", LocalDate.class),
        row.get("effective_to", LocalDate.class));
  }

  private String roomCapacityIssue(UUID classId, UUID schoolId, UUID roomId) {
    var row =
        sql.fetchOne(
            "select r.capacity,(select count(*) from teaching.enrollment_class where class_id=? and active) as members"
                + " from organization.room r where r.id=? and r.school_id=?",
            classId,
            roomId,
            schoolId);
    if (row == null) return null;
    var capacity = row.get("capacity", Integer.class);
    if (capacity == null) return "ROOM_CAPACITY_UNSET";
    return capacity < row.get("members", Long.class) ? "ROOM_SEAT_NOT_ENOUGH" : null;
  }

  private Map<String, String> activeAttendanceReasonLabels(
      UUID schoolId, Collection<AttendanceInput> inputs) {
    var requested = new TreeSet<String>();
    if (inputs != null) {
      for (var input : inputs) {
        if (input == null) continue;
        var code = input.reasonCode();
        if (code == null) continue;
        if (code.isBlank()) throw new IllegalArgumentException("考勤原因代码不能为空");
        if (!code.matches("[A-Z][A-Z0-9_]{0,63}")) throw new IllegalArgumentException("考勤原因代码无效");
        if (!"ABSENT".equals(input.status()) && !"LEAVE".equals(input.status()))
          throw new IllegalArgumentException("仅缺勤或请假可以选择原因");
        requested.add(code);
      }
    }
    if (requested.isEmpty()) return Map.of();

    var labels = new HashMap<String, String>();
    for (var item : dictionaries.list(schoolId, "ATTENDANCE_REASON", false))
      if (item.active() && requested.contains(item.itemCode()))
        labels.put(item.itemCode(), item.label());
    if (!labels.keySet().containsAll(requested))
      throw new IllegalArgumentException("考勤原因已停用或不存在，请重新选择");
    return Map.copyOf(labels);
  }

  private String enrollmentWithdrawalReason(UUID schoolId, String reasonCode, String reasonText) {
    var configured = dictionaries.list(schoolId, "ENROLLMENT_REASON", true);
    if (reasonCode != null) {
      return configured.stream()
          .filter(item -> item.active() && reasonCode.equals(item.itemCode()))
          .map(DataDictionaries.Item::label)
          .findFirst()
          .orElseThrow(() -> new IllegalArgumentException("退班原因已停用或不存在，请重新选择"));
    }
    if (!configured.isEmpty()) throw new IllegalArgumentException("当前已配置退班原因，请从启用项中选择");
    return reasonText;
  }

  @Override
  public LessonView confirmAttendance(UUID id, ConfirmAttendance command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return confirmWithTrace(id, command);
    }
  }

  private LessonView confirmWithTrace(UUID id, ConfirmAttendance command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要课次和版本");
    var record = actors.requireAction("ATTENDANCE_RECORD");
    return tx.execute(
        record.tenantId(),
        () -> {
          schools.lockTenant(record.tenantId());
          var verified = actors.requireActionInTransaction("ATTENDANCE_RECORD");
          var teaching = actors.requireResourceScopeInTransaction("TEACHING");
          var row = requireLessonForUpdate(id, "ATTENDANCE_RECORD");
          var schoolId = classSchool(row.get("class_id", UUID.class));
          if (!verified.schools().contains(schoolId)
              || !teaching.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的授课确认权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能登记考勤");
          if (!"PUBLISHED".equals(row.get("status", String.class)))
            throw new TeachingConflict("LESSON_NOT_PUBLISHED");
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new TeachingConflict("VERSION_CONFLICT");
          var members = lookups.attendanceRoster(id);
          if (members.isEmpty()) throw new TeachingConflict("CLASS_HAS_NO_MEMBER");
          var reasonLabels = activeAttendanceReasonLabels(schoolId, command.records());
          var provided = new HashMap<UUID, AttendanceInput>();
          for (var input : command.records()) {
            if (input == null
                || input.enrollmentId() == null
                || !ATTENDANCE.contains(input.status()))
              throw new IllegalArgumentException("考勤状态无效");
            if ("PARTIAL".equals(input.status())) {
              var duration =
                  java.time.Duration.between(
                          row.get("starts_at", LocalTime.class),
                          row.get("ends_at", LocalTime.class))
                      .toMinutes();
              if (input.attendedMinutes() == null
                  || input.attendedMinutes() <= 0
                  || input.attendedMinutes() >= duration)
                throw new IllegalArgumentException("部分缺勤分钟必须大于 0 且少于课次时长");
              var billableHours =
                  row.get("hours", BigDecimal.class)
                      .multiply(BigDecimal.valueOf(input.attendedMinutes()))
                      .divide(BigDecimal.valueOf(duration), 2, RoundingMode.HALF_UP);
              if (billableHours.signum() <= 0)
                throw new IllegalArgumentException("部分缺勤时间过短，按当前课时精度无法计费");
            } else if (input.attendedMinutes() != null) {
              throw new IllegalArgumentException("仅部分缺勤可以填写实际出勤分钟");
            }
            attendanceSource(input);
            if (provided.put(input.enrollmentId(), input) != null)
              throw new IllegalArgumentException("同一次考勤出现重复报名");
          }
          if (!provided.keySet().equals(new HashSet<>(members)))
            throw new TeachingConflict("ATTENDANCE_MUST_COVER_MEMBERS");
          var actualTeacher =
              command.actualTeacherId() == null
                  ? null
                  : resource(command.actualTeacherId(), "TEACHER", schoolId, null);
          if (actualTeacher != null)
            eligibility.require(
                schoolId, row.get("curriculum_id", UUID.class), actualTeacher.id(), true);
          var actualRoom =
              command.actualRoomId() == null
                  ? null
                  : resource(command.actualRoomId(), "ROOM", schoolId, null);
          var sources = lookups.makeupSources(id);
          for (var entry : provided.entrySet()) {
            requireNotSuspended(entry.getKey(), row.get("lesson_date", LocalDate.class));
            var source = sources.forEnrollment(entry.getKey());
            if (billableAttendance(entry.getValue())) {
              if (source != null
                  && !lookups.makeupEligible(source.id(), id).contains(entry.getKey()))
                throw new TeachingConflict("MAKEUP_ATTENDANCE_NOT_ELIGIBLE");
              admission.requireLessonPayment(
                  source == null ? row.get("class_id", UUID.class) : source.classId(),
                  entry.getKey(),
                  row.get("lesson_date", LocalDate.class),
                  id);
            }
            if (source == null)
              exceptions.recordAbsence(
                  verified.tenantId(),
                  id,
                  row.get("exception_rule_id", UUID.class),
                  row.get("hours", BigDecimal.class),
                  entry.getValue());
            sql.execute(
                "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status,attended_minutes,reason_code,reason_label_snapshot,source,recorded_by)"
                    + " values (?,?,?,?,?,?,?,?,?) on conflict (lesson_id,enrollment_id)"
                    + " do update set status=excluded.status,attended_minutes=excluded.attended_minutes,"
                    + "reason_code=excluded.reason_code,reason_label_snapshot=excluded.reason_label_snapshot,"
                    + "source=excluded.source,recorded_by=excluded.recorded_by,"
                    + " recorded_at=CURRENT_TIMESTAMP",
                record.tenantId(),
                id,
                entry.getKey(),
                entry.getValue().status(),
                entry.getValue().attendedMinutes(),
                entry.getValue().reasonCode(),
                entry.getValue().reasonCode() == null
                    ? null
                    : reasonLabels.get(entry.getValue().reasonCode()),
                attendanceSource(entry.getValue()),
                record.accountId());
          }
          var actualMemo = command.actualMemo() == null ? null : command.actualMemo().strip();
          if (actualMemo != null && actualMemo.length() > 200)
            throw new IllegalArgumentException("实际备注不能超过200字");
          if ("".equals(actualMemo)) actualMemo = null;
          int updated =
              sql.execute(
                  "update teaching.lesson set status='CONFIRMED',confirmed_at=CURRENT_TIMESTAMP,"
                      + "actual_teacher_id=coalesce(cast(? as uuid),teacher_id),"
                      + "actual_teacher_name=coalesce(cast(? as varchar),teacher_name),"
                      + "actual_room_id=coalesce(cast(? as uuid),room_id),"
                      + "actual_room_name=coalesce(cast(? as varchar),room_name),actual_memo=?,"
                      + "version=version+1 where id=? and version=? and status='PUBLISHED'",
                  actualTeacher == null ? null : actualTeacher.id(),
                  actualTeacher == null ? null : actualTeacher.name(),
                  actualRoom == null ? null : actualRoom.id(),
                  actualRoom == null ? null : actualRoom.name(),
                  actualMemo,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
          audit(
              record,
              "ATTENDANCE_CONFIRMED",
              id,
              schoolId,
              "attendance records="
                  + provided.size()
                  + " source="
                  + attendanceSourceSummary(provided.values()));
          writebacks.recordNotConfigured(record.tenantId(), record.accountId(), id, "ATTENDANCE");
          return lessonView(requireLessonForUpdate(id, "ATTENDANCE_RECORD"));
        });
  }

  @Override
  public LessonView saveAttendance(UUID id, SaveAttendance command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return saveAttendanceWithTrace(id, command);
    }
  }

  /** 只落考勤，不确认；批量录考勤用。确认仍走 confirmAttendance。 */
  private LessonView saveAttendanceWithTrace(UUID id, SaveAttendance command) {
    if (id == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要课次和请求号");
    var record = actors.requireAction("ATTENDANCE_RECORD");
    return tx.execute(
        record.tenantId(),
        () -> {
          schools.lockTenant(record.tenantId());
          var verified = actors.requireActionInTransaction("ATTENDANCE_RECORD");
          var row = requireLessonForUpdate(id, "ATTENDANCE_RECORD", false);
          var schoolId = classSchool(row.get("class_id", UUID.class));
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的考勤登记权限");
          if (!hasSchoolTeachingRead(schoolId)) {
            var personal = actors.requireActionInTransaction("TEACHING_SELF_READ");
            if (!personal.schools().contains(schoolId)
                || !isAssignedTeacher(verified.accountId(), schoolId, row))
              throw new AccessDeniedException("只能登记本人任课的考勤");
          }
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能登记考勤");
          if (!"PUBLISHED".equals(row.get("status", String.class)))
            throw new TeachingConflict("LESSON_NOT_PUBLISHED");
          var members = new HashSet<>(lookups.attendanceRoster(id));
          if (members.isEmpty()) throw new TeachingConflict("CLASS_HAS_NO_MEMBER");
          var inputs = command.records() == null ? List.<AttendanceInput>of() : command.records();
          if (inputs.isEmpty()) throw new IllegalArgumentException("需要至少一条考勤");
          var reasonLabels = activeAttendanceReasonLabels(schoolId, inputs);
          var duration =
              java.time.Duration.between(
                      row.get("starts_at", LocalTime.class), row.get("ends_at", LocalTime.class))
                  .toMinutes();
          var provided = new HashMap<UUID, AttendanceInput>();
          for (var input : inputs) {
            if (input == null
                || input.enrollmentId() == null
                || !ATTENDANCE.contains(input.status()))
              throw new IllegalArgumentException("考勤状态无效");
            if (!members.contains(input.enrollmentId()))
              throw new TeachingConflict("ENROLLMENT_NOT_ACTIVE");
            if ("PARTIAL".equals(input.status())) {
              if (input.attendedMinutes() == null
                  || input.attendedMinutes() <= 0
                  || input.attendedMinutes() >= duration)
                throw new IllegalArgumentException("部分缺勤分钟必须大于 0 且少于课次时长");
            } else if (input.attendedMinutes() != null) {
              throw new IllegalArgumentException("仅部分缺勤可以填写实际出勤分钟");
            }
            attendanceSource(input);
            if (provided.put(input.enrollmentId(), input) != null)
              throw new IllegalArgumentException("同一次考勤出现重复报名");
          }
          var sources = lookups.makeupSources(id);
          for (var entry : provided.entrySet()) {
            requireNotSuspended(entry.getKey(), row.get("lesson_date", LocalDate.class));
            var source = sources.forEnrollment(entry.getKey());
            if (billableAttendance(entry.getValue())) {
              if (source != null
                  && !lookups.makeupEligible(source.id(), id).contains(entry.getKey()))
                throw new TeachingConflict("MAKEUP_ATTENDANCE_NOT_ELIGIBLE");
              admission.requireLessonPayment(
                  source == null ? row.get("class_id", UUID.class) : source.classId(),
                  entry.getKey(),
                  row.get("lesson_date", LocalDate.class),
                  null);
            }
            sql.execute(
                "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status,attended_minutes,reason_code,reason_label_snapshot,source,recorded_by)"
                    + " values (?,?,?,?,?,?,?,?,?) on conflict (lesson_id,enrollment_id)"
                    + " do update set status=excluded.status,attended_minutes=excluded.attended_minutes,"
                    + "reason_code=excluded.reason_code,reason_label_snapshot=excluded.reason_label_snapshot,"
                    + "source=excluded.source,recorded_by=excluded.recorded_by,"
                    + " recorded_at=CURRENT_TIMESTAMP",
                record.tenantId(),
                id,
                entry.getKey(),
                entry.getValue().status(),
                entry.getValue().attendedMinutes(),
                entry.getValue().reasonCode(),
                entry.getValue().reasonCode() == null
                    ? null
                    : reasonLabels.get(entry.getValue().reasonCode()),
                attendanceSource(entry.getValue()),
                record.accountId());
          }
          audit(
              record,
              "ATTENDANCE_SAVED",
              id,
              schoolId,
              "records="
                  + provided.size()
                  + " source="
                  + attendanceSourceSummary(provided.values()));
          return lessonView(requireLessonForUpdate(id, "ATTENDANCE_RECORD", false));
        });
  }

  @Override
  public LessonView updateLessonNote(UUID id, UpdateLessonNote command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return updateLessonNoteWithTrace(id, command);
    }
  }

  /** 课次备注是可编辑的展示字段：只校验维护权限与状态，不触发冲突检测。 */
  private LessonView updateLessonNoteWithTrace(UUID id, UpdateLessonNote command) {
    if (id == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要课次和请求号");
    if (command.expectedVersion() == null) throw new IllegalArgumentException("需要课次版本");
    var note = command.memo() == null ? null : command.memo().strip();
    if (note != null && note.length() > 200) throw new IllegalArgumentException("备注最多 200 字");
    var maintain = actors.requireAction("TEACHING_MAINTAIN");
    return tx.execute(
        maintain.tenantId(),
        () -> {
          schools.lockTenant(maintain.tenantId());
          var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
          var row = requireLessonForUpdate(id);
          var schoolId = classSchool(row.get("class_id", UUID.class));
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的教务维护权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能修改课次");
          if (!Set.of("DRAFT", "PUBLISHED").contains(row.get("status", String.class)))
            throw new TeachingConflict("LESSON_NOT_ASSIGNABLE");
          if (Objects.equals(note, row.get("memo", String.class))) return lessonView(row);
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new TeachingConflict("VERSION_CONFLICT");
          int updated =
              sql.execute(
                  "update teaching.lesson set memo=?,version=version+1"
                      + " where id=? and version=? and status in ('DRAFT','PUBLISHED')",
                  note,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
          audit(verified, "LESSON_NOTE_UPDATED", id, schoolId, note == null ? "" : note);
          return lessonView(requireLessonForUpdate(id));
        });
  }

  @Override
  public LessonView closeLesson(UUID id, LessonVersion command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return closeWithTrace(id, command);
    }
  }

  private LessonView closeWithTrace(UUID id, LessonVersion command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要课次和版本");
    var close = actors.requireAction("LESSON_CLOSE");
    return tx.execute(
        close.tenantId(),
        () -> {
          schools.lockTenant(close.tenantId());
          var verified = actors.requireActionInTransaction("LESSON_CLOSE");
          var row = requireLessonForUpdate(id, "LESSON_CLOSE", false);
          var schoolId = classSchool(row.get("class_id", UUID.class));
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的课次关闭权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能关闭课次");
          var status = row.get("status", String.class);
          if (!"CONFIRMED".equals(status)
              && !("CANCELLED".equals(status) && row.get("closed_at") == null))
            throw new TeachingConflict(
                "LESSON_NOT_CONFIRMED"); // 结算模式防护：历史数据若是未实现的模式，宁可拒绝消费也不按模式 1 静默计算。
          // 出勤名单在下面读取，这里先做一次同源校验。
          // 课次消费按上课日期归属期间；该月已锁定则拒绝关闭。
          periods.requireOpen(schoolId, row.get("lesson_date", LocalDate.class));
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new TeachingConflict("VERSION_CONFLICT");
          var lessonHours = row.get("hours", BigDecimal.class);
          var lessonDate = row.get("lesson_date", LocalDate.class);
          var settlementItems =
              sql.fetch(
                  "select a.enrollment_id,a.status,a.attended_minutes,i.charge_hours as exception_hours"
                      + " from teaching.attendance a left join teaching.lesson_exception_impact i"
                      + " on i.lesson_id=a.lesson_id and i.enrollment_id=a.enrollment_id where a.lesson_id=?"
                      + " union all select i.enrollment_id,i.event_kind,null,i.charge_hours"
                      + " from teaching.lesson_exception_impact i where i.lesson_id=? and ?='CANCELLED'",
                  id,
                  id,
                  status);
          var lessonDurationMinutes =
              java.time.Duration.between(
                      row.get("starts_at", LocalTime.class), row.get("ends_at", LocalTime.class))
                  .toMinutes();
          var lessonCurriculum = row.get("curriculum_id", UUID.class);
          var sources = lookups.makeupSources(id);
          for (var item : settlementItems) {
            var enrollmentId = item.get("enrollment_id", UUID.class);
            var exceptionHours = item.get("exception_hours", BigDecimal.class);
            var consumedLessonHours =
                switch (item.get("status", String.class)) {
                  case "PRESENT" -> lessonHours;
                  // 迟到照常消耗整节课时，只是出勤质量标注，不改变结算。
                  case "LATE" -> lessonHours;
                  case "PARTIAL" ->
                      lessonHours
                          .multiply(BigDecimal.valueOf(item.get("attended_minutes", Integer.class)))
                          .divide(
                              BigDecimal.valueOf(lessonDurationMinutes), 2, RoundingMode.HALF_UP);
                  default -> exceptionHours == null ? BigDecimal.ZERO : exceptionHours;
                };
            if ("PARTIAL".equals(item.get("status", String.class))
                && consumedLessonHours.signum() <= 0)
              throw new TeachingConflict("PARTIAL_ATTENDANCE_TOO_SHORT_TO_BILL");
            var source = sources.forEnrollment(enrollmentId);
            if (source != null && consumedLessonHours.signum() > 0)
              consumedLessonHours =
                  consumedLessonHours
                      .min(source.hours())
                      .subtract(pricing.lessonHours(source.id(), enrollmentId))
                      .max(BigDecimal.ZERO);
            var enrollment = enrollments.require(enrollmentId);
            var basis = pricing.currentBasis(enrollment, lessonCurriculum);
            if (basis != null) pricing.remember(close.tenantId(), id, enrollmentId, basis);
            if (consumedLessonHours.signum() == 0) continue;
            requireNotSuspended(enrollmentId, lessonDate);
            if (enrollment.validUntil() != null && lessonDate.isAfter(enrollment.validUntil()))
              throw new TeachingConflict("ENROLLMENT_TERM_EXPIRED");
            if (enrollment.settlementMode() < 1 || enrollment.settlementMode() > 5)
              throw new TeachingConflict("SETTLEMENT_MODE_UNSUPPORTED");
            if (basis == null) continue;
            var amount =
                pricing.amount(
                    enrollment,
                    basis,
                    consumedLessonHours,
                    BigDecimal.ZERO,
                    BigDecimal.ZERO,
                    exceptionHours != null);
            if (amount == null) continue;
            sql.execute(
                "insert into teaching.consumption(tenant_id,enrollment_id,lesson_id,hours,amount,"
                    + "settlement_mode,price_snapshot,hours_snapshot,curriculum_id)"
                    + " values (?,?,?,?,?,?,?,?,?)" // 唯一约束改成了"仅课次消费"的部分索引，冲突推断需要带同样的谓词。
                    + " on conflict (enrollment_id,lesson_id) where source='LESSON' do nothing",
                close.tenantId(),
                enrollmentId,
                id,
                consumedLessonHours,
                amount,
                basis.mode(),
                basis.price(),
                basis.hours(),
                basis.curriculum() == null ? lessonCurriculum : basis.curriculum());
          }
          int updated =
              sql.execute(
                  "update teaching.lesson set status=case when status='CANCELLED' then status else 'CLOSED' end,"
                      + "closed_at=CURRENT_TIMESTAMP,version=version+1 where id=? and version=? and status=?",
                  id,
                  command.expectedVersion(),
                  status);
          if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
          audit(
              close, "LESSON_CLOSED", id, schoolId, lessonDate + "/" + lessonHours.toPlainString());
          return lessonView(requireLessonForUpdate(id, "LESSON_CLOSE", false));
        });
  }

  /** 停课冻结：停课窗口内的课次不允许登记出勤，也不允许课消；提前复课或顺延结束后的课次照常。窗口按左闭右开计。 */
  private void requireNotSuspended(UUID enrollmentId, LocalDate lessonDate) {
    if (enrollments.suspensionOn(enrollmentId, lessonDate) != null)
      throw new TeachingConflict("ENROLLMENT_SUSPENDED");
  }

  // ---------------------------------------------------------------- 内部

  @Override
  public BatchLessonOutcome publishLessons(BatchLessonIds command) {
    return eachLesson(command, "TEACHING_MAINTAIN", this::publishLesson);
  }

  @Override
  public BatchLessonOutcome closeLessons(BatchLessonIds command) {
    return eachLesson(command, "LESSON_CLOSE", this::closeLesson);
  }

  @Override
  public BatchAttendancePreview previewBatchAttendance(BatchLessonIds command) {
    var ids = batchIds(command);
    var actor = actors.requireAction("ATTENDANCE_RECORD");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var scope = actors.requireResourceScopeInTransaction("TEACHING");
          var previews = new ArrayList<BatchAttendancePreview.LessonPreview>();
          var skipped = new ArrayList<BatchLessonOutcome.Skipped>();
          for (var id : ids) {
            try {
              var lesson = requireLesson(scope, id);
              var version = lesson.get("version", Long.class);
              var input = batchAttendance(id);
              var impact =
                  exceptions.previewAttendance(id, new ConfirmAttendance(version, input.records()));
              previews.add(
                  new BatchAttendancePreview.LessonPreview(
                      id,
                      date(lesson.get("lesson_date", LocalDate.class)),
                      time(lesson.get("starts_at", LocalTime.class)),
                      batchToken(id, version, input),
                      input.records().size(),
                      input.usesDraft(),
                      impact));
            } catch (TeachingConflict conflict) {
              skipped.add(new BatchLessonOutcome.Skipped(id, conflict.code()));
            }
          }
          return new BatchAttendancePreview(previews, skipped);
        });
  }

  @Override
  public BatchLessonOutcome confirmLessons(BatchLessonIds command) {
    var actor = actors.requireAction("ATTENDANCE_RECORD");
    return eachLesson(
        command,
        "ATTENDANCE_RECORD",
        (id, version) ->
            tx.execute(
                actor.tenantId(),
                () -> {
                  schools.lockTenant(actor.tenantId());
                  var input = batchAttendance(id);
                  var token = command.previewTokens().get(id);
                  if (token == null && (input.usesDraft() || !command.previewTokens().isEmpty()))
                    throw new TeachingConflict("BATCH_ATTENDANCE_PREVIEW_REQUIRED");
                  if (token != null
                      && !token.equals(batchToken(id, version.expectedVersion(), input)))
                    throw new TeachingConflict("BATCH_ATTENDANCE_PREVIEW_CHANGED");
                  return confirmAttendance(
                      id, new ConfirmAttendance(version.expectedVersion(), input.records()));
                }));
  }

  private record BatchAttendanceInput(List<AttendanceInput> records, boolean usesDraft) {}

  private BatchAttendanceInput batchAttendance(UUID id) {
    var records =
        sql.fetch(
                "select enrollment_id,status,attended_minutes,reason_code,reason_label_snapshot "
                    + "from teaching.attendance"
                    + " where lesson_id=? order by enrollment_id",
                id)
            .map(
                row ->
                    new AttendanceInput(
                        row.get("enrollment_id", UUID.class),
                        row.get("status", String.class),
                        row.get("attended_minutes", Integer.class),
                        row.get("reason_code", String.class)));
    if (!records.isEmpty()) return new BatchAttendanceInput(records, true);
    if (!lookups.makeupGuests(id).isEmpty())
      throw new TeachingConflict("BATCH_MAKEUP_ATTENDANCE_REQUIRED");
    var defaults = lookups.attendanceRoster(id);
    if (defaults.isEmpty()) throw new TeachingConflict("ATTENDANCE_NOT_RECORDED");
    return new BatchAttendanceInput(
        defaults.stream().map(enrollment -> new AttendanceInput(enrollment, "PRESENT")).toList(),
        false);
  }

  private String batchToken(UUID id, long version, BatchAttendanceInput input) {
    return LessonExceptions.hash(id + "|" + version + "|" + input);
  }

  /** 批量入口逐个课次走各自的完整校验；失败只跳过该课次，不影响已成功的。 */
  private BatchLessonOutcome eachLesson(
      BatchLessonIds command,
      String permission,
      java.util.function.BiFunction<UUID, LessonVersion, LessonView> operation) {
    var ids = batchIds(command);
    var doneIds = new ArrayList<UUID>();
    var skipped = new ArrayList<BatchLessonOutcome.Skipped>();
    for (var id : ids) {
      try {
        operation.apply(id, new LessonVersion(currentLessonVersion(id, permission)));
        doneIds.add(id);
      } catch (TeachingConflict conflict) {
        skipped.add(new BatchLessonOutcome.Skipped(id, conflict.code()));
      }
    }
    return new BatchLessonOutcome(doneIds.size(), List.copyOf(doneIds), List.copyOf(skipped));
  }

  private Set<UUID> batchIds(BatchLessonIds command) {
    if (command == null || command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var ids = command.lessonIds() == null ? List.<UUID>of() : command.lessonIds();
    if (ids.isEmpty()) throw new IllegalArgumentException("需要至少一个课次");
    if (ids.size() > 200) throw new IllegalArgumentException("一次最多处理 200 个课次");
    if (ids.stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("课次编号不能为空");
    return new LinkedHashSet<>(ids);
  }

  private long currentLessonVersion(UUID id, String permission) {
    var actor = actors.requireAction(permission);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var row = sql.fetchOne("select version from teaching.lesson where id=?", id);
          if (row == null) throw new TeachingConflict("LESSON_NOT_FOUND");
          return row.get("version", Long.class);
        });
  }

  private LessonView transition(
      UUID id, LessonVersion command, String to, String action, String requiredAction) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要课次和版本");
    var actor = actors.requireAction(requiredAction);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(requiredAction);
          var row = requireLessonForUpdate(id, requiredAction);
          var schoolId = classSchool(row.get("class_id", UUID.class));
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的课次操作权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能操作课次");
          if (!"DRAFT".equals(row.get("status", String.class)))
            throw new TeachingConflict("LESSON_NOT_DRAFT");
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new TeachingConflict("VERSION_CONFLICT");
          var lessonDate = row.get("lesson_date", LocalDate.class);
          var slot =
              ensureLessonSlotAvailable(
                  row,
                  schoolId,
                  lessonDate,
                  row.get("starts_at", LocalTime.class),
                  row.get("ends_at", LocalTime.class));
          // DEC-030：只有学校打开“通勤时间不足阻断”开关时，才在发布这一步拦住冲突课次；默认关闭。
          var blockedByDistance = distanceClashBlock(row);
          if (blockedByDistance != null) throw new TeachingConflict(blockedByDistance);
          eligibility.require(
              schoolId,
              row.get("curriculum_id", UUID.class),
              row.get("teacher_id", UUID.class),
              row.get("teacher_id", UUID.class) != null
                  || row.get("teacher_name", String.class) != null);
          admission.requireAppointment(
              row.get("class_id", UUID.class), Checkpoint.JOIN, lessonDate);
          int updated =
              sql.execute(
                  "update teaching.lesson set status=?,published_at=CURRENT_TIMESTAMP,"
                      + "clash_flags=?,version=version+1,exception_rule_id=?"
                      + " where id=? and version=? and status='DRAFT'",
                  to,
                  publicationFlags(row, slot),
                  exceptions.ruleForPublication(schoolId, row.get("class_id", UUID.class)),
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
          audit(verified, action, id, schoolId, "status");
          // 发布是课次对外同步的触发点之一；DEC-038 未接入外部系统，只留“未配置”事实。
          if ("PUBLISHED".equals(to))
            writebacks.recordNotConfigured(
                verified.tenantId(), verified.accountId(), id, "PUBLISH");
          if (sql.fetchOne("select 1 from teaching.lesson_makeup where makeup_lesson_id=?", id)
              != null) {
            var className =
                sql.fetchOne(
                        "select name from teaching.class where id=?",
                        row.get("class_id", UUID.class))
                    .get(0, String.class);
            notices.send(
                verified,
                schoolId,
                "LESSON_MAKEUP_PUBLISHED",
                "补课已发布",
                className
                    + " "
                    + row.get("lesson_date", LocalDate.class)
                    + " "
                    + time(row.get("starts_at", LocalTime.class)),
                id,
                "version:" + command.expectedVersion());
          }
          return lessonView(requireLessonForUpdate(id, requiredAction));
        });
  }

  /** 班级生命周期命令的公共入参校验：必须带幂等请求身份与读取时的班级版本。 */
  private void requireLifecycleCommand(UUID classId, ClassLifecycleCommand command) {
    if (classId == null
        || command == null
        || command.requestId() == null
        || command.expectedVersion() == null) throw new IllegalArgumentException("需要班级、请求身份与版本");
  }

  /** 生命周期动作按学校独立授权，不与教务维护权限合并。 */
  private void requireClassAction(
      ResourceScope scope, UUID schoolId, String action, String denied) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId)) throw new AccessDeniedException(denied);
    boolean granted;
    try {
      granted = actors.requireActionInTransaction(action).schools().contains(schoolId);
    } catch (AccessDeniedException refused) {
      granted = false;
    }
    if (!granted) throw new AccessDeniedException(denied);
  }

  /** 排课门禁：开班后班级锁定课表，任何改动课次的操作都先经过这里。 */
  private void requireScheduleUnlocked(UUID classId) {
    var row = sql.fetchOne("select schedule_locked from teaching.class where id=?", classId);
    if (row == null) throw new AccessDeniedException("班级不存在或不可访问");
    requireScheduleUnlocked(row);
  }

  private void requireScheduleUnlocked(Record classRow) {
    if (Boolean.TRUE.equals(classRow.get("schedule_locked", Boolean.class)))
      throw new TeachingConflict("CLASS_SCHEDULE_LOCKED");
  }

  private boolean nameTaken(UUID schoolId, String name) {
    return sql.fetchOne(
            "select 1 from teaching.class where school_id=? and name=? limit 1", schoolId, name)
        != null;
  }

  private static boolean anyReadable(ResourceScope scope, Set<UUID> granted) {
    return scope.readableSchoolIds().stream().anyMatch(granted::contains);
  }

  private Set<UUID> schoolsOf(String action) {
    try {
      return actors.requireAction(action).schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  /** 迟到同样计课时：迟到只是出勤质量的标注，不改变课次是否消耗。 */
  private static boolean billableAttendance(AttendanceInput input) {
    return "PRESENT".equals(input.status())
        || "LATE".equals(input.status())
        || "PARTIAL".equals(input.status());
  }

  /** 考勤来源：留空按 ADMIN；DEVICE 只预留枚举，硬件对接前拒绝写入。 */
  private static String attendanceSource(AttendanceInput input) {
    if (input == null || input.source() == null || input.source().isBlank()) return "ADMIN";
    var source = input.source().strip().toUpperCase(Locale.ROOT);
    if (!ATTENDANCE_SOURCES.contains(source))
      throw new IllegalArgumentException("考勤来源无效，只能是 ADMIN 或 MANUAL");
    if ("DEVICE".equals(source)) throw new IllegalArgumentException("设备签到接口尚未接入，暂不能登记设备来源考勤");
    return source;
  }

  private static String attendanceSourceSummary(Collection<AttendanceInput> inputs) {
    return inputs.stream()
        .map(TeachingService::attendanceSource)
        .distinct()
        .sorted()
        .collect(java.util.stream.Collectors.joining(","));
  }

  private boolean hasSchoolTeachingRead(UUID schoolId) {
    try {
      return actors.requireActionInTransaction("TEACHING_READ").schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private boolean isAssignedTeacher(UUID accountId, UUID schoolId, Record lesson) {
    // 本人课次按学校与课次关联的在职教师校验。
    return sql.fetchOne(
            "select 1 from organization.teacher t"
                + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                + " where t.id=? and t.school_id=? and e.account_id=? and t.active",
            lesson.get("teacher_id", UUID.class),
            schoolId,
            accountId)
        != null;
  }

  private void requireReadable(ResourceScope scope, UUID schoolId) {
    lookups.requireReadable(scope, schoolId);
  }

  private void requireMaintainable(ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务读取权限");
    if (!scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务维护权限");
  }

  private Record requireClass(ResourceScope scope, UUID id) {
    return lookups.requireClass(scope, id);
  }

  private void requireEnrollmentCurriculumRead(
      UUID enrollmentId, org.teraschool.identity.api.EntityIdScope curriculumScope) {
    var curriculumIds =
        sql.fetch(
                "select curriculum_id from enrollment.enrollment_course where enrollment_id=?",
                enrollmentId)
            .map(row -> row.get("curriculum_id", UUID.class));
    if (curriculumIds.isEmpty()
        || curriculumIds.stream().anyMatch(id -> !curriculumScope.allows(id)))
      throw new AccessDeniedException("报名不存在或不可访问");
  }

  private Record requireClassForMaintenance(ResourceScope scope, UUID id) {
    return lookups.requireClass(scope, id, "TEACHING_MAINTAIN", true);
  }

  private Record requireLesson(ResourceScope scope, UUID id) {
    var row =
        sql.fetchOne(
            "select l.id,l.class_id,l.curriculum_id,l.lesson_date,l.starts_at,l.ends_at,l.teacher_name,l.room_name,"
                + "l.topic,l.hours,l.status,l.version,l.teacher_id,l.room_id,l.closed_at,l.clash_flags,"
                + "l.actual_teacher_id,l.actual_room_id,l.actual_teacher_name,l.actual_room_name,l.memo,l.actual_memo,"
                + "(select count(*) from teaching.attendance a where a.lesson_id=l.id) as attendance_count"
                + " from teaching.lesson l where l.id=?",
            id);
    if (row == null) throw new AccessDeniedException("课次不存在或不可访问");
    var classId = row.get("class_id", UUID.class);
    var schoolId = classSchool(classId);
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("课次不存在或不可访问");
    lookups.requireClass(scope, classId);
    if (!curriculumReadScope(schoolId).allows(row.get("curriculum_id", UUID.class)))
      throw new AccessDeniedException("课次不存在或不可访问");
    return row;
  }

  // 排课时通勤冲突已解除教师绑定，发布复查无法从空教师还原原因。其他冲突按最新检查结果展示。
  private String publicationFlags(Record row, SlotPlan slot) {
    var previous = row.get("clash_flags", String.class);
    if (row.get("teacher_id") == null
        && row.get("teacher_name") == null
        && previous != null
        && java.util.Arrays.asList(previous.split(";")).contains("TEACHER_DISTANCE_CLASH")) {
      return slot.clashFlags() == null
          ? "TEACHER_DISTANCE_CLASH"
          : slot.clashFlags() + ";TEACHER_DISTANCE_CLASH";
    }
    return slot.clashFlags();
  }

  private Record requireLessonForUpdate(UUID id) {
    return requireLessonForUpdate(id, "TEACHING_MAINTAIN");
  }

  private Record requireLessonForUpdate(UUID id, String action) {
    return requireLessonForUpdate(id, action, true);
  }

  /**
   * 读取课次并复核课程范围。
   *
   * <p>关课、录考勤不改变课次教室，教室的校区范围只约束选室（排课、改课、换教室）， 因此这两类业务动作传 {@code
   * checkRoom=false}，避免只持有业务动作的岗位（财务、学习顾问） 还必须额外拿到教务维护权限。
   */
  private Record requireLessonForUpdate(UUID id, String action, boolean checkRoom) {
    var row =
        sql.fetchOne(
            "select l.id,l.class_id,l.lesson_date,l.starts_at,l.ends_at,l.teacher_name,l.room_name,"
                + "l.topic,l.hours,l.status,l.version,l.teacher_id,l.room_id,l.curriculum_id,l.closed_at,l.exception_rule_id,l.clash_flags,"
                + "l.actual_teacher_id,l.actual_room_id,l.actual_teacher_name,l.actual_room_name,l.memo,l.actual_memo,"
                + "(select count(*) from teaching.attendance a where a.lesson_id=l.id) as attendance_count"
                + " from teaching.lesson l where l.id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("课次不存在或不可访问");
    var classId = row.get("class_id", UUID.class);
    var schoolId = classSchool(classId);
    var classRow = sql.fetchOne("select curriculum_id from teaching.class where id=?", classId);
    if (classRow == null) throw new AccessDeniedException("班级不存在或不可访问");
    lookups.requireClassCurriculumScope(
        schoolId, classId, classRow.get("curriculum_id", UUID.class), action, true);
    if (!actors
        .requireCurriculumScopeInTransaction(schoolId, action, true)
        .allows(row.get("curriculum_id", UUID.class)))
      throw new AccessDeniedException("课次不存在或不可访问");
    if (checkRoom)
      requireRoomReference(
          schoolId, row.get("room_id", UUID.class), row.get("room_name", String.class));
    return row;
  }

  private org.teraschool.identity.api.EntityIdScope curriculumReadScope(UUID schoolId) {
    try {
      return actors.requireCurriculumScopeInTransaction(schoolId, "TEACHING_READ", false);
    } catch (AccessDeniedException noSchoolRead) {
      return actors.requireCurriculumScopeInTransaction(schoolId, "TEACHING_SELF_READ", false);
    }
  }

  private void requireRoomReference(UUID schoolId, UUID roomId, String roomName) {
    if (roomId != null) roomAccess.requireRoom(schoolId, roomId);
    else roomAccess.requireUnlinkedNameAllowed(schoolId, roomName);
  }

  private UUID classSchool(UUID classId) {
    var row = sql.fetchOne("select school_id from teaching.class where id=?", classId);
    if (row == null) throw new AccessDeniedException("班级不存在或不可访问");
    return row.get("school_id", UUID.class);
  }

  private ClassView classView(Record row, String schoolName) {
    var period = ClassSchedulingPeriod.saved(row);
    return new ClassView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        schoolName,
        row.get("curriculum_id", UUID.class),
        row.get("curriculum_name", String.class),
        row.get("name", String.class),
        row.get("status", String.class),
        Boolean.TRUE.equals(row.get("schedule_locked", Boolean.class)),
        row.get("group_training", Boolean.class),
        row.get("member_count", Integer.class),
        row.get("version", Long.class),
        row.get("capacity", Integer.class),
        row.get("class_type", String.class),
        period.startText(),
        period.endText());
  }

  /** 课次的教师/教室：给了实体就校验并取名称快照，否则退回自由文本。 */
  private ResourceRef resource(UUID id, String kind, UUID schoolId, String fallbackName) {
    if (id == null) {
      if ("ROOM".equals(kind)) roomAccess.requireUnlinkedNameAllowed(schoolId, fallbackName);
      return new ResourceRef(null, text(fallbackName, 50, "教师"));
    }
    var row =
        "TEACHER".equals(kind)
            ? sql.fetchOne(
                "select t.id,t.name,t.active from organization.teacher t where t.id=? and"
                    + " (t.school_id=? or exists (select 1 from organization.teacher_school_share s"
                    + " where s.teacher_id=t.id and s.target_school_id=?))",
                id,
                schoolId,
                schoolId)
            : sql.fetchOne(
                "select id,name,active from organization.room where id=? and school_id=?",
                id,
                schoolId);
    if (row == null) throw new TeachingConflict("RESOURCE_NOT_IN_SCHOOL");
    if (!row.get("active", Boolean.class)) throw new TeachingConflict("RESOURCE_INACTIVE");
    if ("ROOM".equals(kind)) roomAccess.requireRoom(schoolId, id);
    return new ResourceRef(row.get("id", UUID.class), row.get("name", String.class));
  }

  private record ResourceRef(UUID id, String name) {}

  /**
   * * 结算模式 0（自动）的解析：VIP 走平均价格(1)，其余（大班/普通）走课程匹配(2)。 * *
   *
   * <p>只在声明值为 0 且尚未解析时写入一次，之后消费与退费共用同一口径。
   */
  private void resolveAutoMode(
      org.teraschool.enrollment.api.EnrollmentAccess.EnrollmentRef enrollment, UUID classId) {
    if (enrollment.settlementMode() != 0) return;
    var row = sql.fetchOne("select class_type,school_id from teaching.class where id=?", classId);
    var type = row == null ? "NORMAL" : row.get("class_type", String.class);
    var schoolId = row == null ? null : row.get("school_id", UUID.class);
    // 班型目录给出显式的结算模式映射时以目录为准；目录仍是自动(0)或未配置时沿用内置 VIP/一对一规则。
    var mapped =
        schoolId == null
            ? java.util.Optional.<org.teraschool.product.api.ClassModelAccess.ClassModelSpec>empty()
            : classModels.find(schoolId, type).filter(spec -> spec.settlementMode() != 0);
    var mode =
        mapped
            .map(org.teraschool.product.api.ClassModelAccess.ClassModelSpec::settlementMode)
            .orElse("VIP".equals(type) || "ONE_ON_ONE".equals(type) ? 1 : 2);
    enrollments.resolveSettlementMode(enrollment.id(), mode);
  }

  /** 班型目录配置了默认容量时以目录为准，否则沿用旧系统内置名额：一对一 1、一对四 4、一对八 8。 */
  private Integer defaultCapacity(UUID schoolId, String classType) {
    if (schoolId != null) {
      var spec = classModels.find(schoolId, classType);
      if (spec.isPresent() && spec.get().defaultCapacity() > 0) return spec.get().defaultCapacity();
    }
    return switch (classType) {
      case "ONE_ON_ONE" -> 1;
      case "ONE_TO_FOUR" -> 4;
      case "ONE_TO_EIGHT" -> 8;
      default -> null;
    };
  }

  /** 班型校验：学校配置了班型目录时只接受目录中启用的班型；目录缺失的旧学校仍接受内置六码，避免存量学校无法建班。 */
  private String classType(UUID schoolId, String value) {
    var text =
        value == null || value.isBlank()
            ? "NORMAL"
            : value.strip().toUpperCase(java.util.Locale.ROOT);
    if (schoolId != null) {
      var spec = classModels.find(schoolId, text);
      if (spec.isPresent()) {
        if (!spec.get().active()) throw new IllegalArgumentException("班型已停用：" + text);
        return text;
      }
      var configured = classModels.listCodes(schoolId);
      if (!configured.isEmpty())
        throw new IllegalArgumentException("班型须取自本校班型目录：" + String.join(" / ", configured));
    }
    if (!java.util.Set.of("VIP", "LARGE", "NORMAL", "ONE_ON_ONE", "ONE_TO_FOUR", "ONE_TO_EIGHT")
        .contains(text))
      throw new IllegalArgumentException(
          "班型须为 VIP / LARGE / NORMAL / ONE_ON_ONE / ONE_TO_FOUR / ONE_TO_EIGHT");
    return text;
  }

  @Override
  public String exportLessonsCsv(UUID schoolId, String from, String to) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
        throw new AccessDeniedException("无该学校的课次读取权限");
      var start = from == null || from.isBlank() ? LocalDate.now() : businessDate(from, "开始日期");
      var end = to == null || to.isBlank() ? start.plusDays(60) : businessDate(to, "结束日期");
      return tx.execute(
          scope.tenantId(),
          () -> {
            if (!actors
                    .requireResourceScopeInTransaction("TEACHING")
                    .readableSchoolIds()
                    .contains(schoolId)
                || !actors
                    .requireActionInTransaction("LESSONS_EXPORT")
                    .schools()
                    .contains(schoolId)) throw new AccessDeniedException("无本校导出权限");

            var args = TeachingCurriculumScope.baseArguments(schoolId, start, end);
            var curriculumPredicate =
                TeachingCurriculumScope.classPredicate(curriculumReadScope(schoolId), "c", args);
            var supervisionPredicate =
                TeachingClassScope.predicate(
                    supervision.teamScopes(scope.readableSchoolIds(), scope.accountId()),
                    scope.tenantId(),
                    schoolId,
                    scope.accountId(),
                    args);
            var rowsLimit = 5001;
            args.add(rowsLimit);
            var rows =
                sql.fetch(
                    "select c.name as class_name,cl.curriculum_id,l.lesson_date,l.starts_at,"
                        + "l.ends_at,l.teacher_name,l.room_id,l.room_name,l.hours,l.status"
                        + " from teaching.lesson l"
                        + " join teaching.class c on c.id=l.class_id"
                        + " left join teaching.class cl on cl.id=l.class_id"
                        + " where c.school_id=? and l.lesson_date between ? and ?"
                        + curriculumPredicate
                        + supervisionPredicate
                        + " order by l.lesson_date, l.starts_at limit ?",
                    args.toArray());
            org.teraschool.platform.api.CsvExport.requireComplete(rows.size());
            var roomIds = rows.map(row -> row.get("room_id", UUID.class));
            var visibleRooms = roomAccess.visibleRoomIds(schoolId, roomIds);
            boolean unlinkedNamesVisible = roomAccess.visibleUnlinkedName(schoolId);
            var csv = new StringBuilder();
            csv.append("班级,日期,开始,结束,教师,教室,课时,状态").append(NEWLINE);
            for (var row : rows) {
              csv.append(cell(row.get("class_name", String.class)))
                  .append(',')
                  .append(cell(date(row.get("lesson_date", LocalDate.class))))
                  .append(',')
                  .append(cell(time(row.get("starts_at", LocalTime.class))))
                  .append(',')
                  .append(cell(time(row.get("ends_at", LocalTime.class))))
                  .append(',')
                  .append(cell(row.get("teacher_name", String.class)))
                  .append(',')
                  .append(
                      cell(
                          visibleRoomName(
                              row.get("room_id", UUID.class),
                              row.get("room_name", String.class),
                              visibleRooms,
                              unlinkedNamesVisible)))
                  .append(',')
                  .append(cell(hours(row.get("hours", BigDecimal.class))))
                  .append(',')
                  .append(cell(row.get("status", String.class)))
                  .append(NEWLINE);
            }
            auditLessonsExport(scope, schoolId, rows.size());
            return csv.toString();
          });
    }
  }

  private void auditLessonsExport(ResourceScope scope, UUID schoolId, int rows) {
    sql.execute(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,"
            + "changed_fields,trace_id) values (?,?,'LESSONS_EXPORTED',?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        schoolId,
        schoolId,
        "rows=" + rows,
        RequestTrace.id());
  }

  private static final char NEWLINE = (char) 10;

  private String cell(String value) {
    return org.teraschool.platform.api.CsvExport.cell(value);
  }

  private String visibleRoomName(
      UUID roomId, String roomName, Set<UUID> visibleRooms, boolean unlinkedNamesVisible) {
    if (roomId != null) return visibleRooms.contains(roomId) ? roomName : null;
    return unlinkedNamesVisible ? roomName : null;
  }

  @Override
  public void openingConsumption(UUID enrollmentId, OpeningConsumption command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      actors.requireAction("MIGRATION_MANAGE");
      tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var migrationScope = actors.requireActionInTransaction("MIGRATION_MANAGE");
            if (enrollmentId == null || command == null)
              throw new IllegalArgumentException("需要报名与期初消耗");
            var enrollment = enrollments.require(enrollmentId);
            if (!verified.schools().contains(enrollment.schoolId())
                || !migrationScope.schools().contains(enrollment.schoolId()))
              throw new AccessDeniedException("无该学校的课次维护权限");
            if (!schools.require(enrollment.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能登记期初消费");
            var occurredOn = businessDate(command.occurredOn(), "期初日期");
            if (enrollment.validUntil() != null && occurredOn.isAfter(enrollment.validUntil()))
              throw new TeachingConflict("ENROLLMENT_TERM_EXPIRED");
            periods.requireOpen(enrollment.schoolId(), occurredOn);
            var hours = positiveHours(command.hours(), "期初消耗课时"); // 旧库可能只有课时没有金额：允许 0，但不接受负数。
            var amount = nonNegativeAmount(command.amount());
            var existing =
                sql.fetchOne(
                    "select id from teaching.consumption where enrollment_id=? and source='OPENING'",
                    enrollmentId);
            if (existing != null) throw new TeachingConflict("OPENING_ALREADY_RECORDED");
            var consumed = consumedHours(enrollmentId);
            if (consumed
                    .add(hours)
                    .compareTo(enrollment.hours().subtract(enrollment.cancelledHours()))
                > 0) throw new TeachingConflict("HOURS_EXCEED_PURCHASED");
            sql.execute(
                "insert into teaching.consumption(tenant_id,enrollment_id,lesson_id,hours,amount,"
                    + "settlement_mode,price_snapshot,hours_snapshot,source,opening_occurred_on)"
                    + " values (?,?,null,?,?,?,?,?,'OPENING',?)",
                scope.tenantId(),
                enrollmentId,
                hours,
                amount,
                enrollment.settlementMode(),
                enrollment.price(),
                enrollment.hours(),
                occurredOn);
            audit(
                verified,
                "OPENING_CONSUMPTION_POSTED",
                enrollmentId,
                enrollment.schoolId(),
                hours.toPlainString() + "/" + amount.toPlainString());
            return null;
          });
    }
  }

  private LessonView lessonView(Record row) {
    return visibleLessonView(lookups.lessonView(row));
  }

  private LessonView lessonView(Record row, Map<UUID, List<ClassMemberView>> guests) {
    return visibleLessonView(lookups.lessonView(row, guests));
  }

  private LessonView visibleLessonView(LessonView view) {
    var roomIds = new ArrayList<UUID>();
    if (view.roomId() != null) roomIds.add(view.roomId());
    if (view.actualRoomId() != null) roomIds.add(view.actualRoomId());
    UUID schoolId = null;
    if (view.roomId() != null
        || view.roomName() != null
        || view.actualRoomId() != null
        || view.actualRoomName() != null) schoolId = classSchool(view.classId());
    var visibleRooms = roomAccess.visibleRoomIds(schoolId, roomIds);
    boolean unlinkedNameVisible = schoolId != null && roomAccess.visibleUnlinkedName(schoolId);
    boolean roomVisible =
        view.roomId() == null
            ? view.roomName() == null || unlinkedNameVisible
            : visibleRooms.contains(view.roomId());
    boolean actualRoomVisible =
        view.actualRoomId() == null
            ? view.actualRoomName() == null || unlinkedNameVisible
            : visibleRooms.contains(view.actualRoomId());
    if (roomVisible && actualRoomVisible) return view;
    return new LessonView(
        view.id(),
        view.classId(),
        view.lessonDate(),
        view.startsAt(),
        view.endsAt(),
        view.teacherName(),
        roomVisible ? view.roomName() : null,
        view.topic(),
        view.hours(),
        view.status(),
        view.version(),
        view.attendanceCount(),
        view.teacherId(),
        roomVisible ? view.roomId() : null,
        view.makeupSourceLessonId(),
        view.makeupEnrollmentIds(),
        view.actualTeacherId(),
        actualRoomVisible ? view.actualRoomId() : null,
        view.actualTeacherName(),
        actualRoomVisible ? view.actualRoomName() : null,
        view.memo(),
        view.actualMemo(),
        view.clashFlags(),
        view.cancellationSettlementPending(),
        view.makeupAvailable(),
        view.makeupGuests());
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private BigDecimal nonNegativeAmount(String value) {
    if (value == null || value.isBlank()) return BigDecimal.ZERO.setScale(2);
    var text = value.strip();
    if (!HOURS.matcher(text).matches()) throw new IllegalArgumentException("金额须为最多两位小数的十进制数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() < 0) throw new IllegalArgumentException("金额不能为负");
    return amount;
  }

  private BigDecimal positiveHours(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "必填");
    var text = value.strip();
    if (!HOURS.matcher(text).matches()) throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    var hours = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (hours.signum() <= 0) throw new IllegalArgumentException(label + "必须大于零");
    return hours;
  }

  /** 每课时折算分钟数；未配置时按 60 分钟，保持与历史课次一致。 */
  private int minutesPerHour(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select minutes_per_hour from teaching.schedule_policy where school_id=?", schoolId);
    return row == null ? 60 : row.get("minutes_per_hour", Integer.class);
  }

  /** 课时数 = 课次时长 / 每课时分钟数，保留两位小数；至少 0.01，避免 5 分钟课次落成 0。 */
  private BigDecimal lessonHoursFromDuration(
      LocalTime startsAt, LocalTime endsAt, int minutesPerHour) {
    var minutes = java.time.Duration.between(startsAt, endsAt).toMinutes();
    var hours =
        BigDecimal.valueOf(minutes)
            .divide(
                BigDecimal.valueOf(minutesPerHour <= 0 ? 60 : minutesPerHour),
                2,
                RoundingMode.HALF_UP);
    return hours.signum() <= 0 ? new BigDecimal("0.01") : hours;
  }

  private LocalDate businessDate(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "必填");
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private LocalTime time(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "必填");
    try {
      return LocalTime.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 HH:mm");
    }
  }

  private String date(LocalDate value) {
    return lookups.date(value);
  }

  private String time(LocalTime value) {
    return lookups.time(value);
  }

  private BigDecimal consumedHours(UUID enrollmentId) {
    return lookups.consumedHours(enrollmentId);
  }

  private String hours(BigDecimal value) {
    return lookups.hours(value);
  }

  private String money(BigDecimal value) {
    return lookups.money(value);
  }

  private UUID previousRequest(
      ResourceScope scope, UUID requestId, String kind, String fingerprint) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint,kind from teaching.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            scope.tenantId(),
            scope.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class))
        || !kind.equals(row.get("kind", String.class)))
      throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      ResourceScope scope, UUID requestId, String kind, UUID resource, String fingerprint) {
    sql.execute(
        "insert into teaching.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        requestId,
        kind,
        resource,
        fingerprint);
  }

  private boolean uniqueViolation(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof java.sql.SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    return false;
  }

  private String fingerprint(String... parts) {
    var text = String.join("\u001f", parts);
    try {
      var digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      var hex = new StringBuilder(digest.length * 2);
      for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value));
      return hex.toString();
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("无法计算请求摘要", unavailable);
    }
  }

  private void audit(
      ResourceScope scope, String action, UUID resource, UUID school, String fields) {
    audit(scope.reader(), action, resource, school, fields);
  }

  private void audit(Actor actor, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        fields,
        RequestTrace.id());
  }

  /**
   * 结束单个报名在班关系，并同时写入退出证据（上海业务日期、退出类型、原因）。
   *
   * @return 受影响行数，调用方可据此判断在班关系是否被并发改变
   */
  private int endMembership(UUID enrollmentId, UUID classId, String leftKind, String leftReason) {
    return sql.execute(
        "update teaching.enrollment_class set active=false,left_on=?,left_kind=?,left_reason=?"
            + " where enrollment_id=? and class_id=? and active",
        clock.today(),
        leftKind,
        leftReason,
        enrollmentId,
        classId);
  }

  /** 结束整班全部在班关系，并写入共同的退出证据。 */
  private void endClassMemberships(UUID classId, String leftKind, String leftReason) {
    sql.execute(
        "update teaching.enrollment_class set active=false,left_on=?,left_kind=?,left_reason=?"
            + " where class_id=? and active",
        clock.today(),
        leftKind,
        leftReason,
        classId);
  }

  private PreassignmentView preassignmentView(UUID id, UUID tenantId) {
    var row =
        sql.fetchOne(
            "select p.id,p.enrollment_id,s.name as student_name,p.class_id,c.name as class_name,"
                + "p.note,p.status,p.version,p.created_at,p.confirmed_at,p.canceled_at"
                + " from teaching.class_preassignment p"
                + " join teaching.class c on c.id=p.class_id and c.tenant_id=p.tenant_id"
                + " join enrollment.enrollment e on e.id=p.enrollment_id and e.tenant_id=p.tenant_id"
                + " left join archive.student s on s.id=e.student_id and s.tenant_id=e.tenant_id"
                + " where p.id=? and p.tenant_id=?",
            id,
            tenantId);
    if (row == null) throw new ClassOperationConflict("PREASSIGNMENT_NOT_FOUND");
    return preassignmentView(row);
  }

  private PreassignmentView preassignmentView(Record row) {
    return new PreassignmentView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("student_name", String.class),
        row.get("class_id", UUID.class),
        row.get("class_name", String.class),
        row.get("note", String.class),
        row.get("status", String.class),
        row.get("version", Long.class),
        timestamp(row.get("created_at", java.time.OffsetDateTime.class)),
        timestamp(row.get("confirmed_at", java.time.OffsetDateTime.class)),
        timestamp(row.get("canceled_at", java.time.OffsetDateTime.class)));
  }

  private Record preassignmentRowForUpdate(UUID id, UUID tenantId) {
    var row =
        sql.fetchOne(
            "select id,school_id,enrollment_id,class_id,status,version"
                + " from teaching.class_preassignment where id=? and tenant_id=? for update",
            id,
            tenantId);
    if (row == null) throw new ClassOperationConflict("PREASSIGNMENT_NOT_FOUND");
    return row;
  }

  /** 合并预览共用的计算；人数、重复学员、容量、未消课时与可迁移课次都在这里一次算完。 */
  private ClassMergePreview buildMergePreview(Record source, Record target, UUID targetClassId) {
    var sourceId = source.get("id", UUID.class);
    var sourceSchool = source.get("school_id", UUID.class);
    var targetSchool = target.get("school_id", UUID.class);
    var sourceStatus = source.get("status", String.class);
    var targetStatus = target.get("status", String.class);
    var blockers = new ArrayList<String>();
    if (sourceId.equals(targetClassId)) blockers.add("CLASS_MERGE_SAME_CLASS");
    if (!sourceSchool.equals(targetSchool)) blockers.add("CLASS_MERGE_SCHOOL_MISMATCH");
    if (!Set.of("ACTIVE", "STARTED").contains(sourceStatus))
      blockers.add("CLASS_MERGE_SOURCE_STATUS");
    if (!Set.of("ACTIVE", "STARTED").contains(targetStatus))
      blockers.add("CLASS_MERGE_TARGET_STATUS");
    var members =
        sql.fetch(
            "select ec.enrollment_id,e.student_id,"
                + " exists(select 1 from teaching.enrollment_class t"
                + " where t.class_id=? and t.enrollment_id=ec.enrollment_id and t.active) as already_target,"
                + " exists(select 1 from teaching.enrollment_class t"
                + " join enrollment.enrollment te on te.id=t.enrollment_id and te.tenant_id=t.tenant_id"
                + " where t.class_id=? and t.active and te.student_id=e.student_id and te.id<>e.id) as duplicate"
                + " from teaching.enrollment_class ec"
                + " join enrollment.enrollment e on e.id=ec.enrollment_id and e.tenant_id=ec.tenant_id"
                + " where ec.class_id=? and ec.active order by ec.joined_on,ec.enrollment_id",
            targetClassId,
            targetClassId,
            sourceId);
    var migratable =
        members.stream()
            .filter(row -> !Boolean.TRUE.equals(row.get("already_target", Boolean.class)))
            .toList();
    if (migratable.stream()
        .anyMatch(row -> Boolean.TRUE.equals(row.get("duplicate", Boolean.class))))
      blockers.add("CLASS_MERGE_STUDENT_DUPLICATE");
    var targetMembers = target.get("member_count", Integer.class);
    var capacity = target.get("capacity", Integer.class);
    Integer remaining =
        capacity == null
            ? null
            : capacity - targetMembers - admission.reserved(targetClassId, null);
    if (remaining != null && remaining < migratable.size()) blockers.add("CLASS_MERGE_CAPACITY");
    var hoursRow =
        sql.fetchOne(
            "select coalesce(sum(greatest(e.hours - coalesce("
                + "(select sum(c.hours) from teaching.consumption c where c.enrollment_id=e.id),0),0)),0) as hours"
                + " from teaching.enrollment_class ec"
                + " join enrollment.enrollment e on e.id=ec.enrollment_id and e.tenant_id=ec.tenant_id"
                + " where ec.class_id=? and ec.active",
            sourceId);
    var unconsumed =
        hoursRow == null
            ? BigDecimal.ZERO.setScale(2)
            : hoursRow.get("hours", BigDecimal.class).setScale(2, RoundingMode.HALF_UP);
    var futureCount =
        sql.fetchOne(
                "select count(*) as total from teaching.lesson l"
                    + " where l.class_id=? and l.lesson_date>=CURRENT_DATE"
                    + " and l.status in ('DRAFT','PUBLISHED')"
                    + " and not exists (select 1 from teaching.attendance a where a.lesson_id=l.id)"
                    + " and not exists (select 1 from teaching.consumption c where c.lesson_id=l.id)",
                sourceId)
            .get("total", Long.class)
            .intValue();
    var futureLessons =
        sql.fetch(
                "select l.id,l.lesson_date,l.starts_at,l.ends_at,l.teacher_name,l.topic,l.status"
                    + " from teaching.lesson l"
                    + " where l.class_id=? and l.lesson_date>=CURRENT_DATE"
                    + " and l.status in ('DRAFT','PUBLISHED')"
                    + " and not exists (select 1 from teaching.attendance a where a.lesson_id=l.id)"
                    + " and not exists (select 1 from teaching.consumption c where c.lesson_id=l.id)"
                    + " order by l.lesson_date,l.starts_at,l.id limit 20",
                sourceId)
            .map(
                row ->
                    new MergeLessonView(
                        row.get("id", UUID.class),
                        date(row.get("lesson_date", LocalDate.class)),
                        time(row.get("starts_at", LocalTime.class)),
                        time(row.get("ends_at", LocalTime.class)),
                        row.get("teacher_name", String.class),
                        row.get("topic", String.class),
                        row.get("status", String.class)));
    return new ClassMergePreview(
        sourceId,
        source.get("name", String.class),
        sourceStatus,
        targetClassId,
        target.get("name", String.class),
        targetStatus,
        members.size(),
        targetMembers,
        capacity,
        remaining,
        migratable.size(),
        unconsumed,
        futureCount,
        futureLessons,
        futureCount,
        blockers);
  }

  /** 幂等重放从合并记录里恢复首次迁移数量；记录缺失时返回 0，避免重放触发二次迁移。 */
  private int[] mergeRecordCounts(UUID tenantId, UUID requestId) {
    var row =
        sql.fetchOne(
            "select migrated_members,migrated_lessons from teaching.class_merge"
                + " where tenant_id=? and request_id=?",
            tenantId,
            requestId);
    if (row == null) return new int[] {0, 0};
    return new int[] {
      row.get("migrated_members", Integer.class), row.get("migrated_lessons", Integer.class)
    };
  }

  private String timestamp(java.time.OffsetDateTime value) {
    return value == null ? null : value.toString();
  }

  private long expectedVersion(Long value) {
    if (value == null) throw new IllegalArgumentException("缺少版本号");
    return value;
  }

  private static String placeholders(int count) {
    return String.join(",", Collections.nCopies(count, "?"));
  }

  public boolean transferredSince(UUID id, java.time.OffsetDateTime since) {
    return sql.fetchOne(
            "select 1 from teaching.class_transfer where enrollment_id=? and created_at>=?::timestamptz limit 1",
            id,
            since)
        != null;
  }
}
