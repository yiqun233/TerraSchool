package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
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
import org.teraschool.teaching.api.ClassMemberView;
import org.teraschool.teaching.api.GuestMakeup;
import org.teraschool.teaching.api.TeachingConflict;

@Service
class GuestMakeupService implements GuestMakeup {
  private static final String MAINTAIN = "TEACHING_MAINTAIN";
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final SchoolAccess schools;
  private final CurrentActor actors;
  private final TeachingLookups lookups;
  private final TeachingNotices notices;

  GuestMakeupService(
      DSLContext sql,
      TenantTransactions tx,
      SchoolAccess schools,
      CurrentActor actors,
      TeachingLookups lookups,
      TeachingNotices notices) {
    this.sql = sql;
    this.tx = tx;
    this.schools = schools;
    this.actors = actors;
    this.lookups = lookups;
    this.notices = notices;
  }

  @Override
  public GuestMakeupOptions options(UUID sourceLessonId) {
    var actor = actors.requireAction(MAINTAIN);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var source = lesson(actors.requireActionInTransaction(MAINTAIN), sourceLessonId);
          requireSource(source);
          var eligible = lookups.makeupEligible(sourceLessonId, null);
          if (eligible.isEmpty()) return new GuestMakeupOptions(List.of(), List.of());
          var members =
              sql.fetch(
                      "select e.id,s.name from enrollment.enrollment e"
                          + " join archive.student s on s.id=e.student_id where e.id=any(cast(? as uuid[])) order by s.name,e.id",
                      (Object) eligible.toArray(UUID[]::new))
                  .map(
                      item ->
                          new ClassMemberView(
                              item.get("id", UUID.class),
                              item.get("name", String.class),
                              null,
                              "ACTIVE"));
          var now = LocalDateTime.now();
          var targets =
              sql.fetch(
                      "select l.id,c.name,l.lesson_date,l.starts_at,l.ends_at"
                          + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                          + " where c.school_id=? and c.id<>? and c.status='ACTIVE' and c.class_type<>'ONE_ON_ONE'"
                          + " and l.status='PUBLISHED' and l.curriculum_id=? and l.lesson_date>?"
                          + " and l.lesson_date+l.starts_at>?"
                          + " and not exists(select 1 from teaching.school_closure sc"
                          + " where sc.school_id=c.school_id and sc.closed_on=l.lesson_date and sc.active)"
                          + " and not exists(select 1 from teaching.lesson_makeup m where m.makeup_lesson_id=l.id)"
                          + " and not exists(select 1 from teaching.attendance a where a.lesson_id=l.id)"
                          + " order by l.lesson_date,l.starts_at,c.name,l.id limit 100",
                      source.get("school_id", UUID.class),
                      source.get("class_id", UUID.class),
                      source.get("curriculum_id", UUID.class),
                      source.get("lesson_date", LocalDate.class),
                      now)
                  .map(
                      item ->
                          new GuestMakeupLesson(
                              item.get("id", UUID.class),
                              item.get("name", String.class),
                              lookups.date(item.get("lesson_date", LocalDate.class)),
                              lookups.time(item.get("starts_at", LocalTime.class)),
                              lookups.time(item.get("ends_at", LocalTime.class))));
          return new GuestMakeupOptions(members, targets);
        });
  }

  @Override
  public GuestMakeupReservation schedule(UUID sourceLessonId, ScheduleGuestMakeup command) {
    if (command == null
        || command.requestId() == null
        || command.targetLessonId() == null
        || command.enrollmentId() == null
        || command.reason() == null) throw new IllegalArgumentException("需要请求编号、补课课次、学员与原因");
    var reason = command.reason().strip();
    if (reason.isEmpty() || reason.length() > 200)
      throw new IllegalArgumentException("请填写 1 到 200 字的原因");
    var actor = actors.requireAction(MAINTAIN);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            var source = lesson(verified, sourceLessonId);
            var target = lesson(verified, command.targetLessonId());
            var school = source.get("school_id", UUID.class);
            if (!school.equals(target.get("school_id", UUID.class)))
              throw new AccessDeniedException("借班补课须安排在同一学校");
            if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
            var previous =
                sql.fetchOne(
                    "select source_lesson_id,target_lesson_id,enrollment_id,reason"
                        + " from teaching.lesson_makeup_guest where requested_by=? and request_id=?",
                    actor.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!sourceLessonId.equals(previous.get("source_lesson_id", UUID.class))
                  || !command.targetLessonId().equals(previous.get("target_lesson_id", UUID.class))
                  || !command.enrollmentId().equals(previous.get("enrollment_id", UUID.class))
                  || !reason.equals(previous.get("reason", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return new GuestMakeupReservation(
                  sourceLessonId, command.targetLessonId(), command.enrollmentId());
            }
            requireSource(source);
            requireTarget(source, target, command.enrollmentId());
            if (!lookups.makeupEligible(sourceLessonId, null).contains(command.enrollmentId()))
              throw new TeachingConflict("MAKEUP_ATTENDANCE_NOT_ELIGIBLE");
            sql.execute(
                "insert into teaching.lesson_makeup_guest(tenant_id,source_lesson_id,target_lesson_id,enrollment_id,"
                    + "requested_by,request_id,reason) values (?,?,?,?,?,?,?)",
                actor.tenantId(),
                sourceLessonId,
                command.targetLessonId(),
                command.enrollmentId(),
                actor.accountId(),
                command.requestId(),
                reason);
            sql.execute(
                "update teaching.lesson set version=version+1 where id=?",
                command.targetLessonId());
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,'LESSON_MAKEUP_CREATED',?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                command.targetLessonId(),
                school,
                sourceLessonId + " / " + command.enrollmentId() + " / " + reason,
                RequestTrace.id());
            notices.send(
                verified,
                school,
                "LESSON_MAKEUP_BOOKED",
                "借班补课已安排",
                target.get("class_name", String.class)
                    + " "
                    + target.get("lesson_date", LocalDate.class)
                    + " "
                    + lookups.time(target.get("starts_at", LocalTime.class)),
                command.targetLessonId(),
                command.requestId().toString());
            return new GuestMakeupReservation(
                sourceLessonId, command.targetLessonId(), command.enrollmentId());
          });
    }
  }

  private void requireSource(Record source) {
    if (!"CLOSED".equals(source.get("status", String.class))
        && !("CANCELLED".equals(source.get("status", String.class))
            && source.get("closed_at") != null))
      throw new TeachingConflict("MAKEUP_SOURCE_NOT_CLOSED");
    if (sql.fetchOne(
            "select 1 from teaching.lesson_makeup_assignment where target_lesson_id=? and enrollment_id is null",
            source.get("id", UUID.class))
        != null) throw new TeachingConflict("MAKEUP_USE_ORIGINAL_LESSON");
  }

  private void requireTarget(Record source, Record target, UUID enrollment) {
    var targetId = target.get("id", UUID.class);
    var day = target.get("lesson_date", LocalDate.class);
    if (lookups.schoolClosed(target.get("school_id", UUID.class), day))
      throw new TeachingConflict("SCHOOL_CLOSED");
    var start = target.get("starts_at", LocalTime.class);
    var end = target.get("ends_at", LocalTime.class);
    if (source.get("class_id", UUID.class).equals(target.get("class_id", UUID.class))
        || !source.get("curriculum_id", UUID.class).equals(target.get("curriculum_id", UUID.class))
        || !day.isAfter(source.get("lesson_date", LocalDate.class))
        || !LocalDateTime.now().isBefore(LocalDateTime.of(day, start))
        || !"PUBLISHED".equals(target.get("status", String.class))
        || !"ACTIVE".equals(target.get("class_status", String.class))
        || "ONE_ON_ONE".equals(target.get("class_type", String.class))
        || sql.fetchOne("select 1 from teaching.lesson_makeup where makeup_lesson_id=?", targetId)
            != null
        || sql.fetchOne("select 1 from teaching.attendance where lesson_id=?", targetId) != null)
      throw new TeachingConflict("MAKEUP_TARGET_NOT_AVAILABLE");
    var roster = lookups.attendanceRoster(targetId);
    if (roster.contains(enrollment)) throw new TeachingConflict("MAKEUP_TARGET_ALREADY_MEMBER");
    var classCapacity = target.get("capacity", Integer.class);
    var roomCapacity = target.get("room_capacity", Integer.class);
    if ((classCapacity != null && roster.size() >= classCapacity)
        || (roomCapacity != null && roster.size() >= roomCapacity))
      throw new TeachingConflict("MAKEUP_TARGET_CAPACITY_REACHED");
    if (sql.fetchOne(
            "select 1 from teaching.occupied_lesson l join teaching.attendance_roster roster on roster.lesson_id=l.id"
                + " join enrollment.enrollment e on e.id=roster.enrollment_id"
                + " join enrollment.enrollment guest on guest.student_id=e.student_id and guest.id=?"
                + " where l.lesson_date=? and l.starts_at<? and l.ends_at>? limit 1",
            enrollment,
            day,
            end,
            start)
        != null) throw new TeachingConflict("STUDENT_CLASH");
  }

  private Record lesson(Actor actor, UUID id) {
    var row =
        sql.fetchOne(
            "select l.*,c.name as class_name,c.status as class_status,c.school_id,c.class_type,"
                + "c.capacity,r.capacity as room_capacity from teaching.lesson l join teaching.class c on c.id=l.class_id"
                + " left join organization.room r on r.id=l.room_id where l.id=?",
            id);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("课次不存在或不可访问");
    return row;
  }
}
