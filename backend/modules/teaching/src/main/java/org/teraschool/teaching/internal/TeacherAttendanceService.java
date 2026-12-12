package org.teraschool.teaching.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.TeacherAttendanceOperations;
import org.teraschool.teaching.api.TeacherSelfUnavailableException;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 教师签到、员工考勤台账与考勤申诉（G02-01）。
 *
 * <p>台账是“自动结算 + 人工更正”的组合：课次开始后，凡是已发布以上的课次且未签到，就按课次开始时间结算一行 ABSENT；教师签到后把同一行的自动结果改写成 ON_TIME 或
 * LATE（迟到分钟数按签到时间与课次开始时间计算）。 已被教务更正或申诉改写的行不再被自动结算覆盖；更正与申诉通过都保留更正人、原因、时间并写审计。
 *
 * <p>权限分三档：教师本人用 TEACHING_CHECK_IN 签到与提申诉、用 TEACHING_SELF_READ 查自己的签到；教务用 TEACHING_ATTENDANCE_READ
 * 查全校台账与申诉、用 TEACHING_ATTENDANCE_MAINTAIN 更正与处理申诉。所有写入按 “请求号 + 完整指纹”幂等，并发用台账 version 乐观锁。
 */
@Service
class TeacherAttendanceService implements TeacherAttendanceOperations {
  private static final String SELF = "TEACHING_SELF_READ";
  private static final List<String> RESULTS = List.of("ON_TIME", "LATE", "ABSENT");
  private static final List<String> SIGNABLE = List.of("PUBLISHED", "CONFIRMED");
  private static final int MAX_RANGE_DAYS = 366;
  private static final int MAX_LIST = 500;
  private static final int MAX_REASON = 200;
  private static final int MAX_APPEAL_REASON = 500;
  private static final DateTimeFormatter CLOCK_FORMAT = DateTimeFormatter.ofPattern("HH:mm");
  private static final DateTimeFormatter STAMP_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final TeachingClock clock;

  TeacherAttendanceService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      TeachingClock clock) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.clock = clock;
  }

  @Override
  public TeacherCheckInView checkIn(UUID lessonId, LessonCheckIn command) {
    if (lessonId == null) throw new IllegalArgumentException("需要课次");
    if (command == null) throw new IllegalArgumentException("需要签到信息");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var requestedAt = trim(command.checkInAt(), 40);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_CHECK_IN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_CHECK_IN");
            var lesson = requireLesson(verified.tenantId(), lessonId);
            var schoolId = lesson.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的签到权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能签到");
            var teacherId = lesson.get("teacher_id", UUID.class);
            if (teacherId == null) throw new TeachingConflict("LESSON_TEACHER_MISSING");
            var own = selfTeacherId(verified, schoolId, null);
            if (!own.equals(teacherId))
              throw new TeacherSelfUnavailableException("CHECK_IN_NOT_OWN_LESSON", "只能签到本人任教的课次");
            if (!SIGNABLE.contains(lesson.get("status", String.class)))
              throw new TeachingConflict("LESSON_NOT_SIGNABLE");
            // 指纹只认“本人在该课次签到”这件事：自动签到时间不参与指纹，原样重试永远命中同一条。
            var fingerprint = fingerprint("teacher-check-in", lessonId, teacherId);
            var replayed =
                sql.fetchOne(
                    "select id,fingerprint from teaching.teacher_check_in"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (replayed != null) {
              if (!fingerprint.equals(replayed.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return checkInView(replayed.get("id", UUID.class));
            }
            var existing =
                sql.fetchOne(
                    "select id from teaching.teacher_check_in"
                        + " where tenant_id=? and lesson_id=? and teacher_id=?",
                    verified.tenantId(),
                    lessonId,
                    teacherId);
            if (existing != null) return checkInView(existing.get("id", UUID.class));
            var checkInAt =
                requestedAt == null ? OffsetDateTime.now(clock.zone()) : offset(requestedAt);
            var start =
                lesson
                    .get("lesson_date", LocalDate.class)
                    .atTime(lesson.get("starts_at", LocalTime.class));
            var late = lateMinutes(start, checkInAt);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.teacher_check_in"
                    + "(id,tenant_id,school_id,lesson_id,teacher_id,check_in_at,source,status,"
                    + "recorded_by,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?::timestamptz,'TEACHER',?,?,?,?,?)",
                id,
                verified.tenantId(),
                schoolId,
                lessonId,
                teacherId,
                checkInAt,
                late > 0 ? "LATE" : "ON_TIME",
                verified.accountId(),
                verified.accountId(),
                command.requestId(),
                fingerprint);
            applyCheckIn(
                verified.tenantId(),
                schoolId,
                lessonId,
                teacherId,
                lesson.get("lesson_date", LocalDate.class),
                id,
                checkInAt,
                late);
            return checkInView(id);
          });
    }
  }

  @Override
  public List<MyCheckInRow> myCheckIns(UUID schoolId, String fromText, String toText) {
    var from = fromText == null || fromText.isBlank() ? clock.today() : date(fromText, "开始日期");
    var to = toText == null || toText.isBlank() ? from : date(toText, "结束日期");
    requireRange(from, to);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var self = actors.requireAction(SELF);
      return tx.execute(
          self.tenantId(),
          () -> {
            var own = selfTeacherId(actors.requireActionInTransaction(SELF), schoolId, null);
            var out = new ArrayList<MyCheckInRow>();
            for (var row :
                sql.fetch(
                    "select l.id as lesson_id,ci.id as check_in_id,l.lesson_date,l.starts_at,"
                        + "l.ends_at,l.topic,coalesce(c.name,'') as class_name,ci.check_in_at,"
                        + "ci.status as check_in_status from teaching.lesson l"
                        + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                        + " left join teaching.teacher_check_in ci on ci.tenant_id=l.tenant_id"
                        + " and ci.lesson_id=l.id and ci.teacher_id=l.teacher_id"
                        + " where l.tenant_id=? and c.school_id=? and l.teacher_id=?"
                        + " and l.lesson_date between ? and ?"
                        + " and l.status in ('PUBLISHED','CONFIRMED','CLOSED')"
                        + " order by l.lesson_date desc,l.starts_at desc,l.id limit ?",
                    self.tenantId(),
                    schoolId,
                    own,
                    from,
                    to,
                    MAX_LIST)) {
              var checkInAt = row.get("check_in_at", OffsetDateTime.class);
              var start =
                  row.get("lesson_date", LocalDate.class)
                      .atTime(row.get("starts_at", LocalTime.class));
              var late = checkInAt == null ? 0 : lateMinutes(start, checkInAt);
              out.add(
                  new MyCheckInRow(
                      row.get("lesson_id", UUID.class),
                      row.get("check_in_id", UUID.class),
                      row.get("class_name", String.class),
                      row.get("lesson_date", LocalDate.class).toString(),
                      format(row.get("starts_at", LocalTime.class)),
                      format(row.get("ends_at", LocalTime.class)),
                      row.get("topic", String.class),
                      stamp(checkInAt),
                      checkInAt == null ? "NOT_CHECKED" : (late > 0 ? "LATE" : "ON_TIME"),
                      late));
            }
            return List.copyOf(out);
          });
    }
  }

  @Override
  public TeacherAttendanceLedger teacherAttendance(
      UUID schoolId, String fromText, String toText, UUID teacherId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var from =
        fromText == null || fromText.isBlank()
            ? clock.today().minusDays(30)
            : date(fromText, "开始日期");
    var to = toText == null || toText.isBlank() ? clock.today() : date(toText, "结束日期");
    requireRange(from, to);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (schoolWideRead()) {
        var scope = actors.requireAction("TEACHING_ATTENDANCE_READ");
        return tx.execute(
            scope.tenantId(),
            () -> {
              var verified = actors.requireActionInTransaction("TEACHING_ATTENDANCE_READ");
              if (!verified.schools().contains(schoolId))
                throw new AccessDeniedException("无该学校的考勤读取权限");
              return ledgerOf(verified.tenantId(), schoolId, from, to, teacherId);
            });
      }
      // 只有 TEACHING_SELF_READ 的教师：台账只显示本人。
      var self = actors.requireAction(SELF);
      return tx.execute(
          self.tenantId(),
          () -> {
            var own = selfTeacherId(actors.requireActionInTransaction(SELF), schoolId, teacherId);
            return ledgerOf(self.tenantId(), schoolId, from, to, own);
          });
    }
  }

  @Override
  public TeacherAttendanceRow correct(UUID attendanceId, CorrectTeacherAttendance command) {
    if (attendanceId == null) throw new IllegalArgumentException("需要台账行");
    if (command == null) throw new IllegalArgumentException("需要更正内容");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var result = result(command.result(), "考勤结果");
    var reason = requiredTrim(command.reason(), MAX_REASON, "更正原因");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_ATTENDANCE_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_ATTENDANCE_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select id,school_id,lesson_id,teacher_id,attendance_date,result,source,"
                        + "late_minutes,version,correction_request_id,correction_fingerprint"
                        + " from teaching.teacher_attendance where tenant_id=? and id=? for update",
                    verified.tenantId(),
                    attendanceId);
            if (row == null) throw new TeachingConflict("TEACHER_ATTENDANCE_NOT_FOUND");
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的考勤维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能更正考勤");
            var fingerprint =
                fingerprint(
                    "teacher-attendance-correct",
                    attendanceId,
                    result,
                    reason,
                    command.expectedVersion());
            if (command.requestId().equals(row.get("correction_request_id", String.class))) {
              if (!fingerprint.equals(row.get("correction_fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return attendanceRow(
                  verified.tenantId(),
                  row.get("lesson_id", UUID.class),
                  row.get("teacher_id", UUID.class));
            }
            Long version = row.get("version", Long.class);
            if (command.expectedVersion() == null)
              throw new TeachingConflict("TEACHER_ATTENDANCE_VERSION_REQUIRED");
            if (!command.expectedVersion().equals(version))
              throw new TeachingConflict("TEACHER_ATTENDANCE_VERSION_CONFLICT");
            sql.execute(
                "update teaching.teacher_attendance set result=?,late_minutes=?,source='MANUAL',"
                    + "corrected_by=?,corrected_at=?::timestamptz,correction_reason=?,correction_request_id=?,"
                    + "correction_fingerprint=?,version=version+1,updated_at=now()"
                    + " where tenant_id=? and id=?",
                result,
                lateMinutesFor(result, row.get("late_minutes", Integer.class)),
                verified.accountId(),
                OffsetDateTime.now(clock.zone()),
                reason,
                command.requestId(),
                fingerprint,
                verified.tenantId(),
                attendanceId);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_ATTENDANCE_CORRECT",
                attendanceId,
                schoolId,
                "result=" + row.get("result", String.class) + "->" + result + ";reason=" + reason);
            return attendanceRow(
                verified.tenantId(),
                row.get("lesson_id", UUID.class),
                row.get("teacher_id", UUID.class));
          });
    }
  }

  @Override
  public List<AttendanceAppealView> appeals(
      UUID schoolId, String status, String fromText, String toText, UUID teacherId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var wanted = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
    if (wanted != null && !List.of("PENDING", "APPROVED", "REJECTED").contains(wanted))
      throw new IllegalArgumentException("申诉状态无效");
    var from =
        fromText == null || fromText.isBlank()
            ? clock.today().minusDays(30)
            : date(fromText, "开始日期");
    var to = toText == null || toText.isBlank() ? clock.today().plusDays(1) : date(toText, "结束日期");
    requireRange(from, to);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (schoolWideRead()) {
        var scope = actors.requireAction("TEACHING_ATTENDANCE_READ");
        return tx.execute(
            scope.tenantId(),
            () -> {
              var verified = actors.requireActionInTransaction("TEACHING_ATTENDANCE_READ");
              if (!verified.schools().contains(schoolId))
                throw new AccessDeniedException("无该学校的考勤读取权限");
              return appealsOf(verified.tenantId(), schoolId, wanted, from, to, teacherId);
            });
      }
      var self = actors.requireAction(SELF);
      return tx.execute(
          self.tenantId(),
          () -> {
            var own = selfTeacherId(actors.requireActionInTransaction(SELF), schoolId, teacherId);
            return appealsOf(self.tenantId(), schoolId, wanted, from, to, own);
          });
    }
  }

  @Override
  public AttendanceAppealView appeal(CreateAttendanceAppeal command) {
    if (command == null || command.lessonId() == null) throw new IllegalArgumentException("需要课次");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var reason = requiredTrim(command.reason(), MAX_APPEAL_REASON, "申诉原因");
    var evidence = trim(command.evidence(), MAX_APPEAL_REASON);
    var requested = result(command.requestedResult(), "申诉期望结果");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_CHECK_IN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_CHECK_IN");
            if (!verified.schools().contains(command.schoolId()))
              throw new AccessDeniedException("无该学校的签到权限");
            var lesson = requireLesson(verified.tenantId(), command.lessonId());
            var schoolId = lesson.get("school_id", UUID.class);
            if (!schoolId.equals(command.schoolId()))
              throw new TeachingConflict("LESSON_NOT_IN_SCHOOL");
            var teacherId = lesson.get("teacher_id", UUID.class);
            if (teacherId == null) throw new TeachingConflict("LESSON_TEACHER_MISSING");
            var own = selfTeacherId(verified, schoolId, null);
            if (!own.equals(teacherId))
              throw new TeacherSelfUnavailableException("APPEAL_NOT_OWN_LESSON", "只能对本人的课次提申诉");
            var fingerprint =
                fingerprint(
                    "teacher-attendance-appeal",
                    schoolId,
                    command.lessonId(),
                    teacherId,
                    requested,
                    reason,
                    evidence);
            var replayed =
                sql.fetchOne(
                    "select id,fingerprint from teaching.teacher_attendance_appeal"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (replayed != null) {
              if (!fingerprint.equals(replayed.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return appealView(verified.tenantId(), replayed.get("id", UUID.class));
            }
            var current = currentResult(verified.tenantId(), command.lessonId(), teacherId);
            if (requested.equals(current))
              throw new TeachingConflict("TEACHER_ATTENDANCE_APPEAL_UNNECESSARY");
            var id = UUID.randomUUID();
            try {
              sql.execute(
                  "insert into teaching.teacher_attendance_appeal"
                      + "(id,tenant_id,school_id,lesson_id,teacher_id,reason,evidence,"
                      + "requested_result,status,created_by,request_id,fingerprint)"
                      + " values (?,?,?,?,?,?,?,?,'PENDING',?,?,?)",
                  id,
                  verified.tenantId(),
                  schoolId,
                  command.lessonId(),
                  teacherId,
                  reason,
                  evidence,
                  requested,
                  verified.accountId(),
                  command.requestId(),
                  fingerprint);
            } catch (RuntimeException e) {
              if (uniqueViolation(e))
                throw new TeachingConflict("TEACHER_ATTENDANCE_APPEAL_PENDING");
              throw e;
            }
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_ATTENDANCE_APPEAL",
                id,
                schoolId,
                "requested=" + requested + ";reason=" + reason);
            return appealView(verified.tenantId(), id);
          });
    }
  }

  @Override
  public AttendanceAppealView decideAppeal(UUID appealId, DecideAttendanceAppeal command) {
    if (appealId == null) throw new IllegalArgumentException("需要申诉");
    if (command == null) throw new IllegalArgumentException("需要处理决定");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var decision = decision(command.decision());
    var note = trim(command.note(), MAX_REASON);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_ATTENDANCE_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_ATTENDANCE_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select id,school_id,lesson_id,teacher_id,status,requested_result,"
                        + "version,decision_request_id,decision_fingerprint"
                        + " from teaching.teacher_attendance_appeal"
                        + " where tenant_id=? and id=? for update",
                    verified.tenantId(),
                    appealId);
            if (row == null) throw new TeachingConflict("TEACHER_ATTENDANCE_APPEAL_NOT_FOUND");
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的考勤维护权限");
            var fingerprint =
                fingerprint("teacher-attendance-appeal-decide", appealId, decision, note);
            if (command.requestId().equals(row.get("decision_request_id", String.class))) {
              if (!fingerprint.equals(row.get("decision_fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return appealView(verified.tenantId(), appealId);
            }
            if (!"PENDING".equals(row.get("status", String.class)))
              throw new TeachingConflict("TEACHER_ATTENDANCE_APPEAL_NOT_PENDING");
            sql.execute(
                "update teaching.teacher_attendance_appeal set status=?,decided_by=?,decided_at=?::timestamptz,"
                    + "decision_note=?,decision_request_id=?,decision_fingerprint=?,"
                    + "version=version+1,updated_at=now() where tenant_id=? and id=?",
                decision,
                verified.accountId(),
                OffsetDateTime.now(clock.zone()),
                note,
                command.requestId(),
                fingerprint,
                verified.tenantId(),
                appealId);
            if ("APPROVED".equals(decision)) {
              applyAppeal(
                  verified.tenantId(),
                  schoolId,
                  row.get("lesson_id", UUID.class),
                  row.get("teacher_id", UUID.class),
                  row.get("requested_result", String.class),
                  verified.accountId(),
                  note);
            }
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_ATTENDANCE_APPEAL_DECIDE",
                appealId,
                schoolId,
                "decision=" + decision + ";note=" + (note == null ? "" : note));
            return appealView(verified.tenantId(), appealId);
          });
    }
  }

  /** 教师签到后把自动台账行改写成签到结果；人工更正、申诉改写过的行不动。 */
  private void applyCheckIn(
      UUID tenantId,
      UUID schoolId,
      UUID lessonId,
      UUID teacherId,
      LocalDate day,
      UUID checkInId,
      OffsetDateTime checkInAt,
      int late) {
    var result = late > 0 ? "LATE" : "ON_TIME";
    sql.execute(
        "insert into teaching.teacher_attendance"
            + "(id,tenant_id,school_id,lesson_id,teacher_id,attendance_date,result,source,"
            + "check_in_id,check_in_at,late_minutes)"
            + " values (?,?,?,?,?,?,?,'AUTO',?,?::timestamptz,?)"
            + " on conflict (tenant_id,lesson_id,teacher_id) do update set result=excluded.result,"
            + "late_minutes=excluded.late_minutes,check_in_id=excluded.check_in_id,"
            + "check_in_at=excluded.check_in_at,source='AUTO',version="
            + "teaching.teacher_attendance.version+1,updated_at=now()"
            + " where teaching.teacher_attendance.source='AUTO'"
            + " and teaching.teacher_attendance.corrected_at is null",
        UUID.randomUUID(),
        tenantId,
        schoolId,
        lessonId,
        teacherId,
        day,
        result,
        checkInId,
        checkInAt,
        late);
  }

  /** 申诉通过后把台账改成申诉期望结果；没有台账行（例如课次尚未结算）就补一行。 */
  private void applyAppeal(
      UUID tenantId,
      UUID schoolId,
      UUID lessonId,
      UUID teacherId,
      String requested,
      UUID actorId,
      String note) {
    var lesson = requireLesson(tenantId, lessonId);
    var day = lesson.get("lesson_date", LocalDate.class);
    var reason = "申诉通过" + (note == null || note.isBlank() ? "" : "：" + note);
    var updated =
        sql.execute(
            "update teaching.teacher_attendance set result=?,late_minutes=?,source='APPEAL',"
                + "corrected_by=?,corrected_at=?::timestamptz,correction_reason=?,version=version+1,"
                + "updated_at=now() where tenant_id=? and lesson_id=? and teacher_id=?",
            requested,
            lateMinutesFor(requested, null),
            actorId,
            OffsetDateTime.now(clock.zone()),
            reason,
            tenantId,
            lessonId,
            teacherId);
    if (updated > 0) return;
    sql.execute(
        "insert into teaching.teacher_attendance"
            + "(id,tenant_id,school_id,lesson_id,teacher_id,attendance_date,result,source,"
            + "late_minutes,corrected_by,corrected_at,correction_reason)"
            + " values (?,?,?,?,?,?,?,'APPEAL',?,?::timestamptz,?,?)"
            + " on conflict (tenant_id,lesson_id,teacher_id) do nothing",
        UUID.randomUUID(),
        tenantId,
        schoolId,
        lessonId,
        teacherId,
        day,
        requested,
        lateMinutesFor(requested, null),
        actorId,
        OffsetDateTime.now(clock.zone()),
        reason);
  }

  private String currentResult(UUID tenantId, UUID lessonId, UUID teacherId) {
    var row =
        sql.fetchOne(
            "select result from teaching.teacher_attendance"
                + " where tenant_id=? and lesson_id=? and teacher_id=?",
            tenantId,
            lessonId,
            teacherId);
    if (row != null) return row.get("result", String.class);
    var pending =
        sql.fetchOne(
            "select 1 from teaching.teacher_check_in where tenant_id=? and lesson_id=? and teacher_id=?",
            tenantId,
            lessonId,
            teacherId);
    return pending == null ? "ABSENT" : "ON_TIME";
  }

  private TeacherAttendanceLedger ledgerOf(
      UUID tenantId, UUID schoolId, LocalDate from, LocalDate to, UUID teacherId) {
    ensureLedger(tenantId, schoolId, from, to);
    var args = new ArrayList<Object>();
    args.add(tenantId);
    args.add(schoolId);
    args.add(from);
    args.add(to);
    if (teacherId != null) args.add(teacherId);
    var where =
        " where a.tenant_id=? and a.school_id=? and a.attendance_date between ? and ?"
            + (teacherId == null ? "" : " and a.teacher_id=?");
    var rows = new ArrayList<TeacherAttendanceRow>();
    for (var row :
        sql.fetch(
            "select a.id,a.lesson_id,a.teacher_id,a.attendance_date,a.result,a.late_minutes,"
                + "a.source,a.check_in_at,a.corrected_by,a.corrected_at,a.correction_reason,a.version,"
                + "l.starts_at,l.ends_at,coalesce(c.name,'') as class_name,t.name as teacher_name,"
                + "exists(select 1 from teaching.teacher_attendance_appeal p"
                + " where p.tenant_id=a.tenant_id and p.lesson_id=a.lesson_id"
                + " and p.teacher_id=a.teacher_id and p.status='PENDING') as appeal_pending"
                + " from teaching.teacher_attendance a"
                + " join teaching.lesson l on l.tenant_id=a.tenant_id and l.id=a.lesson_id"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " join organization.teacher t on t.tenant_id=a.tenant_id and t.id=a.teacher_id"
                + where
                + " order by a.attendance_date desc,l.starts_at desc,a.id limit ?",
            concat(args, MAX_LIST))) {
      rows.add(attendanceView(row));
    }
    var summary =
        sql.fetchOne(
            "select count(*) filter (where a.result='ON_TIME') as on_time,"
                + "count(*) filter (where a.result='LATE') as late,"
                + "count(*) filter (where a.result='ABSENT') as absent"
                + " from teaching.teacher_attendance a"
                + where,
            args.toArray());
    var pendingArgs = new ArrayList<Object>();
    pendingArgs.add(tenantId);
    pendingArgs.add(schoolId);
    pendingArgs.add(from);
    pendingArgs.add(to);
    if (teacherId != null) pendingArgs.add(teacherId);
    var pending =
        sql.fetchOne(
            "select count(*) as n from teaching.teacher_attendance_appeal p"
                + " where p.tenant_id=? and p.school_id=? and p.status='PENDING'"
                + " and p.created_at::date between ? and ?"
                + (teacherId == null ? "" : " and p.teacher_id=?"),
            pendingArgs.toArray());
    return new TeacherAttendanceLedger(
        from.toString(),
        to.toString(),
        summary == null ? 0 : summary.get("on_time", Long.class).intValue(),
        summary == null ? 0 : summary.get("late", Long.class).intValue(),
        summary == null ? 0 : summary.get("absent", Long.class).intValue(),
        pending == null ? 0 : pending.get("n", Long.class).intValue(),
        List.copyOf(rows));
  }

  private List<AttendanceAppealView> appealsOf(
      UUID tenantId, UUID schoolId, String status, LocalDate from, LocalDate to, UUID teacherId) {
    var args = new ArrayList<Object>();
    args.add(tenantId);
    args.add(schoolId);
    args.add(from);
    args.add(to);
    if (status != null) args.add(status);
    if (teacherId != null) args.add(teacherId);
    var where =
        " where p.tenant_id=? and p.school_id=? and p.created_at::date between ? and ?"
            + (status == null ? "" : " and p.status=?")
            + (teacherId == null ? "" : " and p.teacher_id=?");
    var out = new ArrayList<AttendanceAppealView>();
    for (var row :
        sql.fetch(
            "select p.id,p.school_id,p.lesson_id,p.teacher_id,p.requested_result,p.reason,"
                + "p.evidence,p.status,p.decided_by,p.decided_at,p.decision_note,p.created_at,"
                + "p.version,l.lesson_date,coalesce(c.name,'') as class_name,"
                + "t.name as teacher_name,"
                + "coalesce(a.result,'ABSENT') as current_result"
                + " from teaching.teacher_attendance_appeal p"
                + " join teaching.lesson l on l.tenant_id=p.tenant_id and l.id=p.lesson_id"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " join organization.teacher t on t.tenant_id=p.tenant_id and t.id=p.teacher_id"
                + " left join teaching.teacher_attendance a on a.tenant_id=p.tenant_id"
                + " and a.lesson_id=p.lesson_id and a.teacher_id=p.teacher_id"
                + where
                + " order by p.created_at desc,p.id limit ?",
            concat(args, MAX_LIST))) {
      out.add(appealView(row));
    }
    return List.copyOf(out);
  }

  /** 课次开始后补结算自动台账行；已被人工更正或申诉改写的行不会被自动结果覆盖。 */
  private void ensureLedger(UUID tenantId, UUID schoolId, LocalDate from, LocalDate to) {
    var now = clock.now();
    for (var row :
        sql.fetch(
            "select l.id as lesson_id,l.teacher_id,l.lesson_date,l.starts_at,ci.id as check_in_id,"
                + "ci.check_in_at from teaching.lesson l"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " left join teaching.teacher_check_in ci on ci.tenant_id=l.tenant_id"
                + " and ci.lesson_id=l.id and ci.teacher_id=l.teacher_id"
                + " where l.tenant_id=? and c.school_id=? and l.teacher_id is not null"
                + " and l.lesson_date between ? and ?"
                + " and l.status in ('PUBLISHED','CONFIRMED','CLOSED')"
                + " and (l.lesson_date < ? or (l.lesson_date = ? and l.starts_at <= ?)) limit ?",
            tenantId,
            schoolId,
            from,
            to,
            now.toLocalDate(),
            now.toLocalDate(),
            now.toLocalTime(),
            MAX_LIST)) {
      var checkInAt = row.get("check_in_at", OffsetDateTime.class);
      var start =
          row.get("lesson_date", LocalDate.class).atTime(row.get("starts_at", LocalTime.class));
      var late = checkInAt == null ? 0 : lateMinutes(start, checkInAt);
      sql.execute(
          "insert into teaching.teacher_attendance"
              + "(id,tenant_id,school_id,lesson_id,teacher_id,attendance_date,result,source,"
              + "check_in_id,check_in_at,late_minutes)"
              + " values (?,?,?,?,?,?,?,'AUTO',?,?::timestamptz,?)"
              + " on conflict (tenant_id,lesson_id,teacher_id) do nothing",
          UUID.randomUUID(),
          tenantId,
          schoolId,
          row.get("lesson_id", UUID.class),
          row.get("teacher_id", UUID.class),
          row.get("lesson_date", LocalDate.class),
          checkInAt == null ? "ABSENT" : (late > 0 ? "LATE" : "ON_TIME"),
          row.get("check_in_id", UUID.class),
          checkInAt,
          checkInAt == null ? 0 : late);
    }
  }

  private Record requireLesson(UUID tenantId, UUID lessonId) {
    var lesson =
        sql.fetchOne(
            "select l.id,l.lesson_date,l.starts_at,l.ends_at,l.status,l.teacher_id,c.school_id"
                + " from teaching.lesson l"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " where l.tenant_id=? and l.id=?",
            tenantId,
            lessonId);
    if (lesson == null) throw new TeachingConflict("LESSON_NOT_FOUND");
    return lesson;
  }

  private TeacherCheckInView checkInView(UUID checkInId) {
    var row =
        sql.fetchOne(
            "select ci.id,ci.lesson_id,ci.teacher_id,ci.check_in_at,ci.source,ci.status,"
                + "l.lesson_date,l.starts_at,l.ends_at,coalesce(c.name,'') as class_name,"
                + "t.name as teacher_name from teaching.teacher_check_in ci"
                + " join teaching.lesson l on l.tenant_id=ci.tenant_id and l.id=ci.lesson_id"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " join organization.teacher t on t.tenant_id=ci.tenant_id and t.id=ci.teacher_id"
                + " where ci.id=?",
            checkInId);
    if (row == null) throw new TeachingConflict("TEACHER_CHECK_IN_NOT_FOUND");
    var checkInAt = row.get("check_in_at", OffsetDateTime.class);
    var late =
        lateMinutes(
            row.get("lesson_date", LocalDate.class).atTime(row.get("starts_at", LocalTime.class)),
            checkInAt);
    return new TeacherCheckInView(
        row.get("id", UUID.class),
        row.get("lesson_id", UUID.class),
        row.get("lesson_date", LocalDate.class).toString(),
        format(row.get("starts_at", LocalTime.class)),
        format(row.get("ends_at", LocalTime.class)),
        row.get("class_name", String.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        stamp(checkInAt),
        row.get("source", String.class),
        row.get("status", String.class),
        late);
  }

  private TeacherAttendanceRow attendanceRow(UUID tenantId, UUID lessonId, UUID teacherId) {
    var row =
        sql.fetchOne(
            "select a.id,a.lesson_id,a.teacher_id,a.attendance_date,a.result,a.late_minutes,"
                + "a.source,a.check_in_at,a.corrected_by,a.corrected_at,a.correction_reason,a.version,"
                + "l.starts_at,l.ends_at,coalesce(c.name,'') as class_name,t.name as teacher_name,"
                + "exists(select 1 from teaching.teacher_attendance_appeal p"
                + " where p.tenant_id=a.tenant_id and p.lesson_id=a.lesson_id"
                + " and p.teacher_id=a.teacher_id and p.status='PENDING') as appeal_pending"
                + " from teaching.teacher_attendance a"
                + " join teaching.lesson l on l.tenant_id=a.tenant_id and l.id=a.lesson_id"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " join organization.teacher t on t.tenant_id=a.tenant_id and t.id=a.teacher_id"
                + " where a.tenant_id=? and a.lesson_id=? and a.teacher_id=?",
            tenantId,
            lessonId,
            teacherId);
    if (row == null) throw new TeachingConflict("TEACHER_ATTENDANCE_NOT_FOUND");
    return attendanceView(row);
  }

  private TeacherAttendanceRow attendanceView(Record row) {
    var correctedBy = row.get("corrected_by", UUID.class);
    return new TeacherAttendanceRow(
        row.get("id", UUID.class),
        row.get("lesson_id", UUID.class),
        row.get("class_name", String.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("attendance_date", LocalDate.class).toString(),
        format(row.get("starts_at", LocalTime.class)),
        format(row.get("ends_at", LocalTime.class)),
        row.get("result", String.class),
        row.get("late_minutes", Integer.class),
        row.get("source", String.class),
        stamp(row.get("check_in_at", OffsetDateTime.class)),
        correctedBy == null ? null : correctedBy.toString(),
        stamp(row.get("corrected_at", OffsetDateTime.class)),
        row.get("correction_reason", String.class),
        Boolean.TRUE.equals(row.get("appeal_pending", Boolean.class)),
        row.get("version", Integer.class));
  }

  private AttendanceAppealView appealView(UUID tenantId, UUID appealId) {
    var row =
        sql.fetchOne(
            "select p.id,p.school_id,p.lesson_id,p.teacher_id,p.requested_result,p.reason,"
                + "p.evidence,p.status,p.decided_by,p.decided_at,p.decision_note,p.created_at,"
                + "p.version,l.lesson_date,coalesce(c.name,'') as class_name,t.name as teacher_name,"
                + "coalesce(a.result,'ABSENT') as current_result"
                + " from teaching.teacher_attendance_appeal p"
                + " join teaching.lesson l on l.tenant_id=p.tenant_id and l.id=p.lesson_id"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " join organization.teacher t on t.tenant_id=p.tenant_id and t.id=p.teacher_id"
                + " left join teaching.teacher_attendance a on a.tenant_id=p.tenant_id"
                + " and a.lesson_id=p.lesson_id and a.teacher_id=p.teacher_id"
                + " where p.tenant_id=? and p.id=?",
            tenantId,
            appealId);
    if (row == null) throw new TeachingConflict("TEACHER_ATTENDANCE_APPEAL_NOT_FOUND");
    return appealView(row);
  }

  private AttendanceAppealView appealView(Record row) {
    var decidedBy = row.get("decided_by", UUID.class);
    return new AttendanceAppealView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("lesson_id", UUID.class),
        row.get("lesson_date", LocalDate.class).toString(),
        row.get("class_name", String.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("current_result", String.class),
        row.get("requested_result", String.class),
        row.get("reason", String.class),
        row.get("evidence", String.class),
        row.get("status", String.class),
        decidedBy == null ? null : decidedBy.toString(),
        stamp(row.get("decided_at", OffsetDateTime.class)),
        row.get("decision_note", String.class),
        stamp(row.get("created_at", OffsetDateTime.class)),
        row.get("version", Integer.class));
  }

  /** 当前账号在指定学校关联的教师档案；没有关联或指定了别人的档案时按自助限制拒绝。 */
  private UUID selfTeacherId(Actor verified, UUID schoolId, UUID requestedTeacherId) {
    if (schoolId == null) throw new AccessDeniedException("需要学校");
    if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的权限");
    var row =
        sql.fetchOne(
            "select t.id from organization.teacher t"
                + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                + " where t.tenant_id=? and t.school_id=? and e.account_id=? and t.active",
            verified.tenantId(),
            schoolId,
            verified.accountId());
    if (row == null)
      throw new TeacherSelfUnavailableException(
          "TEACHER_SELF_NOT_LINKED", "当前账号未关联该学校的教师档案，不能签到或查看本人考勤");
    var own = row.get("id", UUID.class);
    if (requestedTeacherId != null && !requestedTeacherId.equals(own))
      throw new TeacherSelfUnavailableException("TEACHER_SELF_ONLY", "只能查看本人考勤；查看其他教师考勤需要考勤读取权限");
    return own;
  }

  private boolean schoolWideRead() {
    return actors.permissions().grantedActions().contains("TEACHING_ATTENDANCE_READ");
  }

  private void requireRange(LocalDate from, LocalDate to) {
    if (to.isBefore(from)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(from, to) > MAX_RANGE_DAYS)
      throw new IllegalArgumentException("查询区间最多 " + MAX_RANGE_DAYS + " 天");
  }

  private String result(String value, String label) {
    var text = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    var normalized = text.equals("PRESENT") ? "ON_TIME" : text;
    if (!RESULTS.contains(normalized))
      throw new IllegalArgumentException(label + "只能是 ON_TIME、LATE 或 ABSENT");
    return normalized;
  }

  private String decision(String value) {
    var text = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    if (!List.of("APPROVED", "REJECTED").contains(text))
      throw new IllegalArgumentException("处理决定只能是 APPROVED 或 REJECTED");
    return text;
  }

  private int lateMinutes(LocalDateTime start, OffsetDateTime checkInAt) {
    if (checkInAt == null) return 0;
    var minutes =
        Duration.between(start, checkInAt.atZoneSameInstant(clock.zone()).toLocalDateTime())
            .toMinutes();
    return (int) Math.max(0, Math.min(minutes, Integer.MAX_VALUE));
  }

  private int lateMinutesFor(String result, Integer existing) {
    if (!"LATE".equals(result)) return 0;
    if (existing != null && existing > 0) return existing;
    return 1;
  }

  private String format(LocalTime value) {
    return value == null ? null : CLOCK_FORMAT.format(value);
  }

  private String stamp(OffsetDateTime value) {
    return value == null ? null : STAMP_FORMAT.format(value.atZoneSameInstant(clock.zone()));
  }

  private OffsetDateTime offset(String value) {
    if (value == null) return OffsetDateTime.now(clock.zone());
    var text = value.trim();
    try {
      return OffsetDateTime.parse(text);
    } catch (DateTimeParseException ignored) {
      // 也接受业务时区的本地时间写法
    }
    try {
      var local =
          text.length() == 16
              ? LocalDateTime.parse(text.replace(' ', 'T'))
              : LocalDateTime.parse(text.replace(' ', 'T'));
      return local.atZone(clock.zone()).toOffsetDateTime();
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("签到时间格式无效，用 ISO 时间或 yyyy-MM-dd HH:mm");
    }
  }

  private LocalDate date(String value, String label) {
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException(label + "格式无效，用 yyyy-MM-dd");
    }
  }

  private String trim(String value, int max) {
    if (value == null) return null;
    var text = value.trim();
    if (text.isEmpty()) return null;
    if (text.codePointCount(0, text.length()) > max)
      throw new IllegalArgumentException("内容最多 " + max + " 字");
    return text;
  }

  private String requiredTrim(String value, int max, String label) {
    var text = trim(value, max);
    if (text == null) throw new IllegalArgumentException("需要" + label);
    return text;
  }

  private Object[] concat(List<Object> args, Object last) {
    var all = new ArrayList<Object>(args);
    all.add(last);
    return all.toArray();
  }

  private String fingerprint(Object... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : parts) {
        digest.update(Objects.toString(part, "").getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JVM 缺少 SHA-256", e);
    }
  }

  private boolean uniqueViolation(Throwable error) {
    for (var cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && "23505".equals(sql.getSQLState())) return true;
    }
    return false;
  }

  private void audit(
      UUID tenantId, UUID accountId, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.teaching_event"
            + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        tenantId,
        accountId,
        action,
        resourceId,
        schoolId,
        fields.length() > 400 ? fields.substring(0, 400) : fields,
        RequestTrace.id());
  }
}
