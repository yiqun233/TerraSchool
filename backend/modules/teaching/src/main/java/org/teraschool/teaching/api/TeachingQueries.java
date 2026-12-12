package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

public interface TeachingQueries {
  record TeacherClassView(
      UUID id,
      String name,
      String curriculumName,
      String status,
      boolean groupTraining,
      int lessonCount) {}

  record TeacherLessonView(
      UUID id,
      UUID classId,
      String className,
      String curriculumName,
      String lessonDate,
      String startsAt,
      String endsAt,
      String roomName,
      String topic,
      String status,
      long version,
      List<ClassMemberView> makeupGuests) {}

  record TeacherWorkbench(List<TeacherClassView> classes, List<TeacherLessonView> lessons) {}

  record TeacherClassWorkbench(
      TeacherClassView classInfo,
      List<ClassMemberView> members,
      List<TeacherLessonView> lessons,
      boolean canRecordAttendance) {
    public TeacherClassWorkbench {
      members = List.copyOf(members);
      lessons = List.copyOf(lessons);
    }
  }

  record ResourceScheduleSlot(
      UUID lessonId,
      String className,
      String lessonDate,
      String startsAt,
      String endsAt,
      String teacherName,
      String roomName,
      String topic,
      String status,
      String clashFlags) {}

  record DailyResourceSchedule(
      String day,
      List<ResourceScheduleSlot> lessons,
      int missingTeacher,
      int missingRoom,
      long total,
      int page,
      int pageSize) {
    public DailyResourceSchedule {
      lessons = List.copyOf(lessons);
    }
  }

  /**
   * 学员消费明细的一行。
   *
   * <p>金额一律是十进制字符串、课时一位小数，缺数据返回 "0.00" 而不是 null，前端无需再补空值判断。 净消费合计 = 课次 + 服务费 + 额外 +
   * 差额；差额本身带符号（课时更正可能冲减消费）。 剩余应收 = 应收 − 已退 − 净消费合计：已退回学员的钱不能再算应收。
   */
  record StudentConsumptionRow(
      UUID enrollmentId,
      UUID studentId,
      String studentName,
      String enrollmentStatus,
      int settlementMode,
      String price,
      String purchasedHours,
      String consumedHours,
      String consumedAmount,
      String cancelledHours,
      String remainingHours,
      String refundedAmount,
      String serviceFeeAmount,
      String extraAmount,
      String differenceAmount,
      String netConsumption,
      String remainingReceivable) {}

  record StudentConsumptionPage(List<StudentConsumptionRow> items, int page, int size, long total) {
    public StudentConsumptionPage {
      items = List.copyOf(items);
    }
  }

  /** 消费汇总的一行；groupKey 是分组键（报名/学员 UUID、结算方式序号或 YYYY-MM），total 行 groupKey 为 "TOTAL"。 */
  record StudentConsumptionSummaryRow(
      String groupKey,
      String groupLabel,
      long studentCount,
      long enrollmentCount,
      String consumedHours,
      String lessonAmount,
      String serviceFeeAmount,
      String extraAmount,
      String refundedAmount,
      String differenceAmount,
      String netConsumption) {}

  record StudentConsumptionSummary(
      String from,
      String to,
      String groupBy,
      List<StudentConsumptionSummaryRow> rows,
      StudentConsumptionSummaryRow total) {
    public StudentConsumptionSummary {
      rows = List.copyOf(rows);
    }
  }

  record ClassConsumptionRow(
      UUID classId,
      String className,
      long lessonCount,
      String consumedHours,
      String consumedAmount) {}

  record ClassConsumptionReport(String from, String to, List<ClassConsumptionRow> classes) {
    public ClassConsumptionReport {
      classes = List.copyOf(classes);
    }
  }

  record LessonAttendanceSummary(
      UUID lessonId,
      String className,
      String lessonDate,
      String startsAt,
      String endsAt,
      String lessonStatus,
      long present,
      long late,
      long partial,
      long absent,
      long leave,
      long recorded,
      String reasonSummary) {
    public LessonAttendanceSummary(
        UUID lessonId,
        String className,
        String lessonDate,
        String startsAt,
        String endsAt,
        String lessonStatus,
        long present,
        long late,
        long partial,
        long absent,
        long leave,
        long recorded) {
      this(
          lessonId,
          className,
          lessonDate,
          startsAt,
          endsAt,
          lessonStatus,
          present,
          late,
          partial,
          absent,
          leave,
          recorded,
          "");
    }
  }

  record AttendanceReport(String from, String to, List<LessonAttendanceSummary> lessons) {
    public AttendanceReport {
      lessons = List.copyOf(lessons);
    }
  }

  record TeachingOverviewReport(
      String from,
      String to,
      long activeClasses,
      long closedClasses,
      long cancelledClasses,
      long lessons,
      long draftLessons,
      long publishedLessons,
      long confirmedLessons,
      long closedLessons,
      long present,
      long late,
      long partial,
      long absent,
      long leave,
      long recorded) {}

  TeachingCapabilities capabilities();

  /** 当前账号绑定的教师在明确日期区间内的课表及所授班级。 */
  TeacherWorkbench myWorkbench(String from, String to);

  /** 当前账号绑定的教师仅能查看本人实际任教班级的名册与课次。 */
  TeacherClassWorkbench myClass(UUID classId);

  default DailyResourceSchedule dailyResourceSchedule(
      UUID schoolId, String day, int page, int pageSize) {
    return dailyResourceSchedule(schoolId, day, page, pageSize, null);
  }

  DailyResourceSchedule dailyResourceSchedule(
      UUID schoolId, String day, int page, int pageSize, UUID classId);

  /** 教师/学员视角的周课表：行按 teacher|student 聚合，列由前端按日期铺。 */
  List<TimetableGroupRow> timetableRows(UUID schoolId, String from, String to, String view);

  /**
   * 学员消费明细：学校范围内逐报名的累计消费、退款、差额与剩余课时/应收。
   *
   * <p>日期区间按各组件的发生日归属（课次消费取课次日期，服务费/额外取各自发生日，差额取台账期间首日， 退款取 Asia/Shanghai
   * 的支付日期）；不传日期即全部历史。需教务、资金与学生消费报表三类权限。
   */
  StudentConsumptionPage studentConsumption(
      UUID schoolId,
      String from,
      String to,
      UUID studentId,
      UUID enrollmentId,
      UUID classId,
      Integer settlementMode,
      int page,
      int size);

  default StudentConsumptionPage studentConsumption(UUID schoolId, int page, int size) {
    return studentConsumption(schoolId, null, null, null, null, null, null, page, size);
  }

  /** 学员消费汇总：groupBy 取 ENROLLMENT、STUDENT、MODE 或 MONTH，末行合计由 total 字段给出。 */
  StudentConsumptionSummary studentConsumptionSummary(
      UUID schoolId, String from, String to, String groupBy);

  /** 学员消费明细 CSV：UTF-8 BOM、防公式注入、单次最多 5000 行，导出写审计。 */
  String exportStudentConsumptionCsv(
      UUID schoolId,
      String from,
      String to,
      UUID studentId,
      UUID enrollmentId,
      UUID classId,
      Integer settlementMode);

  /** 学员消费汇总 CSV：内容与汇总接口一致，末行合计，导出写审计。 */
  String exportStudentConsumptionSummaryCsv(UUID schoolId, String from, String to, String groupBy);

  /** 按课次日期和班级汇总已固化课次消费；金额是消费额，不代表现金实收或班级收入。 */
  ClassConsumptionReport classConsumptionReport(UUID schoolId, String from, String to);

  /** 学校范围按课次和日期汇总已登记考勤；未登记课次的各状态计数为 0。 */
  AttendanceReport attendanceReport(UUID schoolId, String from, String to, String reasonCode);

  default AttendanceReport attendanceReport(UUID schoolId, String from, String to) {
    return attendanceReport(schoolId, from, to, null);
  }

  /** 当前班级状态快照及指定课次日期范围的课次/考勤状态候选汇总。 */
  TeachingOverviewReport teachingOverviewReport(UUID schoolId, String from, String to);

  List<ClassView> classes(UUID schoolId);

  /** 班级开设的课程及各自课时/价格；主课程来自 teaching.class.curriculum_id。 */
  List<ClassCurriculumView> classCurricula(UUID classId);

  /** 指定时段的可选教师，按班级所属学校与课程过滤，并标注占用原因。 */
  List<TeacherOption> teacherOptions(
      UUID classId, String day, String startsAt, String endsAt, UUID curriculumId);

  /** 指定时段的可选教室，默认限定在班级所在校区。 */
  List<RoomOption> roomOptions(UUID classId, String day, String startsAt, String endsAt);

  /** 一节课的冲突明细（班级/教师/教室/学员/停课）。 */
  List<LessonConflict> lessonConflicts(UUID lessonId);

  /** 拖拽可行性矩阵：一次返回目标日期范围内每天的时段可放性。 */
  MoveScheme moveScheme(UUID lessonId, MoveSchemeQuery query);

  /** 链式调课方案：最多 5 步、20 条，按步骤数从少到多。 */
  List<SwapSchemePlan> swapSchemes(UUID lessonId, SwapSchemeQuery query);

  /**
   * 冲突中心：全域扫描课次冲突。type 为空表示全部类型；classId/teacherId/roomId/campusId 可窄化范围。 跨校教师通勤不足以 severity=WARN
   * 单列，不阻断保存。
   */
  List<SchoolConflict> schoolConflicts(
      UUID schoolId,
      String from,
      String to,
      String type,
      UUID classId,
      UUID teacherId,
      UUID roomId,
      UUID campusId);

  /** 课次调整可行性：按步长枚举候选时段，供拖拽时给出绿/黄/红底色与原因。 */
  List<MoveOption> lessonMoveOptions(UUID lessonId, String from, String to, Integer stepMinutes);

  /** 课次处理轨迹：审计事件 + 考勤 + 课次消费 + 更正记录，按时间倒序。 */
  List<LessonTimelineEntry> lessonTimeline(UUID lessonId, Integer limit);

  /** 收入下钻第一层：班级 × 课程的消费汇总。 */
  List<RevenueRow> revenue(UUID schoolId, String from, String to);

  /** 收入下钻第二层：某班某课程的逐课次 × 学员消费明细。 */
  List<RevenueDetail> revenueDetails(UUID schoolId, UUID classId, String from, String to);

  /** 站内信列表，按时间倒序；unreadOnly 只返回未读。 */
  List<NotificationView> notifications(UUID schoolId, boolean unreadOnly);

  /** 学校在职教师，供教师模式筛选与改派选择。 */
  List<TeacherBrief> teachers(UUID schoolId);

  /** 学校下的校区，用于班级归属与报名校区选择。 */
  List<CampusBrief> campuses(UUID schoolId);

  /** 学员进度：按报名 × 课程列出已消费课时、剩余课时与课节进度。 */
  List<StudentProgressView> studentProgress(UUID schoolId, String keyword);

  /** 当前在班报名，供考勤登记选择。 */
  List<ClassMemberView> members(UUID classId);

  List<LessonView> lessons(UUID classId);

  /** 课次 CSV 导出（学校 + 日期范围），导出写审计。 */
  String exportLessonsCsv(UUID schoolId, String from, String to);

  List<AttendanceView> attendance(UUID lessonId);

  EnrollmentReconciliation reconciliation(UUID enrollmentId);

  /** 预进班记录：按班级、报名或状态筛选，按创建时间倒序分页。 */
  PreassignmentPage preassignments(
      UUID classId, UUID enrollmentId, String status, int page, int size);

  /** 整班合并预览：人数、容量、未消课时、未来课次与阻断原因。 */
  ClassMergePreview mergePreview(UUID sourceClassId, UUID targetClassId);

  /** 未进班监控：报名无在班关系，附带建议班级与全量汇总。 */
  UnassignedEnrollmentPage unassignedEnrollments(
      UUID schoolId,
      String from,
      String to,
      String paymentStatus,
      String classHint,
      int page,
      int size);
}
