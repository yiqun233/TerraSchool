package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.RoomCapacityProjection;
import org.teraschool.organization.api.RoomCapacityProjection.FutureLessons;
import org.teraschool.organization.api.RoomLifecycleProjection;

/**
 * 教室启停/有效期影响的教务投影。
 *
 * <p>只读 teaching.lesson / teaching.class，不回写课次。目标停用时全部未来课次都受影响；目标仍启用时只返回目标 有效期之外的未来课次。人数、总数、摘要和前
 * 200 条明细来自同一条 SQL 快照，摘要覆盖全部命中课次，因此第 200 条之后的版本、人数或状态变化也会改变预览令牌。
 */
@Component
public class TeachingRoomLifecycleProjection implements RoomLifecycleProjection {
  private static final int LIMIT = 200;
  private static final String QUERY =
      "with matched as materialized ("
          + " select l.id,l.class_id,c.name as class_name,l.lesson_date,l.starts_at,l.ends_at,"
          + " l.status,l.version,"
          + " (select count(*) from teaching.enrollment_class ec"
          + " where ec.class_id=l.class_id and ec.active) as member_count"
          + " from teaching.lesson l join teaching.class c"
          + " on c.tenant_id=l.tenant_id and c.id=l.class_id"
          + " where l.room_id=? and c.school_id=? and l.status in ('DRAFT','PUBLISHED')"
          + " and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))"
          + " and (? = false or ((cast(? as date) is not null and cast(? as date) is not null)"
          + " and (l.lesson_date<cast(? as date) or l.lesson_date>cast(? as date))))"
          + "), summary as ("
          + " select count(*) as total,"
          + " md5(string_agg("
          + " md5(jsonb_build_array(id,class_id,class_name,lesson_date,starts_at,ends_at,"
          + " status,member_count,version)::text), E'\\n' order by id)) as digest"
          + " from matched"
          + ")"
          + " select s.total,s.digest,m.id,m.class_id,m.class_name,m.lesson_date,m.starts_at,"
          + " m.ends_at,m.status,m.member_count,m.version"
          + " from summary s"
          + " left join lateral ("
          + " select * from matched order by lesson_date,starts_at,id limit ?"
          + " ) m on true"
          + " order by m.lesson_date,m.starts_at,m.id";

  private final DSLContext sql;
  private final TeachingClock clock;

  public TeachingRoomLifecycleProjection(DSLContext sql, TeachingClock clock) {
    this.sql = sql;
    this.clock = clock;
  }

  @Override
  public String source() {
    return "teaching.lesson";
  }

  @Override
  public FutureLessons futureAffected(
      UUID schoolId,
      UUID roomId,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo) {
    return futureAffected(
        schoolId, roomId, targetActive, targetEffectiveFrom, targetEffectiveTo, clock.now());
  }

  /** 显式传入业务时刻的测试入口，验证业务时区边界不影响数据库会话时区。 */
  public FutureLessons futureAffected(
      UUID schoolId,
      UUID roomId,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo,
      LocalDateTime businessNow) {
    if (schoolId == null || roomId == null || businessNow == null)
      return new FutureLessons(List.of(), 0, null);
    LocalDate today = businessNow.toLocalDate();
    var rows =
        sql.fetch(
            QUERY,
            roomId,
            schoolId,
            today,
            today,
            businessNow.toLocalTime(),
            targetActive,
            targetEffectiveFrom,
            targetEffectiveTo,
            targetEffectiveFrom,
            targetEffectiveTo,
            LIMIT);
    if (rows.isEmpty()) return new FutureLessons(List.of(), 0, null);
    long total = rows.getFirst().get("total", Long.class);
    String digest = rows.getFirst().get("digest", String.class);
    if (total == 0) return new FutureLessons(List.of(), 0, null);
    var items =
        rows.stream()
            .filter(row -> row.get("id", UUID.class) != null)
            .map(
                row ->
                    new RoomCapacityProjection.FutureLesson(
                        row.get("id", UUID.class),
                        row.get("class_id", UUID.class),
                        row.get("class_name", String.class),
                        row.get("lesson_date", LocalDate.class),
                        row.get("starts_at", java.time.LocalTime.class),
                        row.get("ends_at", java.time.LocalTime.class),
                        row.get("status", String.class),
                        row.get("member_count", Long.class),
                        row.get("version", Long.class)))
            .toList();
    return new FutureLessons(items, total, digest);
  }
}
