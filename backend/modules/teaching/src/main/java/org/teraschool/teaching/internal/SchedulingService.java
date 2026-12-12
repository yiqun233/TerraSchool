package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Time;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.RoomAdjustmentNotice;
import org.teraschool.organization.api.RoomTeachingAccess;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.*;

/**
 * 自动排课：按「周几 + 固定时段」在日期范围内生成课次。
 *
 * <p>硬冲突拒绝排课。教师不可用、教室预订和缺失的校区距离按学校策略显示警告或阻断。
 *
 * <p>预览不写库；确认只把可用时段写成 DRAFT 课次，发布与确认仍走既有状态机；重复确认是幂等的。
 */
@Service
public class SchedulingService implements org.teraschool.teaching.api.SchedulingOperations {
  private static final Pattern TIME = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");
  private static final Pattern DAY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final int MAX_DAYS = 180;
  private static final int MAX_SLOTS = 400;
  private static final int MAX_BATCH_CLASSES = 20;
  private static final int MAX_BATCH_SLOTS = 400;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final TeachingAdmission admission;
  private final TeacherCourseEligibility eligibility;
  private final SchedulingConstraints schedulingConstraints;
  private final TeachingClock clock;
  private final RoomAdjustmentNotice adjustments;
  private final RoomTeachingAccess roomAccess;

  public SchedulingService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      TeachingAdmission admission,
      TeacherCourseEligibility eligibility,
      SchedulingConstraints schedulingConstraints,
      TeachingClock clock,
      RoomAdjustmentNotice adjustments,
      RoomTeachingAccess roomAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.admission = admission;
    this.eligibility = eligibility;
    this.schedulingConstraints = schedulingConstraints;
    this.clock = clock;
    this.adjustments = adjustments;
    this.roomAccess = roomAccess;
  }

  public SchedulePreview preview(UUID classId, ScheduleRule rule) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(scope.tenantId(), () -> previewInTx(classId, rule, scope));
    }
  }

  public ScheduleResult confirm(UUID classId, ScheduleRule rule) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var plan = plan(classId, rule, verified);
            requireScheduleUnlocked(classId);
            var created = 0;
            var skipped = new ArrayList<String>();
            for (var slot : plan.slots()) {
              if (!slot.available()) {
                skipped.add(slot.lessonDate() + ":" + slot.reason());
                continue;
              }
              admission.requireAppointment(
                  classId,
                  org.teraschool.enrollment.api.AdmissionGate.Checkpoint.HOLD,
                  LocalDate.parse(slot.lessonDate()));
              sql.execute(
                  "insert into teaching.lesson(tenant_id,class_id,lesson_date,starts_at,ends_at,"
                      + "teacher_name,room_name,topic,hours,teacher_id,room_id,curriculum_id,"
                      + "clash_flags)"
                      + " values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                  verified.tenantId(),
                  classId,
                  LocalDate.parse(slot.lessonDate()),
                  Time.valueOf(LocalTime.parse(slot.startsAt())),
                  Time.valueOf(LocalTime.parse(slot.endsAt())),
                  plan.teacherName(),
                  plan.roomName(),
                  plan.topic(),
                  plan.hours(),
                  plan.teacherId(),
                  plan.roomId(),
                  plan.curriculumId(),
                  "WARN".equals(slot.severity()) ? slot.reason() : null);
              created++;
            }
            audit(verified, classId, plan.schoolId(), created, skipped.size());
            return new ScheduleResult(created, skipped.size(), skipped);
          });
    }
  }

  @Override
  public ScheduleBatchPreview previewBatch(ScheduleBatchRequest request) {
    if (request == null) throw new IllegalArgumentException("需要多班排课请求");
    validateBatch(request.items());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var reservations = new ArrayList<Reservation>();
            var previews = new ArrayList<SchedulePreview>();
            var total = 0;
            for (var item : request.items()) {
              var plan = plan(item.classId(), item.rule(), verified, reservations);
              total += plan.slots().size();
              if (total > MAX_BATCH_SLOTS)
                throw new ScheduleConflict("SCHEDULE_BATCH_TOO_MANY_SLOTS");
              var preview = preview(plan, item.classId());
              previews.add(preview);
              reserve(item.classId(), plan, reservations);
            }
            return new ScheduleBatchPreview(previews);
          });
    }
  }

  @Override
  public ScheduleBatchResult confirmBatch(ScheduleBatchRequest request) {
    if (request == null) throw new IllegalArgumentException("需要多班排课请求");
    validateBatch(request.items());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var total = 0;
            var createdAll = 0;
            var skippedAll = 0;
            var results = new ArrayList<ScheduleBatchResult.ClassResult>();
            for (var item : request.items()) {
              var plan = plan(item.classId(), item.rule(), verified);
              requireScheduleUnlocked(item.classId());
              total += plan.slots().size();
              if (total > MAX_BATCH_SLOTS)
                throw new ScheduleConflict("SCHEDULE_BATCH_TOO_MANY_SLOTS");
              var created = 0;
              var skippedDates = new ArrayList<String>();
              for (var slot : plan.slots()) {
                if (!slot.available()) {
                  skippedDates.add(slot.lessonDate() + ":" + slot.reason());
                  continue;
                }
                admission.requireAppointment(
                    item.classId(),
                    org.teraschool.enrollment.api.AdmissionGate.Checkpoint.HOLD,
                    LocalDate.parse(slot.lessonDate()));
                sql.execute(
                    "insert into teaching.lesson(tenant_id,class_id,lesson_date,starts_at,ends_at,"
                        + "teacher_name,room_name,topic,hours,teacher_id,room_id,curriculum_id,"
                        + "clash_flags)"
                        + " values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    verified.tenantId(),
                    item.classId(),
                    LocalDate.parse(slot.lessonDate()),
                    Time.valueOf(LocalTime.parse(slot.startsAt())),
                    Time.valueOf(LocalTime.parse(slot.endsAt())),
                    plan.teacherName(),
                    plan.roomName(),
                    plan.topic(),
                    plan.hours(),
                    plan.teacherId(),
                    plan.roomId(),
                    plan.curriculumId(),
                    "WARN".equals(slot.severity()) ? slot.reason() : null);
                created++;
              }
              audit(verified, item.classId(), plan.schoolId(), created, skippedDates.size());
              var result = new ScheduleResult(created, skippedDates.size(), skippedDates);
              results.add(new ScheduleBatchResult.ClassResult(item.classId(), result));
              createdAll += created;
              skippedAll += skippedDates.size();
            }
            return new ScheduleBatchResult(createdAll, skippedAll, results);
          });
    }
  }

  /** 排课门禁：开班后课表锁定，确认排课不能再往班级追加课次。 */
  private void requireScheduleUnlocked(UUID classId) {
    var row = sql.fetchOne("select schedule_locked from teaching.class where id=?", classId);
    if (row != null && Boolean.TRUE.equals(row.get("schedule_locked", Boolean.class)))
      throw new TeachingConflict("CLASS_SCHEDULE_LOCKED");
  }

  private void validateBatch(List<ScheduleBatchItem> items) {
    if (items == null || items.isEmpty() || items.size() > MAX_BATCH_CLASSES)
      throw new ScheduleConflict("SCHEDULE_BATCH_SIZE_INVALID");
    var ids = new HashSet<UUID>();
    for (var item : items) {
      if (item == null || item.classId() == null || item.rule() == null)
        throw new IllegalArgumentException("每个排课项都需要班级和规则");
      if (!ids.add(item.classId())) throw new ScheduleConflict("SCHEDULE_BATCH_DUPLICATE_CLASS");
    }
  }

  private SchedulePreview preview(Plan plan, UUID classId) {
    var available = plan.slots().stream().filter(ScheduleSlot::available).count();
    return new SchedulePreview(
        classId,
        plan.slots().size(),
        (int) available,
        plan.slots().size() - (int) available,
        plan.teacherName(),
        plan.roomName(),
        plan.roomCapacity(),
        plan.slots());
  }

  private record Reservation(
      UUID classId,
      UUID campusId,
      LocalDate date,
      LocalTime startsAt,
      LocalTime endsAt,
      UUID teacherId,
      String teacherName,
      UUID roomId,
      String roomName) {
    SchedulingConstraints.Peer peer() {
      return new SchedulingConstraints.Peer(
          null, classId, null, campusId, date, startsAt, endsAt, teacherId);
    }
  }

  private void reserve(UUID classId, Plan plan, List<Reservation> reservations) {
    for (var slot : plan.slots())
      if (slot.available())
        reservations.add(
            new Reservation(
                classId,
                plan.campusId(),
                LocalDate.parse(slot.lessonDate()),
                LocalTime.parse(slot.startsAt()),
                LocalTime.parse(slot.endsAt()),
                plan.teacherId(),
                plan.teacherName(),
                plan.roomId(),
                plan.roomName()));
  }

  // ---------------------------------------------------------------- 资源不可用时间与策略

  @Override
  public ResourceBlockPreview previewBlock(ResourceBlock command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      var target = blockTarget(command);
      if (!scope.schools().contains(target.schoolId()))
        throw new AccessDeniedException("无该学校的排课权限");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            if (!verified.schools().contains(target.schoolId()))
              throw new AccessDeniedException("无该学校的排课权限");
            if (!schools.require(target.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能维护不可用时间");
            requireBlockResource(target);
            // 明细是否可见取决于同一事务内重新核验后的 TEACHING_READ 及学校范围，
            // 不能沿用维护权限或调用方传入的任何“可读”标志。
            return blockPreview(target, canReadTeachingInTransaction(target.schoolId()));
          });
    }
  }

  @Override
  public ResourceBlockView createBlock(ResourceBlock command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      var target = blockTarget(command);
      if (!scope.schools().contains(target.schoolId()))
        throw new AccessDeniedException("无该学校的排课权限");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            if (!verified.schools().contains(target.schoolId()))
              throw new AccessDeniedException("无该学校的排课权限");
            if (!schools.require(target.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能维护不可用时间");
            requireBlockResource(target);
            if (target.requestId() != null) {
              var previous =
                  sql.fetchOne(
                      "select id,fingerprint from teaching.resource_block"
                          + " where tenant_id=? and created_by=? and request_id=?",
                      verified.tenantId(),
                      verified.accountId(),
                      target.requestId());
              if (previous != null) {
                if (!blockFingerprint(target).equals(previous.get("fingerprint", String.class)))
                  throw new ScheduleConflict("IDEMPOTENCY_MISMATCH");
                return blockView(previous.get("id", UUID.class));
              }
            }
            // 同一资源、日期和时段用事务级咨询锁串行，避免旧 UI 无请求号时并发插入重复占位；
            // 不依赖可能失败的存量唯一索引，保留 V1–V129 历史数据。
            sql.fetch(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                "resource-block:"
                    + verified.tenantId()
                    + ":"
                    + target.schoolId()
                    + ":"
                    + (target.teacherId() != null ? target.teacherId() : target.roomId())
                    + ":"
                    + target.date()
                    + ":"
                    + target.startsAt()
                    + ":"
                    + target.endsAt());
            var existing = activeBlock(target);
            if (existing != null) {
              if (target.requestId() == null
                  && Objects.equals(target.reason(), existing.get("reason", String.class)))
                return blockView(existing.get("id", UUID.class));
              throw new ScheduleConflict("RESOURCE_BLOCK_EXISTS");
            }
            // 教室已被预订的时段不能再登记为不可用：预订是行政占位，静默作废会让前台与教务各说各话。
            if (target.roomId() != null
                && sql.fetchExists(
                    sql.selectOne()
                        .from("teaching.room_booking")
                        .where(
                            "room_id=? and book_date=? and starts_at<? and ends_at>? and status='ACTIVE'",
                            target.roomId(),
                            target.date(),
                            Time.valueOf(target.endsAt()),
                            Time.valueOf(target.startsAt()))))
              throw new ScheduleConflict("ROOM_BOOKING_CONFLICT");
            BlockImpact impact = null;
            if (target.roomId() != null) {
              // 无 TEACHING_READ 时不能仅凭预览是否命中间接得知课程是否存在：
              // 空集也发不透明令牌，写入一律要求同轮预览令牌和显式确认。
              var detailsVisible = canReadTeachingInTransaction(target.schoolId());
              impact = blockImpact(target, detailsVisible);
              if (!detailsVisible) {
                if (impact.token() == null) throw new IllegalStateException("教室预订空集影响令牌缺失");
                if (!Boolean.TRUE.equals(target.confirmed())
                    || target.impactToken() == null
                    || target.impactToken().isBlank())
                  throw new ScheduleConflict("ROOM_BLOCK_IMPACT_REQUIRED");
                if (!impact.token().equals(target.impactToken()))
                  throw new ScheduleConflict("ROOM_BLOCK_IMPACT_CHANGED");
              } else if (impact.token() != null) {
                if (!Boolean.TRUE.equals(target.confirmed())
                    || target.impactToken() == null
                    || target.impactToken().isBlank())
                  throw new ScheduleConflict("ROOM_BLOCK_IMPACT_REQUIRED");
                if (!impact.token().equals(target.impactToken()))
                  throw new ScheduleConflict("ROOM_BLOCK_IMPACT_CHANGED");
              } else if (target.impactToken() != null && !target.impactToken().isBlank()) {
                // 预览后冲突课次被移走/取消，旧令牌不再代表当前影响，要求重新预览。
                throw new ScheduleConflict("ROOM_BLOCK_IMPACT_CHANGED");
              }
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.resource_block(id,tenant_id,school_id,teacher_id,room_id,"
                    + "block_date,starts_at,ends_at,reason,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                verified.tenantId(),
                target.schoolId(),
                target.teacherId(),
                target.roomId(),
                target.date(),
                Time.valueOf(target.startsAt()),
                Time.valueOf(target.endsAt()),
                target.reason(),
                verified.accountId(),
                target.requestId(),
                blockFingerprint(target));
            if (target.roomId() != null && impact != null && impact.total() > 0)
              adjustments.roomUnavailableRegistered(
                  verified.tenantId(),
                  verified.accountId(),
                  target.schoolId(),
                  target.roomId(),
                  id,
                  target.date(),
                  target.startsAt(),
                  target.endsAt());
            blockAudit(verified, "RESOURCE_BLOCK_CREATED", id, target.schoolId(), "created");
            return blockView(id);
          });
    }
  }

  @Override
  public List<ResourceBlockView> blocks(
      UUID schoolId, String from, String to, boolean includeRevoked) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的读取权限");
    var start = from == null || from.isBlank() ? clock.today() : date(from, "开始日期");
    var end = to == null || to.isBlank() ? start.plusDays(60) : date(to, "结束日期");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var rows =
              sql.fetch(
                  "select b.id,b.teacher_id,b.room_id,b.block_date,b.starts_at,b.ends_at,b.reason,"
                      + "b.revoked_at,b.revoked_by,b.version,b.request_id,"
                      + "t.name as teacher_name,r.name as room_name from teaching.resource_block b"
                      + " left join organization.teacher t on t.id=b.teacher_id"
                      + " left join organization.room r on r.id=b.room_id"
                      + " where b.school_id=? and b.block_date between ? and ?"
                      + (includeRevoked ? "" : " and b.revoked_at is null")
                      + " order by b.block_date, b.starts_at limit 5000",
                  schoolId,
                  start,
                  end);
          var roomIds = rows.stream().map(row -> row.get("room_id", UUID.class)).toList();
          var accessibleRooms = roomAccess.accessibleRoomIds(schoolId, roomIds, false);
          return rows.stream()
              .filter(
                  row -> {
                    var roomId = row.get("room_id", UUID.class);
                    return roomId == null || accessibleRooms.contains(roomId);
                  })
              .limit(500)
              .map(this::blockViewOf)
              .toList();
        });
  }

  public SchedulePolicyView policyOf(UUID schoolId) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的读取权限");
    return tx.execute(scope.tenantId(), () -> policyView(schoolId));
  }

  public SchedulePolicyView savePolicy(UUID schoolId, SchedulePolicy command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            if (schoolId == null || !verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的排课权限");
            if (command == null || command.minGapMinutes() < 0 || command.minGapMinutes() > 240)
              throw new ScheduleConflict("SCHEDULE_GAP_INVALID");
            if (command.minutesPerHour() < 15 || command.minutesPerHour() > 240)
              throw new ScheduleConflict("MINUTES_PER_HOUR_INVALID");
            var existing =
                sql.fetchOne(
                    "select id,version,require_campus_distance from teaching.schedule_policy where school_id=? for update",
                    schoolId);
            if (existing == null) {
              if (command.expectedVersion() != null && command.expectedVersion() != 0)
                throw new ScheduleConflict("VERSION_CONFLICT");
              sql.execute(
                  "insert into teaching.schedule_policy(tenant_id,school_id,block_teacher_unavailable,"
                      + "block_room_unavailable,min_gap_minutes,minutes_per_hour,require_campus_distance) values (?,?,?,?,?,?,?)",
                  scope.tenantId(),
                  schoolId,
                  command.blockTeacherUnavailable(),
                  command.blockRoomUnavailable(),
                  command.minGapMinutes(),
                  command.minutesPerHour(),
                  Boolean.TRUE.equals(command.requireCampusDistance()));
            } else {
              if (command.expectedVersion() != null
                  && !existing.get("version", Long.class).equals(command.expectedVersion()))
                throw new ScheduleConflict("VERSION_CONFLICT");
              sql.execute(
                  "update teaching.schedule_policy set block_teacher_unavailable=?,"
                      + "block_room_unavailable=?,min_gap_minutes=?,minutes_per_hour=?,"
                      + "require_campus_distance=coalesce(?,require_campus_distance),"
                      + "version=version+1,updated_at=CURRENT_TIMESTAMP where id=?",
                  command.blockTeacherUnavailable(),
                  command.blockRoomUnavailable(),
                  command.minGapMinutes(),
                  command.minutesPerHour(),
                  command.requireCampusDistance(),
                  existing.get("id", UUID.class));
            }
            var previousDistancePolicy =
                existing != null && existing.get("require_campus_distance", Boolean.class);
            if (command.requireCampusDistance() != null
                && previousDistancePolicy != command.requireCampusDistance()) {
              sql.execute(
                  "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                      + " values (?,?,'SCHEDULE_DISTANCE_POLICY_UPDATED',?,?,?,?)",
                  verified.tenantId(),
                  verified.accountId(),
                  schoolId,
                  schoolId,
                  "require_campus_distance=" + command.requireCampusDistance(),
                  RequestTrace.id());
            }
            return policyView(schoolId);
          });
    }
  }

  private record BlockTarget(
      UUID schoolId,
      UUID teacherId,
      UUID roomId,
      LocalDate date,
      LocalTime startsAt,
      LocalTime endsAt,
      String reason,
      UUID requestId,
      String impactToken,
      Boolean confirmed) {}

  private BlockTarget blockTarget(ResourceBlock command) {
    if (command == null || command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if ((command.teacherId() == null) == (command.roomId() == null))
      throw new ScheduleConflict("RESOURCE_REQUIRED");
    var date = date(command.blockDate(), "日期");
    var startsAt = time(command.startsAt(), "开始时间");
    var endsAt = time(command.endsAt(), "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new ScheduleConflict("SCHEDULE_TIME_INVALID");
    if (command.roomId() != null
        && (command.impactToken() != null && command.impactToken().length() > 128))
      throw new IllegalArgumentException("影响令牌无效");
    return new BlockTarget(
        command.schoolId(),
        command.teacherId(),
        command.roomId(),
        date,
        startsAt,
        endsAt,
        trim(command.reason(), 100),
        command.requestId(),
        command.impactToken(),
        command.confirmed());
  }

  /** 事务内重新核验目标教师/教室属于本校；旧入口也不能借实体 ID 跨校或跨租户登记。 */
  private void requireBlockResource(BlockTarget target) {
    if (target.teacherId() != null
        && sql.fetchOne(
                "select 1 from organization.teacher t where t.id=? and"
                    + " (t.school_id=? or exists (select 1 from organization.teacher_school_share s"
                    + " where s.teacher_id=t.id and s.target_school_id=?))",
                target.teacherId(),
                target.schoolId(),
                target.schoolId())
            == null) throw new AccessDeniedException("教师不可访问");
    if (target.roomId() != null
        && sql.fetchOne(
                "select 1 from organization.room where id=? and school_id=?",
                target.roomId(),
                target.schoolId())
            == null) throw new AccessDeniedException("教室不可访问");
    if (target.roomId() != null) roomAccess.requireRoom(target.schoolId(), target.roomId());
  }

  /**
   * 事务内判断当前账号是否能读取目标学校的教务明细。
   *
   * <p>TEACHING_READ 与 TEACHING_MAINTAIN 是独立动作；维护者可能没有读取资格，此时预览必须脱敏，
   * 不能让“是否命中课次”通过数量、明细或令牌空值泄露。缺少读取资格不是错误，统一按不可见处理； 一旦功能资格存在，学校范围仍以事务内重新读取的授权为准。
   */
  private boolean canReadTeachingInTransaction(UUID schoolId) {
    if (!actors.permissions().grantedActions().contains("TEACHING_READ")) return false;
    return actors.requireActionInTransaction("TEACHING_READ").schools().contains(schoolId);
  }

  private org.jooq.Record activeBlock(BlockTarget target) {
    return sql.fetchOne(
        "select id,reason from teaching.resource_block"
            + " where tenant_id=current_setting('app.tenant_id')::uuid and school_id=?"
            + " and teacher_id is not distinct from ? and room_id is not distinct from ?"
            + " and block_date=? and starts_at=? and ends_at=? and revoked_at is null for update",
        target.schoolId(),
        target.teacherId(),
        target.roomId(),
        target.date(),
        Time.valueOf(target.startsAt()),
        Time.valueOf(target.endsAt()));
  }

  private static String blockFingerprint(BlockTarget target) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      String canonical =
          "school="
              + target.schoolId()
              + "\nteacher="
              + Objects.toString(target.teacherId(), "")
              + "\nroom="
              + Objects.toString(target.roomId(), "")
              + "\ndate="
              + target.date()
              + "\nstart="
              + target.startsAt()
              + "\nend="
              + target.endsAt()
              + "\nreason="
              + Objects.toString(target.reason(), "");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  /** 教室登记前的有限影响预览；教师不可用不产生课次占用预览。 */
  private ResourceBlockPreview blockPreview(BlockTarget target, boolean detailsVisible) {
    if (target.roomId() == null) {
      return new ResourceBlockPreview(
          target.schoolId(),
          null,
          null,
          target.date().toString(),
          target.startsAt().toString(),
          target.endsAt().toString(),
          detailsVisible ? Long.valueOf(0L) : null,
          false,
          List.of(),
          detailsVisible,
          null);
    }
    var impact = blockImpact(target, detailsVisible);
    return new ResourceBlockPreview(
        target.schoolId(),
        target.roomId(),
        impact.roomName(),
        target.date().toString(),
        target.startsAt().toString(),
        target.endsAt().toString(),
        detailsVisible ? Long.valueOf(impact.total()) : null,
        detailsVisible && impact.truncated(),
        detailsVisible ? impact.lessons() : List.of(),
        detailsVisible,
        impact.token());
  }

  private record BlockImpact(
      UUID roomId,
      String roomName,
      long total,
      boolean truncated,
      List<ResourceBlockPreview.AffectedLesson> lessons,
      String token) {}

  private BlockImpact blockImpact(BlockTarget target, boolean detailsVisible) {
    var room =
        sql.fetchOne(
            "select name from organization.room where id=? and school_id=?",
            target.roomId(),
            target.schoolId());
    if (room == null) throw new AccessDeniedException("教室不可访问");
    var now = clock.now();
    var rows =
        sql.fetch(
            "with matched as materialized ("
                + " select l.id,l.class_id,c.name as class_name,l.lesson_date,l.starts_at,"
                + " l.ends_at,l.status,l.version"
                + " from teaching.lesson l join teaching.class c"
                + " on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " where l.room_id=? and c.school_id=? and l.status in ('DRAFT','PUBLISHED')"
                + " and l.lesson_date=? and l.starts_at<? and l.ends_at>?"
                + " and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))"
                + "), summary as ("
                + " select count(*) as total,"
                + " md5(string_agg(md5(jsonb_build_array(id,class_id,class_name,lesson_date,"
                + " starts_at,ends_at,status,version)::text), E'\\n' order by id)) as digest"
                + " from matched"
                + ")"
                + " select s.total,s.digest,m.id,m.class_id,m.class_name,m.lesson_date,"
                + " m.starts_at,m.ends_at,m.status,m.version"
                + " from summary s left join lateral ("
                + " select * from matched order by lesson_date,starts_at,id limit 200"
                + " ) m on true order by m.lesson_date,m.starts_at,m.id",
            target.roomId(),
            target.schoolId(),
            target.date(),
            Time.valueOf(target.endsAt()),
            Time.valueOf(target.startsAt()),
            now.toLocalDate(),
            now.toLocalDate(),
            now.toLocalTime());
    long total = rows.isEmpty() ? 0 : rows.getFirst().get("total", Long.class);
    String digest = rows.isEmpty() ? null : rows.getFirst().get("digest", String.class);
    var lessons =
        rows.stream()
            .filter(row -> row.get("id", UUID.class) != null)
            .map(
                row ->
                    new ResourceBlockPreview.AffectedLesson(
                        row.get("id", UUID.class),
                        row.get("class_id", UUID.class),
                        row.get("class_name", String.class),
                        date(row.get("lesson_date", LocalDate.class)),
                        time(row.get("starts_at", LocalTime.class)),
                        time(row.get("ends_at", LocalTime.class)),
                        row.get("status", String.class),
                        row.get("version", Long.class)))
            .toList();
    String token =
        !detailsVisible || total > 0
            ? blockToken(target, room.get("name", String.class), total, digest, lessons.size())
            : null;
    return new BlockImpact(
        target.roomId(),
        room.get("name", String.class),
        total,
        total > lessons.size(),
        lessons,
        token);
  }

  private static String blockToken(
      BlockTarget target, String roomName, long total, String digest, int itemCount) {
    if (digest == null && total > itemCount) throw new IllegalStateException("教室预订影响摘要缺失");
    try {
      var sha = MessageDigest.getInstance("SHA-256");
      // 原因也是预览时确认的目标事实；参与摘要后不能在确认阶段改填其他原因复用同一令牌。
      String canonical =
          "school="
              + target.schoolId()
              + "\nroom="
              + target.roomId()
              + "\nname="
              + Objects.toString(roomName, "")
              + "\ndate="
              + target.date()
              + "\nstart="
              + target.startsAt()
              + "\nend="
              + target.endsAt()
              + "\nreason="
              + Objects.toString(target.reason(), "")
              + "\ntotal="
              + total
              + "\ndigest="
              + Objects.toString(digest, "");
      return java.util.HexFormat.of()
          .formatHex(sha.digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  /** 撤销一条不可用时间：保留原原因、资源和时段，只记录撤销人、时间和版本。 */
  public boolean deleteBlock(UUID id) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select id,school_id,room_id,revoked_at from teaching.resource_block"
                        + " where id=? for update",
                    id);
            if (row == null) return true;
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的排课权限");
            var roomId = row.get("room_id", UUID.class);
            if (roomId != null) roomAccess.requireRoom(schoolId, roomId);
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能撤销不可用时间");
            if (row.get("revoked_at", java.time.OffsetDateTime.class) != null) return true;
            requireNotDerived(id);
            sql.execute(
                "update teaching.resource_block set revoked_at=CURRENT_TIMESTAMP,revoked_by=?,"
                    + "version=version+1 where id=? and revoked_at is null",
                verified.accountId(),
                id);
            blockAudit(verified, "RESOURCE_BLOCK_REVOKED", id, schoolId, "revoked");
            return true;
          });
    }
  }

  /**
   * 拒绝手工撤销由教师休假或活动派生的占用。
   *
   * <p>派生占用与休假/活动记录共享状态，若在这里直接撤销，休假仍显示已批准而排课已不占用，两侧事实会分叉； 因此只能回到休假或活动入口撤销，由那里同步撤销记录与占用。
   */
  private void requireNotDerived(UUID blockId) {
    var row =
        sql.fetchOne(
            "select 1 as derived from teaching.teacher_leave_request"
                + " where ?=any(occupancy_block_ids)"
                + " union all select 1 from teaching.teacher_activity where occupancy_block_id=?"
                + " limit 1",
            blockId,
            blockId);
    if (row != null) throw new ScheduleConflict("TEACHING_BLOCK_DERIVED_BY_LEAVE");
  }

  private void blockAudit(Actor actor, String action, UUID id, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,"
            + "changed_fields,trace_id) values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        id,
        schoolId,
        fields,
        RequestTrace.id());
  }

  @Override
  public SchoolClosureView createSchoolClosure(CreateSchoolClosure command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      if (command == null || command.schoolId() == null)
        throw new IllegalArgumentException("需要学校与停课日期");
      var closedOn = date(command.closedOn(), "停课日期");
      var reason = trim(command.reason(), 200);
      if (reason == null) throw new IllegalArgumentException("需要填写停课原因");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            if (!verified.schools().contains(command.schoolId()))
              throw new AccessDeniedException("无该学校的校历维护权限");
            if (!schools.require(command.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能维护校历");
            var existing =
                sql.fetchOne(
                    "select id,reason,active,version from teaching.school_closure"
                        + " where school_id=? and closed_on=? and active for update",
                    command.schoolId(),
                    closedOn);
            if (existing != null) {
              if (!reason.equals(existing.get("reason", String.class)))
                throw new ScheduleConflict("SCHOOL_CLOSURE_EXISTS");
              return schoolClosureView(existing, command.schoolId(), closedOn);
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.school_closure(id,tenant_id,school_id,closed_on,reason,created_by)"
                    + " values (?,?,?,?,?,?)",
                id,
                verified.tenantId(),
                command.schoolId(),
                closedOn,
                reason,
                verified.accountId());
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,'SCHOOL_CLOSURE_CREATED',?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                id,
                command.schoolId(),
                "closed_on:" + closedOn,
                RequestTrace.id());
            return requireSchoolClosure(id);
          });
    }
  }

  @Override
  public List<SchoolClosureView> schoolClosures(UUID schoolId, String from, String to) {
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的校历读取权限");
    var start = from == null || from.isBlank() ? clock.today() : date(from, "开始日期");
    var end = to == null || to.isBlank() ? start.plusDays(60) : date(to, "结束日期");
    if (end.isBefore(start) || ChronoUnit.DAYS.between(start, end) > 366)
      throw new ScheduleConflict("SCHOOL_CALENDAR_RANGE_INVALID");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("TEACHING");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的校历读取权限");
          return sql.fetch(
                  "select id,school_id,closed_on,reason,active,version from teaching.school_closure"
                      + " where school_id=? and closed_on between ? and ? order by closed_on,id limit 500",
                  schoolId,
                  start,
                  end)
              .map(this::schoolClosureView);
        });
  }

  @Override
  public SchoolClosureView cancelSchoolClosure(UUID id, Long expectedVersion) {
    if (id == null || expectedVersion == null || expectedVersion < 0)
      throw new IllegalArgumentException("需要校历记录和有效版本");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("TEACHING_MAINTAIN");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select id,school_id,closed_on,reason,active,version from teaching.school_closure"
                        + " where id=? for update",
                    id);
            if (row == null) throw new ScheduleConflict("SCHOOL_CLOSURE_NOT_FOUND");
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的校历维护权限");
            if (row.get("version", Long.class) != expectedVersion)
              throw new ScheduleConflict("VERSION_CONFLICT");
            if (!row.get("active", Boolean.class)) return schoolClosureView(row);
            var updated =
                sql.execute(
                    "update teaching.school_closure set active=false,version=version+1,"
                        + "cancelled_by=?,cancelled_at=CURRENT_TIMESTAMP where id=? and version=? and active",
                    verified.accountId(),
                    id,
                    expectedVersion);
            if (updated != 1) throw new ScheduleConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,'SCHOOL_CLOSURE_CANCELLED',?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                id,
                schoolId,
                "version:" + (expectedVersion + 1),
                RequestTrace.id());
            return requireSchoolClosure(id);
          });
    }
  }

  private SchoolClosureView requireSchoolClosure(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,closed_on,reason,active,version from teaching.school_closure where id=?",
            id);
    if (row == null) throw new IllegalStateException("校历记录写入后不可见");
    return schoolClosureView(row);
  }

  private SchoolClosureView schoolClosureView(org.jooq.Record row) {
    return new SchoolClosureView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        date(row.get("closed_on", LocalDate.class)),
        row.get("reason", String.class),
        row.get("active", Boolean.class),
        row.get("version", Long.class));
  }

  private SchoolClosureView schoolClosureView(
      org.jooq.Record row, UUID schoolId, LocalDate closedOn) {
    return new SchoolClosureView(
        row.get("id", UUID.class),
        schoolId,
        date(closedOn),
        row.get("reason", String.class),
        row.get("active", Boolean.class),
        row.get("version", Long.class));
  }

  private SchedulePolicyView policyView(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select block_teacher_unavailable,block_room_unavailable,min_gap_minutes,"
                + "minutes_per_hour,version,require_campus_distance from teaching.schedule_policy where school_id=?",
            schoolId);
    if (row == null) return new SchedulePolicyView(schoolId, true, true, 0, 0, 60, false);
    return new SchedulePolicyView(
        schoolId,
        row.get("block_teacher_unavailable", Boolean.class),
        row.get("block_room_unavailable", Boolean.class),
        row.get("min_gap_minutes", Integer.class),
        row.get("version", Long.class),
        row.get("minutes_per_hour", Integer.class),
        row.get("require_campus_distance", Boolean.class));
  }

  private ResourceBlockView blockViewOf(org.jooq.Record row) {
    var revokedAt = row.get("revoked_at", java.time.OffsetDateTime.class);
    return new ResourceBlockView(
        row.get("id", UUID.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("room_id", UUID.class),
        row.get("room_name", String.class),
        date(row.get("block_date", LocalDate.class)),
        time(row.get("starts_at", LocalTime.class)),
        time(row.get("ends_at", LocalTime.class)),
        row.get("reason", String.class),
        revokedAt != null,
        revokedAt == null ? null : revokedAt.toInstant().toString(),
        row.get("revoked_by", UUID.class),
        row.get("version", Long.class),
        row.get("request_id", UUID.class));
  }

  private ResourceBlockView blockView(UUID id) {
    var row =
        sql.fetchOne(
            "select b.id,b.teacher_id,b.room_id,b.block_date,b.starts_at,b.ends_at,b.reason,"
                + "b.revoked_at,b.revoked_by,b.version,b.request_id,"
                + "t.name as teacher_name,r.name as room_name from teaching.resource_block b"
                + " left join organization.teacher t on t.id=b.teacher_id"
                + " left join organization.room r on r.id=b.room_id where b.id=?",
            id);
    if (row == null) throw new IllegalStateException("不可用时间写入后不可见");
    return blockViewOf(row);
  }

  // ---------------------------------------------------------------- 内部

  private record Plan(
      UUID schoolId,
      UUID campusId,
      UUID curriculumId,
      UUID teacherId,
      String teacherName,
      UUID roomId,
      String roomName,
      // 选中教室的容量；null 表示未维护，预览据此警示「容量未知」，而不是拒绝排课。
      Integer roomCapacity,
      String topic,
      BigDecimal hours,
      List<ScheduleSlot> slots) {}

  private SchedulePreview previewInTx(UUID classId, ScheduleRule rule, Actor actor) {
    var plan = plan(classId, rule, actor);
    return preview(plan, classId);
  }

  private Plan plan(UUID classId, ScheduleRule rule, Actor actor) {
    return plan(classId, rule, actor, List.of());
  }

  private Plan plan(UUID classId, ScheduleRule rule, Actor actor, List<Reservation> reservations) {
    if (classId == null || rule == null) throw new IllegalArgumentException("需要班级与排课规则");
    var start = date(rule.startDate(), "开始日期");
    var end = date(rule.endDate(), "结束日期");
    if (end.isBefore(start)) throw new ScheduleConflict("SCHEDULE_RANGE_INVALID");
    if (ChronoUnit.DAYS.between(start, end) > MAX_DAYS)
      throw new ScheduleConflict("SCHEDULE_RANGE_TOO_LONG");
    var weekdays = rule.weekdays() == null ? List.<Integer>of() : rule.weekdays();
    if (weekdays.isEmpty()) throw new ScheduleConflict("SCHEDULE_WEEKDAY_REQUIRED");
    for (var day : weekdays)
      if (day == null || day < 1 || day > 7) throw new ScheduleConflict("SCHEDULE_WEEKDAY_INVALID");
    var startsAt = time(rule.startsAt(), "开始时间");
    var endsAt = time(rule.endsAt(), "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new ScheduleConflict("SCHEDULE_TIME_INVALID");
    var hours = hours(rule.hours());
    var topic = trim(rule.topic(), 100);

    var row =
        sql.fetchOne(
            "select id,school_id,status,curriculum_id,campus_id from teaching.class where id=?",
            classId);
    if (row == null) throw new AccessDeniedException("班级不存在或不可访问");
    var schoolId = row.get("school_id", UUID.class);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的排课权限");
    if (!"ACTIVE".equals(row.get("status", String.class))
        && !"STARTED".equals(row.get("status", String.class)))
      throw new ScheduleConflict("CLASS_NOT_ACTIVE");
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能排课");
    var campusId = row.get("campus_id", UUID.class);
    // 自动/批量排课的预览与确认都先排除停用校区，避免只在确认时才发现。
    if (campusId != null) schools.requireCampus(schoolId, campusId);
    var dates = new ArrayList<LocalDate>();
    for (var date = start; !date.isAfter(end); date = date.plusDays(1))
      if (weekdays.contains(date.getDayOfWeek().getValue())) dates.add(date);
    if (dates.isEmpty()) throw new ScheduleConflict("SCHEDULE_NO_DATE");
    if (dates.size() > MAX_SLOTS) throw new ScheduleConflict("SCHEDULE_TOO_MANY_SLOTS");

    var policy = policy(schoolId);
    var constraints = schedulingConstraints.load(classId, start, end);
    var reservedPeers = reservations.stream().map(Reservation::peer).toList();
    var closedDays =
        sql
            .fetch(
                "select closed_on from teaching.school_closure where school_id=? and active"
                    + " and closed_on between ? and ?",
                schoolId,
                start,
                end)
            .map(closureRow -> closureRow.get("closed_on", LocalDate.class))
            .stream()
            .collect(java.util.stream.Collectors.toSet());
    // 班级休息日与学校整日停课叠加生效：两者命中的日期都不进入自动排课。
    var restDays =
        sql
            .fetch(
                "select rest_date from teaching.class_rest_day where class_id=?"
                    + " and rest_date between ? and ?",
                classId,
                start,
                end)
            .map(restRow -> restRow.get("rest_date", LocalDate.class))
            .stream()
            .collect(java.util.stream.Collectors.toSet());
    var eligibleDays =
        dates.stream()
            .filter(
                date ->
                    !closedDays.contains(date)
                        && !restDays.contains(date)
                        && constraints.period().contains(date))
            .toList();
    var assignment =
        selectResources(
            classId,
            schoolId,
            row.get("curriculum_id", UUID.class),
            rule,
            eligibleDays,
            startsAt,
            endsAt,
            policy,
            reservations,
            constraints,
            reservedPeers);
    // 教室容量未维护时无法按人数判断装不装得下：只降级为 WARN 提示人工核对，不拒绝排课。
    var memberCount =
        sql.fetchOne(
                "select count(*) as total from teaching.enrollment_class where class_id=? and active",
                classId)
            .get("total", Long.class);
    Integer roomCapacity = null;
    if (assignment.room().id() != null) {
      var roomRow =
          sql.fetchOne("select capacity from organization.room where id=?", assignment.room().id());
      if (roomRow != null) roomCapacity = roomRow.get("capacity", Integer.class);
    }
    var capacityUnknown = roomCapacity == null && memberCount != null && memberCount > 0;
    // 学校维护了上课时段模板后，整段规则时间必须落在某一段模板内，否则这一天不可自动排课。
    var outsideMinuteSpace = outsideMinuteSpace(schoolId, startsAt, endsAt);
    var slots = new ArrayList<ScheduleSlot>();
    for (var date : dates) {
      var clash =
          closedDays.contains(date)
              ? new Clash("SCHOOL_CLOSED", "HARD")
              : restDays.contains(date)
                  ? new Clash("CLASS_REST_DAY_CONFLICT", "HARD")
                  : !constraints.period().contains(date)
                      ? new Clash("LESSON_OUTSIDE_CLASS_PLAN", "HARD")
                      : outsideMinuteSpace
                          ? new Clash("TIME_OUTSIDE_MINUTE_SPACE", "HARD")
                          : assignment.failureReason() == null
                              ? conflict(
                                  classId,
                                  date,
                                  startsAt,
                                  endsAt,
                                  assignment.teacher().id(),
                                  assignment.teacher().name(),
                                  assignment.room().id(),
                                  assignment.room().name(),
                                  policy,
                                  reservations,
                                  constraints,
                                  reservedPeers)
                              : new Clash(assignment.failureReason(), "HARD");
      // 容量未维护不构成硬冲突：可用时段保留，只附加告警原因供人工核对。
      if (clash == null && capacityUnknown) clash = new Clash("ROOM_CAPACITY_UNKNOWN", "WARN");
      var hard = clash != null && "HARD".equals(clash.severity());
      slots.add(
          new ScheduleSlot(
              date.toString(),
              startsAt.toString(),
              endsAt.toString(),
              !hard,
              clash == null ? null : clash.code(),
              clash == null ? null : clash.severity()));
    }

    return new Plan(
        schoolId,
        row.get("campus_id", UUID.class),
        row.get("curriculum_id", UUID.class),
        assignment.teacher().id(),
        assignment.teacher().name(),
        assignment.room().id(),
        assignment.room().name(),
        roomCapacity,
        topic,
        hours,
        slots);
  }

  /** 学校上课时段模板非空且规则课时段不被单段完整包含时为 true；模板为空返回 false 保持原行为。 */
  private boolean outsideMinuteSpace(UUID schoolId, LocalTime startsAt, LocalTime endsAt) {
    var spaces =
        sql.fetch(
            "select begin_minute,end_minute from teaching.school_minute_space where school_id=?",
            schoolId);
    if (spaces.isEmpty()) return false;
    var start = startsAt.toSecondOfDay();
    var end = endsAt.toSecondOfDay();
    for (var row : spaces) {
      var begin = row.get("begin_minute", Short.class).intValue() * 60;
      var finish = row.get("end_minute", Short.class).intValue() * 60;
      if (start >= begin && end <= finish) return false;
    }
    return true;
  }

  private record ResourceAssignment(ResourceRef teacher, ResourceRef room, String failureReason) {}

  private ResourceAssignment selectResources(
      UUID classId,
      UUID schoolId,
      UUID curriculumId,
      ScheduleRule rule,
      List<LocalDate> dates,
      LocalTime startsAt,
      LocalTime endsAt,
      Policy policy,
      List<Reservation> reservations,
      SchedulingConstraints.Context constraints,
      List<SchedulingConstraints.Peer> reservedPeers) {
    var fixedTeacher = resource(rule.teacherId(), "TEACHER", schoolId, rule.teacherName());
    var fixedRoom = resource(rule.roomId(), "ROOM", schoolId, rule.roomName());
    var eligible = eligibility.requiredTeachers(schoolId, curriculumId);
    if (eligible != null && fixedTeacher.name() != null && !eligible.contains(fixedTeacher.id()))
      return new ResourceAssignment(fixedTeacher, fixedRoom, "TEACHER_NOT_QUALIFIED_FOR_COURSE");
    var memberCount =
        sql.fetchOne(
                "select count(*) as total from teaching.enrollment_class where class_id=? and active",
                classId)
            .get("total", Long.class);
    if (fixedRoom.id() != null) {
      var capacity =
          sql.fetchOne("select capacity from organization.room where id=?", fixedRoom.id())
              .get("capacity", Integer.class);
      if (capacity != null && capacity < memberCount)
        return new ResourceAssignment(fixedTeacher, fixedRoom, "ROOM_CAPACITY_INSUFFICIENT");
    }
    if (!rule.autoAssignResources()) {
      eligibility.require(schoolId, curriculumId, fixedTeacher.id(), fixedTeacher.name() != null);
      return new ResourceAssignment(fixedTeacher, fixedRoom, null);
    }

    var teachers =
        fixedTeacher.id() != null || fixedTeacher.name() != null
            ? List.of(fixedTeacher)
            : sql
                .fetch(
                    "select t.id,t.name from organization.teacher t where t.active and"
                        + " (t.school_id=? or exists (select 1 from organization.teacher_school_share s"
                        + " where s.teacher_id=t.id and s.target_school_id=?))"
                        // 班级已设置教师候选时，自动排课只在候选内挑选（可授课程仍由下方 eligible 校验）
                        + " and (not exists (select 1 from teaching.class_teacher_candidate c"
                        + " where c.class_id=?) or exists (select 1 from"
                        + " teaching.class_teacher_candidate c where c.class_id=? and c.teacher_id=t.id))"
                        + " order by t.name,t.id",
                    schoolId,
                    schoolId,
                    classId,
                    classId)
                .stream()
                .filter(row -> eligible == null || eligible.contains(row.get("id", UUID.class)))
                .map(
                    row ->
                        new ResourceRef(row.get("id", UUID.class), row.get("name", String.class)))
                .toList();
    if (teachers.isEmpty())
      return new ResourceAssignment(fixedTeacher, fixedRoom, "NO_TEACHER_CANDIDATE");

    var rooms =
        fixedRoom.id() != null || fixedRoom.name() != null
            ? List.of(fixedRoom)
            : roomAccess.candidates(schoolId, null, memberCount.intValue(), 500, true).stream()
                .map(candidate -> new ResourceRef(candidate.id(), candidate.name()))
                .toList();
    if (rooms.isEmpty())
      return new ResourceAssignment(fixedTeacher, fixedRoom, "NO_ROOM_CANDIDATE");

    // 优化目标只影响「哪个教师×教室组合更好」：默认取可用时段最多，COMPACT 取覆盖日期跨度最小。
    var compact = ScheduleRule.COMPACT.equals(rule.objective());
    ResourceAssignment best = null;
    int bestAvailable = -1;
    int bestSpan = Integer.MAX_VALUE;
    for (var teacher : teachers) {
      for (var room : rooms) {
        int available = 0;
        LocalDate firstAvailable = null;
        LocalDate lastAvailable = null;
        for (var date : dates) {
          var clash =
              conflict(
                  classId,
                  date,
                  startsAt,
                  endsAt,
                  teacher.id(),
                  teacher.name(),
                  room.id(),
                  room.name(),
                  policy,
                  reservations,
                  constraints,
                  reservedPeers);
          if (clash == null || "WARN".equals(clash.severity())) {
            available++;
            if (firstAvailable == null) firstAvailable = date;
            lastAvailable = date;
          }
        }
        var span =
            firstAvailable == null
                ? Integer.MAX_VALUE
                : (int) ChronoUnit.DAYS.between(firstAvailable, lastAvailable);
        var better =
            compact
                ? span < bestSpan || (span == bestSpan && available > bestAvailable)
                : available > bestAvailable;
        if (better) {
          bestAvailable = available;
          bestSpan = span;
          best = new ResourceAssignment(teacher, room, null);
        }
      }
    }
    if (best != null)
      eligibility.require(
          schoolId, curriculumId, best.teacher().id(), best.teacher().name() != null);
    return best;
  }

  /**
   * 冲突判定（参考旧系统 ClashTypeDictionary 的分类）。
   *
   * <p>HARD = 阻断：重复、本班重叠、教师/教室课程冲突、资源在不可用时间。 只有学校策略显式放宽时，资源不可用才降为 WARN（对应旧系统的 ignore 配置）。
   */
  private Clash conflict(
      UUID classId,
      LocalDate date,
      LocalTime startsAt,
      LocalTime endsAt,
      UUID teacherId,
      String teacherName,
      UUID roomId,
      String roomName,
      Policy policy,
      List<Reservation> reservations,
      SchedulingConstraints.Context constraints,
      List<SchedulingConstraints.Peer> reservedPeers) {
    var starts = Time.valueOf(startsAt);
    var ends = Time.valueOf(endsAt);
    var duplicate =
        sql.fetchOne(
            "select id from teaching.occupied_lesson where class_id=? and lesson_date=? and starts_at=?"
                + " and ends_at=? limit 1",
            classId,
            date,
            starts,
            ends);
    if (duplicate != null) return new Clash("DUPLICATE", "HARD");
    for (var reservation : reservations) {
      if (!reservation.date().equals(date)) continue;
      var overlaps =
          startsAt.isBefore(reservation.endsAt()) && endsAt.isAfter(reservation.startsAt());
      if (overlaps && classId.equals(reservation.classId()))
        return new Clash("LESSON_OVERLAP", "HARD");
      var teacherMatches =
          sameResource(teacherId, teacherName, reservation.teacherId(), reservation.teacherName());
      if (overlaps && teacherMatches) return new Clash("TEACHER_CLASH", "HARD");
      if (teacherMatches && policy.minGapMinutes() > 0) {
        var gap = policy.minGapMinutes();
        if (startsAt.isBefore(reservation.endsAt().plusMinutes(gap))
            && endsAt.isAfter(reservation.startsAt().minusMinutes(gap)))
          return new Clash("TEACHER_MIN_GAP", "HARD");
      }
      if (overlaps
          && RoomIdentity.same(roomId, roomName, reservation.roomId(), reservation.roomName()))
        return new Clash("ROOM_CLASH", "HARD");
    }
    var classClash =
        sql.fetchOne(
            "select id from teaching.occupied_lesson where class_id=? and lesson_date=? and starts_at<?"
                + " and ends_at>? limit 1",
            classId,
            date,
            ends,
            starts);
    if (classClash != null) return new Clash("LESSON_OVERLAP", "HARD");
    Clash warning = null;
    if (teacherId != null || teacherName != null) {
      var teacherClash =
          sql.fetchOne(
              "select id from teaching.occupied_lesson where lesson_date=? and starts_at<? and ends_at>?"
                  + " and (teacher_id=? or teacher_name=?) limit 1",
              date,
              ends,
              starts,
              teacherId,
              teacherName);
      if (teacherClash != null) return new Clash("TEACHER_CLASH", "HARD");
      // 最小间隔：旧系统的 MinSpaceMinute，默认 0 表示关闭。
      if (policy.minGapMinutes() > 0) {
        // 在 Java 里算好间隔边界，避免把分钟数绑成 interval 参数。
        var gapStarts = Time.valueOf(startsAt.minusMinutes(policy.minGapMinutes()));
        var gapEnds = Time.valueOf(endsAt.plusMinutes(policy.minGapMinutes()));
        var gapClash =
            sql.fetchOne(
                "select id from teaching.occupied_lesson where lesson_date=?"
                    + " and (teacher_id=? or teacher_name=?) and ends_at>? and starts_at<? limit 1",
                date,
                teacherId,
                teacherName,
                gapStarts,
                gapEnds);
        if (gapClash != null) return new Clash("TEACHER_MIN_GAP", "HARD");
      }
      var blocked =
          sql.fetchOne(
              "select id from teaching.resource_block where teacher_id=? and block_date=?"
                  + " and starts_at<? and ends_at>? and revoked_at is null limit 1",
              teacherId,
              date,
              ends,
              starts);
      if (blocked != null) {
        if (policy.blockTeacherUnavailable()) return new Clash("TEACHER_UNAVAILABLE", "HARD");
        warning = mergeWarning(warning, "TEACHER_UNAVAILABLE");
      }
      // 教师可授时段只作候选提示：有模板但都不完整覆盖该时段时记警告，不阻断自动排课。
      if (!teacherAvailabilityAllows(teacherId, date, starts.toLocalTime(), ends.toLocalTime()))
        warning = mergeWarning(warning, "TEACHER_AVAILABILITY");
    }
    if (roomId != null || roomName != null) {
      if (roomId != null) {
        // 实体教室的启停/有效期与手动入口共用同一日期规则；自动候选和固定实体都按逐时段硬阻断，
        // 不因学校允许“教室临时预订提示继续”而放行。
        var availability = roomAvailabilityIssue(roomId, date);
        if (availability != null) return new Clash(availability, "HARD");
      }
      // 教室身份与手动排课共用 RoomIdentity：实体 ID 优先，存量文本课次才按名称比较。
      var roomClash =
          sql.fetchExists(
              sql.selectOne()
                  .from("teaching.occupied_lesson")
                  .where("lesson_date=? and starts_at<? and ends_at>?", date, ends, starts)
                  .and(RoomIdentity.matches(roomId, roomName)));
      if (roomClash) return new Clash("ROOM_CLASH", "HARD");
      var blocked =
          sql.fetchOne(
              "select id from teaching.resource_block where room_id=? and block_date=?"
                  + " and starts_at<? and ends_at>? and revoked_at is null limit 1",
              roomId,
              date,
              ends,
              starts);
      if (blocked != null) {
        if (policy.blockRoomUnavailable()) return new Clash("ROOM_UNAVAILABLE", "HARD");
        warning = mergeWarning(warning, "ROOM_UNAVAILABLE");
      }
      // 行政预订一律硬阻断：教室被预订的时段不能自动排进去，学校开关只影响不可用时间的处理。
      if (roomId != null) {
        var booked =
            sql.fetchExists(
                sql.selectOne()
                    .from("teaching.room_booking")
                    .where(
                        "room_id=? and book_date=? and starts_at<? and ends_at>? and status='ACTIVE'",
                        roomId,
                        date,
                        ends,
                        starts));
        if (booked) return new Clash("ROOM_BOOKED", "HARD");
      }
    }
    var issue = constraints.issue(date, startsAt, endsAt, teacherId, null, reservedPeers);
    if (issue != null && !issue.warning()) return new Clash(issue.code(), "HARD");
    if (issue != null) return mergeWarning(warning, issue.code());
    return warning;
  }

  /** 教师可授时段只作候选提示：有模板但都不完整覆盖该时段时返回 false；没有模板时视为不约束。 */
  private boolean teacherAvailabilityAllows(
      UUID teacherId, LocalDate date, LocalTime startsAt, LocalTime endsAt) {
    if (teacherId == null) return true;
    var rows =
        sql.fetch(
            "select starts_at,ends_at from teaching.teacher_availability"
                + " where teacher_id=? and weekday=? and revoked_at is null"
                + " and effective_from<=? and (effective_to is null or effective_to>=?)",
            teacherId,
            date.getDayOfWeek().getValue(),
            date,
            date);
    if (rows.isEmpty()) return true;
    for (var row : rows)
      if (!row.get("starts_at", LocalTime.class).isAfter(startsAt)
          && !row.get("ends_at", LocalTime.class).isBefore(endsAt)) return true;
    return false;
  }

  /** 自动排课逐时段复核实体教室启停和有效期；存量纯名称教室没有实体可核，保持原口径。 */
  private String roomAvailabilityIssue(UUID roomId, LocalDate date) {
    var row =
        sql.fetchOne(
            "select active,effective_from,effective_to from organization.room where id=?", roomId);
    if (row == null) return null;
    return RoomAvailability.issue(
        date,
        Boolean.TRUE.equals(row.get("active", Boolean.class)),
        row.get("effective_from", LocalDate.class),
        row.get("effective_to", LocalDate.class));
  }

  /** 教师仍保留既有 OR 口径，教师身份统一留待后续教师切片。 */
  private boolean sameResource(UUID leftId, String leftName, UUID rightId, String rightName) {
    return (leftId != null && leftId.equals(rightId))
        || (leftName != null && leftName.equals(rightName));
  }

  /** 同一时段可同时命中多个软冲突；留痕必须保留全部码，不能因只保留一个而漏掉 ROOM_UNAVAILABLE。 */
  private static Clash mergeWarning(Clash existing, String code) {
    if (existing == null) return new Clash(code, "WARN");
    if (java.util.Arrays.asList(existing.code().split(";")).contains(code)) return existing;
    return new Clash(existing.code() + ";" + code, "WARN");
  }

  private record Clash(String code, String severity) {}

  private record Policy(
      boolean blockTeacherUnavailable, boolean blockRoomUnavailable, int minGapMinutes) {}

  private Policy policy(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select block_teacher_unavailable,block_room_unavailable,min_gap_minutes"
                + " from teaching.schedule_policy where school_id=?",
            schoolId);
    if (row == null) return new Policy(true, true, 0);
    return new Policy(
        row.get("block_teacher_unavailable", Boolean.class),
        row.get("block_room_unavailable", Boolean.class),
        row.get("min_gap_minutes", Integer.class));
  }

  private BigDecimal hours(String value) {
    if (value == null || value.isBlank()) throw new ScheduleConflict("SCHEDULE_HOURS_INVALID");
    BigDecimal hours;
    try {
      hours = new BigDecimal(value.strip());
    } catch (NumberFormatException invalid) {
      throw new ScheduleConflict("SCHEDULE_HOURS_INVALID");
    }
    if (hours.signum() <= 0 || hours.scale() > 2)
      throw new ScheduleConflict("SCHEDULE_HOURS_INVALID");
    return hours.setScale(2, RoundingMode.UNNECESSARY);
  }

  /** 教师/教室：给了实体就校验并取名称快照，否则退回自由文本。 */
  private ResourceRef resource(UUID id, String kind, UUID schoolId, String fallbackName) {
    if (id == null) {
      if ("ROOM".equals(kind)) roomAccess.requireUnlinkedNameAllowed(schoolId, fallbackName);
      return new ResourceRef(null, trim(fallbackName, 50));
    }
    var row =
        "TEACHER".equals(kind)
            ? sql.fetchOne(
                "select t.id,t.name,t.active from organization.teacher t where t.id=? and"
                    + " (t.school_id=? or exists (select 1 from organization.teacher_school_share s"
                    + " where s.teacher_id=t.id and s.target_school_id=?))",
                id,
                schoolId,
                schoolId)
            : sql.fetchOne(
                "select id,name,active from organization.room where id=? and school_id=?",
                id,
                schoolId);
    if (row == null) throw new ScheduleConflict("RESOURCE_NOT_IN_SCHOOL");
    if (!row.get("active", Boolean.class)) throw new ScheduleConflict("RESOURCE_INACTIVE");
    if ("ROOM".equals(kind)) roomAccess.requireRoom(schoolId, id);
    return new ResourceRef(row.get("id", UUID.class), row.get("name", String.class));
  }

  private record ResourceRef(UUID id, String name) {}

  private String date(LocalDate value) {
    return value == null ? null : value.toString();
  }

  private String time(LocalTime value) {
    return value == null ? null : value.format(DateTimeFormatter.ofPattern("HH:mm"));
  }

  private LocalDate date(String value, String label) {
    if (value == null || !DAY.matcher(value.strip()).matches())
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为有效日期");
    }
  }

  private LocalTime time(String value, String label) {
    if (value == null || !TIME.matcher(value.strip()).matches())
      throw new IllegalArgumentException(label + "须为 HH:mm");
    return LocalTime.parse(value.strip());
  }

  private String trim(String value, int max) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("文本超出长度或含控制字符");
    return text;
  }

  private void audit(Actor actor, UUID classId, UUID schoolId, int created, int skipped) {
    sql.execute(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,"
            + "changed_fields,trace_id) values (?,?,'LESSON_CREATED',?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        classId,
        schoolId,
        "scheduled:" + created + "/skipped:" + skipped,
        RequestTrace.id());
  }
}
