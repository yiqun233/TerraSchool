package org.teraschool.teaching.internal;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

/** 手动排课和自动排课共用的同日学员冲突、校区通勤和计划日期口径。 */
@Component
class SchedulingConstraints {
  private final DSLContext sql;

  SchedulingConstraints(DSLContext sql) {
    this.sql = sql;
  }

  record Peer(
      UUID id,
      UUID classId,
      String className,
      UUID campusId,
      LocalDate date,
      LocalTime start,
      LocalTime end,
      UUID teacherId,
      boolean crossSchool) {
    Peer(
        UUID id,
        UUID classId,
        String className,
        UUID campusId,
        LocalDate date,
        LocalTime start,
        LocalTime end,
        UUID teacherId) {
      this(id, classId, className, campusId, date, start, end, teacherId, false);
    }
  }

  /**
   * 一条排课约束判定。neededMinutes/availableMinutes 只对通勤类提示填充：把“需要多久、实际留了多久”
   * 直接写进文案，排课人不必再自己反推。
   */
  record Issue(
      String code, boolean warning, Peer peer, Integer neededMinutes, Integer availableMinutes) {
    Issue(String code, boolean warning, Peer peer) {
      this(code, warning, peer, null, null);
    }
  }

  record Context(
      UUID classId,
      UUID campusId,
      ClassSchedulingPeriod period,
      boolean requireDistance,
      Map<UUID, LocalDate> classesSharingStudents,
      Map<UUID, Integer> destinationMinutes,
      Map<LocalDate, List<Peer>> lessonsByDate) {

    Issue issue(
        LocalDate date,
        LocalTime start,
        LocalTime end,
        UUID teacher,
        UUID excluded,
        List<Peer> reservations) {
      if (!period.contains(date)) return new Issue("LESSON_OUTSIDE_CLASS_PLAN", false, null);
      var saved =
          firstIssue(
              lessonsByDate.getOrDefault(date, List.of()), date, start, end, teacher, excluded);
      if (saved != null && !saved.warning()) return saved;
      var reserved = firstIssue(reservations, date, start, end, teacher, excluded);
      return reserved != null && (saved == null || !reserved.warning()) ? reserved : saved;
    }

    /** DEC-030：只收集不阻断的距离类冲突，用于保存时标红留痕与按旧系统口径剥离冲突资源。 */
    List<Issue> distanceClashes(
        LocalDate date, LocalTime start, LocalTime end, UUID teacher, UUID excluded) {
      var out = new ArrayList<Issue>();
      for (var peer : lessonsByDate.getOrDefault(date, List.of())) {
        if (excluded != null && excluded.equals(peer.id())) continue;
        var issue = compare(peer, start, end, teacher);
        if (issue != null && issue.warning() && issue.code().endsWith("_DISTANCE_CLASH")) {
          out.add(issue);
        }
      }
      return out;
    }

    private Issue firstIssue(
        List<Peer> peers,
        LocalDate date,
        LocalTime start,
        LocalTime end,
        UUID teacher,
        UUID excluded) {
      Issue warning = null;
      for (var peer : peers) {
        if (!date.equals(peer.date()) || (excluded != null && excluded.equals(peer.id()))) continue;
        var issue = compare(peer, start, end, teacher);
        if (issue == null) continue;
        if (!issue.warning()) return issue;
        if (warning == null) warning = issue;
      }
      return warning;
    }

    Issue compare(Peer peer, LocalTime start, LocalTime end, UUID teacher) {
      var joined = classesSharingStudents.get(peer.classId());
      var sharedStudent = joined != null && !peer.date().isBefore(joined);
      var sharedTeacher = teacher != null && teacher.equals(peer.teacherId());
      if (!sharedStudent && !sharedTeacher) return null;
      if (start.isBefore(peer.end()) && end.isAfter(peer.start()))
        return sharedStudent
            ? new Issue("STUDENT_CLASH", false, peer)
            : sharedTeacher ? new Issue("TEACHER_CLASH", false, peer) : null;
      if (campusId == null || peer.campusId() == null || campusId.equals(peer.campusId()))
        return null;
      var required = destinationMinutes.get(peer.campusId());
      // DEC-030：通勤时间未维护与通勤不足都不阻断保存，只留作提示（旧系统查不到距离按 0 处理）。
      if (required == null) return new Issue("CAMPUS_DISTANCE_UNSET", true, peer);
      long gap =
          !peer.end().isAfter(start)
              ? Duration.between(peer.end(), start).toMinutes()
              : Duration.between(end, peer.start()).toMinutes();
      if (gap >= required) return null;
      // DEC-030：通勤不足不阻断保存，但把需要的分钟数与实际可用的分钟数带出去，便于前端直接展示。
      return new Issue(
          sharedTeacher ? "TEACHER_DISTANCE_CLASH" : "STUDENT_DISTANCE_CLASH",
          true,
          peer,
          required,
          (int) gap);
    }
  }

  Context load(UUID classId, LocalDate start, LocalDate end) {
    var source =
        sql.fetchOne(
            "select c.school_id,c.campus_id,c.class_type,c.begins_on,c.ends_on,"
                + "coalesce(p.require_campus_distance,false) as require_distance"
                + " from teaching.class c left join teaching.schedule_policy p on p.school_id=c.school_id"
                + " where c.id=?",
            classId);
    var school = source.get("school_id", UUID.class);
    var campus = source.get("campus_id", UUID.class);
    var studentClasses = new HashMap<UUID, LocalDate>();
    for (var membership :
        sql.fetch(
            "select theirs.class_id,min(greatest(mine.joined_on,theirs.joined_on)) as shared_since"
                + " from teaching.enrollment_class mine"
                + " join enrollment.enrollment me on me.id=mine.enrollment_id"
                + " join enrollment.enrollment peer on peer.student_id=me.student_id and peer.school_id=me.school_id"
                + " join teaching.enrollment_class theirs on theirs.enrollment_id=peer.id and theirs.active"
                + " join teaching.class other on other.id=theirs.class_id and other.school_id=?"
                + " where mine.class_id=? and mine.active and theirs.class_id<>mine.class_id"
                + " group by theirs.class_id",
            school,
            classId)) {
      studentClasses.put(
          membership.get("class_id", UUID.class), membership.get("shared_since", LocalDate.class));
    }
    var minutes = new HashMap<UUID, Integer>();
    if (campus != null) {
      for (var row :
          sql.fetch(
              "select case when from_campus_id=? then to_campus_id else from_campus_id end as destination,minutes"
                  + " from organization.campus_distance where from_campus_id=? or to_campus_id=?",
              campus,
              campus,
              campus)) {
        minutes.put(row.get("destination", UUID.class), row.get("minutes", Integer.class));
      }
    }
    var lessons = new HashMap<LocalDate, List<Peer>>();
    var sharedTeachers =
        sql.fetch(
                "select teacher_id from organization.teacher_school_share where target_school_id=?",
                school)
            .map(row -> row.get("teacher_id", UUID.class));
    for (var row :
        sql.fetch(
            "select case when c.school_id=? then l.id else null::uuid end as id,"
                + "case when c.school_id=? then l.class_id else null::uuid end as class_id,"
                + "case when c.school_id=? then c.name else '其他学校已排课' end as name,"
                + "c.campus_id,l.lesson_date,l.starts_at,l.ends_at,l.teacher_id,(c.school_id<>?) as cross_school"
                + " from teaching.occupied_lesson l join teaching.class c on c.id=l.class_id"
                + " where l.lesson_date between ? and ? and ("
                + "(c.school_id=? and c.id<>? and (c.id=any(cast(? as uuid[]))"
                + " or (l.teacher_id is not null and c.campus_id is distinct from ?)))"
                + " or (c.school_id<>? and l.teacher_id=any(cast(? as uuid[]))))"
                + " order by l.lesson_date,l.starts_at,l.id",
            school,
            school,
            school,
            school,
            start,
            end,
            school,
            classId,
            (Object) studentClasses.keySet().toArray(UUID[]::new),
            campus,
            school,
            (Object) sharedTeachers.toArray(UUID[]::new))) {
      var date = row.get("lesson_date", LocalDate.class);
      lessons
          .computeIfAbsent(date, ignored -> new ArrayList<>())
          .add(
              new Peer(
                  row.get("id", UUID.class),
                  row.get("class_id", UUID.class),
                  row.get("name", String.class),
                  row.get("campus_id", UUID.class),
                  date,
                  row.get("starts_at", LocalTime.class),
                  row.get("ends_at", LocalTime.class),
                  row.get("teacher_id", UUID.class),
                  Boolean.TRUE.equals(row.get("cross_school", Boolean.class))));
    }
    var period =
        "ONE_ON_ONE".equals(source.get("class_type", String.class))
            ? new ClassSchedulingPeriod(null, null)
            : ClassSchedulingPeriod.saved(source);
    return new Context(
        classId,
        campus,
        period,
        Boolean.TRUE.equals(source.get("require_distance", Boolean.class)),
        studentClasses,
        minutes,
        lessons);
  }
}
