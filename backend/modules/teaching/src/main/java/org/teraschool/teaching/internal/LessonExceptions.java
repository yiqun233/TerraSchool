package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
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
import org.teraschool.teaching.api.AttendanceInput;
import org.teraschool.teaching.api.ConfirmAttendance;
import org.teraschool.teaching.api.LessonExceptionOperations;
import org.teraschool.teaching.api.TeachingConflict;

@Service
class LessonExceptions implements LessonExceptionOperations {
  private static final String MANAGE = "ORGANIZATION_MAINTAIN";
  private static final String TEACH_READ = "TEACHING_READ";
  private static final String TEACH_WRITE = "TEACHING_MAINTAIN";
  private static final int DEFAULT_NOTICE_MINUTES = 24 * 60;
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final TeachingLookups lookups;
  private final TeachingNotices notices;

  LessonExceptions(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      TeachingLookups lookups,
      TeachingNotices notices) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.lookups = lookups;
    this.notices = notices;
  }

  @Override
  public LessonExceptionPolicy policy(UUID schoolId, String classKind) {
    checkKind(classKind);
    var actor = actors.requireAction(TEACH_READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          scope(actors.requireActionInTransaction(TEACH_READ), schoolId);
          return policyView(schoolId, classKind);
        });
  }

  @Override
  public LessonExceptionPolicy publishPolicy(
      UUID schoolId, String classKind, PublishLessonExceptionPolicy command) {
    checkKind(classKind);
    if (command == null
        || command.expectedRevision() == null
        || command.noticeMinutes() == null
        || command.noticeMinutes() < 0
        || command.outcomes() == null) throw new IllegalArgumentException("需要现有规则版本、提前通知分钟数及处理结果");
    var supplied = new EnumMap<Event, LessonExceptionOutcome>(Event.class);
    for (var outcome : command.outcomes()) {
      if (outcome == null
          || outcome.event() == null
          || outcome.chargePercent() < 0
          || outcome.chargePercent() > 100
          || supplied.putIfAbsent(outcome.event(), outcome) != null)
        throw new IllegalArgumentException("处理结果重复或扣课比例无效");
    }
    if (supplied.size() != Event.values().length) throw new IllegalArgumentException("每种情况都需要处理规则");
    var actor = actors.requireAction(MANAGE);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(MANAGE);
            writable(verified, schoolId);
            var active = latest(schoolId, classKind);
            long current = active == null ? 0 : active.get("revision", Long.class);
            if (command.expectedRevision() != current)
              throw new TeachingConflict("VERSION_CONFLICT");
            long revision = current + 1;
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.lesson_exception_rule"
                    + " (tenant_id,school_id,id,class_kind,revision,notice_minutes,published_by) values (?,?,?,?,?,?,?)",
                actor.tenantId(),
                schoolId,
                id,
                classKind,
                revision,
                command.noticeMinutes(),
                actor.accountId());
            for (var outcome : supplied.values())
              sql.execute(
                  "insert into teaching.lesson_exception_rule_outcome"
                      + " (tenant_id,rule_id,event_kind,charge_percent,makeup_allowed) values (?,?,?,?,?)",
                  actor.tenantId(),
                  id,
                  outcome.event().name(),
                  outcome.chargePercent(),
                  outcome.makeupAllowed());
            audit(
                verified,
                schoolId,
                id,
                "LESSON_EXCEPTION_RULE_PUBLISHED",
                classKind + "/" + revision);
            return policyView(schoolId, classKind);
          });
    }
  }

  /** 发布入口已持有机构锁，绑定当前版本。旧课的空绑定始终走版本 0。 */
  UUID ruleForPublication(UUID schoolId, UUID classId) {
    var type =
        sql.fetchOne("select class_type from teaching.class where id=?", classId)
            .get(0, String.class);
    var rule = latest(schoolId, classKind(type));
    return rule == null ? null : rule.get("id", UUID.class);
  }

  @Override
  public LessonCancellationPreview previewCancellation(UUID lessonId, CancellationCause cause) {
    var actor = actors.requireAction(TEACH_WRITE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var lesson = lesson(lessonId);
          writable(actors.requireActionInTransaction(TEACH_WRITE), schoolId(lesson));
          return preview(lesson, cause, LocalDateTime.now());
        });
  }

  @Override
  public LessonCancellationResult cancel(UUID lessonId, ConfirmLessonCancellation command) {
    if (command == null
        || command.requestId() == null
        || command.expectedVersion() == null
        || command.cause() == null
        || command.previewToken() == null
        || command.reason() == null) throw new IllegalArgumentException("需要取消预览、版本、请求编号和原因");
    var reason = command.reason().strip();
    if (reason.isEmpty() || reason.length() > 200)
      throw new IllegalArgumentException("请填写 1 到 200 字的取消原因");
    var actor = actors.requireAction(TEACH_WRITE);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var lesson = lesson(lessonId);
            var schoolId = schoolId(lesson);
            var verified = actors.requireActionInTransaction(TEACH_WRITE);
            writable(verified, schoolId);
            var previous =
                sql.fetchOne(
                    "select lesson_id,cause,reason,preview_token from teaching.lesson_cancellation"
                        + " where actor_id=? and request_id=?",
                    actor.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!lessonId.equals(previous.get("lesson_id", UUID.class))
                  || !command.cause().name().equals(previous.get("cause", String.class))
                  || !reason.equals(previous.get("reason", String.class))
                  || !command.previewToken().equals(previous.get("preview_token", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return result(lesson);
            }
            if (!command.expectedVersion().equals(lesson.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            var plan = preview(lesson, command.cause(), LocalDateTime.now());
            if (!plan.previewToken().equals(command.previewToken()))
              throw new TeachingConflict("CANCELLATION_PREVIEW_CHANGED");
            var pending =
                plan.effects().stream()
                    .anyMatch(item -> new BigDecimal(item.chargeHours()).signum() > 0);
            sql.execute(
                "update teaching.lesson set status='CANCELLED',version=version+1,"
                    + " closed_at=case when ? then null else current_timestamp end where id=?",
                pending,
                lessonId);
            sql.execute(
                "insert into teaching.lesson_cancellation"
                    + " (tenant_id,lesson_id,actor_id,request_id,cause,reason,preview_token) values (?,?,?,?,?,?,?)",
                actor.tenantId(),
                lessonId,
                actor.accountId(),
                command.requestId(),
                command.cause().name(),
                reason,
                plan.previewToken());
            for (var item : plan.effects()) recordImpact(actor.tenantId(), lessonId, item);
            audit(verified, schoolId, lessonId, "LESSON_CANCELLED", reason);
            notices.send(
                verified,
                schoolId,
                "LESSON_CANCELLED",
                "课次已取消",
                lesson.get("class_name", String.class)
                    + " "
                    + lesson.get("lesson_date", LocalDate.class)
                    + " "
                    + lookups.time(lesson.get("starts_at", LocalTime.class)),
                lessonId,
                command.requestId().toString());
            return result(lesson(lessonId));
          });
    }
  }

  @Override
  public LessonCancellationResult cancellation(UUID lessonId) {
    var actor = actors.requireAction(TEACH_READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var lesson = lesson(lessonId);
          scope(actors.requireActionInTransaction(TEACH_READ), schoolId(lesson));
          return result(lesson);
        });
  }

  void recordAbsence(
      UUID tenant, UUID lessonId, UUID ruleId, BigDecimal hours, AttendanceInput input) {
    if ("ABSENT".equals(input.status()) || "LEAVE".equals(input.status())) {
      var event = Event.valueOf(input.status());
      var outcome = outcome(ruleId, event);
      recordImpact(tenant, lessonId, effect(input.enrollmentId(), null, event, hours, outcome));
    }
  }

  LessonExceptionEffect absenceOutcome(UUID ruleId, BigDecimal hours, AttendanceInput input) {
    var event = Event.valueOf(input.status());
    return effect(input.enrollmentId(), null, event, hours, outcome(ruleId, event));
  }

  long ruleRevision(UUID ruleId) {
    return revision(byId(ruleId));
  }

  @Override
  public LessonAttendancePreview previewAttendance(UUID lessonId, ConfirmAttendance command) {
    var actor = actors.requireAction("ATTENDANCE_RECORD");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var lesson = lesson(lessonId);
          var schoolId = schoolId(lesson);
          writable(actors.requireActionInTransaction("ATTENDANCE_RECORD"), schoolId);
          if (!actors
              .requireResourceScopeInTransaction("TEACHING")
              .maintainableSchoolIds()
              .contains(schoolId)) throw new AccessDeniedException("无该学校的授课确认权限");
          if (!"PUBLISHED".equals(lesson.get("status", String.class)))
            throw new TeachingConflict("LESSON_NOT_PUBLISHED");
          if (!lesson.get("version", Long.class).equals(command.expectedVersion()))
            throw new TeachingConflict("VERSION_CONFLICT");
          var names =
              sql.fetch(
                      "select roster.enrollment_id,s.name as student_name from teaching.attendance_roster roster"
                          + " join enrollment.enrollment e on e.id=roster.enrollment_id join archive.student s on s.id=e.student_id"
                          + " where roster.lesson_id=?",
                      lessonId)
                  .intoMap("enrollment_id", "student_name");
          if (command.records().size() != names.size()
              || !command.records().stream()
                  .map(AttendanceInput::enrollmentId)
                  .collect(java.util.stream.Collectors.toSet())
                  .equals(names.keySet()))
            throw new TeachingConflict("ATTENDANCE_MUST_COVER_MEMBERS");
          var ruleId = lesson.get("exception_rule_id", UUID.class);
          var revision = revision(byId(ruleId));
          if (makeupSource(lessonId) != null)
            return new LessonAttendancePreview(revision, List.of());
          var guests =
              lookups.makeupGuests(lessonId).stream()
                  .map(item -> item.enrollmentId())
                  .collect(java.util.stream.Collectors.toSet());
          var effects =
              command.records().stream()
                  .filter(input -> !guests.contains(input.enrollmentId()))
                  .filter(
                      input -> "ABSENT".equals(input.status()) || "LEAVE".equals(input.status()))
                  .map(
                      input -> {
                        var event = Event.valueOf(input.status());
                        return effect(
                            input.enrollmentId(),
                            (String) names.get(input.enrollmentId()),
                            event,
                            lesson.get("hours", BigDecimal.class),
                            outcome(ruleId, event));
                      })
                  .toList();
          return new LessonAttendancePreview(revision, effects);
        });
  }

  private LessonCancellationPreview preview(
      Record lesson, CancellationCause cause, LocalDateTime now) {
    if (cause == null) throw new IllegalArgumentException("需要选择取消方");
    if (!"PUBLISHED".equals(lesson.get("status", String.class)))
      throw new TeachingConflict("LESSON_NOT_PUBLISHED");
    if (cause == CancellationCause.LEARNER
        && !"ONE_ON_ONE".equals(lesson.get("class_type", String.class)))
      throw new TeachingConflict("GROUP_LEARNER_USE_ATTENDANCE");
    var starts =
        LocalDateTime.of(
            lesson.get("lesson_date", LocalDate.class), lesson.get("starts_at", LocalTime.class));
    if (!now.isBefore(starts)) throw new TeachingConflict("LESSON_ALREADY_STARTED");
    var id = lesson.get("id", UUID.class);
    if (sql.fetchOne("select 1 from teaching.attendance where lesson_id=? limit 1", id) != null)
      throw new TeachingConflict("LESSON_ALREADY_HAS_ATTENDANCE");
    var ruleId = lesson.get("exception_rule_id", UUID.class);
    var rule = byId(ruleId);
    var minutes = rule == null ? DEFAULT_NOTICE_MINUTES : rule.get("notice_minutes", Integer.class);
    var event =
        switch (cause) {
          case SCHOOL -> Event.SCHOOL_CANCEL;
          case TEACHER -> Event.TEACHER_CANCEL;
          case LEARNER ->
              now.isAfter(starts.minusMinutes(minutes)) ? Event.LEARNER_LATE : Event.LEARNER_TIMELY;
        };
    var outcome = outcome(ruleId, event);
    var hours = lesson.get("hours", BigDecimal.class);
    var source = makeupSource(id);
    var eligible =
        source == null ? null : new java.util.HashSet<>(lookups.makeupEligible(source, id));
    // 补课取消保留原课补课名额，并避免就同一节原课再次计费。
    var applied = source == null ? outcome : new LessonExceptionOutcome(event, 0, true);
    var effects =
        roster(lesson.get("class_id", UUID.class)).stream()
            .filter(
                item ->
                    eligible == null || eligible.contains(item.get("enrollment_id", UUID.class)))
            .map(
                item ->
                    effect(
                        item.get("enrollment_id", UUID.class),
                        item.get("student_name", String.class),
                        event,
                        hours,
                        applied))
            .toList();
    var version = lesson.get("version", Long.class);
    var revision = revision(rule);
    return new LessonCancellationPreview(
        version,
        revision,
        event,
        hash(id + "|" + version + "|" + revision + "|" + event + "|" + effects),
        effects);
  }

  private LessonCancellationResult result(Record lesson) {
    var id = lesson.get("id", UUID.class);
    var cancellation =
        sql.fetchOne("select cause,reason from teaching.lesson_cancellation where lesson_id=?", id);
    if (cancellation == null) throw new TeachingConflict("LESSON_NOT_CANCELLED");
    var impacts =
        sql.fetch(
                "select i.enrollment_id,s.name as student_name,i.event_kind,i.charge_hours,i.makeup_allowed"
                    + " from teaching.lesson_exception_impact i join enrollment.enrollment e on e.id=i.enrollment_id"
                    + " join archive.student s on s.id=e.student_id where i.lesson_id=? order by i.enrollment_id",
                id)
            .map(
                item ->
                    new LessonExceptionEffect(
                        item.get("enrollment_id", UUID.class),
                        item.get("student_name", String.class),
                        Event.valueOf(item.get("event_kind", String.class)),
                        item.get("charge_hours", BigDecimal.class).toPlainString(),
                        item.get("makeup_allowed", Boolean.class)));
    var rule = byId(lesson.get("exception_rule_id", UUID.class));
    return new LessonCancellationResult(
        id,
        lesson.get("version", Long.class),
        revision(rule),
        CancellationCause.valueOf(cancellation.get("cause", String.class)),
        cancellation.get("reason", String.class),
        lesson.get("closed_at") == null,
        impacts);
  }

  private void recordImpact(UUID tenant, UUID lessonId, LessonExceptionEffect item) {
    sql.execute(
        "insert into teaching.lesson_exception_impact"
            + " (tenant_id,lesson_id,enrollment_id,event_kind,charge_hours,makeup_allowed) values (?,?,?,?,?,?)",
        tenant,
        lessonId,
        item.enrollmentId(),
        item.event().name(),
        new BigDecimal(item.chargeHours()),
        item.makeupAllowed());
  }

  private static LessonExceptionEffect effect(
      UUID enrollment,
      String studentName,
      Event event,
      BigDecimal hours,
      LessonExceptionOutcome outcome) {
    var charge =
        hours
            .multiply(BigDecimal.valueOf(outcome.chargePercent(), 2))
            .setScale(2, RoundingMode.HALF_UP);
    return new LessonExceptionEffect(
        enrollment, studentName, event, charge.toPlainString(), outcome.makeupAllowed());
  }

  private org.jooq.Result<Record> roster(UUID classId) {
    return sql.fetch(
        "select ec.enrollment_id,s.name as student_name from teaching.enrollment_class ec"
            + " join enrollment.enrollment e on e.id=ec.enrollment_id join archive.student s on s.id=e.student_id"
            + " where ec.class_id=? and ec.active order by ec.enrollment_id",
        classId);
  }

  private UUID makeupSource(UUID lessonId) {
    var row =
        sql.fetchOne(
            "select source_lesson_id from teaching.lesson_makeup where makeup_lesson_id=?",
            lessonId);
    return row == null ? null : row.get("source_lesson_id", UUID.class);
  }

  private static long revision(Record rule) {
    return rule == null ? 0 : rule.get("revision", Long.class);
  }

  private LessonExceptionOutcome outcome(UUID ruleId, Event event) {
    if (ruleId == null) return new LessonExceptionOutcome(event, 0, true);
    var row =
        sql.fetchOne(
            "select charge_percent,makeup_allowed from teaching.lesson_exception_rule_outcome"
                + " where rule_id=? and event_kind=?",
            ruleId,
            event.name());
    return new LessonExceptionOutcome(
        event, row.get("charge_percent", Integer.class), row.get("makeup_allowed", Boolean.class));
  }

  private LessonExceptionPolicy policyView(UUID schoolId, String kind) {
    var latest = latest(schoolId, kind);
    var id = latest == null ? null : latest.get("id", UUID.class);
    var outcomes = new ArrayList<LessonExceptionOutcome>();
    for (var event : Event.values()) outcomes.add(outcome(id, event));
    boolean canEdit;
    try {
      canEdit = actors.requireActionInTransaction(MANAGE).schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      canEdit = false;
    }
    return new LessonExceptionPolicy(
        kind,
        latest == null ? 0 : latest.get("revision", Long.class),
        latest == null ? DEFAULT_NOTICE_MINUTES : latest.get("notice_minutes", Integer.class),
        canEdit,
        outcomes);
  }

  private Record latest(UUID schoolId, String kind) {
    return sql.fetchOne(
        "select id,revision,notice_minutes from teaching.lesson_exception_rule"
            + " where school_id=? and class_kind=? order by revision desc limit 1",
        schoolId,
        kind);
  }

  private Record byId(UUID id) {
    return id == null
        ? null
        : sql.fetchOne(
            "select revision,notice_minutes from teaching.lesson_exception_rule where id=?", id);
  }

  private Record lesson(UUID id) {
    var row =
        sql.fetchOne(
            "select l.*,c.school_id,c.class_type,c.name as class_name from teaching.lesson l"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id where l.id=?",
            id);
    if (row == null) throw new AccessDeniedException("课次不存在或不可访问");
    return row;
  }

  private static UUID schoolId(Record lesson) {
    return lesson.get("school_id", UUID.class);
  }

  private void writable(Actor actor, UUID schoolId) {
    scope(actor, schoolId);
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
  }

  private static void scope(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校权限");
  }

  private static String classKind(String classType) {
    return "ONE_ON_ONE".equals(classType) ? "ONE_ON_ONE" : "GROUP";
  }

  private static void checkKind(String kind) {
    if (!"GROUP".equals(kind) && !"ONE_ON_ONE".equals(kind))
      throw new IllegalArgumentException("班型无效");
  }

  private void audit(Actor actor, UUID schoolId, UUID resourceId, String action, String detail) {
    sql.execute(
        "insert into audit.teaching_event"
            + " (tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id) values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resourceId,
        schoolId,
        detail,
        RequestTrace.id());
  }

  static String hash(String input) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unsupported) {
      throw new IllegalStateException(unsupported);
    }
  }
}
