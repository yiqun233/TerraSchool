package org.teraschool.teaching.internal;

import static org.teraschool.teaching.api.TeachingQueries.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentQueries;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.EntityIdScope;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.RoomTeachingAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.*;

// 报表返回类型是 TeachingQueries 的嵌套 record，静态导入后才可裸用。

/**
 * 教务只读报表：教师本人课表与班级工作台、资源日报、学员消费、班级消费、考勤统计、综合情况。
 *
 * <p>与 TeachingService 分开，是因为这些方法只读、不写业务状态。失败语义也有限：可读学校为空时
 * 返回空集（例如教师课表），其余情况与写路径一样按权限拒绝，不做静默降级。共享的行读取与格式化 统一走 {@link TeachingLookups}。
 */
@Component
class TeachingReporting {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final EnrollmentAccess enrollments;
  private final EnrollmentQueries enrollmentQueries;
  private final StudentAccess students;
  private final TeachingLookups lookups;
  private final RoomTeachingAccess roomAccess;

  TeachingReporting(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      EnrollmentAccess enrollments,
      EnrollmentQueries enrollmentQueries,
      StudentAccess students,
      TeachingLookups lookups,
      RoomTeachingAccess roomAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.enrollments = enrollments;
    this.enrollmentQueries = enrollmentQueries;
    this.students = students;
    this.lookups = lookups;
    this.roomAccess = roomAccess;
  }

  public TeacherWorkbench myWorkbench(String fromText, String toText) {
    var from = workbenchDate(fromText);
    var to = workbenchDate(toText);
    if (to.isBefore(from) || to.isAfter(from.plusDays(92)))
      throw new IllegalArgumentException("教师课表范围不能倒置或超过 93 天");
    var scope = workbenchActor(actors::requireAction);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = workbenchActor(actors::requireActionInTransaction);
          var schoolIds = new ArrayList<>(verified.schools());
          if (schoolIds.isEmpty()) return new TeacherWorkbench(List.of(), List.of());
          var marks = String.join(",", Collections.nCopies(schoolIds.size(), "?"));
          var args = new ArrayList<Object>();
          args.add(verified.accountId());
          args.addAll(schoolIds);
          args.add(from);
          args.add(to);
          var curriculumFilters = new ArrayList<String>();
          var curriculumFilterArgs = new ArrayList<Object>();
          for (var schoolId : schoolIds) {
            var courseScope = workbenchCurriculumScope(schoolId);
            var filterArgs = new ArrayList<Object>();
            var predicate = TeachingCurriculumScope.classPredicate(courseScope, "c", filterArgs);
            curriculumFilters.add("(c.school_id=? " + predicate + ")");
            curriculumFilterArgs.add(schoolId);
            curriculumFilterArgs.addAll(filterArgs);
          }
          args.addAll(curriculumFilterArgs);
          var rows =
              sql.fetch(
                  "select l.id,l.class_id,c.school_id,c.name as class_name,cur.name as curriculum_name,"
                      + "l.lesson_date,l.starts_at,l.ends_at,l.room_id,l.room_name,l.topic,l.status,l.version,"
                      + "c.status as class_status,c.group_training "
                      + "from teaching.lesson l join teaching.class c on c.id=l.class_id "
                      + "join product.curriculum cur on cur.id=c.curriculum_id "
                      + "where l.teacher_id in (select t.id from organization.teacher t "
                      + "join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id "
                      + "where e.account_id=? and t.active and t.school_id in ("
                      + marks
                      + ")) and l.lesson_date between ? and ? "
                      + "and ("
                      + String.join(" or ", curriculumFilters)
                      + ") "
                      + "order by l.lesson_date,l.starts_at,l.id limit 1000",
                  args.toArray());
          var roomVisibility = roomVisibility(rows);
          var lessonViews =
              rows.map(
                  row ->
                      new TeacherLessonView(
                          row.get("id", UUID.class),
                          row.get("class_id", UUID.class),
                          row.get("class_name", String.class),
                          row.get("curriculum_name", String.class),
                          lookups.date(row.get("lesson_date", LocalDate.class)),
                          row.get("starts_at").toString(),
                          row.get("ends_at").toString(),
                          roomVisibility.name(
                              row.get("school_id", UUID.class),
                              row.get("room_id", UUID.class),
                              row.get("room_name", String.class)),
                          row.get("topic", String.class),
                          row.get("status", String.class),
                          row.get("version", Long.class),
                          List.of()));
          var grouped = new LinkedHashMap<UUID, TeacherClassView>();
          for (var row : rows) {
            var id = row.get("class_id", UUID.class);
            var previous = grouped.get(id);
            int count = previous == null ? 1 : previous.lessonCount() + 1;
            grouped.put(
                id,
                new TeacherClassView(
                    id,
                    row.get("class_name", String.class),
                    row.get("curriculum_name", String.class),
                    row.get("class_status", String.class),
                    Boolean.TRUE.equals(row.get("group_training", Boolean.class)),
                    count));
          }
          return new TeacherWorkbench(List.copyOf(grouped.values()), lessonViews);
        });
  }

  static Actor workbenchActor(Function<String, Actor> authorize) {
    Actor schoolReader;
    try {
      schoolReader = authorize.apply("TEACHING_READ");
    } catch (AccessDeniedException denied) {
      return authorize.apply("TEACHING_SELF_READ");
    }
    Actor personalReader;
    try {
      personalReader = authorize.apply("TEACHING_SELF_READ");
    } catch (AccessDeniedException denied) {
      return schoolReader;
    }
    var schools = new LinkedHashSet<>(schoolReader.schools());
    schools.addAll(personalReader.schools());
    return new Actor(schoolReader.accountId(), schoolReader.tenantId(), schools);
  }

  private EntityIdScope workbenchCurriculumScope(UUID schoolId) {
    EntityIdScope scope = null;
    for (var action : List.of("TEACHING_READ", "TEACHING_SELF_READ")) {
      try {
        var candidate = actors.requireCurriculumScopeInTransaction(schoolId, action, false);
        scope = scope == null ? candidate : TeachingCurriculumScope.union(scope, candidate);
      } catch (AccessDeniedException ignored) {
        // 当前账号没有该动作在此校的授权；另一个课表读取动作仍可能授权本人课表。
      }
    }
    if (scope == null) throw new AccessDeniedException("无该学校的教务读取权限");
    return scope;
  }

  private static LocalDate workbenchDate(String input) {
    try {
      if (input == null || !input.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
        throw new IllegalArgumentException("日期格式无效");
      return LocalDate.parse(input);
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("日期格式无效");
    }
  }

  public TeacherClassWorkbench myClass(UUID classId) {
    var scope = workbenchActor(actors::requireAction);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = workbenchActor(actors::requireActionInTransaction);
          var classScope =
              new ResourceScope(
                  verified.accountId(),
                  verified.tenantId(),
                  verified.schools(),
                  Set.of(),
                  Set.of());
          var classRow = lookups.requireClass(classScope, classId);
          var schoolId = classRow.get("school_id", UUID.class);
          var teacherId =
              sql.fetchOne(
                  "select t.id from organization.teacher t"
                      + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                      + " where e.account_id=? and t.school_id=? and t.active",
                  verified.accountId(),
                  schoolId);
          if (teacherId == null) throw new AccessDeniedException("当前账号未绑定该班级学校的在职教师");
          var assignedTeacherId = teacherId.get("id", UUID.class);
          var lessons =
              sql.fetch(
                  "select l.id,l.class_id,c.school_id,c.name as class_name,cur.name as curriculum_name,"
                      + "l.lesson_date,l.starts_at,l.ends_at,l.room_id,l.room_name,l.topic,l.status,l.version "
                      + "from teaching.lesson l join teaching.class c on c.id=l.class_id "
                      + "join product.curriculum cur on cur.id=c.curriculum_id "
                      + "where l.class_id=? and l.teacher_id=? "
                      + "order by l.lesson_date,l.starts_at,l.id limit 1000",
                  classId,
                  assignedTeacherId);
          if (lessons.isEmpty()) throw new AccessDeniedException("当前教师不是该班级的任课教师");
          var roomVisibility = roomVisibility(lessons);

          var memberRows =
              sql.fetch(
                  "select enrollment_id,joined_on,active from teaching.enrollment_class"
                      + " where class_id=? order by joined_on,enrollment_id",
                  classId);
          var enrollmentsInClass =
              memberRows.stream()
                  .map(row -> enrollments.require(row.get("enrollment_id", UUID.class)))
                  .toList();
          var studentNames =
              students.names(
                  enrollmentsInClass.stream()
                      .map(EnrollmentAccess.EnrollmentRef::studentId)
                      .toList());
          var members =
              memberRows.map(
                  row -> {
                    var enrollment = enrollments.require(row.get("enrollment_id", UUID.class));
                    return new ClassMemberView(
                        enrollment.id(),
                        studentNames.get(enrollment.studentId()),
                        row.get("joined_on", LocalDate.class).toString(),
                        Boolean.TRUE.equals(row.get("active", Boolean.class)) ? "ACTIVE" : "LEFT");
                  });
          var guests = lookups.makeupGuests(lessons.getValues("id", UUID.class));
          var lessonViews =
              lessons.map(
                  row ->
                      new TeacherLessonView(
                          row.get("id", UUID.class),
                          row.get("class_id", UUID.class),
                          row.get("class_name", String.class),
                          row.get("curriculum_name", String.class),
                          lookups.date(row.get("lesson_date", LocalDate.class)),
                          row.get("starts_at").toString(),
                          row.get("ends_at").toString(),
                          roomVisibility.name(
                              row.get("school_id", UUID.class),
                              row.get("room_id", UUID.class),
                              row.get("room_name", String.class)),
                          row.get("topic", String.class),
                          row.get("status", String.class),
                          row.get("version", Long.class),
                          guests.getOrDefault(row.get("id", UUID.class), List.of())));
          var classInfo =
              new TeacherClassView(
                  classId,
                  classRow.get("name", String.class),
                  classRow.get("curriculum_name", String.class),
                  classRow.get("status", String.class),
                  Boolean.TRUE.equals(classRow.get("group_training", Boolean.class)),
                  lessonViews.size());
          return new TeacherClassWorkbench(
              classInfo, members, lessonViews, canRecordAttendance(schoolId));
        });
  }

  private boolean canRecordAttendance(UUID schoolId) {
    try {
      return actors.requireActionInTransaction("ATTENDANCE_RECORD").schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private record RoomVisibility(Map<UUID, Set<UUID>> visibleRooms, Set<UUID> unlinkedNamesVisible) {
    String name(UUID schoolId, UUID roomId, String roomName) {
      if (roomName == null) return null;
      if (roomId == null) return unlinkedNamesVisible.contains(schoolId) ? roomName : null;
      return visibleRooms.getOrDefault(schoolId, Set.of()).contains(roomId) ? roomName : null;
    }
  }

  private RoomVisibility roomVisibility(Collection<? extends org.jooq.Record> rows) {
    var idsBySchool = new LinkedHashMap<UUID, List<UUID>>();
    var unlinkedSchools = new LinkedHashSet<UUID>();
    for (var row : rows) {
      var schoolId = row.get("school_id", UUID.class);
      var roomId = row.get("room_id", UUID.class);
      if (roomId != null)
        idsBySchool.computeIfAbsent(schoolId, ignored -> new ArrayList<>()).add(roomId);
      else if (row.get("room_name", String.class) != null) unlinkedSchools.add(schoolId);
    }
    var visibleRooms = new HashMap<UUID, Set<UUID>>();
    idsBySchool.forEach(
        (schoolId, ids) -> visibleRooms.put(schoolId, roomAccess.visibleRoomIds(schoolId, ids)));
    var visibleUnlinkedSchools = new HashSet<UUID>();
    for (var schoolId : unlinkedSchools)
      if (roomAccess.visibleUnlinkedName(schoolId)) visibleUnlinkedSchools.add(schoolId);
    return new RoomVisibility(visibleRooms, visibleUnlinkedSchools);
  }

  public DailyResourceSchedule dailyResourceSchedule(
      UUID schoolId, String dayText, int page, int pageSize, UUID classId) {
    var scope = actors.requireResourceScope("TEACHING");
    if (page < 0 || page > 100_000 || pageSize < 1 || pageSize > 200)
      throw new IllegalArgumentException("资源日报分页参数超出范围");
    var day = workbenchDate(dayText);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          lookups.requireReadable(verified, schoolId);
          var curriculumScope = curriculumReadScope(schoolId);
          var totalsArgs = TeachingCurriculumScope.baseArguments(schoolId, day, classId, classId);
          var curriculumPredicate =
              TeachingCurriculumScope.classPredicate(curriculumScope, "c", totalsArgs);
          var rowsArgs = TeachingCurriculumScope.baseArguments(schoolId, day, classId, classId);
          TeachingCurriculumScope.classPredicate(curriculumScope, "c", rowsArgs);
          rowsArgs.add(pageSize);
          rowsArgs.add((long) page * pageSize);
          var totals =
              sql.fetchOne(
                  "select count(*) as total,count(*) filter (where l.teacher_id is null) as missing_teacher,"
                      + "count(*) filter (where l.room_id is null) as missing_room"
                      + " from teaching.occupied_lesson l join teaching.class c on c.id=l.class_id"
                      + " where c.school_id=? and l.lesson_date=? and (cast(? as uuid) is null or c.id=?)"
                      + curriculumPredicate,
                  totalsArgs.toArray());
          var rows =
              sql.fetch(
                  "select l.id,c.name as class_name,l.lesson_date,l.starts_at,l.ends_at,"
                      + "coalesce(t.name,l.teacher_name) as teacher_name,coalesce(r.name,l.room_name) as room_name,"
                      + "l.topic,l.status,l.teacher_id,l.room_id,l.clash_flags,c.school_id"
                      + " from teaching.occupied_lesson l"
                      + " join teaching.class c on c.id=l.class_id"
                      + " left join organization.teacher t on t.id=l.teacher_id"
                      + " left join organization.room r on r.id=l.room_id"
                      + " where c.school_id=? and l.lesson_date=? and (cast(? as uuid) is null or c.id=?)"
                      + curriculumPredicate
                      + " order by l.starts_at,c.name,l.id limit ? offset ?",
                  rowsArgs.toArray());
          var roomVisibility = roomVisibility(rows);
          var slots =
              rows.map(
                  row ->
                      new ResourceScheduleSlot(
                          row.get("id", UUID.class),
                          row.get("class_name", String.class),
                          lookups.date(row.get("lesson_date", LocalDate.class)),
                          row.get("starts_at").toString(),
                          row.get("ends_at").toString(),
                          row.get("teacher_name", String.class),
                          roomVisibility.name(
                              row.get("school_id", UUID.class),
                              row.get("room_id", UUID.class),
                              row.get("room_name", String.class)),
                          row.get("topic", String.class),
                          row.get("status", String.class),
                          row.get("clash_flags", String.class)));
          return new DailyResourceSchedule(
              day.toString(),
              slots,
              totals.get("missing_teacher", Long.class).intValue(),
              totals.get("missing_room", Long.class).intValue(),
              totals.get("total", Long.class),
              page,
              pageSize);
        });
  }

  public StudentConsumptionPage studentConsumption(
      UUID schoolId,
      String fromText,
      String toText,
      UUID studentId,
      UUID enrollmentId,
      UUID classId,
      Integer settlementMode,
      int page,
      int size) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    var range = consumptionRange(fromText, toText);
    var teachingScope = actors.requireResourceScope("TEACHING");
    var fundsActor = actors.requireAction("FUNDS_READ");
    var reportActor = actors.requireAction("FINANCE_REPORT_READ");
    if (!teachingScope.tenantId().equals(fundsActor.tenantId())
        || !teachingScope.tenantId().equals(reportActor.tenantId())
        || !teachingScope.readableSchoolIds().contains(schoolId)
        || !fundsActor.schools().contains(schoolId)
        || !reportActor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校学员消费报表权限");
    return tx.execute(
        teachingScope.tenantId(),
        () -> {
          requireConsumptionReportScopeInTransaction(schoolId);
          return consumptionPage(
              schoolId,
              range,
              new EnrollmentQueries.ConsumptionFilter(
                  studentId, enrollmentId, classId, settlementMode),
              page,
              size);
        });
  }

  /**
   * 学员消费汇总：按报名、学员、结算方式或消费月份分组，逐组给出人数、报名数和各类消费金额。
   *
   * <p>月份分组按五类组件的发生月份切桶，因此同一条报名会出现在多个月份行里；其余分组按报名整体归属， 没有区间内消费的报名仍保留一行零值，保证「汇总合计 = 明细合计」。
   */
  public StudentConsumptionSummary studentConsumptionSummary(
      UUID schoolId, String fromText, String toText, String groupByText) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var range = consumptionRange(fromText, toText);
    var groupBy = consumptionGrouping(groupByText);
    var teachingScope = actors.requireResourceScope("TEACHING");
    var fundsActor = actors.requireAction("FUNDS_READ");
    var reportActor = actors.requireAction("FINANCE_REPORT_READ");
    if (!teachingScope.tenantId().equals(fundsActor.tenantId())
        || !teachingScope.tenantId().equals(reportActor.tenantId())
        || !teachingScope.readableSchoolIds().contains(schoolId)
        || !fundsActor.schools().contains(schoolId)
        || !reportActor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校学员消费报表权限");
    return tx.execute(
        teachingScope.tenantId(),
        () -> {
          requireConsumptionReportScopeInTransaction(schoolId);
          return consumptionSummary(schoolId, range, groupBy);
        });
  }

  /** 学员消费明细 CSV：翻页取数保证与明细接口同口径，超过 5000 行按导出上限拒绝。 */
  public String exportStudentConsumptionCsv(
      UUID schoolId,
      String fromText,
      String toText,
      UUID studentId,
      UUID enrollmentId,
      UUID classId,
      Integer settlementMode) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var range = consumptionRange(fromText, toText);
    var teachingScope = actors.requireResourceScope("TEACHING");
    var fundsActor = actors.requireAction("FUNDS_READ");
    var reportActor = actors.requireAction("FINANCE_REPORT_READ");
    if (!teachingScope.tenantId().equals(fundsActor.tenantId())
        || !teachingScope.tenantId().equals(reportActor.tenantId())
        || !teachingScope.readableSchoolIds().contains(schoolId)
        || !fundsActor.schools().contains(schoolId)
        || !reportActor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校学员消费报表权限");
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          teachingScope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            requireConsumptionReportScopeInTransaction(schoolId);
            var filter =
                new EnrollmentQueries.ConsumptionFilter(
                    studentId, enrollmentId, classId, settlementMode);
            var csv = new StringBuilder("\ufeff");
            csv.append("学员,报名编号,报名状态,结算方式,应收,已退金额,课次消费金额,")
                .append("课次消费课时,服务费消费金额,额外消费金额,差额,净消费合计,")
                .append("剩余课时,剩余应收\r\n");
            var rows = 0;
            for (var page = 0; ; page++) {
              var items = consumptionPage(schoolId, range, filter, page, 100).items();
              if (items.isEmpty()) break;
              CsvExport.requireComplete(rows + items.size());
              for (var item : items) {
                csv.append(CsvExport.cell(item.studentName()))
                    .append(',')
                    .append(CsvExport.cell(item.enrollmentId().toString()))
                    .append(',')
                    .append(CsvExport.cell(item.enrollmentStatus()))
                    .append(',')
                    .append(item.settlementMode())
                    .append(',')
                    .append(item.price())
                    .append(',')
                    .append(item.refundedAmount())
                    .append(',')
                    .append(item.consumedAmount())
                    .append(',')
                    .append(item.consumedHours())
                    .append(',')
                    .append(item.serviceFeeAmount())
                    .append(',')
                    .append(item.extraAmount())
                    .append(',')
                    .append(item.differenceAmount())
                    .append(',')
                    .append(item.netConsumption())
                    .append(',')
                    .append(item.remainingHours())
                    .append(',')
                    .append(item.remainingReceivable())
                    .append("\r\n");
              }
              rows += items.size();
            }
            auditTeachingExport(verified, schoolId, "CONSUMPTION_EXPORTED", "rows=" + rows);
            return csv.toString();
          });
    }
  }

  /** 学员消费汇总 CSV：表头与汇总接口一致，末行是全校合计。 */
  public String exportStudentConsumptionSummaryCsv(
      UUID schoolId, String fromText, String toText, String groupByText) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var range = consumptionRange(fromText, toText);
    var groupBy = consumptionGrouping(groupByText);
    var teachingScope = actors.requireResourceScope("TEACHING");
    var fundsActor = actors.requireAction("FUNDS_READ");
    var reportActor = actors.requireAction("FINANCE_REPORT_READ");
    if (!teachingScope.tenantId().equals(fundsActor.tenantId())
        || !teachingScope.tenantId().equals(reportActor.tenantId())
        || !teachingScope.readableSchoolIds().contains(schoolId)
        || !fundsActor.schools().contains(schoolId)
        || !reportActor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校学员消费报表权限");
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          teachingScope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            requireConsumptionReportScopeInTransaction(schoolId);
            var summary = consumptionSummary(schoolId, range, groupBy);
            var csv = new StringBuilder("\ufeff");
            csv.append("分组,人数,报名数,课次消费课时,课次消费金额,服务费消费金额,").append("额外消费金额,已退金额,差额,净消费合计\r\n");
            CsvExport.requireComplete(summary.rows().size() + 1);
            for (var row : summary.rows()) appendSummaryCsvRow(csv, row);
            appendSummaryCsvRow(csv, summary.total());
            auditTeachingExport(
                verified,
                schoolId,
                "CONSUMPTION_SUMMARY_EXPORTED",
                "group_by=" + summary.groupBy() + ";rows=" + summary.rows().size());
            return csv.toString();
          });
    }
  }

  private static void appendSummaryCsvRow(StringBuilder csv, StudentConsumptionSummaryRow row) {
    csv.append(CsvExport.cell(row.groupLabel()))
        .append(',')
        .append(row.studentCount())
        .append(',')
        .append(row.enrollmentCount())
        .append(',')
        .append(row.consumedHours())
        .append(',')
        .append(row.lessonAmount())
        .append(',')
        .append(row.serviceFeeAmount())
        .append(',')
        .append(row.extraAmount())
        .append(',')
        .append(row.refundedAmount())
        .append(',')
        .append(row.differenceAmount())
        .append(',')
        .append(row.netConsumption())
        .append("\r\n");
  }

  /** 事务内复核：教务学校范围、资金读取、学员消费报表动作三签一致，否则拒绝。 */
  private void requireConsumptionReportScopeInTransaction(UUID schoolId) {
    var teachingScope = actors.requireResourceScopeInTransaction("TEACHING");
    var fundsActor = actors.requireActionInTransaction("FUNDS_READ");
    var reportActor = actors.requireActionInTransaction("FINANCE_REPORT_READ");
    if (!teachingScope.readableSchoolIds().contains(schoolId)
        || !fundsActor.schools().contains(schoolId)
        || !reportActor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校学员消费报表权限");
  }

  private StudentConsumptionPage consumptionPage(
      UUID schoolId,
      ConsumptionRange range,
      EnrollmentQueries.ConsumptionFilter filter,
      int page,
      int size) {
    var curriculumScope = curriculumReadScope(schoolId);
    var allowedCurricula =
        curriculumScope.unrestricted() ? null : curriculumScope.ids().stream().sorted().toList();
    var bases = enrollmentQueries.consumptionBase(schoolId, allowedCurricula, filter, page, size);
    var enrollmentIds =
        bases.items().stream().map(EnrollmentQueries.ConsumptionBase::enrollmentId).toList();
    var totals = consumptionTotals(schoolId, range, enrollmentIds);
    // 剩余课时与剩余应收是时点余额，不能因为查询区间变窄而变小，因此另按全量事件再聚合一次。
    var balances = consumptionTotals(schoolId, new ConsumptionRange(null, null), enrollmentIds);
    var studentIds =
        bases.items().stream().map(EnrollmentQueries.ConsumptionBase::studentId).toList();
    var studentNames = students.names(studentIds);
    var items =
        bases.items().stream()
            .map(
                base ->
                    consumptionRow(
                        base,
                        totals.get(base.enrollmentId()),
                        balances.get(base.enrollmentId()),
                        studentNames))
            .toList();
    return new StudentConsumptionPage(items, bases.page(), bases.size(), bases.total());
  }

  /**
   * 组装明细行：净消费合计把课次、服务费、额外和带符号差额相加；剩余应收再扣掉已退回学员的钱。
   *
   * <p>剩余课时沿用「已购 − 已消费 − 已取消」，与既有报名对账口径一致。
   */
  private StudentConsumptionRow consumptionRow(
      EnrollmentQueries.ConsumptionBase base,
      ConsumptionTotals totals,
      ConsumptionTotals balance,
      Map<UUID, String> studentNames) {
    var amounts = totals == null ? ConsumptionTotals.EMPTY : totals;
    var balanceAmounts = balance == null ? ConsumptionTotals.EMPTY : balance;
    var net =
        amounts
            .lessonAmount()
            .add(amounts.serviceFee())
            .add(amounts.extra())
            .add(amounts.difference());
    var balanceNet =
        balanceAmounts
            .lessonAmount()
            .add(balanceAmounts.serviceFee())
            .add(balanceAmounts.extra())
            .add(balanceAmounts.difference());
    var remainingHours =
        new BigDecimal(base.purchasedHours())
            .subtract(balanceAmounts.hours())
            .subtract(new BigDecimal(base.cancelledHours()));
    var remainingReceivable =
        new BigDecimal(base.price()).subtract(balanceAmounts.refunded()).subtract(balanceNet);
    return new StudentConsumptionRow(
        base.enrollmentId(),
        base.studentId(),
        studentNames.getOrDefault(base.studentId(), ""),
        base.status(),
        base.settlementMode(),
        base.price(),
        base.purchasedHours(),
        lookups.hours(amounts.hours()),
        lookups.money(amounts.lessonAmount()),
        base.cancelledHours(),
        lookups.hours(remainingHours),
        lookups.money(amounts.refunded()),
        lookups.money(amounts.serviceFee()),
        lookups.money(amounts.extra()),
        lookups.money(amounts.difference()),
        lookups.money(net),
        lookups.money(remainingReceivable));
  }

  private Map<UUID, ConsumptionTotals> consumptionTotals(
      UUID schoolId, ConsumptionRange range, List<UUID> enrollmentIds) {
    var totals = new HashMap<UUID, ConsumptionTotals>();
    if (enrollmentIds.isEmpty()) return totals;
    var arguments = new ArrayList<Object>();
    var cte = consumptionEventCte(schoolId, range, enrollmentIds, arguments);
    var rows =
        sql.fetch(
            cte
                + " select enrollment_id,coalesce(sum(hours),0) as consumed_hours,"
                + "coalesce(sum(lesson_amount),0) as lesson_amount,"
                + "coalesce(sum(service_fee),0) as service_fee,"
                + "coalesce(sum(extra),0) as extra,"
                + "coalesce(sum(difference),0) as difference,"
                + "coalesce(sum(refunded),0) as refunded from events group by enrollment_id",
            arguments.toArray());
    for (var row : rows)
      totals.put(
          row.get("enrollment_id", UUID.class),
          new ConsumptionTotals(
              row.get("consumed_hours", BigDecimal.class),
              row.get("lesson_amount", BigDecimal.class),
              row.get("service_fee", BigDecimal.class),
              row.get("extra", BigDecimal.class),
              row.get("difference", BigDecimal.class),
              row.get("refunded", BigDecimal.class)));
    return totals;
  }

  /**
   * 公共 CTE：先把学校（含教学项目范围）内的报名取出，再把五类金额事件按各自发生日展开。
   *
   * <p>发生日归属：课次消费取课次日期（期初消耗退化为 opening_occurred_on），服务费取 consumed_on， 额外消费取
   * occurred_on，差额取台账期间首日，现金退款取 Asia/Shanghai 支付日期。日期参数追加在 enrollmentIds 之后，调用方必须按此顺序补参。
   */
  private String consumptionEventCte(
      UUID schoolId, ConsumptionRange range, List<UUID> enrollmentIds, List<Object> arguments) {
    var curriculumScope = curriculumReadScope(schoolId);
    arguments.add(schoolId);
    var scopePredicate = new StringBuilder();
    if (!curriculumScope.unrestricted()) {
      var ids = curriculumScope.ids().stream().sorted().toList();
      if (ids.isEmpty()) {
        scopePredicate.append(" and false");
      } else {
        var marks = String.join(",", Collections.nCopies(ids.size(), "?"));
        scopePredicate
            .append(" and exists(select 1 from enrollment.enrollment_course visible_course")
            .append(" where visible_course.enrollment_id=e.id and visible_course.curriculum_id")
            .append(" in (")
            .append(marks)
            .append(")) and not exists(select 1 from enrollment.enrollment_course hidden_course")
            .append(" where hidden_course.enrollment_id=e.id")
            .append(" and hidden_course.curriculum_id not in (")
            .append(marks)
            .append("))");
        arguments.addAll(ids);
        arguments.addAll(ids);
      }
    }
    if (enrollmentIds != null) {
      var marks = String.join(",", Collections.nCopies(enrollmentIds.size(), "?"));
      scopePredicate.append(" and e.id in (").append(marks).append(")");
      arguments.addAll(enrollmentIds);
    }
    var datePredicate = new StringBuilder();
    if (range.from() != null) {
      datePredicate.append(" and occurred_on >= ?");
      arguments.add(range.from());
    }
    if (range.to() != null) {
      datePredicate.append(" and occurred_on <= ?");
      arguments.add(range.to());
    }
    return "with scoped as (select e.id as enrollment_id,e.student_id,e.settlement_mode"
        + " from enrollment.enrollment e where e.school_id=?"
        + scopePredicate
        + "), events as (select * from ("
        + "select sc.enrollment_id,sc.student_id,sc.settlement_mode,"
        + "coalesce(l.lesson_date,c.opening_occurred_on) as occurred_on,c.hours as hours,"
        + "c.amount as lesson_amount,0::numeric as service_fee,0::numeric as extra,"
        + "0::numeric as difference,0::numeric as refunded"
        + " from scoped sc join teaching.consumption c on c.enrollment_id=sc.enrollment_id"
        + " left join teaching.lesson l on l.id=c.lesson_id"
        + " union all select sc.enrollment_id,sc.student_id,sc.settlement_mode,s.consumed_on,"
        + "0::numeric,0::numeric,s.amount,0::numeric,0::numeric,0::numeric"
        + " from scoped sc join enrollment.service_fee_consumption s"
        + " on s.enrollment_id=sc.enrollment_id where s.status='APPROVED'"
        + " union all select sc.enrollment_id,sc.student_id,sc.settlement_mode,x.occurred_on,"
        + "0::numeric,0::numeric,0::numeric,x.amount,0::numeric,0::numeric"
        + " from scoped sc join enrollment.extra_consumption x"
        + " on x.enrollment_id=sc.enrollment_id where x.status='APPROVED'"
        + " union all select sc.enrollment_id,sc.student_id,sc.settlement_mode,"
        + "to_date(d.period || '-01','YYYY-MM-DD'),0::numeric,0::numeric,0::numeric,0::numeric,"
        + "d.amount_delta,0::numeric from scoped sc join finance.difference_ledger d"
        + " on d.enrollment_id=sc.enrollment_id where d.status='APPROVED'"
        + " union all select sc.enrollment_id,sc.student_id,sc.settlement_mode,"
        + "(r.paid_at at time zone 'Asia/Shanghai')::date,0::numeric,0::numeric,0::numeric,"
        + "0::numeric,0::numeric,r.amount from scoped sc join funds.cash_refund r"
        + " on r.enrollment_id=sc.enrollment_id where r.status='PAID'"
        + ") raw where true"
        + datePredicate
        + ")";
  }

  private static String perEnrollmentCte() {
    return ", per_enrollment as (select s.enrollment_id,s.student_id,s.settlement_mode,"
        + "coalesce(sum(ev.hours),0) as hours_,"
        + "coalesce(sum(ev.lesson_amount),0) as lesson_amount,"
        + "coalesce(sum(ev.service_fee),0) as service_fee,"
        + "coalesce(sum(ev.extra),0) as extra,"
        + "coalesce(sum(ev.refunded),0) as refunded,"
        + "coalesce(sum(ev.difference),0) as difference"
        + " from scoped s left join events ev on ev.enrollment_id=s.enrollment_id"
        + " group by s.enrollment_id,s.student_id,s.settlement_mode)";
  }

  private static String summaryAggregates() {
    return " count(distinct student_id) as student_count,"
        + " count(distinct enrollment_id) as enrollment_count,"
        + " coalesce(sum(hours_),0) as consumed_hours,"
        + " coalesce(sum(lesson_amount),0) as lesson_amount,"
        + " coalesce(sum(service_fee),0) as service_fee,"
        + " coalesce(sum(extra),0) as extra,"
        + " coalesce(sum(refunded),0) as refunded,"
        + " coalesce(sum(difference),0) as difference from per_enrollment";
  }

  private StudentConsumptionSummary consumptionSummary(
      UUID schoolId, ConsumptionRange range, String groupBy) {
    var rowArguments = new ArrayList<Object>();
    var rowsSql = consumptionSummaryRowsSql(schoolId, range, groupBy, rowArguments);
    var rows = sql.fetch(rowsSql, rowArguments.toArray()).map(row -> summaryRow(row));
    var totalArguments = new ArrayList<Object>();
    var totalSql = consumptionSummaryTotalSql(schoolId, range, groupBy, totalArguments);
    var total = summaryRow(sql.fetchOne(totalSql, totalArguments.toArray()));
    return new StudentConsumptionSummary(
        range.from() == null ? null : range.from().toString(),
        range.to() == null ? null : range.to().toString(),
        groupBy,
        rows,
        total);
  }

  private String consumptionSummaryRowsSql(
      UUID schoolId, ConsumptionRange range, String groupBy, List<Object> arguments) {
    var cte = consumptionEventCte(schoolId, range, null, arguments);
    if (groupBy.equals("MONTH"))
      return cte
          + " select to_char(occurred_on,'YYYY-MM') as group_key,"
          + " to_char(occurred_on,'YYYY-MM') as group_label,"
          + " count(distinct student_id) as student_count,"
          + " count(distinct enrollment_id) as enrollment_count,"
          + " coalesce(sum(hours),0) as consumed_hours,"
          + " coalesce(sum(lesson_amount),0) as lesson_amount,"
          + " coalesce(sum(service_fee),0) as service_fee,"
          + " coalesce(sum(extra),0) as extra,"
          + " coalesce(sum(refunded),0) as refunded,"
          + " coalesce(sum(difference),0) as difference"
          + " from events where occurred_on is not null group by 1 order by 1";
    if (groupBy.equals("MODE"))
      return cte
          + perEnrollmentCte()
          + " select per_enrollment.settlement_mode::text as group_key,"
          + " case per_enrollment.settlement_mode"
          + " when 0 then '自动' when 1 then '平均价格' when 2 then '课程匹配'"
          + " when 3 then '完全匹配' when 4 then '平均价格·退课时后实际费用'"
          + " when 5 then '完全匹配·退课时后实际费用'"
          + " else '模式' || per_enrollment.settlement_mode end as group_label,"
          + summaryAggregates()
          + " group by 1,2 order by 1";
    if (groupBy.equals("STUDENT"))
      return cte
          + perEnrollmentCte()
          + " select per_enrollment.student_id::text as group_key,"
          + " coalesce(student.name,'') as group_label,"
          + summaryAggregates()
          + " left join archive.student student on student.id=per_enrollment.student_id"
          + " group by 1,2 order by 2,1";
    return cte
        + perEnrollmentCte()
        + " select per_enrollment.enrollment_id::text as group_key,"
        + " coalesce(student.name,'') || ' / '"
        + " || left(per_enrollment.enrollment_id::text,8) as group_label,"
        + summaryAggregates()
        + " left join archive.student student on student.id=per_enrollment.student_id"
        + " group by 1,2 order by 2,1";
  }

  private String consumptionSummaryTotalSql(
      UUID schoolId, ConsumptionRange range, String groupBy, List<Object> arguments) {
    var cte = consumptionEventCte(schoolId, range, null, arguments);
    if (groupBy.equals("MONTH"))
      return cte
          + " select 'TOTAL' as group_key,'合计' as group_label,"
          + " count(distinct student_id) as student_count,"
          + " count(distinct enrollment_id) as enrollment_count,"
          + " coalesce(sum(hours),0) as consumed_hours,"
          + " coalesce(sum(lesson_amount),0) as lesson_amount,"
          + " coalesce(sum(service_fee),0) as service_fee,"
          + " coalesce(sum(extra),0) as extra,"
          + " coalesce(sum(refunded),0) as refunded,"
          + " coalesce(sum(difference),0) as difference"
          + " from events where occurred_on is not null";
    return cte
        + perEnrollmentCte()
        + " select 'TOTAL' as group_key,'合计' as group_label,"
        + summaryAggregates();
  }

  private StudentConsumptionSummaryRow summaryRow(org.jooq.Record row) {
    var hours = row.get("consumed_hours", BigDecimal.class);
    var lesson = row.get("lesson_amount", BigDecimal.class);
    var serviceFee = row.get("service_fee", BigDecimal.class);
    var extra = row.get("extra", BigDecimal.class);
    var refunded = row.get("refunded", BigDecimal.class);
    var difference = row.get("difference", BigDecimal.class);
    return new StudentConsumptionSummaryRow(
        row.get("group_key", String.class),
        row.get("group_label", String.class),
        row.get("student_count", Long.class),
        row.get("enrollment_count", Long.class),
        lookups.hours(hours),
        lookups.money(lesson),
        lookups.money(serviceFee),
        lookups.money(extra),
        lookups.money(refunded),
        lookups.money(difference),
        lookups.money(lesson.add(serviceFee).add(extra).add(difference)));
  }

  private void auditTeachingExport(
      ResourceScope scope, UUID schoolId, String action, String changedFields) {
    sql.execute(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,"
            + "changed_fields,trace_id) values (?,?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        action,
        schoolId,
        schoolId,
        changedFields,
        RequestTrace.id());
  }

  private static ConsumptionRange consumptionRange(String fromText, String toText) {
    var from = fromText == null || fromText.isBlank() ? null : workbenchDate(fromText);
    var to = toText == null || toText.isBlank() ? null : workbenchDate(toText);
    if (from != null && to != null && to.isBefore(from))
      throw new IllegalArgumentException("结束日期不能早于起始日期");
    return new ConsumptionRange(from, to);
  }

  private static String consumptionGrouping(String input) {
    var value =
        input == null || input.isBlank() ? "ENROLLMENT" : input.trim().toUpperCase(Locale.ROOT);
    if (!value.equals("ENROLLMENT")
        && !value.equals("STUDENT")
        && !value.equals("MODE")
        && !value.equals("MONTH"))
      throw new IllegalArgumentException("分组维度须为 ENROLLMENT、STUDENT、MODE 或 MONTH");
    return value;
  }

  private record ConsumptionRange(LocalDate from, LocalDate to) {}

  private record ConsumptionTotals(
      BigDecimal hours,
      BigDecimal lessonAmount,
      BigDecimal serviceFee,
      BigDecimal extra,
      BigDecimal difference,
      BigDecimal refunded) {
    private static final ConsumptionTotals EMPTY =
        new ConsumptionTotals(
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO);
  }

  public ClassConsumptionReport classConsumptionReport(
      UUID schoolId, String fromText, String toText) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var from = workbenchDate(fromText);
    var to = workbenchDate(toText);
    if (to.isBefore(from) || to.isAfter(from.plusDays(30)))
      throw new IllegalArgumentException("班级课次消费日期范围须为 1 至 31 天");
    var teachingScope = actors.requireResourceScope("TEACHING");
    var enrollmentScope = actors.requireResourceScope("ENROLLMENT");
    var fundsActor = actors.requireAction("FUNDS_READ");
    if (!teachingScope.tenantId().equals(enrollmentScope.tenantId())
        || !teachingScope.tenantId().equals(fundsActor.tenantId())
        || !teachingScope.readableSchoolIds().contains(schoolId)
        || !enrollmentScope.readableSchoolIds().contains(schoolId)
        || !fundsActor.schools().contains(schoolId))
      throw new AccessDeniedException("需要报名、教务和资金的学校读取权限");
    return tx.execute(
        teachingScope.tenantId(),
        () -> {
          var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
          var verifiedEnrollment = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var verifiedFunds = actors.requireActionInTransaction("FUNDS_READ");
          if (!verifiedTeaching.readableSchoolIds().contains(schoolId)
              || !verifiedEnrollment.readableSchoolIds().contains(schoolId)
              || !verifiedFunds.schools().contains(schoolId))
            throw new AccessDeniedException("需要报名、教务和资金的学校读取权限");
          var args = TeachingCurriculumScope.baseArguments(schoolId, from, to);
          var curriculumPredicate =
              TeachingCurriculumScope.classPredicate(curriculumReadScope(schoolId), "c", args);
          var rows =
              sql.fetch(
                  "select c.id as class_id,c.name as class_name,count(distinct l.id) as lesson_count,"
                      + "coalesce(sum(x.hours),0) as consumed_hours,coalesce(sum(x.amount),0) as consumed_amount"
                      + " from teaching.consumption x"
                      + " join teaching.lesson l on l.id=x.lesson_id and l.tenant_id=x.tenant_id"
                      + " join teaching.class c on c.id=l.class_id and c.tenant_id=l.tenant_id"
                      + " where c.school_id=? and l.lesson_date between ? and ?"
                      + curriculumPredicate
                      + " group by c.id,c.name order by c.name,c.id limit 5001",
                  args.toArray());
          org.teraschool.platform.api.CsvExport.requireComplete(rows.size());
          return new ClassConsumptionReport(
              from.toString(),
              to.toString(),
              rows.map(
                  row ->
                      new ClassConsumptionRow(
                          row.get("class_id", UUID.class),
                          row.get("class_name", String.class),
                          row.get("lesson_count", Long.class),
                          lookups.hours(row.get("consumed_hours", BigDecimal.class)),
                          lookups.money(row.get("consumed_amount", BigDecimal.class)))));
        });
  }

  public AttendanceReport attendanceReport(
      UUID schoolId, String fromText, String toText, String requestedReasonCode) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var from = workbenchDate(fromText);
    var to = workbenchDate(toText);
    if (to.isBefore(from) || to.isAfter(from.plusDays(30)))
      throw new IllegalArgumentException("考勤报表日期范围须为 1 至 31 天");
    var reasonCode =
        requestedReasonCode == null || requestedReasonCode.isBlank()
            ? null
            : requestedReasonCode.strip();
    if (reasonCode != null && !reasonCode.matches("[A-Z][A-Z0-9_]{0,63}"))
      throw new IllegalArgumentException("考勤原因筛选代码无效");
    var scope = actors.requireResourceScope("TEACHING");
    lookups.requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          lookups.requireReadable(verified, schoolId);
          var args =
              TeachingCurriculumScope.baseArguments(schoolId, from, to, reasonCode, reasonCode);
          var curriculumPredicate =
              TeachingCurriculumScope.classPredicate(curriculumReadScope(schoolId), "c", args);
          var rows =
              sql.fetch(
                  "select l.id,c.name as class_name,l.lesson_date,l.starts_at,l.ends_at,l.status,"
                      + "count(a.enrollment_id) filter (where a.status='PRESENT') as present,"
                      + "count(a.enrollment_id) filter (where a.status='LATE') as late,"
                      + "count(a.enrollment_id) filter (where a.status='PARTIAL') as partial,"
                      + "count(a.enrollment_id) filter (where a.status='ABSENT') as absent,"
                      + "count(a.enrollment_id) filter (where a.status='LEAVE') as leave,"
                      + "count(a.enrollment_id) as recorded,"
                      + "coalesce(max(reason_summary.reason_summary),'') as reason_summary "
                      + "from teaching.lesson l"
                      + " join teaching.class c on c.id=l.class_id"
                      + " left join teaching.effective_attendance a on a.lesson_id=l.id"
                      + " left join lateral (select string_agg(reason_count.reason_label_snapshot"
                      + " || '（' || reason_count.reason_total || '）','、' order by reason_count.reason_label_snapshot)"
                      + " as reason_summary from (select reason_code,reason_label_snapshot,count(*) as reason_total"
                      + " from teaching.effective_attendance where lesson_id=l.id and reason_code is not null"
                      + " group by reason_code,reason_label_snapshot) reason_count) reason_summary on true"
                      + " where c.school_id=? and l.lesson_date between ? and ?"
                      + " and (cast(? as text) is null or exists (select 1 from teaching.effective_attendance reason_filter"
                      + " where reason_filter.lesson_id=l.id and reason_filter.reason_code=cast(? as text)))"
                      + curriculumPredicate
                      + " group by l.id,c.name order by l.lesson_date,l.starts_at,c.name,l.id",
                  args.toArray());
          return new AttendanceReport(
              from.toString(),
              to.toString(),
              rows.map(
                  row ->
                      new LessonAttendanceSummary(
                          row.get("id", UUID.class),
                          row.get("class_name", String.class),
                          lookups.date(row.get("lesson_date", LocalDate.class)),
                          row.get("starts_at").toString(),
                          row.get("ends_at").toString(),
                          row.get("status", String.class),
                          row.get("present", Long.class),
                          row.get("late", Long.class),
                          row.get("partial", Long.class),
                          row.get("absent", Long.class),
                          row.get("leave", Long.class),
                          row.get("recorded", Long.class),
                          row.get("reason_summary", String.class))));
        });
  }

  public TeachingOverviewReport teachingOverviewReport(
      UUID schoolId, String fromText, String toText) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var from = workbenchDate(fromText);
    var to = workbenchDate(toText);
    if (to.isBefore(from) || to.isAfter(from.plusDays(30)))
      throw new IllegalArgumentException("教务综合情况日期范围须为 1 至 31 天");
    var scope = actors.requireResourceScope("TEACHING");
    lookups.requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          lookups.requireReadable(verified, schoolId);
          var classArgs = TeachingCurriculumScope.baseArguments(schoolId);
          var classPredicate =
              TeachingCurriculumScope.classPredicate(curriculumReadScope(schoolId), "c", classArgs);
          var classes =
              sql.fetchOne(
                  "select count(*) filter (where status='ACTIVE') as active,"
                      + "count(*) filter (where status='CLOSED') as closed,"
                      + "count(*) filter (where status='CANCELLED') as cancelled "
                      + "from teaching.class c where c.school_id=?"
                      + classPredicate,
                  classArgs.toArray());
          var lessonArgs = TeachingCurriculumScope.baseArguments(schoolId, from, to);
          var lessonPredicate =
              TeachingCurriculumScope.classPredicate(
                  curriculumReadScope(schoolId), "c", lessonArgs);
          var lessons =
              sql.fetchOne(
                  "select count(l.id) as total,"
                      + "count(l.id) filter (where l.status='DRAFT') as draft,"
                      + "count(l.id) filter (where l.status='PUBLISHED') as published,"
                      + "count(l.id) filter (where l.status='CONFIRMED') as confirmed,"
                      + "count(l.id) filter (where l.status='CLOSED') as closed "
                      + "from teaching.lesson l join teaching.class c on c.id=l.class_id "
                      + "where c.school_id=? and l.lesson_date between ? and ?"
                      + lessonPredicate,
                  lessonArgs.toArray());
          var attendanceArgs = TeachingCurriculumScope.baseArguments(schoolId, from, to);
          var attendancePredicate =
              TeachingCurriculumScope.classPredicate(
                  curriculumReadScope(schoolId), "c", attendanceArgs);
          var attendance =
              sql.fetchOne(
                  "select count(a.enrollment_id) filter (where a.status='PRESENT') as present,"
                      + "count(a.enrollment_id) filter (where a.status='LATE') as late,"
                      + "count(a.enrollment_id) filter (where a.status='PARTIAL') as partial,"
                      + "count(a.enrollment_id) filter (where a.status='ABSENT') as absent,"
                      + "count(a.enrollment_id) filter (where a.status='LEAVE') as leave,"
                      + "count(a.enrollment_id) as recorded "
                      + "from teaching.effective_attendance a join teaching.lesson l on l.id=a.lesson_id "
                      + "join teaching.class c on c.id=l.class_id "
                      + "where c.school_id=? and l.lesson_date between ? and ?"
                      + attendancePredicate,
                  attendanceArgs.toArray());
          return new TeachingOverviewReport(
              from.toString(),
              to.toString(),
              classes.get("active", Long.class),
              classes.get("closed", Long.class),
              classes.get("cancelled", Long.class),
              lessons.get("total", Long.class),
              lessons.get("draft", Long.class),
              lessons.get("published", Long.class),
              lessons.get("confirmed", Long.class),
              lessons.get("closed", Long.class),
              attendance.get("present", Long.class),
              attendance.get("late", Long.class),
              attendance.get("partial", Long.class),
              attendance.get("absent", Long.class),
              attendance.get("leave", Long.class),
              attendance.get("recorded", Long.class));
        });
  }

  // ------------------------------------------------------------------
  // 教师报表：教师业绩、教师工作量与每日安排（J06-01 / J09-01 / J10-01）
  // ------------------------------------------------------------------

  private static final int TEACHER_REPORT_MAX_DAYS = 366;

  /**
   * 教师业绩：课次、课时、去重学员数、出勤率、课消金额与活动酬劳。
   *
   * <p>口径：课次只算已发布之后的状态（排除 DRAFT 与 CANCELLED）；课消金额按课次归属教师；
   * 出勤率分母是已登记的有效考勤（PRESENT/LATE/PARTIAL/ABSENT），请假与未登记不计入； 去重学员数是该教师区间内所授课班级当前在班 enrollments 的去重数。
   */
  public TeacherAchievementReport teacherAchievementReport(
      UUID schoolId, String fromText, String toText, UUID teacherId) {
    var range = teacherReportRange(schoolId, fromText, toText, "教师业绩");
    var scope = actors.requireAction("TEACHER_REPORT_READ");
    if (!scope.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的教师报表权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TEACHER_REPORT_READ");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的教师报表权限");
          var curriculumScope =
              actors.requireCurriculumScopeInTransaction(schoolId, "TEACHER_REPORT_READ", false);
          if (teacherId != null) requireReportTeacher(schoolId, teacherId);
          return achievementRows(verified, schoolId, range, teacherId, curriculumScope);
        });
  }

  public List<TeacherAchievementRow> myAchievements(String from, String to) {
    var scope = workbenchActor(actors::requireAction);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = workbenchActor(actors::requireActionInTransaction);
          var result = new ArrayList<TeacherAchievementRow>();
          for (var school : verified.schools()) {
            var range = teacherReportRange(school, from, to, "本人业绩");
            var teachers =
                sql.fetch(
                    "select t.id from organization.teacher t join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id where t.school_id=? and t.active and e.account_id=? order by t.id",
                    school,
                    verified.accountId());
            for (var teacher : teachers)
              result.addAll(
                  achievementRows(
                          verified,
                          school,
                          range,
                          teacher.get("id", UUID.class),
                          workbenchCurriculumScope(school))
                      .teachers());
          }
          return List.copyOf(result);
        });
  }

  private TeacherAchievementReport achievementRows(
      Actor verified,
      UUID schoolId,
      TeacherReportRange range,
      UUID teacherId,
      EntityIdScope curriculumScope) {
    var lessonArgs = TeachingCurriculumScope.baseArguments();
    var lessonFilter =
        teacherLessonFilter(
            schoolId, range.from(), range.to(), teacherId, curriculumScope, lessonArgs);
    var lessons =
        sql.fetch(
            "select coalesce(l.actual_teacher_id,l.teacher_id) as teacher_id,"
                + "case when coalesce(l.actual_teacher_id,l.teacher_id) is null then '未关联教师' else coalesce(max(t.name),max(coalesce(l.actual_teacher_name,l.teacher_name)),'未指定教师') end as teacher_name,"
                + "count(distinct l.id) as lesson_count,"
                + "coalesce(sum(l.hours),0) as lesson_hours"
                + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                + " left join organization.teacher t on t.id=coalesce(l.actual_teacher_id,l.teacher_id)"
                + lessonFilter
                + " group by coalesce(l.actual_teacher_id,l.teacher_id)",
            lessonArgs.toArray());
    var studentArgs = TeachingCurriculumScope.baseArguments();
    var studentFilter =
        teacherLessonFilter(
            schoolId, range.from(), range.to(), teacherId, curriculumScope, studentArgs);
    var students =
        sql.fetch(
            "select coalesce(l.actual_teacher_id,l.teacher_id) as teacher_id,count(distinct ec.enrollment_id) as students"
                + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                + " join teaching.enrollment_class ec"
                + " on ec.tenant_id=l.tenant_id and ec.class_id=l.class_id and ec.active"
                + studentFilter
                + " group by coalesce(l.actual_teacher_id,l.teacher_id)",
            studentArgs.toArray());
    var attendanceArgs = TeachingCurriculumScope.baseArguments();
    var attendanceFilter =
        teacherLessonFilter(
            schoolId, range.from(), range.to(), teacherId, curriculumScope, attendanceArgs);
    var attendance =
        sql.fetch(
            "select coalesce(l.actual_teacher_id,l.teacher_id) as teacher_id,"
                + "count(a.enrollment_id) filter (where a.status in ('PRESENT','LATE'))"
                + " as present_count,"
                + "count(a.enrollment_id) filter"
                + " (where a.status in ('PRESENT','LATE','PARTIAL','ABSENT')) as recorded_count"
                + " from teaching.effective_attendance a"
                + " join teaching.lesson l on l.id=a.lesson_id"
                + " join teaching.class c on c.id=l.class_id"
                + attendanceFilter
                + " group by coalesce(l.actual_teacher_id,l.teacher_id)",
            attendanceArgs.toArray());
    var consumptionArgs = TeachingCurriculumScope.baseArguments();
    var consumptionFilter =
        teacherLessonFilter(
            schoolId, range.from(), range.to(), teacherId, curriculumScope, consumptionArgs);
    var consumption =
        sql.fetch(
            "select coalesce(l.actual_teacher_id,l.teacher_id) as teacher_id,coalesce(sum(x.amount),0) as amount"
                + " from teaching.consumption x"
                + " join teaching.lesson l on l.id=x.lesson_id and l.tenant_id=x.tenant_id"
                + " join teaching.class c on c.id=l.class_id"
                + consumptionFilter
                + " group by coalesce(l.actual_teacher_id,l.teacher_id)",
            consumptionArgs.toArray());
    var activity =
        sql.fetch(
            "select a.teacher_id as teacher_id,"
                + "coalesce(max(t.name),'未指定教师') as teacher_name,"
                + "coalesce(sum(a.pay_amount),0) as pay"
                + " from teaching.teacher_activity a"
                + " left join organization.teacher t on t.id=a.teacher_id"
                + " where a.school_id=? and a.activity_date between ? and ?"
                + " and a.status='RECORDED'"
                + " and (cast(? as uuid) is null or a.teacher_id=cast(? as uuid))"
                + " group by a.teacher_id",
            schoolId,
            range.from(),
            range.to(),
            teacherId,
            teacherId);
    var names = new LinkedHashMap<UUID, String>();
    var lessonCounts = new HashMap<UUID, Long>();
    var lessonHours = new HashMap<UUID, BigDecimal>();
    for (var row : lessons) {
      var id = row.get("teacher_id", UUID.class);
      names.putIfAbsent(id, row.get("teacher_name", String.class));
      lessonCounts.put(id, row.get("lesson_count", Long.class));
      lessonHours.put(id, row.get("lesson_hours", BigDecimal.class));
    }
    var studentCounts = new HashMap<UUID, Long>();
    for (var row : students)
      studentCounts.put(row.get("teacher_id", UUID.class), row.get("students", Long.class));
    var presentCounts = new HashMap<UUID, Long>();
    var recordedCounts = new HashMap<UUID, Long>();
    for (var row : attendance) {
      var id = row.get("teacher_id", UUID.class);
      presentCounts.put(id, row.get("present_count", Long.class));
      recordedCounts.put(id, row.get("recorded_count", Long.class));
    }
    var consumptionAmounts = new HashMap<UUID, BigDecimal>();
    for (var row : consumption)
      consumptionAmounts.put(
          row.get("teacher_id", UUID.class), row.get("amount", BigDecimal.class));
    var activityPay = new HashMap<UUID, BigDecimal>();
    for (var row : activity) {
      var id = row.get("teacher_id", UUID.class);
      names.putIfAbsent(id, row.get("teacher_name", String.class));
      activityPay.put(id, row.get("pay", BigDecimal.class));
    }
    var teacherIds = new LinkedHashSet<UUID>(names.keySet());
    teacherIds.addAll(studentCounts.keySet());
    teacherIds.addAll(presentCounts.keySet());
    teacherIds.addAll(consumptionAmounts.keySet());
    var teachers = new ArrayList<TeacherAchievementRow>();
    for (var id : teacherIds) {
      var present = presentCounts.getOrDefault(id, 0L);
      var recorded = recordedCounts.getOrDefault(id, 0L);
      teachers.add(
          new TeacherAchievementRow(
              id,
              names.getOrDefault(id, "未指定教师"),
              lessonCounts.getOrDefault(id, 0L),
              lookups.hours(lessonHours.getOrDefault(id, BigDecimal.ZERO)),
              studentCounts.getOrDefault(id, 0L),
              present,
              recorded,
              attendanceRate(present, recorded),
              lookups.money(consumptionAmounts.getOrDefault(id, BigDecimal.ZERO)),
              lookups.money(activityPay.getOrDefault(id, BigDecimal.ZERO))));
    }
    teachers.sort(achievementOrder());
    auditTeacherReport(
        verified,
        schoolId,
        "TEACHER_REPORT_QUERIED",
        "TEACHER_ACHIEVEMENT",
        teachers.size(),
        range.from(),
        range.to());
    return new TeacherAchievementReport(range.from().toString(), range.to().toString(), teachers);
  }

  /**
   * 教师工作量：课次、课时、活动时长、活动酬劳与已批准请假时长。
   *
   * <p>请假口径：只取 APPROVED 且与查询区间相交的部分；整日/跨天假按每天 8 小时计， 半天假（填了起止时间且当天开始结束）按起止时间差计。活动只取 RECORDED，时长按分钟。
   */
  public TeacherWorkloadReport teacherWorkloadReport(
      UUID schoolId, String fromText, String toText, UUID teacherId) {
    var range = teacherReportRange(schoolId, fromText, toText, "教师工作量");
    var scope = actors.requireAction("TEACHER_REPORT_READ");
    if (!scope.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的教师报表权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TEACHER_REPORT_READ");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的教师报表权限");
          var curriculumScope =
              actors.requireCurriculumScopeInTransaction(schoolId, "TEACHER_REPORT_READ", false);
          if (teacherId != null) requireReportTeacher(schoolId, teacherId);
          var lessonArgs = TeachingCurriculumScope.baseArguments();
          var lessonFilter =
              teacherLessonFilter(
                  schoolId, range.from(), range.to(), teacherId, curriculumScope, lessonArgs);
          var lessons =
              sql.fetch(
                  "select coalesce(l.actual_teacher_id,l.teacher_id) as teacher_id,"
                      + "case when coalesce(l.actual_teacher_id,l.teacher_id) is null then '未关联教师' else coalesce(max(t.name),max(coalesce(l.actual_teacher_name,l.teacher_name)),'未指定教师') end as teacher_name,"
                      + "count(distinct l.id) as lesson_count,"
                      + "coalesce(sum(l.hours),0) as lesson_hours"
                      + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                      + " left join organization.teacher t on t.id=coalesce(l.actual_teacher_id,l.teacher_id)"
                      + lessonFilter
                      + " group by coalesce(l.actual_teacher_id,l.teacher_id)",
                  lessonArgs.toArray());
          var activities =
              sql.fetch(
                  "select a.teacher_id as teacher_id,"
                      + "coalesce(max(t.name),'未指定教师') as teacher_name,"
                      + "coalesce(sum(round(extract(epoch from (a.ends_at-a.starts_at))/60)::bigint),0)"
                      + "::bigint as activity_minutes,"
                      + "coalesce(sum(a.pay_amount),0) as activity_pay"
                      + " from teaching.teacher_activity a"
                      + " left join organization.teacher t on t.id=a.teacher_id"
                      + " where a.school_id=? and a.activity_date between ? and ?"
                      + " and a.status='RECORDED'"
                      + " and (cast(? as uuid) is null or a.teacher_id=cast(? as uuid))"
                      + " group by a.teacher_id",
                  schoolId,
                  range.from(),
                  range.to(),
                  teacherId,
                  teacherId);
          var leave =
              sql.fetch(
                  "select r.teacher_id as teacher_id,"
                      + "coalesce(max(t.name),'未指定教师') as teacher_name,"
                      + "round(coalesce(sum(case when r.starts_at is not null then"
                      + " round(extract(epoch from (r.ends_at-r.starts_at))/3600.0,2)"
                      + " else 8*(least(r.ends_on,cast(? as date))"
                      + "-greatest(r.starts_on,cast(? as date))+1) end),0),2) as leave_hours"
                      + " from teaching.teacher_leave_request r"
                      + " left join organization.teacher t on t.id=r.teacher_id"
                      + " where r.school_id=? and r.status='APPROVED'"
                      + " and r.starts_on<=cast(? as date) and r.ends_on>=cast(? as date)"
                      + " and (cast(? as uuid) is null or r.teacher_id=cast(? as uuid))"
                      + " group by r.teacher_id",
                  range.to(),
                  range.from(),
                  schoolId,
                  range.to(),
                  range.from(),
                  teacherId,
                  teacherId);
          var names = new LinkedHashMap<UUID, String>();
          var lessonCounts = new HashMap<UUID, Long>();
          var lessonHours = new HashMap<UUID, BigDecimal>();
          for (var row : lessons) {
            var id = row.get("teacher_id", UUID.class);
            names.putIfAbsent(id, row.get("teacher_name", String.class));
            lessonCounts.put(id, row.get("lesson_count", Long.class));
            lessonHours.put(id, row.get("lesson_hours", BigDecimal.class));
          }
          var activityMinutes = new HashMap<UUID, Long>();
          var activityPay = new HashMap<UUID, BigDecimal>();
          for (var row : activities) {
            var id = row.get("teacher_id", UUID.class);
            names.putIfAbsent(id, row.get("teacher_name", String.class));
            activityMinutes.put(id, row.get("activity_minutes", Long.class));
            activityPay.put(id, row.get("activity_pay", BigDecimal.class));
          }
          var leaveHours = new HashMap<UUID, BigDecimal>();
          for (var row : leave) {
            var id = row.get("teacher_id", UUID.class);
            names.putIfAbsent(id, row.get("teacher_name", String.class));
            leaveHours.put(id, row.get("leave_hours", BigDecimal.class));
          }
          var teachers = new ArrayList<TeacherWorkloadRow>();
          for (var id : names.keySet()) {
            teachers.add(
                new TeacherWorkloadRow(
                    id,
                    names.getOrDefault(id, "未指定教师"),
                    lessonCounts.getOrDefault(id, 0L),
                    lookups.hours(lessonHours.getOrDefault(id, BigDecimal.ZERO)),
                    activityMinutes.getOrDefault(id, 0L),
                    lookups.money(activityPay.getOrDefault(id, BigDecimal.ZERO)),
                    lookups.hours(leaveHours.getOrDefault(id, BigDecimal.ZERO))));
          }
          teachers.sort(workloadOrder());
          auditTeacherReport(
              verified,
              schoolId,
              "TEACHER_REPORT_QUERIED",
              "TEACHER_WORKLOAD",
              teachers.size(),
              range.from(),
              range.to());
          return new TeacherWorkloadReport(
              range.from().toString(), range.to().toString(), teachers);
        });
  }

  /** 某一天的教师安排：逐节课的时间、班级、教室、状态与在班学员数。 */
  public TeacherDailySchedule teacherDailySchedule(
      UUID schoolId,
      String dayText,
      UUID teacherId,
      boolean includeActivity,
      boolean includeLeave) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var day = workbenchDate(dayText);
    var scope = actors.requireAction("TEACHER_REPORT_READ");
    if (!scope.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的教师报表权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TEACHER_REPORT_READ");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的教师报表权限");
          var curriculumScope =
              actors.requireCurriculumScopeInTransaction(schoolId, "TEACHER_REPORT_READ", false);
          if (teacherId != null) requireReportTeacher(schoolId, teacherId);
          var lessons =
              teacherDayRows(
                  schoolId, day, teacherId, curriculumScope, includeActivity, includeLeave);
          var teacherKeys = new HashSet<UUID>();
          for (var lesson : lessons)
            if (lesson.teacherId() != null) teacherKeys.add(lesson.teacherId());
          auditTeacherReport(
              verified,
              schoolId,
              "TEACHER_REPORT_QUERIED",
              "TEACHER_DAILY",
              lessons.size(),
              day,
              day);
          return new TeacherDailySchedule(
              day.toString(), lessons, teacherKeys.size(), lessons.size());
        });
  }

  /** 每日安排 CSV：UTF-8 BOM、防公式注入、单次最多 5000 行，导出写审计。 */
  public String exportTeacherDailyCsv(
      UUID schoolId,
      String dayText,
      UUID teacherId,
      boolean includeActivity,
      boolean includeLeave) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var day = workbenchDate(dayText);
    var scope = actors.requireAction("TEACHER_REPORT_EXPORT");
    if (!scope.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的教师报表导出权限");
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("TEACHER_REPORT_EXPORT");
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的教师报表导出权限");
            var curriculumScope =
                actors.requireCurriculumScopeInTransaction(
                    schoolId, "TEACHER_REPORT_EXPORT", false);
            if (teacherId != null) requireReportTeacher(schoolId, teacherId);
            var lessons =
                teacherDayRows(
                    schoolId, day, teacherId, curriculumScope, includeActivity, includeLeave);
            CsvExport.requireComplete(lessons.size());
            var csv = new StringBuilder("\ufeff");
            csv.append("日期,开始时间,结束时间,教师,班级,教室,状态,学员数\r\n");
            for (var lesson : lessons)
              csv.append(CsvExport.cell(day.toString()))
                  .append(',')
                  .append(CsvExport.cell(lesson.startsAt()))
                  .append(',')
                  .append(CsvExport.cell(lesson.endsAt()))
                  .append(',')
                  .append(CsvExport.cell(lesson.teacherName()))
                  .append(',')
                  .append(CsvExport.cell(lesson.className()))
                  .append(',')
                  .append(CsvExport.cell(lesson.roomName()))
                  .append(',')
                  .append(CsvExport.cell(lesson.status()))
                  .append(',')
                  .append(lesson.students())
                  .append("\r\n");
            auditTeacherReport(
                verified,
                schoolId,
                "TEACHER_REPORT_EXPORTED",
                "TEACHER_DAILY",
                lessons.size(),
                day,
                day);
            return csv.toString();
          });
    }
  }

  private List<TeacherDailyLesson> teacherDayRows(
      UUID schoolId,
      LocalDate day,
      UUID teacherId,
      EntityIdScope curriculumScope,
      boolean includeActivity,
      boolean includeLeave) {
    var rows = new ArrayList<>(teacherDailyLessons(schoolId, day, teacherId, curriculumScope));
    if (!includeActivity && !includeLeave) return rows;
    // 与工作量报表共享活动、休假范围。仅返回占用时间，不展示休假原因或活动酬劳。
    var extras =
        sql.fetch(
            "select a.id,a.teacher_id,t.name,a.starts_at,a.ends_at,'ACTIVITY' as kind from teaching.teacher_activity a join organization.teacher t on t.id=a.teacher_id and t.tenant_id=a.tenant_id"
                + " where ? and a.school_id=? and a.activity_date=? and a.status='RECORDED' and (?::uuid is null or a.teacher_id=?::uuid)"
                + " union all select r.id,r.teacher_id,t.name,r.starts_at,r.ends_at,'LEAVE' as kind from teaching.teacher_leave_request r join organization.teacher t on t.id=r.teacher_id and t.tenant_id=r.tenant_id"
                + " where ? and r.school_id=? and ? between r.starts_on and r.ends_on and r.status='APPROVED' and (?::uuid is null or r.teacher_id=?::uuid) order by id",
            includeActivity,
            schoolId,
            day,
            teacherId,
            teacherId,
            includeLeave,
            schoolId,
            day,
            teacherId,
            teacherId);
    for (var e : extras) {
      var type = e.get("kind", String.class);
      var start = e.get("starts_at", LocalTime.class);
      var end = e.get("ends_at", LocalTime.class);
      rows.add(
          new TeacherDailyLesson(
              e.get("id", UUID.class),
              e.get("teacher_id", UUID.class),
              e.get("name", String.class),
              "LEAVE".equals(type) ? "教师休假" : "教师活动",
              null,
              start == null ? "全天" : lookups.time(start),
              end == null ? "" : lookups.time(end),
              type,
              0));
    }
    rows.sort(java.util.Comparator.comparing(e -> "全天".equals(e.startsAt()) ? "" : e.startsAt()));
    return rows;
  }

  private List<TeacherDailyLesson> teacherDailyLessons(
      UUID schoolId, LocalDate day, UUID teacherId, EntityIdScope curriculumScope) {
    var args = TeachingCurriculumScope.baseArguments();
    var filter = teacherDayFilter(schoolId, day, teacherId, curriculumScope, args);
    var rows =
        sql.fetch(
            "select l.id,coalesce(l.actual_teacher_id,l.teacher_id) as teacher_id,"
                + "coalesce(t.name,coalesce(l.actual_teacher_name,l.teacher_name),'未指定教师') as teacher_name,"
                + "c.name as class_name,coalesce(l.actual_room_id,l.room_id) as room_id,coalesce(l.actual_room_name,l.room_name) as room_name,l.starts_at,l.ends_at,l.status,"
                + "c.school_id,"
                + "(select count(*) from teaching.enrollment_class ec"
                + " where ec.tenant_id=l.tenant_id and ec.class_id=l.class_id and ec.active)"
                + " as students"
                + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                + " left join organization.teacher t on t.id=coalesce(l.actual_teacher_id,l.teacher_id)"
                + filter
                + " order by l.starts_at,c.name,l.id",
            args.toArray());
    var roomVisibility = roomVisibility(rows);
    return rows.map(
        row ->
            new TeacherDailyLesson(
                row.get("id", UUID.class),
                row.get("teacher_id", UUID.class),
                row.get("teacher_name", String.class),
                row.get("class_name", String.class),
                roomVisibility.name(
                    row.get("school_id", UUID.class),
                    row.get("room_id", UUID.class),
                    row.get("room_name", String.class)),
                lookups.time(row.get("starts_at", LocalTime.class)),
                lookups.time(row.get("ends_at", LocalTime.class)),
                row.get("status", String.class),
                row.get("students", Long.class)));
  }

  /**
   * 教师报表区间：日期格式沿用教务口径，跨度 1—366 天（含首尾）。
   *
   * <p>366 而不是 365：跨闰年的一整年也要能一次查完。
   */
  private static TeacherReportRange teacherReportRange(
      UUID schoolId, String fromText, String toText, String label) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var from = workbenchDate(fromText);
    var to = workbenchDate(toText);
    if (to.isBefore(from) || to.isAfter(from.plusDays(TEACHER_REPORT_MAX_DAYS - 1)))
      throw new IllegalArgumentException(label + "日期范围须为 1 至 " + TEACHER_REPORT_MAX_DAYS + " 天");
    return new TeacherReportRange(from, to);
  }

  /** 区间内教师课次的公共谓词；参数顺序与 SQL 中的占位符一致。 */
  private static String teacherLessonFilter(
      UUID schoolId,
      LocalDate from,
      LocalDate to,
      UUID teacherId,
      EntityIdScope curriculumScope,
      List<Object> args) {
    args.add(schoolId);
    args.add(from);
    args.add(to);
    args.add(teacherId);
    args.add(teacherId);
    var curriculumArgs = new ArrayList<Object>();
    var curriculum = TeachingCurriculumScope.classPredicate(curriculumScope, "c", curriculumArgs);
    args.addAll(curriculumArgs);
    return " where c.school_id=? and l.lesson_date between ? and ?"
        + " and l.status in ('PUBLISHED','CONFIRMED','CLOSED')"
        + " and (cast(? as uuid) is null or coalesce(l.actual_teacher_id,l.teacher_id)=cast(? as uuid))"
        + curriculum;
  }

  /** 单日教师安排的公共谓词；参数顺序与 SQL 中的占位符一致。 */
  private static String teacherDayFilter(
      UUID schoolId,
      LocalDate day,
      UUID teacherId,
      EntityIdScope curriculumScope,
      List<Object> args) {
    args.add(schoolId);
    args.add(day);
    args.add(teacherId);
    args.add(teacherId);
    var curriculumArgs = new ArrayList<Object>();
    var curriculum = TeachingCurriculumScope.classPredicate(curriculumScope, "c", curriculumArgs);
    args.addAll(curriculumArgs);
    return " where c.school_id=? and l.lesson_date=?"
        + " and l.status in ('PUBLISHED','CONFIRMED','CLOSED')"
        + " and (cast(? as uuid) is null or coalesce(l.actual_teacher_id,l.teacher_id)=cast(? as uuid))"
        + curriculum;
  }

  /** 教师筛选必须是本校在职教师，避免用任意 UUID 探到别的学校。 */
  private void requireReportTeacher(UUID schoolId, UUID teacherId) {
    var found =
        sql.fetchOne(
            "select 1 from organization.teacher where school_id=? and id=? and active",
            schoolId,
            teacherId);
    if (found == null) throw new IllegalArgumentException("教师不存在或不属于该学校");
  }

  /** 出勤率：PRESENT+LATE 占有效考勤的百分比，两位小数；无有效考勤记 0.00。 */
  private static String attendanceRate(long present, long recorded) {
    if (recorded == 0) return "0.00";
    return BigDecimal.valueOf(present)
        .multiply(BigDecimal.valueOf(100))
        .divide(BigDecimal.valueOf(recorded), 2, java.math.RoundingMode.HALF_UP)
        .toPlainString();
  }

  private static Comparator<TeacherAchievementRow> achievementOrder() {
    return Comparator.comparing((TeacherAchievementRow row) -> row.teacherId() == null)
        .thenComparing(TeacherAchievementRow::teacherName, Comparator.nullsLast(String::compareTo))
        .thenComparing(row -> row.teacherId() == null ? "" : row.teacherId().toString());
  }

  private static Comparator<TeacherWorkloadRow> workloadOrder() {
    return Comparator.comparing((TeacherWorkloadRow row) -> row.teacherId() == null)
        .thenComparing(TeacherWorkloadRow::teacherName, Comparator.nullsLast(String::compareTo))
        .thenComparing(row -> row.teacherId() == null ? "" : row.teacherId().toString());
  }

  /** 教师报表查询与导出留痕：与统计报表共用 audit.query_event 的动作集合。 */
  private void auditTeacherReport(
      Actor scope,
      UUID schoolId,
      String action,
      String domain,
      long rows,
      LocalDate from,
      LocalDate to) {
    sql.execute(
        "insert into audit.query_event"
            + " (tenant_id,actor_id,school_id,action,domain,row_count,range_from,range_to,trace_id)"
            + " values (?,?,?,?,?,?,?::date::timestamptz,?::date::timestamptz,?)",
        scope.tenantId(),
        scope.accountId(),
        schoolId,
        action,
        domain,
        rows,
        from.toString(),
        to.toString(),
        Optional.ofNullable(RequestTrace.id()).orElseGet(UUID::randomUUID));
  }

  private record TeacherReportRange(LocalDate from, LocalDate to) {}

  private EntityIdScope curriculumReadScope(UUID schoolId) {
    try {
      return actors.requireCurriculumScopeInTransaction(schoolId, "TEACHING_READ", false);
    } catch (AccessDeniedException noSchoolRead) {
      return actors.requireCurriculumScopeInTransaction(schoolId, "TEACHING_SELF_READ", false);
    }
  }
}
