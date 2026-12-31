package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.teaching.api.ClassMemberView;
import org.teraschool.teaching.api.LessonView;

/**
 * 教务共享读取与格式化。
 *
 * <p>“这一行是否可读”“课时/金额如何展示”“报名累计消费多少”这三件事，写路径（TeachingService）
 * 与只读报表（TeachingReporting）必须用同一口径；集中在这里，避免两处各写一份后慢慢分叉。
 */
@Component
class TeachingLookups {
  private final DSLContext sql;
  private final CurrentActor actors;

  TeachingLookups(DSLContext sql, CurrentActor actors) {
    this.sql = sql;
    this.actors = actors;
  }

  void requireReadable(ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务读取权限");
  }

  boolean schoolClosed(UUID schoolId, LocalDate date) {
    return sql.fetchOne(
            "select 1 from teaching.school_closure where school_id=? and closed_on=? and active",
            schoolId,
            date)
        != null;
  }

  /** 班级休息日：单班指定日期不排课，与学校整日停课叠加生效。 */
  boolean classRestDay(UUID classId, LocalDate date) {
    return sql.fetchOne(
            "select 1 from teaching.class_rest_day where class_id=? and rest_date=?", classId, date)
        != null;
  }

  Record requireClass(ResourceScope scope, UUID id) {
    return requireClass(scope, id, null, false);
  }

  Record requireClass(ResourceScope scope, UUID id, String action, boolean maintenance) {
    var row =
        sql.fetchOne(
            "select c.id,c.school_id,c.curriculum_id,c.name,c.status,c.version,c.group_training,c.class_type,c.capacity,c.campus_id,c.schedule_locked,"
                + "c.begins_on,c.ends_on,cur.name as curriculum_name,"
                + "(select count(*) from teaching.enrollment_class m where m.class_id=c.id and m.active)"
                + " as member_count from teaching.class c"
                + " join product.curriculum cur on cur.id=c.curriculum_id where c.id=?",
            id);
    if (row == null || !scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("班级不存在或不可访问");
    var curriculumScope =
        action == null
            ? curriculumReadScope(row.get("school_id", UUID.class))
            : actors.requireCurriculumScopeInTransaction(
                row.get("school_id", UUID.class), action, maintenance);
    requireClassCurriculumScope(
        row.get("school_id", UUID.class),
        id,
        row.get("curriculum_id", UUID.class),
        curriculumScope);
    return row;
  }

  void requireClassCurriculumScope(
      UUID schoolId, UUID classId, UUID primaryCurriculumId, String action, boolean maintenance) {
    requireClassCurriculumScope(
        schoolId,
        classId,
        primaryCurriculumId,
        actors.requireCurriculumScopeInTransaction(schoolId, action, maintenance));
  }

  private void requireClassCurriculumScope(
      UUID schoolId,
      UUID classId,
      UUID primaryCurriculumId,
      org.teraschool.identity.api.EntityIdScope curriculumScope) {
    if (!curriculumScope.allows(primaryCurriculumId)) throw new AccessDeniedException("班级不存在或不可访问");
    if (curriculumScope.unrestricted()) return;
    var outside =
        sql.fetchOne(
                "select 1 from teaching.class_curriculum where class_id=? and curriculum_id not in ("
                    + String.join(
                        ",", java.util.Collections.nCopies(curriculumScope.ids().size(), "?"))
                    + ") limit 1",
                java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(classId),
                        curriculumScope.ids().stream().sorted())
                    .toArray())
            != null;
    if (outside) throw new AccessDeniedException("班级不存在或不可访问");
  }

  private org.teraschool.identity.api.EntityIdScope curriculumReadScope(UUID schoolId) {
    try {
      return actors.requireCurriculumScopeInTransaction(schoolId, "TEACHING_READ", false);
    } catch (AccessDeniedException noSchoolRead) {
      return actors.requireCurriculumScopeInTransaction(schoolId, "TEACHING_SELF_READ", false);
    }
  }

  LessonView lessonView(Record row) {
    return lessonView(row, makeupGuests(List.of(row.get("id", UUID.class))));
  }

  LessonView lessonView(Record row, Map<UUID, List<ClassMemberView>> guests) {
    var id = row.get("id", UUID.class);
    var makeup =
        sql.fetchOne(
            "select source_lesson_id from teaching.lesson_makeup where makeup_lesson_id=?", id);
    var makeupSourceId = makeup == null ? null : makeup.get("source_lesson_id", UUID.class);
    var makeupEnrollmentIds =
        makeupSourceId == null ? List.<UUID>of() : makeupEligible(makeupSourceId, id);
    var status = row.get("status", String.class);
    var pending = "CANCELLED".equals(status) && row.get("closed_at") == null;
    var makeupAvailable =
        makeupSourceId == null
            && ("CLOSED".equals(status) || ("CANCELLED".equals(status) && !pending))
            && !makeupEligible(id, null).isEmpty();
    return new LessonView(
        id,
        row.get("class_id", UUID.class),
        date(row.get("lesson_date", LocalDate.class)),
        time(row.get("starts_at", LocalTime.class)),
        time(row.get("ends_at", LocalTime.class)),
        row.get("teacher_name", String.class),
        row.get("room_name", String.class),
        row.get("topic", String.class),
        hours(row.get("hours", BigDecimal.class)),
        status,
        row.get("version", Long.class),
        row.get("attendance_count", Integer.class),
        row.get("teacher_id", UUID.class),
        row.get("room_id", UUID.class),
        makeupSourceId,
        makeupEnrollmentIds,
        row.get("actual_teacher_id", UUID.class),
        row.get("actual_room_id", UUID.class),
        row.get("actual_teacher_name", String.class),
        row.get("actual_room_name", String.class),
        row.get("memo", String.class),
        row.get("actual_memo", String.class),
        row.get("clash_flags", String.class),
        pending,
        makeupAvailable,
        guests.getOrDefault(id, List.of()));
  }

  List<UUID> makeupEligible(UUID source, UUID currentMakeup) {
    return sql.fetch(
            "with latest as (select distinct on (enrollment_id) enrollment_id,after_makeup"
                + " from teaching.lesson_correction where lesson_id=? and status='APPLIED'"
                + " order by enrollment_id,reviewed_at desc,id desc), original as ("
                + " select i.enrollment_id from teaching.lesson_exception_impact i"
                + " where i.lesson_id=? and i.makeup_allowed"
                + " union select a.enrollment_id from teaching.effective_attendance a where a.lesson_id=?"
                + " and a.status in ('ABSENT','LEAVE') and not exists"
                + " (select 1 from teaching.lesson_exception_impact i where i.lesson_id=a.lesson_id"
                + " and i.enrollment_id=a.enrollment_id))"
                + " select eligible.enrollment_id from (select original.enrollment_id from original"
                + " where not exists(select 1 from latest where latest.enrollment_id=original.enrollment_id)"
                + " union select enrollment_id from latest where after_makeup) eligible"
                + " where exists (select 1 from teaching.lesson origin"
                + " join teaching.enrollment_class ec on ec.class_id=origin.class_id"
                + " where origin.id=? and ec.enrollment_id=eligible.enrollment_id and ec.active)"
                + " and not exists (select 1 from teaching.lesson_makeup_assignment m"
                + " join teaching.lesson l on l.id=m.target_lesson_id"
                + " left join teaching.effective_attendance a on a.lesson_id=l.id and a.enrollment_id=eligible.enrollment_id"
                + " where m.source_lesson_id=? and (cast(? as uuid) is null or l.id<>?)"
                + " and (m.enrollment_id is null or m.enrollment_id=eligible.enrollment_id)"
                + " and ((l.status in ('CONFIRMED','CLOSED') and a.status in ('PRESENT','LATE','PARTIAL'))"
                + " or (l.status='PUBLISHED' and m.enrollment_id is not null)"
                // 新安排需排除已排的整班补课。核对现有课次时保留旧数据的资格，以先实到者为准。
                + " or (cast(? as uuid) is null and m.enrollment_id is null and l.status in ('DRAFT','PUBLISHED')))) order by eligible.enrollment_id",
            source,
            source,
            source,
            source,
            source,
            currentMakeup,
            currentMakeup,
            currentMakeup)
        .getValues("enrollment_id", UUID.class);
  }

  List<ClassMemberView> makeupGuests(UUID lessonId) {
    return makeupGuests(List.of(lessonId)).getOrDefault(lessonId, List.of());
  }

  Map<UUID, List<ClassMemberView>> makeupGuests(Collection<UUID> lessons) {
    if (lessons.isEmpty()) return Map.of();
    return sql.fetch(
            "select g.target_lesson_id,g.enrollment_id,s.name,g.created_at::date as joined_on"
                + " from teaching.lesson_makeup_guest g"
                + " join enrollment.enrollment e on e.id=g.enrollment_id join archive.student s on s.id=e.student_id"
                + " where g.target_lesson_id=any(cast(? as uuid[])) order by s.name,g.enrollment_id",
            (Object) lessons.toArray(UUID[]::new))
        .intoGroups(
            row -> row.get("target_lesson_id", UUID.class),
            row ->
                new ClassMemberView(
                    row.get("enrollment_id", UUID.class),
                    row.get("name", String.class),
                    date(row.get("joined_on", LocalDate.class)),
                    "ACTIVE"));
  }

  List<UUID> attendanceRoster(UUID lessonId) {
    return sql.fetch(
            "select enrollment_id from teaching.attendance_roster where lesson_id=? order by enrollment_id",
            lessonId)
        .getValues("enrollment_id", UUID.class);
  }

  record OriginalLesson(UUID id, UUID classId, BigDecimal hours) {}

  record MakeupSources(OriginalLesson wholeClass, Map<UUID, OriginalLesson> guests) {
    OriginalLesson forEnrollment(UUID enrollmentId) {
      return guests.getOrDefault(enrollmentId, wholeClass);
    }
  }

  MakeupSources makeupSources(UUID lessonId) {
    var guests = new HashMap<UUID, OriginalLesson>();
    OriginalLesson wholeClass = null;
    for (var row :
        sql.fetch(
            "select m.enrollment_id,l.id,l.class_id,l.hours from teaching.lesson_makeup_assignment m"
                + " join teaching.lesson l on l.id=m.source_lesson_id where m.target_lesson_id=?",
            lessonId)) {
      var source =
          new OriginalLesson(
              row.get("id", UUID.class),
              row.get("class_id", UUID.class),
              row.get("hours", BigDecimal.class));
      var member = row.get("enrollment_id", UUID.class);
      if (member == null) wholeClass = source;
      else guests.put(member, source);
    }
    return new MakeupSources(wholeClass, guests);
  }

  BigDecimal consumedHours(UUID enrollmentId) {
    return consumedHours(enrollmentId, null);
  }

  BigDecimal consumedHours(UUID enrollmentId, UUID curriculumId) {
    var filter = curriculumId == null ? "" : " and curriculum_id=?";
    var args =
        curriculumId == null
            ? new Object[] {enrollmentId}
            : new Object[] {enrollmentId, curriculumId};
    var value =
        sql.fetchOne(
                "select coalesce(sum(hours),0) as total from teaching.consumption where enrollment_id=?"
                    + filter,
                args)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  String hours(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  String date(LocalDate value) {
    return value == null ? null : value.toString();
  }

  String time(LocalTime value) {
    return value == null ? null : value.toString();
  }

  /**
   * 教务读取上下文：持有全校教务读取动作时按可读学校放行；否则退到本人授课范围（TEACHING_SELF_READ）。
   *
   * <p>课堂内容、作业与反馈都要“教务看全校、教师看本人课次”，这套两段式判定集中在这里， 避免每个新服务各写一份。
   */
  ReadScope readScope() {
    try {
      var scope = actors.requireResourceScope("TEACHING");
      return new ReadScope(scope.accountId(), scope.tenantId(), scope.readableSchoolIds(), false);
    } catch (AccessDeniedException noSchoolTeachingRead) {
      Actor self = actors.requireAction("TEACHING_SELF_READ");
      return new ReadScope(self.accountId(), self.tenantId(), self.schools(), true);
    }
  }

  /**
   * @param selfOnly 只允许本人授课的课次，用于教师自助读取
   */
  record ReadScope(UUID accountId, UUID tenantId, Set<UUID> schools, boolean selfOnly) {}
}
