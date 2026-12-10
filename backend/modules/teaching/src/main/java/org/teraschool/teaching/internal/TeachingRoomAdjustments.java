package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.RoomAdjustmentNotice;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.RoomAdjustmentOperations;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 教室相关待调整关联的写入、查询与逐条解除。
 *
 * <p>写入只追加/复用未解除关联，不改写课次本体；解除只关闭关联并保留原因、来源、处理人和时间。触发范围统一按 业务时区的“未来 DRAFT/PUBLISHED
 * 课次”口径，不读取数据库会话时区。组织模块通过公开 {@link RoomAdjustmentNotice} 调用，不能直接写这里。
 */
@Service
public class TeachingRoomAdjustments implements RoomAdjustmentNotice, RoomAdjustmentOperations {
  private static final int MAX_PAGE_SIZE = 100;
  private static final String VIEW_COLUMNS =
      " a.id,a.school_id,a.lesson_id,a.room_id,a.reason,a.source,a.status,a.detail,a.version,"
          + " a.created_by,a.created_at,a.resolved_by,a.resolved_at,a.resolve_note,"
          + " l.class_id,c.name as class_name,l.lesson_date,l.starts_at,l.ends_at,"
          + " l.status as lesson_status,r.name as room_name";

  private final DSLContext sql;
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final SchoolAccess schools;
  private final TeachingClock clock;

  public TeachingRoomAdjustments(
      DSLContext sql,
      CurrentActor actors,
      TenantTransactions tx,
      SchoolAccess schools,
      TeachingClock clock) {
    this.sql = sql;
    this.actors = actors;
    this.tx = tx;
    this.schools = schools;
    this.clock = clock;
  }

  // ---------------------------------------------------------------- 组织通知写入

  @Override
  public void roomLifecycleChanged(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID roomId,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo,
      String reason) {
    if (tenantId == null || actorId == null || schoolId == null || roomId == null) return;
    if (!ROOM_INACTIVE.equals(reason) && !ROOM_OUTSIDE_EFFECTIVE_PERIOD.equals(reason)) return;
    var now = clock.now();
    if (!targetActive) {
      sql.execute(
          "insert into teaching.lesson_adjustment"
              + "(tenant_id,school_id,lesson_id,room_id,reason,source,detail,created_by)"
              + " select l.tenant_id,?,l.id,l.room_id,?,'ROOM_LIFECYCLE',?,?"
              + " from teaching.lesson l join teaching.class c"
              + " on c.tenant_id=l.tenant_id and c.id=l.class_id"
              + " where l.tenant_id=? and c.school_id=? and l.room_id=?"
              + " and l.status in ('DRAFT','PUBLISHED')"
              + " and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))"
              + " on conflict (tenant_id,lesson_id,room_id,reason) where status='OPEN' do nothing",
          schoolId,
          reason,
          "教室停用影响未来课次",
          actorId,
          tenantId,
          schoolId,
          roomId,
          now.toLocalDate(),
          now.toLocalDate(),
          now.toLocalTime());
      return;
    }
    if (targetEffectiveFrom == null && targetEffectiveTo == null) return;
    sql.execute(
        "insert into teaching.lesson_adjustment"
            + "(tenant_id,school_id,lesson_id,room_id,reason,source,detail,created_by)"
            + " select l.tenant_id,?,l.id,l.room_id,?,'ROOM_LIFECYCLE',?,?"
            + " from teaching.lesson l join teaching.class c"
            + " on c.tenant_id=l.tenant_id and c.id=l.class_id"
            + " where l.tenant_id=? and c.school_id=? and l.room_id=?"
            + " and l.status in ('DRAFT','PUBLISHED')"
            + " and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))"
            + " and (l.lesson_date<? or l.lesson_date>?)"
            + " on conflict (tenant_id,lesson_id,room_id,reason) where status='OPEN' do nothing",
        schoolId,
        reason,
        "教室有效期外影响未来课次",
        actorId,
        tenantId,
        schoolId,
        roomId,
        now.toLocalDate(),
        now.toLocalDate(),
        now.toLocalTime(),
        targetEffectiveFrom,
        targetEffectiveTo);
  }

  @Override
  public void roomCapacityChanged(
      UUID tenantId, UUID actorId, UUID schoolId, UUID roomId, int targetCapacity) {
    if (tenantId == null
        || actorId == null
        || schoolId == null
        || roomId == null
        || targetCapacity <= 0) return;
    var now = clock.now();
    sql.execute(
        "insert into teaching.lesson_adjustment"
            + "(tenant_id,school_id,lesson_id,room_id,reason,source,detail,created_by)"
            + " select l.tenant_id,?,l.id,l.room_id,'ROOM_CAPACITY_REDUCED','ROOM_CAPACITY',?,?"
            + " from teaching.lesson l join teaching.class c"
            + " on c.tenant_id=l.tenant_id and c.id=l.class_id"
            + " where l.tenant_id=? and c.school_id=? and l.room_id=?"
            + " and l.status in ('DRAFT','PUBLISHED')"
            + " and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))"
            + " and (select count(*) from teaching.enrollment_class ec"
            + " where ec.class_id=l.class_id and ec.active)>?"
            + " on conflict (tenant_id,lesson_id,room_id,reason) where status='OPEN' do nothing",
        schoolId,
        "容量低于当前在班人数",
        actorId,
        tenantId,
        schoolId,
        roomId,
        now.toLocalDate(),
        now.toLocalDate(),
        now.toLocalTime(),
        targetCapacity);
  }

  @Override
  public void roomUnavailableRegistered(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID roomId,
      UUID blockId,
      LocalDate blockDate,
      LocalTime startsAt,
      LocalTime endsAt) {
    if (tenantId == null
        || actorId == null
        || schoolId == null
        || roomId == null
        || blockId == null
        || blockDate == null
        || startsAt == null
        || endsAt == null) return;
    var now = clock.now();
    sql.execute(
        "insert into teaching.lesson_adjustment"
            + "(tenant_id,school_id,lesson_id,room_id,reason,source,detail,created_by)"
            + " select l.tenant_id,?,l.id,l.room_id,'ROOM_UNAVAILABLE','RESOURCE_BLOCK',?,?"
            + " from teaching.lesson l join teaching.class c"
            + " on c.tenant_id=l.tenant_id and c.id=l.class_id"
            + " where l.tenant_id=? and c.school_id=? and l.room_id=?"
            + " and l.lesson_date=?"
            + " and l.status in ('DRAFT','PUBLISHED')"
            + " and l.starts_at<? and l.ends_at>?"
            + " and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))"
            + " on conflict (tenant_id,lesson_id,room_id,reason) where status='OPEN' do nothing",
        schoolId,
        "教室临时不可用影响课次",
        actorId,
        tenantId,
        schoolId,
        roomId,
        blockDate,
        endsAt,
        startsAt,
        now.toLocalDate(),
        now.toLocalDate(),
        now.toLocalTime());
  }

  // ---------------------------------------------------------------- 查询与解除

  @Override
  public AdjustmentPage adjustments(
      UUID schoolId, String status, UUID roomId, UUID lessonId, int page, int size) {
    if (page < 0 || page > 100000 || size < 1 || size > MAX_PAGE_SIZE)
      throw new IllegalArgumentException("分页超出范围");
    String normalized = status == null || status.isBlank() ? "OPEN" : status.strip().toUpperCase();
    if (!"OPEN".equals(normalized) && !"RESOLVED".equals(normalized))
      throw new IllegalArgumentException("待调整状态无效");
    var scope = actors.requireResourceScope("TEACHING");
    if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务读取权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          StringBuilder where = new StringBuilder(" where a.school_id=? and a.status=?");
          var args = new java.util.ArrayList<Object>(List.of(schoolId, normalized));
          if (roomId != null) {
            where.append(" and a.room_id=?");
            args.add(roomId);
          }
          if (lessonId != null) {
            where.append(" and a.lesson_id=?");
            args.add(lessonId);
          }
          long total =
              sql.fetchOne(
                      "select count(*) from teaching.lesson_adjustment a" + where, args.toArray())
                  .get(0, Long.class);
          args.add(size);
          args.add(page * size);
          var items =
              sql.fetch(
                      "select"
                          + VIEW_COLUMNS
                          + " from teaching.lesson_adjustment a"
                          + " join teaching.lesson l on l.tenant_id=a.tenant_id and l.id=a.lesson_id"
                          + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                          + " join organization.room r on r.tenant_id=a.tenant_id and r.id=a.room_id"
                          + where
                          + " order by l.lesson_date,l.starts_at,a.id limit ? offset ?",
                      args.toArray())
                  .map(this::adjustmentView);
          return new AdjustmentPage(items, page, size, total);
        });
  }

  @Override
  public AdjustmentView resolve(UUID id, ResolveAdjustment command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null
          || command == null
          || command.expectedVersion() == null
          || command.expectedVersion() < 0) throw new IllegalArgumentException("需要待调整记录、版本和处理说明");
      String note = command.note() == null ? null : command.note().strip();
      if (note != null && note.isEmpty()) note = null;
      if (note != null
          && (note.length() > 200 || note.codePoints().anyMatch(Character::isISOControl)))
        throw new IllegalArgumentException("处理说明不能超过 200 字且不含控制字符");
      var scope = actors.requireAction("TEACHING_MAINTAIN");
      String finalNote = note;
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
            var row =
                sql.fetchOne(
                    "select a.id,a.school_id,a.status,a.version from teaching.lesson_adjustment a"
                        + " where a.id=? for update",
                    id);
            if (row == null) throw new AccessDeniedException("待调整记录不可访问");
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的教务维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能处理待调整");
            if ("RESOLVED".equals(row.get("status", String.class))) return view(id);
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            int updated =
                sql.execute(
                    "update teaching.lesson_adjustment set status='RESOLVED',resolved_by=?,"
                        + "resolved_at=CURRENT_TIMESTAMP,resolve_note=?,version=version+1"
                        + " where id=? and version=? and status='OPEN'",
                    verified.accountId(),
                    finalNote,
                    id,
                    command.expectedVersion());
            if (updated != 1) throw new TeachingConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,"
                    + "changed_fields,trace_id) values (?,?,'LESSON_ADJUSTMENT_RESOLVED',?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                id,
                schoolId,
                "status=RESOLVED",
                RequestTrace.id());
            return view(id);
          });
    }
  }

  private AdjustmentView view(UUID id) {
    var row =
        sql.fetchOne(
            "select"
                + VIEW_COLUMNS
                + " from teaching.lesson_adjustment a"
                + " join teaching.lesson l on l.tenant_id=a.tenant_id and l.id=a.lesson_id"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " join organization.room r on r.tenant_id=a.tenant_id and r.id=a.room_id"
                + " where a.id=?",
            id);
    if (row == null) throw new IllegalStateException("待调整记录写入后不可见");
    return adjustmentView(row);
  }

  private AdjustmentView adjustmentView(Record row) {
    return new AdjustmentView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("lesson_id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("class_name", String.class),
        row.get("room_id", UUID.class),
        row.get("room_name", String.class),
        row.get("lesson_date", LocalDate.class).toString(),
        row.get("starts_at", LocalTime.class).toString(),
        row.get("ends_at", LocalTime.class).toString(),
        row.get("lesson_status", String.class),
        row.get("reason", String.class),
        row.get("source", String.class),
        row.get("status", String.class),
        row.get("detail", String.class),
        timestamp(row.get("created_at", java.time.OffsetDateTime.class)),
        row.get("created_by", UUID.class),
        timestamp(row.get("resolved_at", java.time.OffsetDateTime.class)),
        row.get("resolved_by", UUID.class),
        row.get("resolve_note", String.class),
        row.get("version", Long.class));
  }

  private static String timestamp(java.time.OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }
}
