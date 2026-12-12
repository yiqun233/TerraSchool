package org.teraschool.admissions.internal;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CreateTrialRequest;
import org.teraschool.admissions.api.CustomerQueries;
import org.teraschool.admissions.api.TrialBooking;
import org.teraschool.admissions.api.TrialBookingCommands;
import org.teraschool.admissions.api.TrialBookingQueries;
import org.teraschool.admissions.api.TrialFingerprints;
import org.teraschool.admissions.api.TrialRequest;
import org.teraschool.admissions.api.TrialRequestCommands;
import org.teraschool.admissions.api.TrialRequestConflict;
import org.teraschool.admissions.api.TrialRequestQueries;
import org.teraschool.approval.api.ApprovalCommands;
import org.teraschool.approval.api.ApprovalRequestView;
import org.teraschool.approval.api.CreateApprovalRequest;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 试听申请：登记客户的试听意愿并同事务生成一张 TRIAL_REQUEST 审批单。
 *
 * <p>审批结果由审批模块终审后经 {@link org.teraschool.approval.api.TrialApprovalLink} 回写本表状态；申请被撤销、 审批失效时同样回写为
 * CANCELED。审批通过后由 {@link #convert} 转为试听预约，回填 bookingId 并保证按请求号幂等。
 */
@Service
class TrialRequestService implements TrialRequestCommands, TrialRequestQueries {
  private static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
  private static final Set<String> STATUSES = Set.of("PENDING", "APPROVED", "REJECTED", "CANCELED");
  private static final String REQUEST_SELECT =
      "select r.id,r.school_id,r.customer_id,c.name as customer_name,r.trial_course_id,"
          + "tc.name as course_name,r.preferred_date,r.preferred_time_note,r.note,r.status,"
          + "r.approval_id,r.booking_id,r.requested_by,r.created_at,r.version"
          + " from admissions.trial_request r"
          + " join admissions.customer c on c.tenant_id=r.tenant_id and c.id=r.customer_id"
          + " left join admissions.trial_course tc on tc.tenant_id=r.tenant_id"
          + " and tc.id=r.trial_course_id";
  private static final String LOCK_SELECT =
      "select id,school_id,customer_id,trial_course_id,status,approval_id,booking_id,"
          + "convert_request_id,convert_fingerprint,version"
          + " from admissions.trial_request where id=? for update";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final CustomerQueries customers;
  private final ApprovalCommands approvals;
  private final TrialBookingCommands bookings;
  private final TrialBookingQueries bookingQueries;

  TrialRequestService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      CustomerQueries customers,
      ApprovalCommands approvals,
      TrialBookingCommands bookings,
      TrialBookingQueries bookingQueries) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.customers = customers;
    this.approvals = approvals;
    this.bookings = bookings;
    this.bookingQueries = bookingQueries;
  }

  @Override
  public TrialRequest create(CreateTrialRequest command) {
    if (command == null) throw new IllegalArgumentException("缺少试听申请内容");
    if (command.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
    if (command.schoolId() == null) throw new IllegalArgumentException("缺少校区标识");
    if (command.customerId() == null) throw new IllegalArgumentException("缺少客户标识");
    if (command.preferredDate() == null) throw new IllegalArgumentException("缺少期望试听日期");
    var timeNote = text(command.preferredTimeNote(), 100, "期望时间说明");
    var note = text(command.note(), 200, "申请备注");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            requireMaintainable(verified, command.schoolId());
            var fingerprint =
                TrialFingerprints.of(
                    command.schoolId(),
                    command.customerId(),
                    command.trialCourseId(),
                    command.preferredDate(),
                    timeNote,
                    note);
            var prior =
                sql.fetchOne(
                    "select id,fingerprint from admissions.trial_request"
                        + " where requested_by=? and request_id=?",
                    verified.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class))) {
                throw new TrialRequestConflict("IDEMPOTENCY_MISMATCH");
              }
              return view(prior.get("id", UUID.class));
            }
            var customer =
                sql.fetchOne(
                    "select id,school_id,owner_id,source_category_id,channel_id,merged_into_id"
                        + " from admissions.customer where id=? and school_id=?",
                    command.customerId(),
                    command.schoolId());
            if (customer == null) throw new AccessDeniedException("客户不存在或不可访问");
            if (customer.get("merged_into_id", UUID.class) != null) {
              throw new TrialRequestConflict("CUSTOMER_MERGED");
            }
            if (!customers.canAccessWithinCurrentScope(
                command.schoolId(),
                customer.get("owner_id", UUID.class),
                customer.get("source_category_id", UUID.class),
                customer.get("channel_id", UUID.class),
                true)) {
              throw new AccessDeniedException("客户不存在或不可访问");
            }
            if (command.trialCourseId() != null) {
              var course =
                  sql.fetchOne(
                      "select id from admissions.trial_course where id=? and school_id=?",
                      command.trialCourseId(),
                      command.schoolId());
              if (course == null) throw new AccessDeniedException("试听课程不存在或不可访问");
            }
            var pending =
                sql.fetchOne(
                    "select id from admissions.trial_request"
                        + " where school_id=? and customer_id=? and status='PENDING'"
                        + " and trial_course_id is not distinct from ?",
                    command.schoolId(),
                    command.customerId(),
                    command.trialCourseId());
            if (pending != null) throw new TrialRequestConflict("TRIAL_REQUEST_ALREADY_PENDING");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into admissions.trial_request"
                    + "(id,tenant_id,school_id,customer_id,trial_course_id,preferred_date,"
                    + "preferred_time_note,note,status,requested_by,request_id,fingerprint,version)"
                    + " values (?,?,?,?,?,?,?,?,'PENDING',?,?,?,0)",
                id,
                verified.tenantId(),
                command.schoolId(),
                command.customerId(),
                command.trialCourseId(),
                command.preferredDate(),
                timeNote,
                note,
                verified.accountId(),
                command.requestId(),
                fingerprint);
            audit(
                verified,
                id,
                command.schoolId(),
                command.trialCourseId(),
                null,
                "TRIAL_REQUEST_CREATED",
                "customerId,trialCourseId,preferredDate",
                note,
                command.requestId());
            var reason = "试听申请：期望日期 " + command.preferredDate();
            if (timeNote != null) reason = reason + "，" + timeNote;
            ApprovalRequestView approval =
                approvals.request(
                    new CreateApprovalRequest(
                        command.requestId(),
                        null,
                        "TRIAL_REQUEST",
                        null,
                        reason,
                        null,
                        null,
                        null,
                        id));
            sql.execute(
                "update admissions.trial_request set approval_id=?,updated_at=CURRENT_TIMESTAMP"
                    + " where id=?",
                approval.id(),
                id);
            return view(id);
          });
    }
  }

  @Override
  public TrialRequest cancel(UUID id, long expectedVersion) {
    if (id == null) throw new IllegalArgumentException("缺少试听申请标识");
    if (expectedVersion < 0) throw new IllegalArgumentException("需要申请版本号");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select id,school_id,status,version,approval_id from admissions.trial_request"
                        + " where id=?",
                    id);
            if (row == null) throw new AccessDeniedException("试听申请不存在或不可访问");
            requireMaintainable(verified, row.get("school_id", UUID.class));
            var status = row.get("status", String.class);
            if ("CANCELED".equals(status) && row.get("version", Long.class) == expectedVersion) {
              return view(id);
            }
            if (!"PENDING".equals(status)) {
              throw new TrialRequestConflict("TRIAL_REQUEST_NOT_PENDING");
            }
            if (row.get("version", Long.class) != expectedVersion) {
              throw new TrialRequestConflict("VERSION_CONFLICT");
            }
            var approvalId = row.get("approval_id", UUID.class);
            if (approvalId == null) {
              throw new TrialRequestConflict("TRIAL_REQUEST_APPROVAL_MISSING");
            }
            approvals.withdrawTrial(approvalId);
            return view(id);
          });
    }
  }

  @Override
  public TrialBooking convert(UUID id, ConvertTrialRequest command) {
    if (id == null) throw new IllegalArgumentException("缺少试听申请标识");
    if (command == null || command.requestId() == null) {
      throw new IllegalArgumentException("缺少请求标识");
    }
    var scheduledAt = TrialBookingService.parseScheduledAt(command.scheduledAt());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            var row = sql.fetchOne(LOCK_SELECT, id);
            if (row == null) throw new AccessDeniedException("试听申请不存在或不可访问");
            var schoolId = row.get("school_id", UUID.class);
            requireMaintainable(verified, schoolId);
            if (!"APPROVED".equals(row.get("status", String.class))) {
              throw new TrialRequestConflict("TRIAL_REQUEST_NOT_APPROVED");
            }
            var courseId =
                command.trialCourseId() == null
                    ? row.get("trial_course_id", UUID.class)
                    : command.trialCourseId();
            if (courseId == null) throw new IllegalArgumentException("需要试听课程");
            var advisorId =
                command.advisorId() == null ? verified.accountId() : command.advisorId();
            var fingerprint =
                TrialFingerprints.of(id, courseId, scheduledAt.toInstant(), advisorId);
            var previousRequestId = row.get("convert_request_id", UUID.class);
            if (previousRequestId != null) {
              if (!previousRequestId.equals(command.requestId())) {
                throw new TrialRequestConflict("TRIAL_REQUEST_ALREADY_CONVERTED");
              }
              if (!fingerprint.equals(row.get("convert_fingerprint", String.class))) {
                throw new TrialRequestConflict("IDEMPOTENCY_MISMATCH");
              }
              var bookingId = row.get("booking_id", UUID.class);
              if (bookingId == null) {
                throw new TrialRequestConflict("TRIAL_REQUEST_ALREADY_CONVERTED");
              }
              return bookingQueries.detail(bookingId);
            }
            if (row.get("booking_id", UUID.class) != null) {
              throw new TrialRequestConflict("TRIAL_REQUEST_ALREADY_CONVERTED");
            }
            var booking =
                bookings.book(
                    new org.teraschool.admissions.api.TrialBookingCommands.CreateTrialBooking(
                        command.requestId(),
                        schoolId,
                        row.get("customer_id", UUID.class),
                        courseId,
                        command.scheduledAt(),
                        advisorId));
            var updated =
                sql.execute(
                    "update admissions.trial_request set booking_id=?,convert_request_id=?,"
                        + "convert_fingerprint=?,version=version+1,updated_at=CURRENT_TIMESTAMP"
                        + " where id=? and status='APPROVED' and version=?",
                    booking.id(),
                    command.requestId(),
                    fingerprint,
                    id,
                    row.get("version", Long.class));
            if (updated != 1) throw new TrialRequestConflict("VERSION_CONFLICT");
            audit(
                verified,
                id,
                schoolId,
                courseId,
                booking.id(),
                "TRIAL_REQUEST_CONVERTED",
                "bookingId,trialCourseId,scheduledAt",
                null,
                command.requestId());
            return booking;
          });
    }
  }

  @Override
  public List<TrialRequest> list(UUID schoolId, String status) {
    if (schoolId == null) throw new IllegalArgumentException("缺少校区标识");
    var filter = normalizeStatusFilter(status);
    var scope = actors.requireAction("TRIAL_READ");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TRIAL_READ");
          requireReadable(verified, schoolId);
          var text = new StringBuilder(REQUEST_SELECT).append(" where r.school_id=?");
          var args = new ArrayList<Object>();
          args.add(schoolId);
          if (filter != null) {
            text.append(" and r.status=?");
            args.add(filter);
          }
          text.append(" order by r.created_at desc,r.id limit 200");
          return sql.fetch(text.toString(), args.toArray()).stream().map(this::view).toList();
        });
  }

  @Override
  public TrialRequest detail(UUID id) {
    if (id == null) throw new IllegalArgumentException("缺少试听申请标识");
    var scope = actors.requireAction("TRIAL_READ");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TRIAL_READ");
          var row = sql.fetchOne(REQUEST_SELECT + " where r.id=?", id);
          if (row == null) throw new AccessDeniedException("试听申请不存在或不可访问");
          requireReadable(verified, row.get("school_id", UUID.class));
          return view(row);
        });
  }

  private TrialRequest view(UUID id) {
    var row = sql.fetchOne(REQUEST_SELECT + " where r.id=?", id);
    if (row == null) throw new AccessDeniedException("试听申请不存在或不可访问");
    return view(row);
  }

  private TrialRequest view(Record row) {
    var createdAt = row.get("created_at", OffsetDateTime.class);
    return new TrialRequest(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("customer_id", UUID.class),
        row.get("customer_name", String.class),
        row.get("trial_course_id", UUID.class),
        row.get("course_name", String.class),
        row.get("preferred_date", LocalDate.class),
        row.get("preferred_time_note", String.class),
        row.get("note", String.class),
        row.get("status", String.class),
        row.get("approval_id", UUID.class),
        row.get("booking_id", UUID.class),
        row.get("requested_by", UUID.class),
        createdAt == null ? null : createdAt.atZoneSameInstant(LOCAL_ZONE).format(ISO),
        row.get("version", Long.class));
  }

  private void audit(
      Actor actor,
      UUID requestId,
      UUID schoolId,
      UUID courseId,
      UUID bookingId,
      String action,
      String changedFields,
      String detail,
      UUID commandRequestId) {
    sql.execute(
        "insert into audit.trial_event"
            + "(tenant_id,actor_id,school_id,trial_request_id,trial_course_id,trial_booking_id,"
            + "action,changed_fields,detail,request_id,trace_id)"
            + " values (?,?,?,?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        schoolId,
        requestId,
        courseId,
        bookingId,
        action,
        TrialCourseService.truncate(changedFields, 200),
        TrialCourseService.truncate(detail, 500),
        commandRequestId,
        RequestTrace.id());
  }

  private static String normalizeStatusFilter(String value) {
    if (value == null || value.isBlank()) return null;
    var status = value.strip().toUpperCase(Locale.ROOT);
    if (!STATUSES.contains(status)) throw new IllegalArgumentException("无效的试听申请状态");
    return status;
  }

  private static String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    }
    return text;
  }

  private void requireReadable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无权查看该校区试听申请");
    }
  }

  private void requireMaintainable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无权维护该校区试听申请");
    }
    if (!schools.require(schoolId).active()) {
      throw new IllegalArgumentException("校区已停用");
    }
  }
}
