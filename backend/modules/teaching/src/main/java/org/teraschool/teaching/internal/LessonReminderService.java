package org.teraschool.teaching.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.PortalRecipients;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.LessonReminderOperations;
import org.teraschool.teaching.api.LessonReminders;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 逐人上课提醒（EX10-01）：学员/家庭维度的提前量与开关配置，定时扫描即将开始的课次生成站内消息。
 *
 * <p>去重靠两层：提醒记录的唯一键（课次 + 配置）保证同一配置同一课次只生成一次；站内消息的事件键再加一道 recipient 维度的唯一约束。取消的课次不提醒，已过开始时刻的课次也不补发。
 */
@Service
class LessonReminderService implements LessonReminders, LessonReminderOperations {
  private static final Set<String> TARGET_KINDS = Set.of("STUDENT", "GUARDIAN");
  private static final int DEFAULT_LEAD_MINUTES = 60;
  private static final int MIN_LEAD_MINUTES = 5;
  private static final int MAX_LEAD_MINUTES = 10080;
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("M月d日");
  private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
  private static final int MAX_BODY = 480;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final StudentAccess students;
  private final PortalRecipients recipients;
  private final TeachingClock clock;

  LessonReminderService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      StudentAccess students,
      PortalRecipients recipients,
      TeachingClock clock) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.students = students;
    this.recipients = recipients;
    this.clock = clock;
  }

  @Override
  public List<ReminderSettingView> settings(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("LESSON_REMINDER_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("LESSON_REMINDER_MAINTAIN");
            requireSchool(verified, schoolId, "读取");
            var rows =
                sql.fetch(
                    "select id,school_id,target_kind,student_id,guardian_id,lead_minutes,enabled,"
                        + "version,updated_at from teaching.lesson_reminder_setting"
                        + " where tenant_id=? and school_id=?"
                        + " order by student_id,guardian_id nulls first,id",
                    verified.tenantId(),
                    schoolId);
            return views(verified.tenantId(), rows);
          });
    }
  }

  @Override
  public List<GuardianOption> guardians(UUID schoolId, UUID studentId) {
    if (schoolId == null || studentId == null) throw new IllegalArgumentException("需要学校和学员");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("LESSON_REMINDER_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("LESSON_REMINDER_MAINTAIN");
            requireSchool(verified, schoolId, "读取");
            var student = students.require(studentId);
            if (!schoolId.equals(student.schoolId()))
              throw new IllegalArgumentException("学员不属于该学校");
            var ids = recipients.guardiansOf(verified.tenantId(), studentId);
            if (ids.isEmpty()) return List.<GuardianOption>of();
            var names = recipients.guardianNames(verified.tenantId(), ids);
            return ids.stream()
                .map(id -> new GuardianOption(id, names.getOrDefault(id, "家长")))
                .toList();
          });
    }
  }

  @Override
  public ReminderSettingView save(SaveReminderSetting command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.studentId() == null) throw new IllegalArgumentException("需要学员");
    var targetKind = targetKind(command.targetKind());
    var guardianId = command.guardianId();
    if ("STUDENT".equals(targetKind) && guardianId != null)
      throw new IllegalArgumentException("按学员提醒不需要指定家长");
    if ("GUARDIAN".equals(targetKind) && guardianId == null)
      throw new IllegalArgumentException("按家长提醒需要指定家长");
    var leadMinutes = leadMinutes(command.leadMinutes());
    var enabled = command.enabled() == null ? Boolean.TRUE : command.enabled();
    var fingerprint =
        fingerprint(
            "SAVE",
            command.schoolId().toString(),
            targetKind,
            command.studentId().toString(),
            guardianId == null ? "" : guardianId.toString(),
            String.valueOf(leadMinutes),
            String.valueOf(enabled));
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("LESSON_REMINDER_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("LESSON_REMINDER_MAINTAIN");
            requireSchool(verified, command.schoolId(), "维护");
            var replay = replay(verified, command.requestId(), "SAVE", fingerprint);
            if (replay != null) return view(verified.tenantId(), requireSetting(replay, false));
            var student = students.require(command.studentId());
            if (!command.schoolId().equals(student.schoolId()))
              throw new IllegalArgumentException("学员不属于该学校");
            if ("GUARDIAN".equals(targetKind)
                && !recipients
                    .guardiansOf(verified.tenantId(), command.studentId())
                    .contains(guardianId)) throw new IllegalArgumentException("所选家长与该学员没有有效监护关系");
            var existing =
                sql.fetchOne(
                    "select id from teaching.lesson_reminder_setting"
                        + " where tenant_id=? and school_id=? and target_kind=? and student_id=?"
                        + " and coalesce(guardian_id,'00000000-0000-0000-0000-000000000000'::uuid)"
                        + " = coalesce(cast(? as uuid),'00000000-0000-0000-0000-000000000000'::uuid)",
                    verified.tenantId(),
                    command.schoolId(),
                    targetKind,
                    command.studentId(),
                    guardianId);
            if (existing != null) throw new TeachingConflict("LESSON_REMINDER_SETTING_EXISTS");
            var settingId =
                sql.fetchOne(
                        "insert into teaching.lesson_reminder_setting"
                            + "(tenant_id,school_id,target_kind,student_id,guardian_id,lead_minutes,"
                            + "enabled,request_id,fingerprint,updated_by)"
                            + " values (?,?,?,?,?,?,?,?,?,?) returning id",
                        verified.tenantId(),
                        command.schoolId(),
                        targetKind,
                        command.studentId(),
                        guardianId,
                        leadMinutes,
                        enabled,
                        command.requestId().toString(),
                        fingerprint,
                        verified.accountId())
                    .get("id", UUID.class);
            remember(verified, command.requestId(), "SAVE", settingId, fingerprint);
            return view(verified.tenantId(), requireSetting(settingId, false));
          });
    }
  }

  @Override
  public ReminderSettingView update(UUID id, UpdateReminderSetting command) {
    if (id == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要配置和请求编号");
    if (command.leadMinutes() == null && command.enabled() == null)
      throw new IllegalArgumentException("需要修改提前量或开关");
    // 只改开关时不动已配置的提前量，避免把 120 分钟悄悄重置为默认 60。
    var leadMinutes = command.leadMinutes() == null ? null : leadMinutes(command.leadMinutes());
    var fingerprint =
        fingerprint(
            "UPDATE",
            id.toString(),
            String.valueOf(leadMinutes),
            String.valueOf(command.enabled()));
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("LESSON_REMINDER_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("LESSON_REMINDER_MAINTAIN");
            var replay = replay(verified, command.requestId(), "UPDATE", fingerprint);
            if (replay != null) return view(verified.tenantId(), requireSetting(replay, false));
            var current = requireSetting(id, true);
            requireSchool(verified, current.get("school_id", UUID.class), "维护");
            if (!current.get("version", Long.class).equals(command.expectedVersion()))
              throw new TeachingConflict("VERSION_CONFLICT");
            var changed =
                sql.execute(
                    "update teaching.lesson_reminder_setting set"
                        + " lead_minutes=coalesce(cast(? as integer),lead_minutes),"
                        + " enabled=coalesce(cast(? as boolean),enabled),"
                        + " request_id=?,fingerprint=?,updated_by=?,updated_at=now(),version=version+1"
                        + " where tenant_id=? and id=? and version=?",
                    leadMinutes,
                    command.enabled(),
                    command.requestId().toString(),
                    fingerprint,
                    verified.accountId(),
                    verified.tenantId(),
                    id,
                    command.expectedVersion());
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            remember(verified, command.requestId(), "UPDATE", id, fingerprint);
            return view(verified.tenantId(), requireSetting(id, false));
          });
    }
  }

  @Override
  public ReminderRunResult run(UUID schoolId, UUID requestId) {
    if (schoolId == null || requestId == null) throw new IllegalArgumentException("需要学校和请求编号");
    var fingerprint = fingerprint("RUN", schoolId.toString());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("LESSON_REMINDER_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("LESSON_REMINDER_MAINTAIN");
            requireSchool(verified, schoolId, "执行");
            var prior = priorRun(verified, requestId, fingerprint);
            if (prior != null) return prior;
            var result = sweep(verified.tenantId(), schoolId);
            var recorded =
                sql.fetchOne(
                    "insert into teaching.lesson_reminder_run"
                        + "(tenant_id,actor_id,request_id,school_id,fingerprint,lessons,reminders,"
                        + "notifications) values (?,?,?,?,?,?,?,?)"
                        + " on conflict (tenant_id,actor_id,request_id) do nothing returning id",
                    verified.tenantId(),
                    verified.accountId(),
                    requestId.toString(),
                    schoolId,
                    fingerprint,
                    result.lessons(),
                    result.reminders(),
                    result.notifications());
            return recorded == null ? priorRun(verified, requestId, fingerprint) : result;
          });
    }
  }

  /** 同一请求号的首次扫描结果；参数不一致说明调用方拿错了请求编号。 */
  private ReminderRunResult priorRun(Actor verified, UUID requestId, String fingerprint) {
    var prior =
        sql.fetchOne(
            "select school_id,fingerprint,lessons,reminders,notifications"
                + " from teaching.lesson_reminder_run"
                + " where tenant_id=? and actor_id=? and request_id=?",
            verified.tenantId(),
            verified.accountId(),
            requestId.toString());
    if (prior == null) return null;
    if (!fingerprint.equals(prior.get("fingerprint", String.class)))
      throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
    return new ReminderRunResult(
        prior.get("school_id", UUID.class),
        prior.get("lessons", Integer.class),
        prior.get("reminders", Integer.class),
        prior.get("notifications", Integer.class));
  }

  @Override
  public int dispatchDue(UUID tenantId) {
    if (tenantId == null) throw new IllegalArgumentException("需要租户");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          tenantId,
          () -> {
            var total = 0;
            for (var schoolId : schools.allSchoolIds()) {
              total += sweep(tenantId, schoolId).reminders();
            }
            return total;
          });
    }
  }

  /** 单校扫描：只处理已到提醒时点且尚未开始的课次；取消的课次、过期报名、停用配置都不在该查询里。 */
  private ReminderRunResult sweep(UUID tenantId, UUID schoolId) {
    var rows =
        sql.fetch(
            "select distinct on (s.id,l.id) s.id as setting_id,s.target_kind,s.student_id,"
                + "s.guardian_id,s.lead_minutes,l.id as lesson_id,l.lesson_date,l.starts_at,l.ends_at,"
                + "coalesce(l.topic,'') as topic,coalesce(c.name,'') as class_name,"
                + "ec.enrollment_id"
                + " from teaching.lesson_reminder_setting s"
                + " join enrollment.enrollment e on e.tenant_id=s.tenant_id"
                + " and e.student_id=s.student_id and e.status='ACTIVE'"
                + " join teaching.enrollment_class ec on ec.tenant_id=e.tenant_id"
                + " and ec.enrollment_id=e.id and ec.active"
                + " join teaching.class c on c.tenant_id=ec.tenant_id and c.id=ec.class_id"
                + " join teaching.lesson l on l.tenant_id=c.tenant_id and l.class_id=c.id"
                + " where s.tenant_id=? and s.school_id=? and s.enabled"
                + " and l.status in ('PUBLISHED','CONFIRMED')"
                + " and l.lesson_date between current_date - 1 and current_date + 8"
                + " and (e.valid_until is null or e.valid_until >= l.lesson_date)"
                + " and not exists (select 1 from teaching.lesson_cancellation lc"
                + " where lc.tenant_id=l.tenant_id and lc.lesson_id=l.id)"
                + " and ((l.lesson_date + l.starts_at) at time zone 'Asia/Shanghai') > now()"
                + " and ((l.lesson_date + l.starts_at) at time zone 'Asia/Shanghai'"
                + " - make_interval(mins => s.lead_minutes)) <= now()"
                + " order by s.id,l.id,ec.enrollment_id",
            tenantId,
            schoolId);
    var studentIds = new LinkedHashSet<UUID>();
    var guardianIds = new LinkedHashSet<UUID>();
    for (var row : rows) {
      studentIds.add(row.get("student_id", UUID.class));
      if (row.get("guardian_id", UUID.class) != null)
        guardianIds.add(row.get("guardian_id", UUID.class));
    }
    var studentAccounts = new LinkedHashMap<UUID, UUID>();
    for (var account : recipients.studentAccounts(tenantId, studentIds))
      studentAccounts.put(account.studentId(), account.accountId());
    var guardianAccounts = recipients.guardianAccounts(tenantId, guardianIds);
    var reminders = 0;
    var notifications = 0;
    for (var row : rows) {
      var targetKind = row.get("target_kind", String.class);
      var guardianId = row.get("guardian_id", UUID.class);
      var accountId =
          "GUARDIAN".equals(targetKind)
              ? guardianAccounts.get(guardianId)
              : studentAccounts.get(row.get("student_id", UUID.class));
      if (accountId == null) continue;
      var settingId = row.get("setting_id", UUID.class);
      var lessonId = row.get("lesson_id", UUID.class);
      var eventKey = "LESSON_REMINDER:" + lessonId + ":" + settingId;
      var inserted =
          sql.fetchOne(
              "insert into teaching.lesson_reminder"
                  + "(tenant_id,school_id,lesson_id,setting_id,enrollment_id,student_id,guardian_id,"
                  + "target_kind,recipient_account_id,remind_at,event_key)"
                  + " values (?,?,?,?,?,?,?,?,?,"
                  + "((?::date + ?::time) - make_interval(mins => ?))"
                  + " at time zone 'Asia/Shanghai',?)"
                  + " on conflict (tenant_id,lesson_id,setting_id) do nothing returning id",
              tenantId,
              schoolId,
              lessonId,
              settingId,
              row.get("enrollment_id", UUID.class),
              row.get("student_id", UUID.class),
              guardianId,
              targetKind,
              accountId,
              row.get("lesson_date", LocalDate.class),
              row.get("starts_at", LocalTime.class),
              row.get("lead_minutes", Integer.class),
              eventKey);
      if (inserted == null) continue;
      reminders++;
      var title = "上课提醒：" + row.get("class_name", String.class);
      var body = body(row);
      var sent =
          sql.execute(
              "insert into teaching.notification"
                  + "(id,tenant_id,school_id,kind,title,body,ref_type,ref_id,recipient_account_id,event_key)"
                  + " values (?,?,?,?,?,?,?,?,?,?)"
                  + " on conflict (tenant_id,event_key,recipient_account_id)"
                  + " where event_key is not null and recipient_account_id is not null do nothing",
              UUID.randomUUID(),
              tenantId,
              schoolId,
              "LESSON_REMINDER",
              title,
              body,
              "LESSON",
              lessonId,
              accountId,
              eventKey);
      notifications += sent;
      if (sent > 0)
        sql.execute(
            "insert into audit.business_notification_event"
                + "(tenant_id,actor_id,school_id,event_key,kind,ref_type,ref_id,trace_id)"
                + " values (?,?,?,?,?,?,?,?) on conflict(tenant_id,event_key) do nothing",
            tenantId,
            null,
            schoolId,
            eventKey,
            "LESSON_REMINDER",
            "LESSON",
            lessonId,
            RequestTrace.id());
    }
    return new ReminderRunResult(schoolId, rows.size(), reminders, notifications);
  }

  private String body(Record row) {
    var text = new StringBuilder();
    text.append(DAY.format(row.get("lesson_date", LocalDate.class)))
        .append(' ')
        .append(CLOCK.format(row.get("starts_at", LocalTime.class)))
        .append('-')
        .append(CLOCK.format(row.get("ends_at", LocalTime.class)))
        .append(' ')
        .append(row.get("class_name", String.class));
    var topic = row.get("topic", String.class);
    if (topic != null && !topic.isBlank()) text.append(" · ").append(topic);
    var value = text.toString();
    return value.length() > MAX_BODY ? value.substring(0, MAX_BODY) : value;
  }

  private List<ReminderSettingView> views(UUID tenantId, List<Record> rows) {
    var studentIds = new LinkedHashSet<UUID>();
    var guardianIds = new LinkedHashSet<UUID>();
    for (var row : rows) {
      studentIds.add(row.get("student_id", UUID.class));
      if (row.get("guardian_id", UUID.class) != null)
        guardianIds.add(row.get("guardian_id", UUID.class));
    }
    var studentNames = students.names(studentIds);
    var guardianNames = recipients.guardianNames(tenantId, guardianIds);
    var views = new ArrayList<ReminderSettingView>(rows.size());
    for (var row : rows) views.add(view(tenantId, row, studentNames, guardianNames));
    return views;
  }

  private ReminderSettingView view(UUID tenantId, Record row) {
    var studentIds = List.of(row.get("student_id", UUID.class));
    var studentNames = students.names(studentIds);
    var guardianId = row.get("guardian_id", UUID.class);
    var guardianNames =
        guardianId == null
            ? Map.<UUID, String>of()
            : recipients.guardianNames(tenantId, List.of(guardianId));
    return view(tenantId, row, studentNames, guardianNames);
  }

  private ReminderSettingView view(
      UUID tenantId, Record row, Map<UUID, String> studentNames, Map<UUID, String> guardianNames) {
    var studentId = row.get("student_id", UUID.class);
    var guardianId = row.get("guardian_id", UUID.class);
    var updatedAt = row.get("updated_at", OffsetDateTime.class);
    return new ReminderSettingView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("target_kind", String.class),
        studentId,
        null,
        studentNames.getOrDefault(studentId, ""),
        guardianId,
        guardianId == null ? null : guardianNames.getOrDefault(guardianId, ""),
        row.get("lead_minutes", Integer.class),
        Boolean.TRUE.equals(row.get("enabled", Boolean.class)),
        row.get("version", Long.class),
        updatedAt == null ? null : STAMP.format(updatedAt.atZoneSameInstant(clock.zone())));
  }

  private Record requireSetting(UUID id, boolean lock) {
    return sql.fetchOne(
        "select id,school_id,target_kind,student_id,guardian_id,lead_minutes,enabled,version,"
            + "created_at,updated_at from teaching.lesson_reminder_setting where id=?"
            + (lock ? " for update" : ""),
        id);
  }

  /** 请求号重放：同一请求号同参数返回原配置，换参数拒绝。 */
  private UUID replay(Actor verified, UUID requestId, String kind, String fingerprint) {
    var prior =
        sql.fetchOne(
            "select kind,setting_id,fingerprint from teaching.lesson_reminder_command"
                + " where tenant_id=? and actor_id=? and request_id=?",
            verified.tenantId(),
            verified.accountId(),
            requestId.toString());
    if (prior == null) return null;
    if (!kind.equals(prior.get("kind", String.class))
        || !fingerprint.equals(prior.get("fingerprint", String.class)))
      throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
    return prior.get("setting_id", UUID.class);
  }

  private void remember(
      Actor verified, UUID requestId, String kind, UUID settingId, String fingerprint) {
    sql.execute(
        "insert into teaching.lesson_reminder_command"
            + "(tenant_id,actor_id,request_id,kind,setting_id,fingerprint)"
            + " values (?,?,?,?,?,?) on conflict (tenant_id,actor_id,request_id) do nothing",
        verified.tenantId(),
        verified.accountId(),
        requestId.toString(),
        kind,
        settingId,
        fingerprint);
  }

  private void requireSchool(Actor verified, UUID schoolId, String verb) {
    if (!verified.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的上课提醒" + verb + "权限");
    if (!schools.require(schoolId).active())
      throw new AccessDeniedException("学校已停用，不能" + verb + "上课提醒配置");
  }

  private static String targetKind(String value) {
    var text = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    if (!TARGET_KINDS.contains(text))
      throw new IllegalArgumentException("提醒对象只能是 STUDENT 或 GUARDIAN");
    return text;
  }

  private static Integer leadMinutes(Integer value) {
    if (value == null) return DEFAULT_LEAD_MINUTES;
    if (value < MIN_LEAD_MINUTES || value > MAX_LEAD_MINUTES)
      throw new IllegalArgumentException("提前量须在 5 分钟到 10080 分钟（7 天）之间");
    return value;
  }

  private static String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(String.join("\u001f", parts).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unsupported) {
      throw new IllegalStateException(unsupported);
    }
  }
}
