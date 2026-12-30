package org.teraschool.teaching.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.MinuteSpace;
import org.teraschool.teaching.api.SchedulingSettingsOperations;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 排课设置写读实现：班级休息日、教师可授时段模板、教师/教室空闲搜索。
 *
 * <p>读用 TEACHING_READ 的学校范围，写用 TEACHING_MAINTAIN 并先取机构锁再复核； 两类写入都用“请求号 +
 * 完整指纹”保证原样重试幂等。空闲搜索只反查可用区间，不写入排课事实。
 */
@Service
class SchedulingSettingsService implements SchedulingSettingsOperations {
  private static final int MAX_FREE_SLOT_DAYS = 62;
  private static final int MAX_FREE_SLOT_RESOURCES = 200;
  private static final int MAX_FREE_SLOT_SEGMENTS = 2000;
  private static final int MAX_BATCH_TEACHERS = 50;
  private static final int MAX_BATCH_RANGES = 20;
  private static final int MAX_COPY_TARGETS = 50;
  private static final int MAX_MINUTE_SPACES = 50;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  SchedulingSettingsService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<ClassRestDayView> classRestDays(UUID classId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            requireClass(verified, classId);
            var rows =
                sql.fetch(
                    "select id,class_id,rest_date,note from teaching.class_rest_day"
                        + " where class_id=? order by rest_date,id",
                    classId);
            var out = new ArrayList<ClassRestDayView>(rows.size());
            for (var row : rows) out.add(restDayView(row));
            return out;
          });
    }
  }

  @Override
  public ClassRestDayView addClassRestDay(UUID classId, CreateClassRestDay command) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    if (command == null) throw new IllegalArgumentException("缺少休息日");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var restDate = date(command.restDate(), "休息日期");
    var note = trim(command.note(), 200);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var cls = classRow(classId);
            if (cls == null || !verified.schools().contains(cls.get("school_id", UUID.class)))
              throw new AccessDeniedException("班级不存在或不可访问");
            var schoolId = cls.get("school_id", UUID.class);
            // 休息日是排课的前置设置：待定班、新班与已解锁的已开班都可维护，
            // 已锁课表或已结班/已取消的班级不允许再改。
            var classStatus = cls.get("status", String.class);
            if (!"DRAFT".equals(classStatus)
                && !"ACTIVE".equals(classStatus)
                && !"STARTED".equals(classStatus)) throw new TeachingConflict("CLASS_NOT_ACTIVE");
            if (Boolean.TRUE.equals(cls.get("schedule_locked", Boolean.class)))
              throw new TeachingConflict("CLASS_SCHEDULE_LOCKED");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能维护班级休息日");
            var fingerprint = fingerprint("rest-day", classId, restDate, note);
            var previous =
                sql.fetchOne(
                    "select id,class_id,rest_date,note,fingerprint from teaching.class_rest_day"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (previous != null) {
              // 同一请求号不同事实必须拒绝，不能把旧记录当成新请求的结果。
              if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return restDayView(previous);
            }
            var existing =
                sql.fetchOne(
                    "select id from teaching.class_rest_day where class_id=? and rest_date=?",
                    classId,
                    restDate);
            if (existing != null) throw new TeachingConflict("CLASS_REST_DAY_EXISTS");
            var id = UUID.randomUUID();
            try {
              sql.execute(
                  "insert into teaching.class_rest_day"
                      + "(id,tenant_id,class_id,rest_date,note,created_by,request_id,fingerprint)"
                      + " values (?,?,?,?,?,?,?,?)",
                  id,
                  verified.tenantId(),
                  classId,
                  restDate,
                  note,
                  verified.accountId(),
                  command.requestId(),
                  fingerprint);
            } catch (RuntimeException error) {
              if (uniqueViolation(error)) throw new TeachingConflict("CLASS_REST_DAY_EXISTS");
              throw error;
            }
            audit(
                verified.tenantId(),
                verified.accountId(),
                "CLASS_REST_DAY_ADDED",
                id,
                schoolId,
                "rest_date:" + restDate);
            return new ClassRestDayView(id, classId, restDate.toString(), note);
          });
    }
  }

  @Override
  public void removeClassRestDay(UUID classId, UUID id) {
    if (classId == null || id == null) throw new IllegalArgumentException("需要班级与休息日");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select r.id,r.rest_date,c.school_id from teaching.class_rest_day r"
                        + " join teaching.class c on c.id=r.class_id"
                        + " where r.id=? and r.class_id=?",
                    // 休息日只有增删，没有更新语义，因此不申请 UPDATE 权限，也不加 FOR UPDATE。
                    id,
                    classId);
            if (row == null) throw new TeachingConflict("CLASS_REST_DAY_NOT_FOUND");
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的教务维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能维护班级休息日");
            sql.execute("delete from teaching.class_rest_day where id=?", id);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "CLASS_REST_DAY_REMOVED",
                id,
                schoolId,
                "rest_date:" + row.get("rest_date", LocalDate.class));
            return null;
          });
    }
  }

  @Override
  public List<TeacherAvailabilityView> teacherAvailabilities(UUID teacherId, Integer weekday) {
    if (teacherId == null) throw new IllegalArgumentException("需要教师");
    if (weekday != null && (weekday < 1 || weekday > 7))
      throw new IllegalArgumentException("weekday 需在 1-7 之间");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            var teacher = readableTeacher(verified, teacherId);
            var query =
                "select a.id,a.teacher_id,a.weekday,a.starts_at,a.ends_at,a.effective_from,"
                    + "a.effective_to,a.note,t.name as teacher_name from teaching.teacher_availability a"
                    + " join organization.teacher t on t.id=a.teacher_id"
                    + " where a.teacher_id=? and a.revoked_at is null";
            var rows =
                weekday == null
                    ? sql.fetch(query + " order by a.weekday,a.starts_at,a.id", teacherId)
                    : sql.fetch(
                        query + " and a.weekday=? order by a.weekday,a.starts_at,a.id",
                        teacherId,
                        weekday);
            var out = new ArrayList<TeacherAvailabilityView>(rows.size());
            for (var row : rows) out.add(availabilityView(row));
            return out;
          });
    }
  }

  @Override
  public TeacherAvailabilityView addTeacherAvailability(CreateTeacherAvailability command) {
    if (command == null) throw new IllegalArgumentException("缺少可授时段");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.teacherId() == null) throw new IllegalArgumentException("需要教师");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var template =
        template(
            command.weekday(),
            command.startsAt(),
            command.endsAt(),
            command.effectiveFrom(),
            command.effectiveTo(),
            command.note());
    var fingerprint =
        fingerprint(
            "teacher-availability-single",
            command.schoolId(),
            command.teacherId(),
            template.weekday(),
            template.startsAt(),
            template.endsAt(),
            template.from(),
            template.to(),
            template.note());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            requireWritableSchool(verified, command.schoolId());
            var teacher = requireTeacherInSchool(command.schoolId(), command.teacherId());
            var replay = replayAvailabilities(verified, command.requestId(), fingerprint);
            if (replay != null) return replay.get(0);
            if (activeTemplateExists(command.teacherId(), template))
              throw new TeachingConflict("TEACHER_AVAILABILITY_EXISTS");
            UUID id;
            try {
              id =
                  insertTemplate(
                      verified.tenantId(),
                      verified.accountId(),
                      command.schoolId(),
                      command.teacherId(),
                      template,
                      command.requestId(),
                      fingerprint);
            } catch (RuntimeException error) {
              if (uniqueViolation(error)) throw new TeachingConflict("TEACHER_AVAILABILITY_EXISTS");
              throw error;
            }
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_AVAILABILITY_ADDED",
                id,
                command.schoolId(),
                "teacher:" + command.teacherId() + ";weekday:" + template.weekday());
            return new TeacherAvailabilityView(
                id,
                command.teacherId(),
                teacher.get("name", String.class),
                template.weekday(),
                template.startsAt().toString(),
                template.endsAt().toString(),
                template.from().toString(),
                template.to() == null ? null : template.to().toString(),
                template.note());
          });
    }
  }

  @Override
  public List<TeacherAvailabilityView> addTeacherAvailabilities(BatchTeacherAvailability command) {
    if (command == null) throw new IllegalArgumentException("缺少可授时段");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var teachers = distinctTeachers(command.teacherIds());
    var ranges = normalizeRanges(command.weekdayRanges());
    var from = date(command.effectiveFrom(), "生效开始日期");
    var to =
        command.effectiveTo() == null || command.effectiveTo().isBlank()
            ? null
            : date(command.effectiveTo(), "生效结束日期");
    if (to != null && to.isBefore(from)) throw new IllegalArgumentException("生效结束日期不能早于开始日期");
    var note = trim(command.note(), 200);
    var fingerprint =
        fingerprint(
            "teacher-availability-batch",
            command.schoolId(),
            teachers,
            rangeKey(ranges),
            from,
            to,
            note);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            requireWritableSchool(verified, command.schoolId());
            var replay = replayAvailabilities(verified, command.requestId(), fingerprint);
            if (replay != null) return replay;
            for (var teacherId : teachers) {
              requireTeacherInSchool(command.schoolId(), teacherId);
              for (var range : ranges) {
                var template =
                    new SlotTemplate(
                        range.weekday(), range.startsAt(), range.endsAt(), from, to, note);
                if (activeTemplateExists(teacherId, template)) continue;
                UUID id;
                try {
                  id =
                      insertTemplate(
                          verified.tenantId(),
                          verified.accountId(),
                          command.schoolId(),
                          teacherId,
                          template,
                          command.requestId(),
                          fingerprint);
                } catch (RuntimeException error) {
                  // 并发写入同一模板时以既有行为准，不把批量整单回滚。
                  if (uniqueViolation(error)) continue;
                  throw error;
                }
                audit(
                    verified.tenantId(),
                    verified.accountId(),
                    "TEACHER_AVAILABILITY_ADDED",
                    id,
                    command.schoolId(),
                    "teacher:" + teacherId + ";weekday:" + range.weekday());
              }
            }
            var created = replayAvailabilities(verified, command.requestId(), fingerprint);
            return created == null ? List.<TeacherAvailabilityView>of() : created;
          });
    }
  }

  @Override
  public boolean revokeTeacherAvailability(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要可授时段");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select id,school_id,teacher_id,weekday,revoked_at from teaching.teacher_availability"
                        + " where id=? for update",
                    id);
            if (row == null) throw new TeachingConflict("TEACHER_AVAILABILITY_NOT_FOUND");
            var schoolId = row.get("school_id", UUID.class);
            requireWritableSchool(verified, schoolId);
            if (row.get("revoked_at", java.time.OffsetDateTime.class) != null) return true;
            sql.execute(
                "update teaching.teacher_availability set revoked_at=current_timestamp,revoked_by=?"
                    + " where id=?",
                verified.accountId(),
                id);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_AVAILABILITY_REVOKED",
                id,
                schoolId,
                "teacher:"
                    + row.get("teacher_id", UUID.class)
                    + ";weekday:"
                    + row.get("weekday", Short.class));
            return true;
          });
    }
  }

  @Override
  public List<TeacherAvailabilityView> copyTeacherAvailabilities(CopyTeacherAvailability command) {
    if (command == null) throw new IllegalArgumentException("缺少复制任务");
    if (command.fromTeacherId() == null) throw new IllegalArgumentException("需要来源教师");
    var targets = distinctTeachers(command.toTeacherIds());
    if (targets.size() > MAX_COPY_TARGETS)
      throw new IllegalArgumentException("单次最多复制给 " + MAX_COPY_TARGETS + " 名教师");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var source = requireTeacher(command.fromTeacherId());
            var schoolId = source.get("school_id", UUID.class);
            requireWritableSchool(verified, schoolId);
            var templates =
                sql.fetch(
                    "select weekday,starts_at,ends_at,effective_from,effective_to,note"
                        + " from teaching.teacher_availability"
                        + " where teacher_id=? and revoked_at is null order by weekday,starts_at,id",
                    command.fromTeacherId());
            if (templates.isEmpty())
              throw new TeachingConflict("TEACHER_AVAILABILITY_SOURCE_EMPTY");
            var fingerprint =
                fingerprint(
                    "teacher-availability-copy",
                    command.fromTeacherId(),
                    targets,
                    templateKey(templates));
            var replay = replayAvailabilities(verified, command.requestId(), fingerprint);
            if (replay != null) return replay;
            for (var target : targets) {
              requireTeacherInSchool(schoolId, target);
              for (var sourceTemplate : templates) {
                var template =
                    new SlotTemplate(
                        sourceTemplate.get("weekday", Short.class),
                        sourceTemplate.get("starts_at", LocalTime.class),
                        sourceTemplate.get("ends_at", LocalTime.class),
                        sourceTemplate.get("effective_from", LocalDate.class),
                        sourceTemplate.get("effective_to", LocalDate.class),
                        sourceTemplate.get("note", String.class));
                if (activeTemplateExists(target, template)) continue;
                UUID id;
                try {
                  id =
                      insertTemplate(
                          verified.tenantId(),
                          verified.accountId(),
                          schoolId,
                          target,
                          template,
                          command.requestId(),
                          fingerprint);
                } catch (RuntimeException error) {
                  if (uniqueViolation(error)) continue;
                  throw error;
                }
                audit(
                    verified.tenantId(),
                    verified.accountId(),
                    "TEACHER_AVAILABILITY_COPIED",
                    id,
                    schoolId,
                    "from:" + command.fromTeacherId() + ";to:" + target);
              }
            }
            var created = replayAvailabilities(verified, command.requestId(), fingerprint);
            return created == null ? List.<TeacherAvailabilityView>of() : created;
          });
    }
  }

  @Override
  public MinuteSpaceSettingsView minuteSpaces(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            if (!verified.readableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("学校不存在或不可访问");
            return minuteSpaceView(schoolId);
          });
    }
  }

  @Override
  public MinuteSpaceSettingsView updateMinuteSpaces(UUID schoolId, UpdateMinuteSpaces command) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (command == null) throw new IllegalArgumentException("缺少上课时段模板");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var items = minuteSpaceItems(command.items());
    var note = trim(command.note(), 200);
    var payload = minuteSpacePayload(schoolId, items, note);
    var digest = fingerprint("minute-spaces", payload);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            requireWritableSchool(verified, schoolId);
            var previous =
                sql.fetchOne(
                    "select version,fingerprint from teaching.minute_space_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (previous != null) {
              // 同一请求号必须对应同一份事实；不同事实直接拒绝，不能把旧结果当成新请求的结果。
              if (!digest.equals(previous.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return new MinuteSpaceSettingsView(items, note, previous.get("version", Long.class));
            }
            var version = nextMinuteSpaceVersion(schoolId);
            // 整表替换：先清空该学校全部模板段，再按新列表落库，避免残留旧段。
            sql.execute("delete from teaching.school_minute_space where school_id=?", schoolId);
            for (var item : items)
              sql.execute(
                  "insert into teaching.school_minute_space"
                      + "(id,tenant_id,school_id,begin_minute,end_minute,note,updated_at,updated_by)"
                      + " values (?,?,?,?,?,?,CURRENT_TIMESTAMP,?)",
                  UUID.randomUUID(),
                  verified.tenantId(),
                  schoolId,
                  (short) item.beginMinute(),
                  (short) item.endMinute(),
                  note,
                  verified.accountId());
            sql.execute(
                "insert into teaching.minute_space_request"
                    + "(tenant_id,actor_id,request_id,fingerprint,school_id,payload_hash,note,version)"
                    + " values (?,?,?,?,?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                command.requestId(),
                digest,
                schoolId,
                digest,
                note,
                version);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "MINUTE_SPACES_UPDATED",
                schoolId,
                schoolId,
                "segments:" + items.size() + (note == null ? "" : ";note:" + note));
            return new MinuteSpaceSettingsView(items, note, version);
          });
    }
  }

  /** 模板视图：注释与版本来自最近一次整表替换，行本身按开始分钟升序。 */
  private MinuteSpaceSettingsView minuteSpaceView(UUID schoolId) {
    var rows =
        sql.fetch(
            "select begin_minute,end_minute from teaching.school_minute_space"
                + " where school_id=? order by begin_minute,end_minute",
            schoolId);
    var items = new ArrayList<MinuteSpace>(rows.size());
    for (var row : rows)
      items.add(
          new MinuteSpace(
              row.get("begin_minute", Short.class).intValue(),
              row.get("end_minute", Short.class).intValue()));
    var latest =
        sql.fetchOne(
            "select note,version from teaching.minute_space_request"
                + " where school_id=? order by version desc limit 1",
            schoolId);
    return new MinuteSpaceSettingsView(
        items,
        latest == null ? null : latest.get("note", String.class),
        latest == null ? 0L : latest.get("version", Long.class));
  }

  private long nextMinuteSpaceVersion(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select coalesce(max(version),0) as version from teaching.minute_space_request"
                + " where school_id=?",
            schoolId);
    return row == null ? 1L : row.get("version", Long.class) + 1L;
  }

  /** 校验并规范化模板段：0-50 段、0≤开始<结束≤1440、按开始分钟排序且互不重叠。 */
  private static List<MinuteSpace> minuteSpaceItems(List<MinuteSpace> input) {
    if (input == null) throw new IllegalArgumentException("需要上课时段列表");
    if (input.size() > MAX_MINUTE_SPACES)
      throw new IllegalArgumentException("上课时段最多 " + MAX_MINUTE_SPACES + " 段");
    var sorted = new ArrayList<MinuteSpace>(input.size());
    for (var item : input) {
      if (item == null) throw new IllegalArgumentException("上课时段不能为空");
      if (item.beginMinute() < 0 || item.beginMinute() >= 1440)
        throw new IllegalArgumentException("开始分钟需在 0-1439 之间");
      if (item.endMinute() <= item.beginMinute() || item.endMinute() > 1440)
        throw new IllegalArgumentException("结束分钟需大于开始分钟且不超过 1440");
      sorted.add(new MinuteSpace(item.beginMinute(), item.endMinute()));
    }
    sorted.sort(
        Comparator.comparingInt(MinuteSpace::beginMinute).thenComparingInt(MinuteSpace::endMinute));
    for (var index = 1; index < sorted.size(); index++)
      if (sorted.get(index).beginMinute() < sorted.get(index - 1).endMinute())
        throw new IllegalArgumentException("上课时段不能重叠");
    return List.copyOf(sorted);
  }

  /** 幂等指纹载荷：学校 + 全部时段 + 说明，任何一项变化都视为不同事实。 */
  private static String minuteSpacePayload(UUID schoolId, List<MinuteSpace> items, String note) {
    var builder = new StringBuilder(schoolId.toString()).append('|');
    for (var item : items)
      builder.append(item.beginMinute()).append('-').append(item.endMinute()).append(';');
    return builder.append('|').append(note == null ? "" : note).toString();
  }

  @Override
  public List<FreeSlotDay> freeSlots(String kind, FreeSlotQuery query) {
    var normalized = kind == null ? "" : kind.strip().toUpperCase(Locale.ROOT);
    if (!"TEACHER".equals(normalized) && !"ROOM".equals(normalized))
      throw new IllegalArgumentException("kind 只能是 TEACHER 或 ROOM");
    if (query == null) throw new IllegalArgumentException("缺少空闲搜索条件");
    var from = date(query.from(), "开始日期");
    var to = date(query.to(), "结束日期");
    if (to.isBefore(from)) throw new TeachingConflict("FREE_SLOT_DATE_RANGE_INVALID");
    if (ChronoUnit.DAYS.between(from, to) > MAX_FREE_SLOT_DAYS)
      throw new TeachingConflict("FREE_SLOT_DATE_RANGE_TOO_LONG");
    var windowStart =
        query.fromTime() == null || query.fromTime().isBlank()
            ? LocalTime.of(8, 0)
            : time(query.fromTime(), "开始时间");
    var windowEnd =
        query.toTime() == null || query.toTime().isBlank()
            ? LocalTime.of(21, 0)
            : time(query.toTime(), "结束时间");
    if (!windowEnd.isAfter(windowStart)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    if (query.durationMinutes() < 5 || query.durationMinutes() > 720)
      throw new IllegalArgumentException("时长需在 5-720 分钟之间");
    if (query.weekday() != null && (query.weekday() < 1 || query.weekday() > 7))
      throw new IllegalArgumentException("weekday 需在 1-7 之间");
    var teacherMode = "TEACHER".equals(normalized);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("TEACHING");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("TEACHING");
            UUID schoolId;
            String campusName = "";
            if (query.campusId() != null) {
              var campus =
                  sql.fetchOne(
                      "select id,school_id,name from organization.unit where id=? and kind='CAMPUS'",
                      query.campusId());
              if (campus == null) throw new TeachingConflict("CAMPUS_NOT_FOUND");
              schoolId = campus.get("school_id", UUID.class);
              campusName = campus.get("name", String.class);
              if (!verified.readableSchoolIds().contains(schoolId))
                throw new AccessDeniedException("无该学校的教务读取权限");
              schools.requireCampus(schoolId, query.campusId());
            } else if (query.teacherId() != null) {
              var teacher = requireTeacher(query.teacherId());
              schoolId = teacher.get("school_id", UUID.class);
              if (!verified.readableSchoolIds().contains(schoolId))
                throw new AccessDeniedException("无该学校的教务读取权限");
            } else {
              throw new IllegalArgumentException("空闲搜索需要校区或教师");
            }
            return freeSlotsInTransaction(
                verified,
                teacherMode,
                schoolId,
                campusName,
                from,
                to,
                query,
                windowStart,
                windowEnd);
          });
    }
  }

  private List<FreeSlotDay> freeSlotsInTransaction(
      ResourceScope scope,
      boolean teacherMode,
      UUID schoolId,
      String campusName,
      LocalDate from,
      LocalDate to,
      FreeSlotQuery query,
      LocalTime windowStart,
      LocalTime windowEnd) {
    var dates = new ArrayList<LocalDate>();
    for (var day = from; !day.isAfter(to); day = day.plusDays(1)) {
      if (query.weekday() == null || day.getDayOfWeek().getValue() == query.weekday())
        dates.add(day);
    }
    if (dates.isEmpty()) return List.of();
    var closed = new HashSet<LocalDate>();
    var closedRows =
        sql.fetch(
            "select closed_on from teaching.school_closure where school_id=? and active"
                + " and closed_on between ? and ?",
            schoolId,
            from,
            to);
    for (var row : closedRows) closed.add(row.get("closed_on", LocalDate.class));
    var candidates = new ArrayList<FreeCandidate>();
    if (teacherMode) {
      var rows =
          sql.fetch(
              "select id,name from organization.teacher where school_id=? and active"
                  + " order by name,id limit ?",
              schoolId,
              MAX_FREE_SLOT_RESOURCES);
      UUID only = query.teacherId();
      for (var row : rows) {
        var id = row.get("id", UUID.class);
        if (only != null && !only.equals(id)) continue;
        candidates.add(
            new FreeCandidate(id, row.get("name", String.class), "", true, null, null, null));
      }
      if (only != null && candidates.isEmpty()) throw new TeachingConflict("TEACHER_NOT_FOUND");
    } else {
      var rows =
          sql.fetch(
              "select r.id,r.name,r.campus_id,r.active,r.effective_from,r.effective_to,u.name as campus_name"
                  + " from organization.room r left join organization.unit u on u.id=r.campus_id"
                  + " where r.school_id=? order by r.name,r.id limit ?",
              schoolId,
              MAX_FREE_SLOT_RESOURCES);
      for (var row : rows) {
        var campusId = row.get("campus_id", UUID.class);
        if (query.campusId() != null && !query.campusId().equals(campusId)) continue;
        candidates.add(
            new FreeCandidate(
                row.get("id", UUID.class),
                row.get("name", String.class),
                row.get("campus_name", String.class) == null
                    ? ""
                    : row.get("campus_name", String.class),
                Boolean.TRUE.equals(row.get("active", Boolean.class)),
                row.get("effective_from", LocalDate.class),
                row.get("effective_to", LocalDate.class),
                campusId));
      }
    }
    var templatesByTeacher = new HashMap<UUID, List<TemplateSlot>>();
    if (teacherMode) {
      var rows =
          sql.fetch(
              "select teacher_id,weekday,starts_at,ends_at,effective_from,effective_to"
                  + " from teaching.teacher_availability where school_id=? and revoked_at is null",
              schoolId);
      for (var row : rows) {
        templatesByTeacher
            .computeIfAbsent(row.get("teacher_id", UUID.class), ignore -> new ArrayList<>())
            .add(
                new TemplateSlot(
                    row.get("weekday", Short.class),
                    row.get("starts_at", LocalTime.class),
                    row.get("ends_at", LocalTime.class),
                    row.get("effective_from", LocalDate.class),
                    row.get("effective_to", LocalDate.class)));
      }
    }
    var lessonRows =
        sql.fetch(
            "select teacher_id,teacher_name,room_id,room_name,lesson_date,starts_at,ends_at"
                + " from teaching.occupied_lesson where lesson_date between ? and ?",
            from,
            to);
    // 行政预订与课次、资源不可用分别存储，撤销后即释放时段。
    var blockRows =
        sql.fetch(
            "select teacher_id,room_id,block_date,starts_at,ends_at from teaching.resource_block"
                + " where school_id=? and block_date between ? and ? and revoked_at is null"
                + " union all select null,room_id,book_date,starts_at,ends_at from teaching.room_booking"
                + " where ? and school_id=? and book_date between ? and ? and status='ACTIVE'",
            schoolId,
            from,
            to,
            !teacherMode,
            schoolId,
            from,
            to);
    var busy = new HashMap<UUID, Map<LocalDate, List<int[]>>>();
    for (var candidate : candidates) {
      for (var row : lessonRows) {
        boolean same;
        if (teacherMode) {
          same =
              sameResource(
                  candidate.id(),
                  candidate.name(),
                  row.get("teacher_id", UUID.class),
                  row.get("teacher_name", String.class));
        } else {
          same =
              RoomIdentity.same(
                  candidate.id(),
                  candidate.name(),
                  row.get("room_id", UUID.class),
                  row.get("room_name", String.class));
        }
        if (!same) continue;
        addBusy(
            busy,
            candidate.id(),
            row.get("lesson_date", LocalDate.class),
            row.get("starts_at", LocalTime.class),
            row.get("ends_at", LocalTime.class));
      }
      for (var row : blockRows) {
        var resourceId =
            teacherMode ? row.get("teacher_id", UUID.class) : row.get("room_id", UUID.class);
        if (!candidate.id().equals(resourceId)) continue;
        addBusy(
            busy,
            candidate.id(),
            row.get("block_date", LocalDate.class),
            row.get("starts_at", LocalTime.class),
            row.get("ends_at", LocalTime.class));
      }
    }
    var fromMinute = minutes(windowStart);
    var toMinute = minutes(windowEnd);
    var grouped = new TreeMap<LocalDate, List<FreeSlot>>();
    var total = 0;
    var templateWindows = new HashMap<UUID, Map<LocalDate, List<int[]>>>();
    for (var date : dates) {
      if (closed.contains(date)) continue;
      for (var candidate : candidates) {
        if (!teacherMode && !roomUsable(candidate, date)) continue;
        var intervals =
            busy.getOrDefault(candidate.id(), Map.of()).getOrDefault(date, List.<int[]>of());
        var windows = freeWindows(intervals, fromMinute, toMinute, query.durationMinutes());
        var coveredWindows =
            teacherMode
                ? templateWindows(
                    templateWindows,
                    candidate.id(),
                    templatesByTeacher.getOrDefault(candidate.id(), List.of()),
                    date)
                : List.<int[]>of();
        for (var window : windows) {
          total++;
          if (total > MAX_FREE_SLOT_SEGMENTS)
            throw new TeachingConflict("FREE_SLOT_RESULT_TOO_LARGE");
          grouped
              .computeIfAbsent(date, ignore -> new ArrayList<>())
              .add(
                  new FreeSlot(
                      date.toString(),
                      clockText(window[0]),
                      clockText(window[1]),
                      candidate.id(),
                      candidate.name(),
                      teacherMode ? campusName : candidate.campusName(),
                      teacherMode && covered(coveredWindows, window[0], window[1])));
        }
      }
    }
    var out = new ArrayList<FreeSlotDay>(grouped.size());
    for (var entry : grouped.entrySet()) {
      var slots = entry.getValue();
      slots.sort(
          Comparator.comparing(FreeSlot::start)
              .thenComparing(slot -> slot.resourceName() == null ? "" : slot.resourceName()));
      out.add(new FreeSlotDay(entry.getKey().toString(), List.copyOf(slots)));
    }
    return out;
  }

  private List<int[]> templateWindows(
      Map<UUID, Map<LocalDate, List<int[]>>> cache,
      UUID teacherId,
      List<TemplateSlot> templates,
      LocalDate date) {
    var byDate = cache.computeIfAbsent(teacherId, ignore -> new HashMap<>());
    return byDate.computeIfAbsent(
        date,
        ignore -> {
          var weekday = date.getDayOfWeek().getValue();
          var intervals = new ArrayList<int[]>();
          for (var template : templates) {
            if (template.weekday() != weekday) continue;
            if (template.from() != null && date.isBefore(template.from())) continue;
            if (template.to() != null && date.isAfter(template.to())) continue;
            intervals.add(new int[] {minutes(template.startsAt()), minutes(template.endsAt())});
          }
          return mergeIntervals(intervals);
        });
  }

  private static boolean covered(List<int[]> windows, int start, int end) {
    for (var window : windows) if (window[0] <= start && window[1] >= end) return true;
    return false;
  }

  private static List<int[]> freeWindows(
      List<int[]> busy, int fromMinute, int toMinute, int minLength) {
    var clipped = new ArrayList<int[]>();
    for (var interval : busy) {
      var start = Math.max(fromMinute, interval[0]);
      var end = Math.min(toMinute, interval[1]);
      if (end > start) clipped.add(new int[] {start, end});
    }
    var merged = mergeIntervals(clipped);
    var out = new ArrayList<int[]>();
    var cursor = fromMinute;
    for (var interval : merged) {
      if (interval[0] > cursor && interval[0] - cursor >= minLength)
        out.add(new int[] {cursor, interval[0]});
      cursor = Math.max(cursor, interval[1]);
      if (cursor >= toMinute) break;
    }
    if (toMinute - cursor >= minLength) out.add(new int[] {cursor, toMinute});
    return out;
  }

  private static List<int[]> mergeIntervals(List<int[]> intervals) {
    var sorted = new ArrayList<>(intervals);
    sorted.sort(Comparator.comparingInt((int[] i) -> i[0]).thenComparingInt(i -> i[1]));
    var merged = new ArrayList<int[]>();
    for (var interval : sorted) {
      if (merged.isEmpty()) {
        merged.add(new int[] {interval[0], interval[1]});
        continue;
      }
      var last = merged.get(merged.size() - 1);
      if (interval[0] <= last[1]) {
        last[1] = Math.max(last[1], interval[1]);
      } else {
        merged.add(new int[] {interval[0], interval[1]});
      }
    }
    return merged;
  }

  private static void addBusy(
      Map<UUID, Map<LocalDate, List<int[]>>> busy,
      UUID resourceId,
      LocalDate date,
      LocalTime startsAt,
      LocalTime endsAt) {
    if (resourceId == null || date == null || startsAt == null || endsAt == null) return;
    var start = minutes(startsAt);
    var end = minutes(endsAt);
    if (end <= start) return;
    busy.computeIfAbsent(resourceId, ignore -> new HashMap<>())
        .computeIfAbsent(date, ignore -> new ArrayList<>())
        .add(new int[] {start, end});
  }

  private static boolean roomUsable(FreeCandidate candidate, LocalDate date) {
    if (!candidate.active()) return false;
    if (candidate.effectiveFrom() != null && date.isBefore(candidate.effectiveFrom())) return false;
    return candidate.effectiveTo() == null || !date.isAfter(candidate.effectiveTo());
  }

  /** 教师实体优先、缺实体时按名称的占用口径，与排课冲突计算保持一致。 */
  private static boolean sameResource(
      UUID leftId, String leftName, UUID rightId, String rightName) {
    return (leftId != null && leftId.equals(rightId))
        || (leftName != null && leftName.equals(rightName));
  }

  private static int minutes(LocalTime value) {
    return value.getHour() * 60 + value.getMinute();
  }

  private static String clockText(int minute) {
    return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
  }

  private Record classRow(UUID classId) {
    return sql.fetchOne(
        "select id,school_id,status,schedule_locked from teaching.class where id=?", classId);
  }

  private Record requireClass(ResourceScope scope, UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    var row = classRow(classId);
    if (row == null || !scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("班级不存在或不可访问");
    return row;
  }

  private Record requireTeacher(UUID teacherId) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,active from organization.teacher where id=?", teacherId);
    if (row == null) throw new TeachingConflict("TEACHER_NOT_FOUND");
    return row;
  }

  private Record readableTeacher(ResourceScope scope, UUID teacherId) {
    var row = requireTeacher(teacherId);
    if (!scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("教师不存在或不可访问");
    return row;
  }

  private Record requireTeacherInSchool(UUID schoolId, UUID teacherId) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,active from organization.teacher where id=? and school_id=?",
            teacherId,
            schoolId);
    if (row == null) throw new TeachingConflict("TEACHER_NOT_FOUND");
    if (!Boolean.TRUE.equals(row.get("active", Boolean.class)))
      throw new TeachingConflict("TEACHER_INACTIVE");
    return row;
  }

  private void requireWritableSchool(Actor verified, UUID schoolId) {
    if (schoolId == null || !verified.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务维护权限");
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能维护排课设置");
  }

  private boolean activeTemplateExists(UUID teacherId, SlotTemplate template) {
    return sql.fetchOne(
            "select 1 from teaching.teacher_availability where teacher_id=? and weekday=?"
                + " and starts_at=? and ends_at=? and effective_from=? and effective_to is not distinct from ?"
                + " and revoked_at is null",
            teacherId,
            template.weekday(),
            Time.valueOf(template.startsAt()),
            Time.valueOf(template.endsAt()),
            template.from(),
            template.to())
        != null;
  }

  private UUID insertTemplate(
      UUID tenantId,
      UUID accountId,
      UUID schoolId,
      UUID teacherId,
      SlotTemplate template,
      UUID requestId,
      String fingerprint) {
    var id = UUID.randomUUID();
    sql.execute(
        "insert into teaching.teacher_availability"
            + "(id,tenant_id,school_id,teacher_id,weekday,starts_at,ends_at,effective_from,effective_to,note,"
            + "created_by,request_id,fingerprint) values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        id,
        tenantId,
        schoolId,
        teacherId,
        template.weekday(),
        Time.valueOf(template.startsAt()),
        Time.valueOf(template.endsAt()),
        template.from(),
        template.to(),
        template.note(),
        accountId,
        requestId,
        requestId == null ? null : fingerprint);
    return id;
  }

  /** 同一请求号回放：返回首次写入的模板；指纹不同直接拒绝。 */
  private List<TeacherAvailabilityView> replayAvailabilities(
      Actor verified, UUID requestId, String fingerprint) {
    if (requestId == null) return null;
    var rows =
        sql.fetch(
            "select a.id,a.teacher_id,a.weekday,a.starts_at,a.ends_at,a.effective_from,"
                + "a.effective_to,a.note,a.fingerprint,t.name as teacher_name"
                + " from teaching.teacher_availability a"
                + " join organization.teacher t on t.id=a.teacher_id"
                + " where a.tenant_id=? and a.created_by=? and a.request_id=?"
                + " order by a.teacher_id,a.weekday,a.starts_at,a.id",
            verified.tenantId(),
            verified.accountId(),
            requestId);
    if (rows.isEmpty()) return null;
    if (!fingerprint.equals(rows.get(0).get("fingerprint", String.class)))
      throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
    var out = new ArrayList<TeacherAvailabilityView>(rows.size());
    for (var row : rows) out.add(availabilityView(row));
    return out;
  }

  private static ClassRestDayView restDayView(Record row) {
    return new ClassRestDayView(
        row.get("id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("rest_date", LocalDate.class).toString(),
        row.get("note", String.class));
  }

  private static TeacherAvailabilityView availabilityView(Record row) {
    var effectiveTo = row.get("effective_to", LocalDate.class);
    return new TeacherAvailabilityView(
        row.get("id", UUID.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("weekday", Short.class).intValue(),
        row.get("starts_at", LocalTime.class).toString(),
        row.get("ends_at", LocalTime.class).toString(),
        row.get("effective_from", LocalDate.class).toString(),
        effectiveTo == null ? null : effectiveTo.toString(),
        row.get("note", String.class));
  }

  private void audit(
      UUID tenantId, UUID accountId, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.teaching_event"
            + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        tenantId,
        accountId,
        action,
        resourceId,
        schoolId,
        fields,
        RequestTrace.id());
  }

  private static List<UUID> distinctTeachers(List<UUID> teacherIds) {
    if (teacherIds == null || teacherIds.isEmpty()) throw new IllegalArgumentException("需要教师");
    var distinct = new LinkedHashSet<UUID>();
    for (var id : teacherIds) {
      if (id == null) throw new IllegalArgumentException("教师不能为空");
      distinct.add(id);
    }
    if (distinct.size() > MAX_BATCH_TEACHERS)
      throw new IllegalArgumentException("单次最多 " + MAX_BATCH_TEACHERS + " 名教师");
    return new ArrayList<>(distinct);
  }

  private List<SlotRange> normalizeRanges(List<AvailabilityRange> ranges) {
    if (ranges == null || ranges.isEmpty()) throw new IllegalArgumentException("需要周内时段");
    if (ranges.size() > MAX_BATCH_RANGES)
      throw new IllegalArgumentException("单次最多 " + MAX_BATCH_RANGES + " 个时段");
    var distinct = new LinkedHashSet<String>();
    var out = new ArrayList<SlotRange>();
    for (var range : ranges) {
      if (range == null) throw new IllegalArgumentException("缺少周内时段");
      if (range.weekday() < 1 || range.weekday() > 7)
        throw new IllegalArgumentException("weekday 需在 1-7 之间");
      var startsAt = time(range.startsAt(), "开始时间");
      var endsAt = time(range.endsAt(), "结束时间");
      if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
      if (distinct.add(range.weekday() + ":" + startsAt + ":" + endsAt))
        out.add(new SlotRange(range.weekday(), startsAt, endsAt));
    }
    out.sort(Comparator.comparingInt(SlotRange::weekday).thenComparing(SlotRange::startsAt));
    return out;
  }

  private static String rangeKey(List<SlotRange> ranges) {
    var builder = new StringBuilder();
    for (var range : ranges)
      builder
          .append(range.weekday())
          .append(':')
          .append(range.startsAt())
          .append('-')
          .append(range.endsAt())
          .append(';');
    return builder.toString();
  }

  private static String templateKey(List<Record> templates) {
    var builder = new StringBuilder();
    for (var row : templates)
      builder
          .append(row.get("weekday", Short.class))
          .append(':')
          .append(row.get("starts_at", LocalTime.class))
          .append('-')
          .append(row.get("ends_at", LocalTime.class))
          .append('@')
          .append(row.get("effective_from", LocalDate.class))
          .append('~')
          .append(row.get("effective_to", LocalDate.class))
          .append(';');
    return builder.toString();
  }

  private SlotTemplate template(
      int weekday,
      String startsText,
      String endsText,
      String fromText,
      String toText,
      String noteText) {
    if (weekday < 1 || weekday > 7) throw new IllegalArgumentException("weekday 需在 1-7 之间");
    var startsAt = time(startsText, "开始时间");
    var endsAt = time(endsText, "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    var from = date(fromText, "生效开始日期");
    var to = toText == null || toText.isBlank() ? null : date(toText, "生效结束日期");
    if (to != null && to.isBefore(from)) throw new IllegalArgumentException("生效结束日期不能早于开始日期");
    return new SlotTemplate(weekday, startsAt, endsAt, from, to, trim(noteText, 200));
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  private static LocalTime time(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      var text = value.strip();
      return text.length() == 5 ? LocalTime.parse(text + ":00") : LocalTime.parse(text);
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  private static String trim(String value, int max) {
    if (value == null) return null;
    var text = value.strip();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException("说明最多 " + max + " 字");
    return text;
  }

  private static String fingerprint(Object... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var builder = new StringBuilder();
      for (var part : parts) builder.append(Objects.toString(part, "")).append('\n');
      return HexFormat.of()
          .formatHex(digest.digest(builder.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  private static boolean uniqueViolation(Throwable error) {
    for (var cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    }
    return false;
  }

  private record SlotRange(int weekday, LocalTime startsAt, LocalTime endsAt) {}

  private record SlotTemplate(
      int weekday,
      LocalTime startsAt,
      LocalTime endsAt,
      LocalDate from,
      LocalDate to,
      String note) {}

  private record TemplateSlot(
      int weekday, LocalTime startsAt, LocalTime endsAt, LocalDate from, LocalDate to) {}

  private record FreeCandidate(
      UUID id,
      String name,
      String campusName,
      boolean active,
      LocalDate effectiveFrom,
      LocalDate effectiveTo,
      UUID campusId) {}
}
