package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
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
import org.teraschool.teaching.api.Homework;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 作业：教师按班级或课次布置，学员提交，教师批改或退回重交。
 *
 * <p>两条边界：逾期只打标记不阻断；同一作业每名学员一条提交记录，退回后在原行上重交，避免重复提交混淆。
 */
@Service
class HomeworkService implements Homework {
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final DateTimeFormatter DUE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final SchoolAccess schools;
  private final CurrentActor actors;
  private final TeachingLookups lookups;

  private final org.teraschool.archive.api.PortalStudents students;

  HomeworkService(
      org.teraschool.archive.api.PortalStudents students,
      DSLContext sql,
      TenantTransactions tx,
      SchoolAccess schools,
      CurrentActor actors,
      TeachingLookups lookups) {
    this.students = students;
    this.sql = sql;
    this.tx = tx;
    this.schools = schools;
    this.actors = actors;
    this.lookups = lookups;
  }

  @Override
  public List<HomeworkView> list(UUID classId) {
    var scope = lookups.readScope();
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireClass(scope, classId);
          return sql.fetch(
                  homeworkSelect() + " where h.class_id=? order by h.created_at desc,h.id", classId)
              .map(this::homeworkView);
        });
  }

  @Override
  public HomeworkView get(UUID id) {
    var scope = lookups.readScope();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = sql.fetchOne(homeworkSelect() + " where h.id=?", id);
          if (row == null) throw new AccessDeniedException("作业不存在或不可访问");
          requireClass(scope, row.get("class_id", UUID.class));
          return homeworkView(row);
        });
  }

  @Override
  public List<SubmissionView> submissions(UUID homeworkId) {
    var scope = lookups.readScope();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var homework = requireHomework(scope, homeworkId);
          requireGradingAccess(scope, homework.get("school_id", UUID.class));
          return sql.fetch(
                  submissionSelect() + " where s.homework_id=? order by s.submitted_at,s.id",
                  homeworkId)
              .map(this::submissionView);
        });
  }

  @Override
  public HomeworkView create(CreateHomework command) {
    if (command == null || command.requestId() == null || command.classId() == null)
      throw new IllegalArgumentException("需要请求编号与班级");
    var title = title(command.title());
    var requirement = text(command.requirement(), 4000, "作业要求");
    var dueAt = dueAt(command.dueAt());
    var actor = actors.requireAction("HOMEWORK_MAINTAIN");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("HOMEWORK_MAINTAIN");
            var previous =
                sql.fetchOne(
                    "select id,class_id,lesson_id,title,requirement,due_at from teaching.homework"
                        + " where request_id=?",
                    command.requestId());
            if (previous != null) {
              if (!command.classId().equals(previous.get("class_id", UUID.class))
                  || !Objects.equals(command.lessonId(), previous.get("lesson_id", UUID.class))
                  || !title.equals(previous.get("title", String.class))
                  || !requirement.equals(previous.get("requirement", String.class))
                  || !sameInstant(dueAt, previous.get("due_at", OffsetDateTime.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return homeworkView(
                  sql.fetchOne(homeworkSelect() + " where h.id=?", previous.get("id", UUID.class)));
            }
            var school = requireClassForWrite(verified, command.classId());
            if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
            if (command.lessonId() != null) {
              var lesson =
                  sql.fetchOne(
                      "select 1 from teaching.lesson where id=? and class_id=?",
                      command.lessonId(),
                      command.classId());
              if (lesson == null) throw new IllegalArgumentException("课次不属于该班级");
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.homework(id,tenant_id,class_id,lesson_id,title,requirement,due_at,status,created_by,request_id)"
                    + " values (?,?,?,?,?,?,cast(? as timestamptz),'PUBLISHED',?,?)",
                id,
                actor.tenantId(),
                command.classId(),
                command.lessonId(),
                title,
                requirement,
                dueAt,
                actor.accountId(),
                command.requestId());
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,'HOMEWORK_PUBLISHED',?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                id,
                school,
                "class=" + command.classId() + " title=" + title,
                RequestTrace.id());
            return homeworkView(sql.fetchOne(homeworkSelect() + " where h.id=?", id));
          });
    }
  }

  @Override
  public void submitOwn(UUID homeworkId, SubmitHomework command) {
    submitInternal(homeworkId, command, true);
  }

  @Override
  public SubmissionView submit(UUID homeworkId, SubmitHomework command) {
    return submitInternal(homeworkId, command, false);
  }

  private SubmissionView submitInternal(UUID homeworkId, SubmitHomework command, boolean personal) {
    if (command == null || command.requestId() == null || command.enrollmentId() == null)
      throw new IllegalArgumentException("需要请求编号与学员报名");
    var content = text(command.content(), 10000, "提交内容");
    if (content.isEmpty()) throw new IllegalArgumentException("请填写提交内容");
    var context = actors.sessionContext();
    if (personal && !"STUDENT".equals(context.accountKind()))
      throw new AccessDeniedException("仅学员本人可提交");
    var actor =
        personal
            ? new Actor(context.accountId(), context.tenantId(), java.util.Set.of())
            : actors.requireAction("HOMEWORK_SUBMIT");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = personal ? null : actors.requireActionInTransaction("HOMEWORK_SUBMIT");
            if (personal) {
              var owner =
                  sql.fetchOne(
                      "select e.student_id from enrollment.enrollment e join teaching.enrollment_class m on m.enrollment_id=e.id and m.active join teaching.homework h on h.class_id=m.class_id left join teaching.lesson l on l.id=h.lesson_id and l.class_id=h.class_id where e.id=? and e.status='ACTIVE' and h.id=? and h.status='PUBLISHED' and (h.lesson_id is null or l.status in ('PUBLISHED','CONFIRMED','CLOSED')) for share of e,m,h",
                      command.enrollmentId(),
                      homeworkId);
              if (owner == null
                  || students.visible().stream()
                      .noneMatch(s -> s.id().equals(owner.get("student_id", UUID.class))))
                throw new AccessDeniedException("无该作业提交权限");
            }
            var homework =
                sql.fetchOne(
                    "select h.id,h.due_at,c.school_id from teaching.homework h"
                        + " join teaching.class c on c.id=h.class_id where h.id=?",
                    homeworkId);
            if (homework == null
                || !personal && !verified.schools().contains(homework.get("school_id", UUID.class)))
              throw new AccessDeniedException("作业不存在或不可访问");
            var member =
                sql.fetchOne(
                    "select 1 from teaching.enrollment_class m where m.class_id=(select class_id from teaching.homework where id=?)"
                        + " and m.enrollment_id=? and m.active",
                    homeworkId,
                    command.enrollmentId());
            if (member == null) throw new TeachingConflict("ENROLLMENT_NOT_IN_CLASS");
            var dueAt = homework.get("due_at", OffsetDateTime.class);
            var late = dueAt != null && OffsetDateTime.now().isAfter(dueAt);
            var previous =
                sql.fetchOne(
                    "select id,enrollment_id,content,status,late,version,request_id from teaching.homework_submission"
                        + " where homework_id=? and enrollment_id=? for update",
                    homeworkId,
                    command.enrollmentId());
            if (previous != null
                && command.requestId().equals(previous.get("request_id", UUID.class))) {
              if (!content.equals(previous.get("content", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return submissionView(
                  sql.fetchOne(
                      submissionSelect() + " where s.id=?", previous.get("id", UUID.class)));
            }
            if (previous != null && "GRADED".equals(previous.get("status", String.class)))
              throw new TeachingConflict("SUBMISSION_ALREADY_GRADED");
            var id = previous == null ? UUID.randomUUID() : previous.get("id", UUID.class);
            if (previous == null)
              sql.execute(
                  "insert into teaching.homework_submission(id,tenant_id,homework_id,enrollment_id,content,status,late,"
                      + "submitted_by,request_id) values (?,?,?,?,?,'SUBMITTED',?,?,?)",
                  id,
                  actor.tenantId(),
                  homeworkId,
                  command.enrollmentId(),
                  content,
                  late,
                  actor.accountId(),
                  command.requestId());
            else {
              // 退回/未批改的提交可覆盖重交；清空上一轮评分与评语，回到待批改。
              var updated =
                  sql.execute(
                      "update teaching.homework_submission set content=?,status='SUBMITTED',late=?,"
                          + "score=null,comment=null,submitted_by=?,submitted_at=CURRENT_TIMESTAMP,"
                          + "graded_by=null,graded_at=null,request_id=?,version=version+1"
                          + " where id=? and version=?",
                      content,
                      late,
                      actor.accountId(),
                      command.requestId(),
                      id,
                      previous.get("version", Long.class));
              if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            }
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,'HOMEWORK_SUBMITTED',?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                id,
                homework.get("school_id", UUID.class),
                "homework="
                    + homeworkId
                    + " enrollment="
                    + command.enrollmentId()
                    + " late="
                    + late,
                RequestTrace.id());
            return submissionView(sql.fetchOne(submissionSelect() + " where s.id=?", id));
          });
    }
  }

  @Override
  public SubmissionView grade(UUID submissionId, GradeSubmission command) {
    return review(submissionId, command, false);
  }

  @Override
  public SubmissionView returnSubmission(UUID submissionId, GradeSubmission command) {
    return review(submissionId, command, true);
  }

  /** 批改与退回共用一套门禁与版本校验，只有落库字段与审计动作不同。 */
  private SubmissionView review(UUID submissionId, GradeSubmission command, boolean returning) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var comment = text(command.comment(), 500, "评语");
    var score = returning ? null : requiredScore(command.score());
    if (returning && comment.isEmpty()) throw new IllegalArgumentException("退回重交需要填写评语");
    var actor = actors.requireAction("HOMEWORK_MAINTAIN");
    var returned = returning;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("HOMEWORK_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select s.id,s.homework_id,s.status,s.version,s.request_id,s.score,s.comment,c.school_id,c.id as class_id"
                        + " from teaching.homework_submission s join teaching.homework h on h.id=s.homework_id"
                        + " join teaching.class c on c.id=h.class_id where s.id=? for update",
                    submissionId);
            if (row == null) throw new AccessDeniedException("提交不存在或不可访问");
            var school = row.get("school_id", UUID.class);
            if (!verified.schools().contains(school)) throw new AccessDeniedException("提交不存在或不可访问");
            if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
            requireGradingAccess(verified, school, row.get("class_id", UUID.class));
            if (returned
                && row.get("request_id", UUID.class) != null
                && command.requestId().equals(row.get("request_id", UUID.class)))
              return submissionView(
                  sql.fetchOne(submissionSelect() + " where s.id=?", submissionId));
            if (!returned
                && command.requestId().equals(row.get("request_id", UUID.class))
                && Objects.equals(score, row.get("score", BigDecimal.class))
                && comment.equals(Objects.toString(row.get("comment", String.class), "")))
              return submissionView(
                  sql.fetchOne(submissionSelect() + " where s.id=?", submissionId));
            if (command.expectedVersion() != null
                && !Objects.equals(command.expectedVersion(), row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            if ("RETURNED".equals(row.get("status", String.class)) && !returned)
              throw new TeachingConflict("SUBMISSION_NOT_SUBMITTED");
            var updated =
                sql.execute(
                    "update teaching.homework_submission set status=?,score=?,comment=?,graded_by=?,"
                        + "graded_at=CURRENT_TIMESTAMP,request_id=?,version=version+1"
                        + " where id=? and version=?",
                    returned ? "RETURNED" : "GRADED",
                    score,
                    comment.isEmpty() ? null : comment,
                    actor.accountId(),
                    command.requestId(),
                    submissionId,
                    row.get("version", Long.class));
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,?,?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                returned ? "HOMEWORK_RETURNED" : "HOMEWORK_GRADED",
                submissionId,
                school,
                returned ? "comment=" + comment : "score=" + score.toPlainString(),
                RequestTrace.id());
            return submissionView(sql.fetchOne(submissionSelect() + " where s.id=?", submissionId));
          });
    }
  }

  private static BigDecimal requiredScore(BigDecimal raw) {
    if (raw == null) throw new IllegalArgumentException("请填写评分");
    if (raw.signum() < 0 || raw.compareTo(BigDecimal.valueOf(100)) > 0)
      throw new IllegalArgumentException("评分需在 0 到 100 之间");
    return raw;
  }

  private String homeworkSelect() {
    return "select h.id,h.class_id,h.lesson_id,h.title,h.requirement,h.due_at,h.status,h.created_at,"
        + "c.name as class_name,l.lesson_date,"
        + "(select count(*) from teaching.homework_submission s where s.homework_id=h.id) as submissions"
        + " from teaching.homework h join teaching.class c on c.id=h.class_id"
        + " left join teaching.lesson l on l.id=h.lesson_id";
  }

  private static String submissionSelect() {
    return "select s.id,s.homework_id,s.enrollment_id,s.content,s.status,s.late,s.score,s.comment,"
        + "s.submitted_by,s.submitted_at,s.graded_by,s.graded_at,s.version,st.name as student_name"
        + " from teaching.homework_submission s join enrollment.enrollment e on e.id=s.enrollment_id"
        + " join archive.student st on st.id=e.student_id";
  }

  /** 读取门禁：学校可读；纯教师自助读还要求本人在该班有授课。 */
  private Record requireClass(TeachingLookups.ReadScope scope, UUID classId) {
    var row =
        sql.fetchOne("select c.id,c.school_id,c.name from teaching.class c where c.id=?", classId);
    if (row == null || !scope.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("班级不存在或不可访问");
    if (scope.selfOnly() && !teachesClass(scope.accountId(), classId))
      throw new AccessDeniedException("班级不存在或不可访问");
    return row;
  }

  private UUID requireClassForWrite(Actor actor, UUID classId) {
    var row = sql.fetchOne("select school_id from teaching.class where id=?", classId);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("班级不存在或不可访问");
    return row.get("school_id", UUID.class);
  }

  private Record requireHomework(TeachingLookups.ReadScope scope, UUID homeworkId) {
    var row =
        sql.fetchOne(
            "select h.id,h.class_id,c.school_id from teaching.homework h"
                + " join teaching.class c on c.id=h.class_id where h.id=?",
            homeworkId);
    if (row == null || !scope.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("作业不存在或不可访问");
    if (scope.selfOnly() && !teachesClass(scope.accountId(), row.get("class_id", UUID.class)))
      throw new AccessDeniedException("作业不存在或不可访问");
    return row;
  }

  /** 批改侧：必须持有作业维护动作，且能读该班（全校教务读或本人授课）。 */
  private void requireGradingAccess(TeachingLookups.ReadScope scope, UUID school) {
    if (!maintains(school)) throw new AccessDeniedException("无作业批改权限");
    if (!hasTeachingRead(school) && !teachingClasses(scope.accountId(), school))
      throw new AccessDeniedException("无该班级的作业批改权限");
  }

  private void requireGradingAccess(Actor actor, UUID school, UUID classId) {
    if (!actor.schools().contains(school)) throw new AccessDeniedException("无作业批改权限");
    if (!hasTeachingRead(school) && !teachesClass(actor.accountId(), classId))
      throw new AccessDeniedException("无该班级的作业批改权限");
  }

  private boolean maintains(UUID school) {
    try {
      return actors.requireAction("HOMEWORK_MAINTAIN").schools().contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private boolean hasTeachingRead(UUID school) {
    try {
      return actors.requireAction("TEACHING_READ").schools().contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private boolean teachingClasses(UUID accountId, UUID school) {
    return sql.fetchOne(
            "select 1 from teaching.lesson l join teaching.class c on c.id=l.class_id"
                + " join organization.teacher t on t.id=l.teacher_id"
                + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                + " where c.school_id=? and e.account_id=? and t.active limit 1",
            school,
            accountId)
        != null;
  }

  private boolean teachesClass(UUID accountId, UUID classId) {
    return sql.fetchOne(
            "select 1 from teaching.lesson l join organization.teacher t on t.id=l.teacher_id"
                + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                + " where l.class_id=? and e.account_id=? and t.active limit 1",
            classId,
            accountId)
        != null;
  }

  private HomeworkView homeworkView(Record row) {
    return new HomeworkView(
        row.get("id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("class_name", String.class),
        row.get("lesson_id", UUID.class),
        lookups.date(row.get("lesson_date", LocalDate.class)),
        row.get("title", String.class),
        row.get("requirement", String.class),
        stamp(row.get("due_at", OffsetDateTime.class)),
        row.get("status", String.class),
        Math.toIntExact(row.get("submissions", Long.class)),
        stamp(row.get("created_at", OffsetDateTime.class)));
  }

  private SubmissionView submissionView(Record row) {
    return new SubmissionView(
        row.get("id", UUID.class),
        row.get("homework_id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("student_name", String.class),
        row.get("content", String.class),
        row.get("status", String.class),
        Boolean.TRUE.equals(row.get("late", Boolean.class)),
        row.get("score", BigDecimal.class),
        row.get("comment", String.class),
        row.get("submitted_by", UUID.class),
        stamp(row.get("submitted_at", OffsetDateTime.class)),
        row.get("graded_by", UUID.class),
        stamp(row.get("graded_at", OffsetDateTime.class)),
        row.get("version", Long.class));
  }

  private static String stamp(OffsetDateTime value) {
    return value == null ? null : STAMP.format(value);
  }

  /** 截止时间：接受 yyyy-MM-dd HH:mm / yyyy-MM-ddTHH:mm / yyyy-MM-dd（当天 23:59）。 */
  private static OffsetDateTime dueAt(String raw) {
    if (raw == null || raw.isBlank()) return null;
    var value = raw.strip().replace('T', ' ');
    try {
      if (value.length() == 10) {
        return LocalDate.parse(value)
            .atTime(23, 59)
            .atZone(ZoneId.systemDefault())
            .toOffsetDateTime();
      }
      return LocalDateTime.parse(value, DUE).atZone(ZoneId.systemDefault()).toOffsetDateTime();
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("截止时间格式应为 yyyy-MM-dd HH:mm");
    }
  }

  private static boolean sameInstant(OffsetDateTime left, OffsetDateTime right) {
    if (left == null || right == null) return left == right;
    return left.toInstant().equals(right.toInstant());
  }

  private static String title(String raw) {
    if (raw == null) throw new IllegalArgumentException("请填写作业标题");
    var value = raw.strip();
    if (value.isEmpty() || value.length() > 100)
      throw new IllegalArgumentException("标题需为 1 到 100 字");
    return value;
  }

  private static String text(String raw, int max, String label) {
    var value = raw == null ? "" : raw.strip();
    if (value.length() > max) throw new IllegalArgumentException(label + "最多 " + max + " 字");
    return value;
  }
}
