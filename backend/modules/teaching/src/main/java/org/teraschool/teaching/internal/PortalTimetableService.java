package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.PortalStudents;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.PortalTimetable;

/**
 * 门户课表：先由档案域解析“当前账号能看到哪些学员”，再按这些学员过滤课次。
 *
 * <p>可见学员集合每次都从绑定关系重新解析，请求里的 studentId 只做交集筛选，不能扩大范围。
 */
@Service
public class PortalTimetableService implements PortalTimetable {
  private static final int MAX_RANGE_DAYS = 180;
  private static final int MAX_LESSONS = 500;

  private static String marks(int size) {
    return String.join(",", java.util.Collections.nCopies(size, "?"));
  }

  private final PortalStudents students;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final CurrentActor actors;

  public PortalTimetableService(
      PortalStudents students, TenantTransactions tx, DSLContext sql, CurrentActor actors) {
    this.students = students;
    this.tx = tx;
    this.sql = sql;
    this.actors = actors;
  }

  @Override
  public Material material(UUID lessonId, UUID enrollmentId) {
    var context = actors.sessionContext();
    if (!"STUDENT".equals(context.accountKind())) throw new AccessDeniedException("仅学员本人可查");
    return tx.execute(
        context.tenantId(),
        () -> {
          var link =
              sql.fetchOne(
                  "select e.student_id,l.class_id from teaching.lesson l join teaching.enrollment_class ec on ec.class_id=l.class_id and ec.active join enrollment.enrollment e on e.id=ec.enrollment_id and e.status='ACTIVE' where e.id=? and l.id=? and l.status in ('PUBLISHED','CONFIRMED','CLOSED')",
                  enrollmentId,
                  lessonId);
          if (link == null
              || students.visible().stream()
                  .noneMatch(s -> s.id().equals(link.get("student_id", UUID.class))))
            throw new AccessDeniedException("无此课次权限");
          var content =
              sql.fetchOne(
                  "select title,body from teaching.lesson_content where lesson_id=? and status='PUBLISHED' order by version_no desc limit 1",
                  lessonId);
          var tasks =
              sql.fetch(
                      "select h.id,h.title,h.requirement,h.due_at,s.content,s.status,s.score,s.comment from teaching.homework h left join teaching.homework_submission s on s.homework_id=h.id and s.enrollment_id=? where h.class_id=? and (h.lesson_id=? or h.lesson_id is null) and h.status='PUBLISHED' order by h.created_at desc",
                      enrollmentId,
                      link.get("class_id", UUID.class),
                      lessonId)
                  .map(
                      r ->
                          new Task(
                              r.get("id", UUID.class),
                              r.get("title", String.class),
                              r.get("requirement", String.class),
                              r.get("due_at", String.class),
                              r.get("content", String.class),
                              r.get("status", String.class),
                              r.get("score", String.class),
                              r.get("comment", String.class)));
          return new Material(
              content == null ? null : content.get("title", String.class),
              content == null ? null : content.get("body", String.class),
              tasks);
        });
  }

  @Override
  public List<PortalLesson> lessons(UUID studentId, LocalDate from, LocalDate to) {
    var visible = students.visible();
    if (visible.isEmpty()) return List.of();
    var scope =
        studentId == null
            ? visible
            : visible.stream().filter(student -> student.id().equals(studentId)).toList();
    if (scope.isEmpty()) throw new AccessDeniedException("学员不在可访问范围");
    var context = actors.sessionContext();
    var start = from == null ? LocalDate.now().minusDays(7) : from;
    var end = to == null ? LocalDate.now().plusDays(30) : to;
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (start.plusDays(MAX_RANGE_DAYS).isBefore(end))
      throw new IllegalArgumentException("查询范围不超过" + MAX_RANGE_DAYS + "天");
    var names =
        visible.stream()
            .collect(
                Collectors.toMap(
                    PortalStudents.PortalStudentRef::id, PortalStudents.PortalStudentRef::name));
    var ids = scope.stream().map(PortalStudents.PortalStudentRef::id).toList();
    var args = new ArrayList<Object>();
    args.add(context.tenantId());
    args.addAll(ids);
    args.add(start);
    args.add(end);
    args.add(MAX_LESSONS);
    var rows =
        tx.execute(
            context.tenantId(),
            () ->
                sql.fetch(
                    "select l.id,l.class_id,c.name as class_name,l.lesson_date,l.starts_at,l.ends_at,"
                        + "e.id as enrollment_id,l.topic,l.teacher_name,l.room_name,l.status,e.student_id"
                        + " from teaching.lesson l"
                        + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                        + " join teaching.enrollment_class ec on ec.tenant_id=l.tenant_id"
                        + " and ec.class_id=l.class_id and ec.active"
                        + " join enrollment.enrollment e on e.tenant_id=ec.tenant_id"
                        + " and e.id=ec.enrollment_id and e.status='ACTIVE'"
                        + " where l.tenant_id=? and e.student_id in ("
                        + marks(ids.size())
                        + ")"
                        + " and l.lesson_date between ? and ? and l.status<>'DRAFT'"
                        + " order by l.lesson_date,l.starts_at,l.id limit ?",
                    args.toArray()));
    return rows.stream()
        .map(
            row ->
                new PortalLesson(
                    row.get("student_id", UUID.class),
                    names.get(row.get("student_id", UUID.class)),
                    row.get("class_id", UUID.class),
                    row.get("class_name", String.class),
                    row.get("lesson_date", LocalDate.class),
                    row.get("starts_at", java.time.LocalTime.class),
                    row.get("ends_at", java.time.LocalTime.class),
                    row.get("topic", String.class),
                    row.get("teacher_name", String.class),
                    row.get("room_name", String.class),
                    row.get("status", String.class),
                    row.get("id", UUID.class),
                    "STUDENT".equals(context.accountKind())
                        ? row.get("enrollment_id", UUID.class)
                        : null))
        .toList();
  }
}
