package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessNotice;
import org.teraschool.platform.api.BusinessNotificationPublisher;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.TeachingDigestOperations;

/**
 * 日课表定时推送（F18-01）。
 *
 * <p>按校配置的推送时间把当日课次清单推给当日有课教师（可选学习顾问）；事件键带学校与业务日期，同一学校 同一天同一账号重复触发只投递一次，last_digest_day
 * 再兜住“一天只跑一次”。旧系统 F18-01 由 DailyCSSendManager 给顾问发当日课表，新口径把教师作为默认接收人，顾问按校配置。
 */
@Service
class TeachingDigestService implements TeachingDigestOperations {
  private static final String MAINTAIN = "TEACHING_MAINTAIN";
  private static final String READ = "TEACHING_READ";
  private static final List<String> RECIPIENTS = List.of("TEACHER", "ADVISOR", "BOTH");
  private static final LocalTime DEFAULT_TIME = LocalTime.of(20, 0);
  private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final int MAX_BODY = 460;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final TeachingClock clock;
  private final BusinessNotificationPublisher publisher;

  TeachingDigestService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      TeachingClock clock,
      BusinessNotificationPublisher publisher) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.clock = clock;
    this.publisher = publisher;
  }

  @Override
  public DailyDigestSettingView setting(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction(MAINTAIN);
            requireSchool(verified, schoolId, "读取");
            var row = readSetting(verified.tenantId(), schoolId);
            return view(schoolId, row);
          });
    }
  }

  @Override
  public DailyDigestSettingView save(SaveDailyDigestSetting command) {
    if (command == null || command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var time = command.digestTime() == null ? null : localTime(command.digestTime());
    var recipients =
        command.recipients() == null ? null : command.recipients().trim().toUpperCase(Locale.ROOT);
    if (recipients != null && !RECIPIENTS.contains(recipients))
      throw new IllegalArgumentException("接收对象只能是 TEACHER、ADVISOR 或 BOTH");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            requireSchool(verified, command.schoolId(), "维护");
            sql.execute(
                "insert into teaching.daily_digest_setting"
                    + "(id,tenant_id,school_id,enabled,digest_time,recipients,version)"
                    + " values (?,?,?,?,?,?,1)"
                    + " on conflict (tenant_id,school_id) do update set"
                    + " enabled=coalesce(?,teaching.daily_digest_setting.enabled),"
                    + " digest_time=coalesce(?,teaching.daily_digest_setting.digest_time),"
                    + " recipients=coalesce(?,teaching.daily_digest_setting.recipients),"
                    + " version=teaching.daily_digest_setting.version+1,updated_at=now()",
                UUID.randomUUID(),
                verified.tenantId(),
                command.schoolId(),
                command.enabled() == null ? Boolean.TRUE : command.enabled(),
                time == null ? DEFAULT_TIME : time,
                recipients == null ? "TEACHER" : recipients,
                command.enabled(),
                time,
                recipients);
            return view(command.schoolId(), readSetting(verified.tenantId(), command.schoolId()));
          });
    }
  }

  @Override
  public DigestRunResult run(UUID schoolId, UUID requestId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            requireSchool(verified, schoolId, "维护");
            return digest(verified.tenantId(), schoolId, clock.today(), false);
          });
    }
  }

  @Override
  public DigestRunResult dispatchDue(UUID tenantId, String day) {
    if (tenantId == null) throw new IllegalArgumentException("需要租户");
    var target = day == null || day.isBlank() ? clock.today() : LocalDate.parse(day.trim());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          tenantId,
          () -> {
            schools.lockTenant(tenantId);
            var schoolIds = schools.allSchoolIds();
            var total = 0;
            var lessons = 0;
            var notifications = 0;
            var touched = 0;
            for (var schoolId : schoolIds) {
              var result = digest(tenantId, schoolId, target, true);
              if (result.disabled()) continue;
              touched++;
              lessons += result.lessons();
              notifications += result.notifications();
            }
            return new DigestRunResult(
                target.toString(), touched, lessons, notifications, touched == 0);
          });
    }
  }

  /** 单校推送：dueOnly 为定时任务路径时按配置时间判断，手工触发忽略时间但仍受“一天一次”约束。 */
  private DigestRunResult digest(UUID tenantId, UUID schoolId, LocalDate day, boolean dueOnly) {
    var setting = readSetting(tenantId, schoolId);
    var enabled = setting == null || Boolean.TRUE.equals(setting.get("enabled", Boolean.class));
    var digestTime = setting == null ? DEFAULT_TIME : setting.get("digest_time", LocalTime.class);
    var recipients = setting == null ? "TEACHER" : setting.get("recipients", String.class);
    if (!enabled) return new DigestRunResult(day.toString(), 0, 0, 0, true);
    if (dueOnly && clock.time().isBefore(digestTime))
      return new DigestRunResult(day.toString(), 0, 0, 0, true);
    var last = setting == null ? null : setting.get("last_digest_day", LocalDate.class);
    if (last != null && !last.isBefore(day))
      return new DigestRunResult(day.toString(), 0, 0, 0, true);
    var lessons = new ArrayList<Record>();
    var teacherAccounts = new LinkedHashSet<UUID>();
    for (var row :
        sql.fetch(
            "select l.id,l.starts_at,l.ends_at,coalesce(l.topic,'') as topic,"
                + "coalesce(c.name,'') as class_name,l.teacher_id,e.account_id"
                + " from teaching.lesson l"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " left join organization.teacher t on t.tenant_id=l.tenant_id and t.id=l.teacher_id and t.active"
                + " left join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id and e.active"
                + " where l.tenant_id=? and c.school_id=? and l.lesson_date=?"
                + " and l.status in ('PUBLISHED','CONFIRMED','CLOSED')"
                + " order by l.starts_at,l.id",
            tenantId,
            schoolId,
            day)) {
      lessons.add(row);
      var accountId = row.get("account_id", UUID.class);
      if (accountId != null) teacherAccounts.add(accountId);
    }
    var advisors =
        "TEACHER".equals(recipients) ? Set.<UUID>of() : advisorAccounts(tenantId, schoolId);
    var eventKey = eventKey(schoolId, day);
    if ("ADVISOR".equals(recipients)) teacherAccounts.clear();
    var sent = 0;
    if (!lessons.isEmpty() && !(teacherAccounts.isEmpty() && advisors.isEmpty())) {
      var title = "今日课表（" + day + "）";
      for (var recipient : recipients(teacherAccounts, advisors)) {
        var personal =
            lessons.stream()
                .filter(r -> recipient.equals(r.get("account_id", UUID.class)))
                .toList();
        boolean teacher = teacherAccounts.contains(recipient);
        var body = teacher ? body(personal) : "今日有排课，请登录教务工作台查看授权范围内的课表。";
        publisher.publishSystem(
            new BusinessNotice(
                tenantId,
                schoolId,
                null,
                "TEACHER_DAILY_DIGEST",
                READ,
                eventKey,
                title,
                body,
                "SCHOOL",
                schoolId,
                "/timetable?schoolId=" + schoolId + "&date=" + day,
                null,
                List.of(),
                List.of(),
                teacher ? List.of(recipient) : List.of(),
                List.of(recipient),
                List.of(),
                java.util.Map.of(
                    "date", day.toString(), "count", String.valueOf(personal.size()))));
      }
      var row =
          sql.fetchOne(
              "select count(*) as n from teaching.notification where tenant_id=? and event_key=?",
              tenantId,
              eventKey);
      sent = row == null ? 0 : row.get("n", Long.class).intValue();
    }
    sql.execute(
        "insert into teaching.daily_digest_setting(id,tenant_id,school_id,last_digest_day)"
            + " values (?,?,?,?)"
            + " on conflict (tenant_id,school_id) do update set"
            + " last_digest_day=excluded.last_digest_day,updated_at=now()",
        UUID.randomUUID(),
        tenantId,
        schoolId,
        day);
    return new DigestRunResult(day.toString(), 1, lessons.size(), sent, false);
  }

  /** 教师账号虽然有 TEACHING_SELF_READ 兜底，但仍须出现在 accountRecipients 才会成为收件人。 */
  private static List<UUID> recipients(Set<UUID> teachers, Set<UUID> advisors) {
    var all = new LinkedHashSet<UUID>(teachers);
    all.addAll(advisors);
    return List.copyOf(all);
  }

  private Set<UUID> advisorAccounts(UUID tenantId, UUID schoolId) {
    var accounts = new LinkedHashSet<UUID>();
    for (var row :
        sql.fetch(
            "select distinct ar.account_id from identity.account_role ar"
                + " join identity.role_action ra on ra.tenant_id=ar.tenant_id"
                + " and ra.role_id=ar.role_id and ra.action=? and ra.effect='ALLOW'"
                + " join identity.account a on a.tenant_id=ar.tenant_id and a.id=ar.account_id and a.active"
                + " where ar.tenant_id=? and ar.school_id=?",
            "TEACHING_ATTENDANCE_READ",
            tenantId,
            schoolId)) {
      accounts.add(row.get("account_id", UUID.class));
    }
    return accounts;
  }

  private String eventKey(UUID schoolId, LocalDate day) {
    return "TEACHER_DAILY_DIGEST:" + schoolId + ":" + day;
  }

  private String body(List<Record> lessons) {
    var text = new StringBuilder();
    text.append("今日 ").append(lessons.size()).append(" 节课：");
    for (var row : lessons) {
      var piece =
          CLOCK.format(row.get("starts_at", LocalTime.class))
              + "-"
              + CLOCK.format(row.get("ends_at", LocalTime.class))
              + " "
              + row.get("class_name", String.class)
              + (row.get("topic", String.class).isBlank()
                  ? ""
                  : " · " + row.get("topic", String.class))
              + "；";
      if (text.length() + piece.length() > MAX_BODY) break;
      text.append(piece);
    }
    return text.toString();
  }

  private Record readSetting(UUID tenantId, UUID schoolId) {
    return sql.fetchOne(
        "select enabled,digest_time,recipients,last_digest_day,updated_at,version"
            + " from teaching.daily_digest_setting where tenant_id=? and school_id=?",
        tenantId,
        schoolId);
  }

  private DailyDigestSettingView view(UUID schoolId, Record row) {
    if (row == null)
      return new DailyDigestSettingView(
          schoolId, true, CLOCK.format(DEFAULT_TIME), "TEACHER", null, null, 0);
    var updatedAt = row.get("updated_at", OffsetDateTime.class);
    return new DailyDigestSettingView(
        schoolId,
        Boolean.TRUE.equals(row.get("enabled", Boolean.class)),
        CLOCK.format(row.get("digest_time", LocalTime.class)),
        row.get("recipients", String.class),
        row.get("last_digest_day", LocalDate.class) == null
            ? null
            : row.get("last_digest_day", LocalDate.class).toString(),
        updatedAt == null ? null : STAMP.format(updatedAt.atZoneSameInstant(clock.zone())),
        row.get("version", Long.class));
  }

  private void requireSchool(Actor verified, UUID schoolId, String verb) {
    if (!verified.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务" + verb + "权限");
    if (!schools.require(schoolId).active())
      throw new AccessDeniedException("学校已停用，不能" + verb + "日课表推送配置");
  }

  private LocalTime localTime(String value) {
    var text = value.trim();
    try {
      return text.length() == 5 ? LocalTime.parse(text + ":00") : LocalTime.parse(text);
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("推送时间格式无效，用 HH:mm");
    }
  }
}
