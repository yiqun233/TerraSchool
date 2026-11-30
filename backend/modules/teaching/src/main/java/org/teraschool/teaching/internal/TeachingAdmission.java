package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.teraschool.enrollment.api.AdmissionGate;
import org.teraschool.enrollment.api.AdmissionGate.Checkpoint;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentAccess.EnrollmentRef;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessDocumentFiles;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.SeatReservations;
import org.teraschool.teaching.api.TeachingConflict;

@Component
class TeachingAdmission implements SeatReservations {
  private final DSLContext sql;
  private final AdmissionGate admission;
  private final EnrollmentAccess enrollments;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final TenantTransactions tx;
  private final BusinessDocumentFiles documents;

  TeachingAdmission(
      DSLContext sql,
      AdmissionGate admission,
      EnrollmentAccess enrollments,
      CurrentActor actors,
      SchoolAccess schools,
      TenantTransactions tx,
      BusinessDocumentFiles documents) {
    this.sql = sql;
    this.admission = admission;
    this.enrollments = enrollments;
    this.actors = actors;
    this.schools = schools;
    this.tx = tx;
    this.documents = documents;
  }

  @Override
  public List<Seat> seats(UUID classId) {
    var actor = actors.requireAction("TEACHING_READ");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var klass = requireClass(actors.requireActionInTransaction("TEACHING_READ"), classId);
          return sql.fetch(
                  "select id,class_id,enrollment_id,expires_on from teaching.seat_hold"
                      + " where class_id=? and ended_at is null and expires_on>=current_date"
                      + " order by expires_on,id",
                  klass.get("id", UUID.class))
              .map(this::view);
        });
  }

  @Override
  public Seat hold(UUID classId, Place input) {
    if (input == null || input.enrollmentId() == null || input.expiresOn() == null)
      throw new IllegalArgumentException("需要报名与留位截止日");
    LocalDate until;
    try {
      until = LocalDate.parse(input.expiresOn());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("留位截止日无效");
    }
    if (until.isBefore(LocalDate.now())) throw new IllegalArgumentException("留位截止日不能早于今天");
    var actor = actors.requireAction("TEACHING_MAINTAIN");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireResourceInTransaction("TEACHING", true);
          var klass = requireClass(verified, classId);
          var enrollment = enrollments.require(input.enrollmentId());
          var school = klass.get("school_id", UUID.class);
          var type = klass.get("class_type", String.class);
          if (!schools.require(school).active()
              || !"ACTIVE".equals(klass.get("status", String.class)))
            throw new TeachingConflict("CLASS_NOT_ACTIVE");
          if ("ONE_ON_ONE".equals(type))
            throw new TeachingConflict("RESERVE_ONE_ON_ONE_WITH_DRAFT");
          if (!school.equals(enrollment.schoolId())) throw new AccessDeniedException("留位报名须属于同校");
          var campus = klass.get("campus_id", UUID.class);
          if (campus != null
              && enrollment.campusId() != null
              && !campus.equals(enrollment.campusId()))
            throw new TeachingConflict("CAMPUS_MISMATCH");
          if (enrollment.courses().stream()
              .noneMatch(
                  course -> course.curriculumId().equals(klass.get("curriculum_id", UUID.class))))
            throw new TeachingConflict("ENROLLMENT_COURSE_MISMATCH");
          if (sql.fetchOne(
                  "select 1 from teaching.enrollment_class where class_id=? and enrollment_id=? and active",
                  classId,
                  enrollment.id())
              != null) throw new TeachingConflict("TARGET_CLASS_ALREADY_ACTIVE");
          require(enrollment, type, Checkpoint.HOLD, LocalDate.now(), null);
          var old =
              sql.fetchOne(
                  "select id,class_id,enrollment_id,expires_on from teaching.seat_hold"
                      + " where class_id=? and enrollment_id=? and ended_at is null",
                  classId,
                  enrollment.id());
          if (old != null && !old.get("expires_on", LocalDate.class).isBefore(LocalDate.now())) {
            if (old.get("expires_on", LocalDate.class).equals(until)) return view(old);
            throw new TeachingConflict("SEAT_ALREADY_HELD");
          }
          if (old != null)
            sql.execute(
                "update teaching.seat_hold set ended_at=current_timestamp,end_reason='EXPIRED' where id=?",
                old.get("id", UUID.class));
          var capacity = klass.get("capacity", Integer.class);
          if (capacity != null
              && klass.get("member_count", Long.class) + reserved(classId, null) >= capacity)
            throw new TeachingConflict("CLASS_CAPACITY_REACHED");
          var id = UUID.randomUUID();
          sql.execute(
              "insert into teaching.seat_hold(id,tenant_id,class_id,enrollment_id,expires_on,created_by)"
                  + " values (?,?,?,?,?,?)",
              id,
              verified.tenantId(),
              classId,
              enrollment.id(),
              until,
              verified.accountId());
          documents.audit(
              verified.tenantId(),
              school,
              verified.accountId(),
              id,
              "CLASS_SEAT_HELD",
              until.toString());
          return new Seat(id, classId, enrollment.id(), until.toString());
        });
  }

  @Override
  public void release(UUID classId, UUID reservationId) {
    var actor = actors.requireAction("TEACHING_MAINTAIN");
    tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireResourceInTransaction("TEACHING", true);
          var klass = requireClass(verified, classId);
          if (sql.execute(
                  "update teaching.seat_hold set ended_at=current_timestamp,ended_by=?,end_reason='RELEASED'"
                      + " where class_id=? and id=? and ended_at is null",
                  verified.accountId(),
                  classId,
                  reservationId)
              == 1)
            documents.audit(
                verified.tenantId(),
                klass.get("school_id", UUID.class),
                verified.accountId(),
                reservationId,
                "CLASS_SEAT_RELEASED",
                "");
          return null;
        });
  }

  int reserved(UUID classId, UUID exceptEnrollment) {
    return sql.fetchOne(
            "select count(*)::integer from teaching.seat_hold where class_id=?"
                + " and ended_at is null and expires_on>=current_date"
                + " and (cast(? as uuid) is null or enrollment_id<>?)",
            classId,
            exceptEnrollment,
            exceptEnrollment)
        .get(0, Integer.class);
  }

  void joined(UUID classId, UUID enrollmentId, UUID actor) {
    sql.execute(
        "update teaching.seat_hold set ended_at=current_timestamp,ended_by=?,end_reason='JOINED'"
            + " where class_id=? and enrollment_id=? and ended_at is null and expires_on>=current_date",
        actor,
        classId,
        enrollmentId);
  }

  void endClassHolds(UUID classId, UUID actor) {
    sql.execute(
        "update teaching.seat_hold set ended_at=current_timestamp,ended_by=?,"
            + " end_reason=case when expires_on<current_date then 'EXPIRED' else 'RELEASED' end"
            + " where class_id=? and ended_at is null",
        actor,
        classId);
  }

  void requireSeat(EnrollmentRef enrollment, String type) {
    require(enrollment, type, Checkpoint.HOLD, LocalDate.now(), null);
    require(enrollment, type, Checkpoint.JOIN, LocalDate.now(), null);
  }

  /** 一对一草稿已占用教师和教室资源，发布才形成正式预约。 */
  void requireAppointment(UUID classId, Checkpoint checkpoint, LocalDate lessonDate) {
    var type = classType(classId);
    if (!"ONE_ON_ONE".equals(type)) return;
    var on = lessonDate.isAfter(LocalDate.now()) ? lessonDate : LocalDate.now();
    for (var enrollment :
        sql.fetch(
                "select enrollment_id from teaching.enrollment_class"
                    + " where class_id=? and active",
                classId)
            .getValues("enrollment_id", UUID.class))
      require(enrollments.require(enrollment), type, checkpoint, on, null);
  }

  void requireLessonPayment(
      UUID classId, UUID enrollmentId, LocalDate lessonDate, UUID actualLessonId) {
    require(
        enrollments.require(enrollmentId),
        classType(classId),
        Checkpoint.START,
        lessonDate,
        actualLessonId);
  }

  private void require(
      EnrollmentRef enrollment, String type, Checkpoint checkpoint, LocalDate on, UUID lessonId) {
    if (!admission.permits(enrollment, type, checkpoint, on, lessonId))
      throw new TeachingConflict("PAYMENT_REQUIRED_" + checkpoint.name());
  }

  private String classType(UUID classId) {
    var type = sql.fetchOne("select class_type from teaching.class where id=?", classId);
    return type == null ? null : type.get("class_type", String.class);
  }

  private Record requireClass(Actor actor, UUID id) {
    var row =
        sql.fetchOne(
            "select c.*, (select count(*) from teaching.enrollment_class m"
                + " where m.class_id=c.id and m.active) member_count from teaching.class c where c.id=?",
            id);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("无该班级权限");
    return row;
  }

  private Seat view(Record row) {
    return new Seat(
        row.get("id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("expires_on", LocalDate.class).toString());
  }
}
