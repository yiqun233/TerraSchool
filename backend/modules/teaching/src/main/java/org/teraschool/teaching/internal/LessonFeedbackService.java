package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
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
import org.teraschool.teaching.api.LessonFeedback;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 反馈：授课反馈按课次、结课反馈按课次或班级登记；模板内置，登记即生效，不做多级审核。
 *
 * <p>可见范围只有两档：CLASS（按分班范围）与 SCHOOL（全校教务）。顾问凭 FEEDBACK_READ 查阅，教师凭本人课次查阅。
 */
@Service
class LessonFeedbackService implements LessonFeedback {
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final List<FeedbackTemplate> TEMPLATES =
      List.of(
          new FeedbackTemplate("LESSON", "STANDARD", "课堂表现"),
          new FeedbackTemplate("LESSON", "PROGRESS", "进度与掌握"),
          new FeedbackTemplate("LESSON", "ATTITUDE", "参与与态度"),
          new FeedbackTemplate("CLOSING", "STANDARD", "结课总结"),
          new FeedbackTemplate("CLOSING", "PROGRESS", "阶段成果"),
          new FeedbackTemplate("CLOSING", "SUGGESTION", "后续建议"));
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final SchoolAccess schools;
  private final CurrentActor actors;
  private final TeachingLookups lookups;

  LessonFeedbackService(
      DSLContext sql,
      TenantTransactions tx,
      SchoolAccess schools,
      CurrentActor actors,
      TeachingLookups lookups) {
    this.sql = sql;
    this.tx = tx;
    this.schools = schools;
    this.actors = actors;
    this.lookups = lookups;
  }

  @Override
  public List<FeedbackTemplate> templates() {
    readScope();
    return TEMPLATES;
  }

  @Override
  public List<FeedbackView> list(UUID classId, UUID lessonId, String kind) {
    var scope = readScope();
    var normalizedKind = kind == null || kind.isBlank() ? null : feedbackKind(kind);
    return tx.execute(
        scope.tenantId(),
        () -> {
          if (classId != null) requireClass(scope, classId);
          if (lessonId != null) requireLesson(scope, lessonId);
          var filter = new StringBuilder(" where f.class_id=c.id");
          var args = new java.util.ArrayList<Object>();
          if (normalizedKind != null) {
            filter.append(" and f.kind=?");
            args.add(normalizedKind);
          }
          if (classId != null) {
            filter.append(" and f.class_id=?");
            args.add(classId);
          }
          if (lessonId != null) {
            filter.append(" and f.lesson_id=?");
            args.add(lessonId);
          }
          if (scope.selfOnly())
            filter.append(
                " and (f.created_by=? or f.lesson_id in (select l.id from teaching.lesson l"
                    + " join organization.teacher t on t.id=l.teacher_id"
                    + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                    + " where e.account_id=?))");
          var schools = scope.schools();
          filter.append(" and c.school_id in (");
          filter.append(String.join(",", java.util.Collections.nCopies(schools.size(), "?")));
          filter.append(")");
          args.addAll(schools);
          if (scope.selfOnly()) {
            args = new java.util.ArrayList<>(args.subList(0, args.size() - schools.size()));
            args.add(scope.accountId());
            args.add(scope.accountId());
            args.addAll(schools);
          }
          return sql.fetch(
                  feedbackSelect() + filter + " order by f.created_at desc,f.id limit 200",
                  args.toArray())
              .map(this::view);
        });
  }

  @Override
  public FeedbackView create(CreateLessonFeedback command) {
    if (command == null || command.requestId() == null || command.classId() == null)
      throw new IllegalArgumentException("需要请求编号与班级");
    var kind = feedbackKind(command.kind());
    var template = template(kind, command.template());
    var content = content(command.content());
    var visibility = visibility(command.visibility());
    var actor = actors.requireAction("FEEDBACK_MAINTAIN");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("FEEDBACK_MAINTAIN");
            var classRow = classRow(verified, command.classId());
            var school = classRow.get("school_id", UUID.class);
            if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
            UUID lessonId = command.lessonId();
            UUID teacherId = command.teacherId();
            if (lessonId != null) {
              var lesson =
                  sql.fetchOne(
                      "select id,class_id,teacher_id from teaching.lesson where id=?", lessonId);
              if (lesson == null || !command.classId().equals(lesson.get("class_id", UUID.class)))
                throw new IllegalArgumentException("课次不属于该班级");
              if (teacherId == null) teacherId = lesson.get("teacher_id", UUID.class);
              if ("LESSON".equals(kind) && teacherId == null)
                throw new IllegalArgumentException("授课反馈需要记录教师");
            } else if ("LESSON".equals(kind)) {
              throw new IllegalArgumentException("授课反馈必须关联课次");
            }
            var previous =
                sql.fetchOne(
                    "select id,class_id,lesson_id,teacher_id,kind,template,content,visibility from teaching.lesson_feedback"
                        + " where request_id=?",
                    command.requestId());
            if (previous != null) {
              if (!command.classId().equals(previous.get("class_id", UUID.class))
                  || !Objects.equals(lessonId, previous.get("lesson_id", UUID.class))
                  || !kind.equals(previous.get("kind", String.class))
                  || !template.equals(previous.get("template", String.class))
                  || !content.equals(previous.get("content", String.class))
                  || !visibility.equals(previous.get("visibility", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return view(
                  sql.fetchOne(feedbackSelect() + " where f.id=?", previous.get("id", UUID.class)));
            }
            // 授课反馈按课次判重、结课反馈按班级判重，与表上的两个部分唯一索引一致。
            var duplicate =
                lessonId == null
                    ? sql.fetchOne(
                        "select 1 from teaching.lesson_feedback where kind=? and created_by=?"
                            + " and lesson_id is null and class_id=? limit 1",
                        kind,
                        actor.accountId(),
                        command.classId())
                    : sql.fetchOne(
                        "select 1 from teaching.lesson_feedback where kind=? and created_by=?"
                            + " and lesson_id=? limit 1",
                        kind,
                        actor.accountId(),
                        lessonId);
            if (duplicate != null) throw new TeachingConflict("FEEDBACK_ALREADY_RECORDED");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.lesson_feedback(id,tenant_id,class_id,lesson_id,teacher_id,kind,template,content,visibility,created_by,request_id)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                command.classId(),
                lessonId,
                teacherId,
                kind,
                template,
                content,
                visibility,
                actor.accountId(),
                command.requestId());
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,'LESSON_FEEDBACK_CREATED',?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                id,
                school,
                "kind=" + kind + " class=" + command.classId() + " lesson=" + lessonId,
                RequestTrace.id());
            return view(sql.fetchOne(feedbackSelect() + " where f.id=?", id));
          });
    }
  }

  private String feedbackSelect() {
    return "select f.id,f.class_id,f.lesson_id,f.teacher_id,f.kind,f.template,f.content,f.visibility,"
        + "f.created_by,f.created_at,c.name as class_name,l.lesson_date,t.name as teacher_name"
        + " from teaching.lesson_feedback f join teaching.class c on c.id=f.class_id"
        + " left join teaching.lesson l on l.id=f.lesson_id"
        + " left join organization.teacher t on t.id=f.teacher_id";
  }

  /** 读取范围：全校教务读 > 反馈查阅动作 > 本人课次；三者都要求至少持有一个。 */
  private TeachingLookups.ReadScope readScope() {
    try {
      var scope = actors.requireResourceScope("TEACHING");
      return new TeachingLookups.ReadScope(
          scope.accountId(), scope.tenantId(), scope.readableSchoolIds(), false);
    } catch (AccessDeniedException noTeachingRead) {
      var feedbackSchools = schoolsOf("FEEDBACK_READ");
      if (!feedbackSchools.isEmpty()) {
        var feedback = actors.requireAction("FEEDBACK_READ");
        return new TeachingLookups.ReadScope(
            feedback.accountId(), feedback.tenantId(), feedbackSchools, false);
      }
      var self = actors.requireAction("TEACHING_SELF_READ");
      return new TeachingLookups.ReadScope(self.accountId(), self.tenantId(), self.schools(), true);
    }
  }

  private Set<UUID> schoolsOf(String action) {
    try {
      return actors.requireAction(action).schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  private Record classRow(Actor actor, UUID classId) {
    var row = sql.fetchOne("select id,school_id,name from teaching.class where id=?", classId);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("班级不存在或不可访问");
    return row;
  }

  private Record requireClass(TeachingLookups.ReadScope scope, UUID classId) {
    var row = sql.fetchOne("select id,school_id from teaching.class where id=?", classId);
    if (row == null || !scope.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("班级不存在或不可访问");
    if (scope.selfOnly() && !teachesClass(scope.accountId(), classId))
      throw new AccessDeniedException("班级不存在或不可访问");
    return row;
  }

  private Record requireLesson(TeachingLookups.ReadScope scope, UUID lessonId) {
    var row =
        sql.fetchOne(
            "select l.id,l.class_id,c.school_id from teaching.lesson l"
                + " join teaching.class c on c.id=l.class_id where l.id=?",
            lessonId);
    if (row == null || !scope.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("课次不存在或不可访问");
    if (scope.selfOnly() && !teachesClass(scope.accountId(), row.get("class_id", UUID.class)))
      throw new AccessDeniedException("课次不存在或不可访问");
    return row;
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

  private FeedbackView view(Record row) {
    return new FeedbackView(
        row.get("id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("class_name", String.class),
        row.get("lesson_id", UUID.class),
        lookups.date(row.get("lesson_date", LocalDate.class)),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("kind", String.class),
        row.get("template", String.class),
        row.get("content", String.class),
        row.get("visibility", String.class),
        row.get("created_by", UUID.class),
        stamp(row.get("created_at", OffsetDateTime.class)));
  }

  private static String stamp(OffsetDateTime value) {
    return value == null ? null : STAMP.format(value);
  }

  private static String feedbackKind(String raw) {
    var value = raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT);
    if ("LESSON".equals(value) || "CLOSING".equals(value)) return value;
    throw new IllegalArgumentException("反馈类型只能是授课反馈（LESSON）或结课反馈（CLOSING）");
  }

  private static String visibility(String raw) {
    if (raw == null || raw.isBlank()) return "CLASS";
    var value = raw.strip().toUpperCase(Locale.ROOT);
    if ("CLASS".equals(value) || "SCHOOL".equals(value)) return value;
    throw new IllegalArgumentException("可见范围只能是分班（CLASS）或全校（SCHOOL）");
  }

  private static String template(String kind, String raw) {
    var wanted = raw == null || raw.isBlank() ? "STANDARD" : raw.strip().toUpperCase(Locale.ROOT);
    return TEMPLATES.stream()
        .filter(item -> item.kind().equals(kind) && item.code().equals(wanted))
        .findFirst()
        .map(FeedbackTemplate::code)
        .orElseThrow(() -> new IllegalArgumentException("反馈模板不存在或不适配该类型"));
  }

  private static String content(String raw) {
    var value = raw == null ? "" : raw.strip();
    if (value.isEmpty() || value.length() > 4000)
      throw new IllegalArgumentException("反馈内容需为 1 到 4000 字");
    return value;
  }
}
