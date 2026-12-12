package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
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
import org.teraschool.teaching.api.LessonContent;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 课堂内容：草稿可反复编辑，发布生成不可变版本记录。
 *
 * <p>课次备注（teaching.lesson.memo）与课堂内容分开：备注写给教务看，内容发布后学员/家长可见，所以每次发布都留一条版本事实。
 */
@Service
class LessonContentService implements LessonContent {
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final SchoolAccess schools;
  private final CurrentActor actors;
  private final TeachingLookups lookups;

  LessonContentService(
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
  public LessonContentView current(UUID lessonId) {
    var scope = lookups.readScope();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var lesson = lesson(scope, lessonId);
          var school = lesson.get("school_id", UUID.class);
          var row =
              sql.fetchOne(contentSelect() + " where k.lesson_id=? and k.status='DRAFT'", lessonId);
          if (row != null && !canSeeDraft(scope, row, school)) row = null;
          if (row == null)
            row =
                sql.fetchOne(
                    contentSelect()
                        + " where k.lesson_id=? and k.status='PUBLISHED' order by k.version_no desc limit 1",
                    lessonId);
          return row == null ? null : view(row);
        });
  }

  @Override
  public List<LessonContentView> history(UUID lessonId) {
    var scope = lookups.readScope();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var lesson = lesson(scope, lessonId);
          var school = lesson.get("school_id", UUID.class);
          return sql
              .fetch(
                  contentSelect()
                      + " where k.lesson_id=? order by (k.status='DRAFT') desc,k.version_no desc",
                  lessonId)
              .stream()
              .filter(
                  row ->
                      !"DRAFT".equals(row.get("status", String.class))
                          || canSeeDraft(scope, row, school))
              .map(this::view)
              .toList();
        });
  }

  @Override
  public LessonContentView version(UUID versionId) {
    var scope = lookups.readScope();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = sql.fetchOne(contentSelect() + " where k.id=?", versionId);
          if (row == null) throw new AccessDeniedException("内容不存在或不可访问");
          var lesson = lesson(scope, row.get("lesson_id", UUID.class));
          // 草稿只对持有内容维护动作的账号（或草稿创建人）可见，避免教师自助读看到未发布内容。
          if ("DRAFT".equals(row.get("status", String.class))
              && !maintains(lesson.get("school_id", UUID.class))
              && !scope.accountId().equals(row.get("created_by", UUID.class)))
            throw new AccessDeniedException("内容不存在或不可访问");
          return view(row);
        });
  }

  @Override
  public LessonContentView saveDraft(UUID lessonId, SaveLessonContent command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var title = title(command.title());
    var body = body(command.body());
    var actor = actors.requireAction("TEACHING_CONTENT_MAINTAIN");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_CONTENT_MAINTAIN");
            var lesson = lesson(verified, lessonId);
            var school = lesson.get("school_id", UUID.class);
            if (!verified.schools().contains(school)) throw new AccessDeniedException("课次不存在或不可访问");
            if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
            var draft =
                sql.fetchOne(
                    "select id,title,body,request_id,version from teaching.lesson_content"
                        + " where lesson_id=? and status='DRAFT' for update",
                    lessonId);
            if (draft == null) {
              var id = UUID.randomUUID();
              sql.execute(
                  "insert into teaching.lesson_content(id,tenant_id,lesson_id,version_no,title,body,status,created_by,request_id)"
                      + " values (?,?,?,0,?,?,'DRAFT',?,?)",
                  id,
                  actor.tenantId(),
                  lessonId,
                  title,
                  body,
                  actor.accountId(),
                  command.requestId());
              return view(content(lessonId, id));
            }
            if (command.requestId().equals(draft.get("request_id", UUID.class))
                && !(title.equals(draft.get("title", String.class))
                    && body.equals(draft.get("body", String.class))))
              throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
            if (title.equals(draft.get("title", String.class))
                && body.equals(draft.get("body", String.class)))
              return view(content(lessonId, draft.get("id", UUID.class)));
            if (command.expectedVersion() != null
                && !Objects.equals(command.expectedVersion(), draft.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            var updated =
                sql.execute(
                    "update teaching.lesson_content set title=?,body=?,updated_at=CURRENT_TIMESTAMP,"
                        + "request_id=?,version=version+1 where id=? and version=?",
                    title,
                    body,
                    command.requestId(),
                    draft.get("id", UUID.class),
                    draft.get("version", Long.class));
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            return view(content(lessonId, draft.get("id", UUID.class)));
          });
    }
  }

  @Override
  public LessonContentView publish(UUID versionId, PublishLessonContent command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var actor = actors.requireAction("TEACHING_CONTENT_MAINTAIN");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_CONTENT_MAINTAIN");
            var row = sql.fetchOne(contentSelect() + " where k.id=? for update", versionId);
            if (row == null) throw new AccessDeniedException("内容不存在或不可访问");
            var lessonId = row.get("lesson_id", UUID.class);
            var lesson = lesson(verified, lessonId);
            var school = lesson.get("school_id", UUID.class);
            if (!verified.schools().contains(school)) throw new AccessDeniedException("内容不存在或不可访问");
            if ("PUBLISHED".equals(row.get("status", String.class))) return view(row);
            if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
            if (command.expectedVersion() != null
                && !Objects.equals(command.expectedVersion(), row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            var next =
                sql.fetchOne(
                        "select coalesce(max(version_no),0)+1 as next from teaching.lesson_content"
                            + " where lesson_id=? and status='PUBLISHED'",
                        lessonId)
                    .get("next", Integer.class);
            var updated =
                sql.execute(
                    "update teaching.lesson_content set status='PUBLISHED',version_no=?,published_by=?,"
                        + "published_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,request_id=?,version=version+1"
                        + " where id=? and status='DRAFT'",
                    next,
                    actor.accountId(),
                    command.requestId(),
                    versionId);
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,'LESSON_CONTENT_PUBLISHED',?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                versionId,
                school,
                "lesson=" + lessonId + " versionNo=" + next,
                RequestTrace.id());
            return view(content(lessonId, versionId));
          });
    }
  }

  private String contentSelect() {
    return "select k.id,k.lesson_id,k.version_no,k.title,k.body,k.status,k.created_by,k.created_at,"
        + "k.published_by,k.published_at,k.version,c.name as class_name,l.lesson_date"
        + " from teaching.lesson_content k join teaching.lesson l on l.id=k.lesson_id"
        + " join teaching.class c on c.id=l.class_id";
  }

  private Record content(UUID lessonId, UUID id) {
    var row = sql.fetchOne(contentSelect() + " where k.lesson_id=? and k.id=?", lessonId, id);
    if (row == null) throw new AccessDeniedException("内容不存在或不可访问");
    return row;
  }

  /** 课次读取门禁：班级所属学校可读；教师自助读再要求本人是该课次教师。 */
  private Record lesson(TeachingLookups.ReadScope scope, UUID lessonId) {
    var row =
        sql.fetchOne(
            "select l.id,l.lesson_date,l.teacher_id,c.name as class_name,c.school_id"
                + " from teaching.lesson l join teaching.class c on c.id=l.class_id where l.id=?",
            lessonId);
    if (row == null || !scope.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("课次不存在或不可访问");
    if (scope.selfOnly() && !assignedTeacher(scope.accountId(), row))
      throw new AccessDeniedException("课次不存在或不可访问");
    return row;
  }

  private Record lesson(Actor actor, UUID lessonId) {
    var row =
        sql.fetchOne(
            "select l.id,l.lesson_date,l.teacher_id,c.name as class_name,c.school_id"
                + " from teaching.lesson l join teaching.class c on c.id=l.class_id where l.id=?",
            lessonId);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("课次不存在或不可访问");
    return row;
  }

  private boolean assignedTeacher(UUID accountId, Record lesson) {
    var teacherId = lesson.get("teacher_id", UUID.class);
    if (teacherId == null) return false;
    return sql.fetchOne(
            "select 1 from organization.teacher t"
                + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                + " where t.id=? and e.account_id=? and t.active",
            teacherId,
            accountId)
        != null;
  }

  /** 草稿只对草稿创建人或持有内容维护动作的账号可见，学员/家长只看到已发布内容。 */
  private boolean canSeeDraft(TeachingLookups.ReadScope scope, Record draft, UUID school) {
    return scope.accountId().equals(draft.get("created_by", UUID.class)) || maintains(school);
  }

  /** 当前账号在该学校是否持有课堂内容维护动作；只用于草稿可见性判断，失败即视为无。 */
  private boolean maintains(UUID school) {
    try {
      return actors.requireAction("TEACHING_CONTENT_MAINTAIN").schools().contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private LessonContentView view(Record row) {
    return new LessonContentView(
        row.get("id", UUID.class),
        row.get("lesson_id", UUID.class),
        row.get("class_name", String.class),
        lookups.date(row.get("lesson_date", LocalDate.class)),
        row.get("version_no", Integer.class),
        row.get("title", String.class),
        row.get("body", String.class),
        row.get("status", String.class),
        row.get("created_by", UUID.class),
        row.get("published_by", UUID.class),
        stamp(row.get("created_at", OffsetDateTime.class)),
        stamp(row.get("published_at", OffsetDateTime.class)),
        row.get("version", Long.class));
  }

  private static String stamp(OffsetDateTime value) {
    return value == null ? null : STAMP.format(value);
  }

  private static String title(String raw) {
    if (raw == null) throw new IllegalArgumentException("请填写内容标题");
    var value = raw.strip();
    if (value.isEmpty() || value.length() > 200)
      throw new IllegalArgumentException("标题需为 1 到 200 字");
    return value;
  }

  private static String body(String raw) {
    var value = raw == null ? "" : raw.strip();
    if (value.length() > 20000) throw new IllegalArgumentException("正文最多 20000 字");
    return value;
  }
}
