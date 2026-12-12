package org.teraschool.admissions.internal;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerQueries;
import org.teraschool.admissions.api.TrialBooking;
import org.teraschool.admissions.api.TrialBookingCommands;
import org.teraschool.admissions.api.TrialBookingQueries;
import org.teraschool.admissions.api.TrialConflict;
import org.teraschool.admissions.api.TrialFingerprints;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 试听预约与签到：顾问只能给本校客户预约本校课程，容量按课程时段计。
 *
 * <p>预约、签到状态与转报名是三段独立写命令，各自留存请求号与指纹：同一请求号重放返回同一结果， 指纹不同报 IDEMPOTENCY_MISMATCH；签到只允许 BOOKED 流转到
 * ATTENDED/NO_SHOW/CANCELED，终态不再可变。
 */
@Service
class TrialBookingService implements TrialBookingCommands, TrialBookingQueries {
  private static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
  private static final Set<String> STATUSES =
      Set.of("BOOKED", "ATTENDED", "NO_SHOW", "CANCELED", "CONVERTED");
  private static final Set<String> TERMINAL_STATUSES = Set.of("ATTENDED", "NO_SHOW", "CANCELED");
  private static final String BOOKING_SELECT =
      "select b.id,b.school_id,b.customer_id,c.name as customer_name,c.version as customer_version,"
          + "b.trial_course_id,"
          + "tc.name as course_name,b.scheduled_at,b.advisor_id,b.status,b.result_note,"
          + "b.checked_in_at,b.checked_in_by,b.outcome_note,b.enrollment_id,b.version"
          + " from admissions.trial_booking b"
          + " join admissions.customer c on c.tenant_id=b.tenant_id and c.id=b.customer_id"
          + " join admissions.trial_course tc on tc.tenant_id=b.tenant_id"
          + " and tc.id=b.trial_course_id";
  private static final String LOCK_SELECT =
      "select id,school_id,customer_id,trial_course_id,advisor_id,status,enrollment_id,"
          + "version,convert_request_id,convert_fingerprint,status_request_id,status_fingerprint"
          + " from admissions.trial_booking where id=? for update";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final CustomerQueries customers;
  private final OrganizationQueries organization;

  TrialBookingService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      CustomerQueries customers,
      OrganizationQueries organization) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.customers = customers;
    this.organization = organization;
  }

  @Override
  public TrialBooking book(CreateTrialBooking command) {
    if (command == null) throw new IllegalArgumentException("缺少预约内容");
    if (command.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
    if (command.schoolId() == null) throw new IllegalArgumentException("缺少校区标识");
    if (command.customerId() == null) throw new IllegalArgumentException("缺少客户标识");
    if (command.trialCourseId() == null) throw new IllegalArgumentException("缺少课程标识");
    var scheduledAt = parseScheduledAt(command.scheduledAt());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            requireMaintainable(verified, command.schoolId());
            var advisorId =
                command.advisorId() == null ? verified.accountId() : command.advisorId();
            var fingerprint =
                TrialFingerprints.of(
                    command.schoolId(),
                    command.customerId(),
                    command.trialCourseId(),
                    scheduledAt.toInstant(),
                    advisorId);
            var prior =
                sql.fetchOne(
                    "select id,fingerprint from admissions.trial_booking"
                        + " where created_by=? and request_id=?",
                    verified.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class))) {
                throw new TrialConflict("IDEMPOTENCY_MISMATCH");
              }
              return view(prior.get("id", UUID.class));
            }
            var course =
                sql.fetchOne(
                    "select id,capacity,status from admissions.trial_course"
                        + " where id=? and school_id=?",
                    command.trialCourseId(),
                    command.schoolId());
            if (course == null) throw new AccessDeniedException("试听课程不存在或不可访问");
            if (!"ACTIVE".equals(course.get("status", String.class))) {
              throw new TrialConflict("TRIAL_COURSE_INACTIVE");
            }
            var customer =
                sql.fetchOne(
                    "select id,school_id,owner_id,source_category_id,channel_id,merged_into_id"
                        + " from admissions.customer where id=? and school_id=?",
                    command.customerId(),
                    command.schoolId());
            if (customer == null) throw new AccessDeniedException("客户不存在或不可访问");
            if (customer.get("merged_into_id", UUID.class) != null) {
              throw new TrialConflict("CUSTOMER_MERGED");
            }
            if (!customers.canAccessWithinCurrentScope(
                command.schoolId(),
                customer.get("owner_id", UUID.class),
                customer.get("source_category_id", UUID.class),
                customer.get("channel_id", UUID.class),
                true)) {
              throw new AccessDeniedException("客户不存在或不可访问");
            }
            if (!advisorId.equals(verified.accountId())
                && organization.employeeDisplayName(advisorId) == null) {
              throw new IllegalArgumentException("试听顾问不存在或已停用");
            }
            sql.execute(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                scope.tenantId()
                    + ":trial-slot:"
                    + command.trialCourseId()
                    + ":"
                    + scheduledAt.toInstant());
            var capacity = course.get("capacity", Integer.class);
            var booked =
                sql.fetchOne(
                        "select count(*) from admissions.trial_booking"
                            + " where trial_course_id=? and scheduled_at=?::timestamptz"
                            + " and status in ('BOOKED','ATTENDED')",
                        command.trialCourseId(),
                        scheduledAt)
                    .get(0, Long.class);
            if (booked != null && booked >= capacity) {
              throw new TrialConflict("TRIAL_CAPACITY_FULL");
            }
            var duplicate =
                sql.fetchOne(
                    "select id from admissions.trial_booking"
                        + " where customer_id=? and trial_course_id=? and scheduled_at=?::timestamptz"
                        + " and status<>'CANCELED'",
                    command.customerId(),
                    command.trialCourseId(),
                    scheduledAt);
            if (duplicate != null) throw new TrialConflict("TRIAL_BOOKING_DUPLICATE");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into admissions.trial_booking"
                    + "(id,tenant_id,school_id,customer_id,trial_course_id,scheduled_at,advisor_id,"
                    + "status,request_id,fingerprint,version,created_by)"
                    + " values (?,?,?,?,?,?::timestamptz,?,'BOOKED',?,?,0,?)",
                id,
                verified.tenantId(),
                command.schoolId(),
                command.customerId(),
                command.trialCourseId(),
                scheduledAt,
                advisorId,
                command.requestId(),
                fingerprint,
                verified.accountId());
            audit(
                verified,
                command.schoolId(),
                null,
                id,
                "BOOKED",
                "customerId,trialCourseId,scheduledAt,advisorId",
                null,
                command.requestId());
            return view(id);
          });
    }
  }

  @Override
  public TrialBooking changeStatus(UUID id, UpdateTrialStatus command) {
    if (id == null) throw new IllegalArgumentException("缺少预约标识");
    if (command == null || command.requestId() == null) {
      throw new IllegalArgumentException("缺少请求标识");
    }
    if (command.expectedVersion() == null) throw new IllegalArgumentException("需要预约版本号");
    var status = requireTerminalStatus(command.status());
    var note = normalizeNote(command.resultNote());
    var fingerprint = TrialFingerprints.of(id, status, note);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            var row = lockBooking(id);
            var schoolId = row.get("school_id", UUID.class);
            requireMaintainable(verified, schoolId);
            if (command.requestId().equals(row.get("status_request_id", UUID.class))) {
              if (!fingerprint.equals(row.get("status_fingerprint", String.class))) {
                throw new TrialConflict("IDEMPOTENCY_MISMATCH");
              }
              return view(id);
            }
            if (row.get("version", Long.class) != command.expectedVersion()) {
              throw new TrialConflict("VERSION_CONFLICT");
            }
            if (!"BOOKED".equals(row.get("status", String.class))) {
              throw new TrialConflict("TRIAL_BOOKING_STATE_INVALID");
            }
            var updated =
                sql.execute(
                    "update admissions.trial_booking"
                        + " set status=?,result_note=?,status_request_id=?,status_fingerprint=?,"
                        + "version=version+1,updated_at=CURRENT_TIMESTAMP"
                        + " where id=? and version=?",
                    status,
                    note,
                    command.requestId(),
                    fingerprint,
                    id,
                    command.expectedVersion());
            if (updated != 1) throw new TrialConflict("VERSION_CONFLICT");
            audit(
                verified,
                schoolId,
                null,
                id,
                status,
                "status,resultNote",
                note,
                command.requestId());
            return view(id);
          });
    }
  }

  @Override
  public TrialBooking checkIn(UUID id, TrialCheckIn command) {
    return recordOutcome(id, command, "ATTENDED", true);
  }

  @Override
  public TrialBooking noShow(UUID id, TrialCheckIn command) {
    return recordOutcome(id, command, "NO_SHOW", false);
  }

  /**
   * 签到与爽约共用的写入口：幂等键沿用预约的 status_request_id/status_fingerprint，终态只允许写一次。
   *
   * <p>签到额外写 checked_in_at/checked_in_by；爽约只写 outcome_note，不伪造签到事实。
   */
  private TrialBooking recordOutcome(
      UUID id, TrialCheckIn command, String status, boolean checkingIn) {
    if (id == null) throw new IllegalArgumentException("缺少预约标识");
    if (command == null || command.requestId() == null) {
      throw new IllegalArgumentException("缺少请求标识");
    }
    if (command.expectedVersion() == null) throw new IllegalArgumentException("需要预约版本号");
    var note = normalizeNote(command.note());
    var fingerprint = TrialFingerprints.of(id, status, note);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            var row = lockBooking(id);
            var schoolId = row.get("school_id", UUID.class);
            requireMaintainable(verified, schoolId);
            if (command.requestId().equals(row.get("status_request_id", UUID.class))) {
              if (!fingerprint.equals(row.get("status_fingerprint", String.class))) {
                throw new TrialConflict("IDEMPOTENCY_MISMATCH");
              }
              return view(id);
            }
            if (row.get("version", Long.class) != command.expectedVersion()) {
              throw new TrialConflict("VERSION_CONFLICT");
            }
            if (!"BOOKED".equals(row.get("status", String.class))) {
              throw new TrialConflict("TRIAL_BOOKING_STATE_INVALID");
            }
            int updated =
                checkingIn
                    ? sql.execute(
                        "update admissions.trial_booking"
                            + " set status=?,outcome_note=?,checked_in_at=CURRENT_TIMESTAMP,"
                            + "checked_in_by=?,status_request_id=?,status_fingerprint=?,"
                            + "version=version+1,updated_at=CURRENT_TIMESTAMP"
                            + " where id=? and version=?",
                        status,
                        note,
                        verified.accountId(),
                        command.requestId(),
                        fingerprint,
                        id,
                        command.expectedVersion())
                    : sql.execute(
                        "update admissions.trial_booking"
                            + " set status=?,outcome_note=?,status_request_id=?,status_fingerprint=?,"
                            + "version=version+1,updated_at=CURRENT_TIMESTAMP"
                            + " where id=? and version=?",
                        status,
                        note,
                        command.requestId(),
                        fingerprint,
                        id,
                        command.expectedVersion());
            if (updated != 1) throw new TrialConflict("VERSION_CONFLICT");
            audit(
                verified,
                schoolId,
                null,
                id,
                checkingIn ? "CHECKED_IN" : "NO_SHOW",
                checkingIn ? "status,checkedInAt,checkedInBy,outcomeNote" : "status,outcomeNote",
                note,
                command.requestId());
            return view(id);
          });
    }
  }

  @Override
  public TrialConversionState prepareConversion(UUID id, Long expectedVersion, String fingerprint) {
    if (id == null) throw new IllegalArgumentException("缺少预约标识");
    if (expectedVersion == null) throw new IllegalArgumentException("需要预约版本号");
    if (fingerprint == null || fingerprint.length() != 64) {
      throw new IllegalArgumentException("缺少转化指纹");
    }
    var scope = actors.requireAction("TRIAL_MAINTAIN");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
          var row = lockBooking(id);
          var schoolId = row.get("school_id", UUID.class);
          requireMaintainable(verified, schoolId);
          var enrollmentId = row.get("enrollment_id", UUID.class);
          if (enrollmentId != null) {
            if (!fingerprint.equals(row.get("convert_fingerprint", String.class))) {
              throw new TrialConflict("TRIAL_ALREADY_CONVERTED");
            }
            return state(row, enrollmentId);
          }
          if (row.get("version", Long.class) != expectedVersion) {
            throw new TrialConflict("VERSION_CONFLICT");
          }
          var status = row.get("status", String.class);
          if (!"BOOKED".equals(status) && !"ATTENDED".equals(status)) {
            throw new TrialConflict("TRIAL_BOOKING_STATE_INVALID");
          }
          return state(row, null);
        });
  }

  @Override
  public TrialBooking completeConversion(
      UUID id, UUID enrollmentId, UUID requestId, String fingerprint) {
    if (id == null) throw new IllegalArgumentException("缺少预约标识");
    if (enrollmentId == null) throw new IllegalArgumentException("缺少报名标识");
    if (requestId == null) throw new IllegalArgumentException("缺少请求标识");
    if (fingerprint == null || fingerprint.length() != 64) {
      throw new IllegalArgumentException("缺少转化指纹");
    }
    var scope = actors.requireAction("TRIAL_MAINTAIN");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
          var row = lockBooking(id);
          var schoolId = row.get("school_id", UUID.class);
          requireMaintainable(verified, schoolId);
          var existing = row.get("enrollment_id", UUID.class);
          if (existing != null) {
            if (requestId.equals(row.get("convert_request_id", UUID.class))
                && fingerprint.equals(row.get("convert_fingerprint", String.class))) {
              return view(id);
            }
            throw new TrialConflict("TRIAL_ALREADY_CONVERTED");
          }
          var status = row.get("status", String.class);
          if (!"BOOKED".equals(status) && !"ATTENDED".equals(status)) {
            throw new TrialConflict("TRIAL_BOOKING_STATE_INVALID");
          }
          var version = row.get("version", Long.class);
          var updated =
              sql.execute(
                  "update admissions.trial_booking"
                      + " set status='CONVERTED',enrollment_id=?,convert_request_id=?,"
                      + "convert_fingerprint=?,version=version+1,updated_at=CURRENT_TIMESTAMP"
                      + " where id=? and version=?",
                  enrollmentId,
                  requestId,
                  fingerprint,
                  id,
                  version);
          if (updated != 1) throw new TrialConflict("VERSION_CONFLICT");
          audit(
              verified,
              schoolId,
              null,
              id,
              "CONVERTED",
              "status,enrollmentId",
              enrollmentId.toString(),
              requestId);
          return view(id);
        });
  }

  @Override
  public List<TrialBooking> list(UUID schoolId, String from, String to, String status) {
    if (schoolId == null) throw new IllegalArgumentException("缺少校区标识");
    var filter = normalizeStatusFilter(status);
    var begin = parseDayStart(from);
    var end = parseDayEnd(to);
    var scope = actors.requireAction("TRIAL_READ");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TRIAL_READ");
          requireReadable(verified, schoolId);
          var text = new StringBuilder(BOOKING_SELECT).append(" where b.school_id=?");
          var args = new ArrayList<Object>();
          args.add(schoolId);
          if (begin != null) {
            text.append(" and b.scheduled_at>=?::timestamptz");
            args.add(begin);
          }
          if (end != null) {
            text.append(" and b.scheduled_at<?::timestamptz");
            args.add(end);
          }
          if (filter != null) {
            text.append(" and b.status=?");
            args.add(filter);
          }
          text.append(" order by b.scheduled_at desc,b.id limit 500");
          var names = new HashMap<UUID, String>();
          Function<UUID, String> resolve =
              advisorId ->
                  advisorId == null
                      ? null
                      : names.computeIfAbsent(advisorId, organization::employeeDisplayName);
          return sql.fetch(text.toString(), args.toArray()).stream()
              .map(row -> view(row, resolve))
              .toList();
        });
  }

  @Override
  public TrialBooking detail(UUID id) {
    if (id == null) throw new IllegalArgumentException("缺少预约标识");
    var scope = actors.requireAction("TRIAL_READ");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TRIAL_READ");
          var row = sql.fetchOne(BOOKING_SELECT + " where b.id=?", id);
          if (row == null) throw new AccessDeniedException("试听预约不存在或不可访问");
          requireReadable(verified, row.get("school_id", UUID.class));
          return view(row, organization::employeeDisplayName);
        });
  }

  private Record lockBooking(UUID id) {
    var row = sql.fetchOne(LOCK_SELECT, id);
    if (row == null) throw new AccessDeniedException("试听预约不存在或不可访问");
    return row;
  }

  private TrialConversionState state(Record row, UUID enrollmentId) {
    return new TrialConversionState(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("customer_id", UUID.class),
        row.get("advisor_id", UUID.class),
        row.get("status", String.class),
        row.get("version", Long.class),
        enrollmentId,
        row.get("convert_request_id", UUID.class),
        row.get("convert_fingerprint", String.class));
  }

  private TrialBooking view(UUID id) {
    var row = sql.fetchOne(BOOKING_SELECT + " where b.id=?", id);
    if (row == null) throw new AccessDeniedException("试听预约不存在或不可访问");
    return view(row, organization::employeeDisplayName);
  }

  private TrialBooking view(Record row, Function<UUID, String> advisorNames) {
    var scheduledAt = row.get("scheduled_at", OffsetDateTime.class);
    var checkedInAt = row.get("checked_in_at", OffsetDateTime.class);
    var advisorId = row.get("advisor_id", UUID.class);
    return new TrialBooking(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("customer_id", UUID.class),
        row.get("customer_name", String.class),
        row.get("customer_version", Long.class),
        row.get("trial_course_id", UUID.class),
        row.get("course_name", String.class),
        scheduledAt == null ? null : scheduledAt.atZoneSameInstant(LOCAL_ZONE).format(ISO),
        advisorId,
        advisorNames.apply(advisorId),
        row.get("status", String.class),
        row.get("result_note", String.class),
        checkedInAt == null ? null : checkedInAt.atZoneSameInstant(LOCAL_ZONE).format(ISO),
        row.get("checked_in_by", UUID.class),
        row.get("outcome_note", String.class),
        row.get("enrollment_id", UUID.class),
        row.get("version", Long.class));
  }

  private void audit(
      Actor actor,
      UUID schoolId,
      UUID courseId,
      UUID bookingId,
      String action,
      String changedFields,
      String detail,
      UUID requestId) {
    sql.execute(
        "insert into audit.trial_event"
            + "(tenant_id,actor_id,school_id,trial_course_id,trial_booking_id,action,changed_fields,detail,request_id,trace_id)"
            + " values (?,?,?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        schoolId,
        courseId,
        bookingId,
        action,
        TrialCourseService.truncate(changedFields, 200),
        TrialCourseService.truncate(detail, 500),
        requestId,
        RequestTrace.id());
  }

  static OffsetDateTime parseScheduledAt(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少试听时间");
    var text = value.strip();
    try {
      return OffsetDateTime.parse(text).atZoneSameInstant(LOCAL_ZONE).toOffsetDateTime();
    } catch (DateTimeParseException error) {
      try {
        return LocalDateTime.parse(text).atZone(LOCAL_ZONE).toOffsetDateTime();
      } catch (DateTimeParseException second) {
        throw new IllegalArgumentException("试听时间格式应为 ISO 日期时间，例如 2026-03-01T19:00:00+08:00");
      }
    }
  }

  static String requireTerminalStatus(String value) {
    var status = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    if (!TERMINAL_STATUSES.contains(status)) {
      throw new IllegalArgumentException("签到状态只能是 ATTENDED、NO_SHOW 或 CANCELED");
    }
    return status;
  }

  static String normalizeNote(String value) {
    if (value == null || value.isBlank()) return null;
    var note = value.strip();
    if (note.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("备注包含非法字符");
    }
    if (note.length() > 500) throw new IllegalArgumentException("备注不能超过 500 个字符");
    return note;
  }

  private static String normalizeStatusFilter(String value) {
    if (value == null || value.isBlank()) return null;
    var status = value.strip().toUpperCase(Locale.ROOT);
    if (!STATUSES.contains(status)) throw new IllegalArgumentException("无效的预约状态");
    return status;
  }

  private static OffsetDateTime parseDayStart(String value) {
    var day = parseDay(value);
    return day == null ? null : day.atStartOfDay(LOCAL_ZONE).toOffsetDateTime();
  }

  private static OffsetDateTime parseDayEnd(String value) {
    var day = parseDay(value);
    return day == null ? null : day.plusDays(1).atStartOfDay(LOCAL_ZONE).toOffsetDateTime();
  }

  private static LocalDate parseDay(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException("日期格式应为 YYYY-MM-DD");
    }
  }

  private void requireReadable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无权查看该校区试听预约");
    }
  }

  private void requireMaintainable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无权维护该校区试听预约");
    }
    if (!schools.require(schoolId).active()) {
      throw new IllegalArgumentException("校区已停用");
    }
  }
}
