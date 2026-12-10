package org.teraschool.teaching.internal;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.RoomCapacityProjection;

/**
 * 教室容量降低预览的教务投影。
 *
 * <p>只读 teaching.lesson / teaching.class / teaching.enrollment_class，不回写课次或班级。人数是当前有效成员数；
 * 已完成、已关闭、已取消的课次不再列为待调整，避免历史数据被容量变更重新打开。
 *
 * <p>“未来”以应用业务时区为准，不读取 PostgreSQL 会话的 {@code current_date}/{@code localtime}：业务日期取 {@link
 * #businessZone} 下的当天日期，当天结束边界取同一时区的当前时刻。默认沿本地参考和客户回收的 Asia/Shanghai，可用配置替换；数据库会话时区只影响连接，不改变业务判断。
 *
 * <p>总数、全部命中课次的摘要和前 200 条明细来自同一条 SQL 快照。摘要覆盖全部命中课次的 ID、班级、日期、时段、 状态、人数和版本，因此第 200
 * 条之后的任何变化都会改变预览令牌；明细仍保持有界，避免异常数据拖垮页面。
 */
@Component
public class TeachingRoomCapacityProjection implements RoomCapacityProjection {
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
          + "), over_capacity as materialized ("
          + " select * from matched where member_count>?"
          + "), summary as ("
          + " select count(*) as total,"
          + " md5(string_agg("
          + " md5(jsonb_build_array(id,class_id,class_name,lesson_date,starts_at,ends_at,"
          + " status,member_count,version)::text), E'\\n' order by id)) as digest"
          + " from over_capacity"
          + ")"
          + " select s.total,s.digest,m.id,m.class_id,m.class_name,m.lesson_date,m.starts_at,"
          + " m.ends_at,m.status,m.member_count,m.version"
          + " from summary s"
          + " left join lateral ("
          + " select * from over_capacity order by lesson_date,starts_at,id limit ?"
          + " ) m on true"
          + " order by m.lesson_date,m.starts_at,m.id";

  private final DSLContext sql;
  private final ZoneId businessZone;

  /** 兼容直接构造的测试；生产仍由 Spring 注入可替换的业务时区。 */
  public TeachingRoomCapacityProjection(DSLContext sql) {
    this(sql, "Asia/Shanghai");
  }

  @Autowired
  public TeachingRoomCapacityProjection(
      DSLContext sql,
      @Value("${teraschool.teaching.business-zone:Asia/Shanghai}") String businessZone) {
    this.sql = sql;
    this.businessZone = ZoneId.of(businessZone);
  }

  @Override
  public String source() {
    return "teaching.lesson";
  }

  @Override
  public FutureLessons futureOverCapacity(UUID schoolId, UUID roomId, int capacity) {
    return futureOverCapacity(schoolId, roomId, capacity, LocalDateTime.now(businessZone));
  }

  /**
   * 显式传入业务日期时间的入口，供回归用例固定“当天结束边界”并验证不受数据库会话时区影响。
   *
   * <p>生产调用始终使用 {@link #businessZone} 的当前时刻；本方法不读取数据库当前时间。
   */
  public FutureLessons futureOverCapacity(
      UUID schoolId, UUID roomId, int capacity, LocalDateTime businessNow) {
    if (schoolId == null || roomId == null || capacity <= 0 || businessNow == null)
      return new FutureLessons(List.of(), 0, null);
    var rows =
        sql.fetch(
            QUERY,
            roomId,
            schoolId,
            businessNow.toLocalDate(),
            businessNow.toLocalDate(),
            businessNow.toLocalTime(),
            capacity,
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
                    new FutureLesson(
                        row.get("id", UUID.class),
                        row.get("class_id", UUID.class),
                        row.get("class_name", String.class),
                        row.get("lesson_date", java.time.LocalDate.class),
                        row.get("starts_at", java.time.LocalTime.class),
                        row.get("ends_at", java.time.LocalTime.class),
                        row.get("status", String.class),
                        row.get("member_count", Long.class),
                        row.get("version", Long.class)))
            .toList();
    return new FutureLessons(items, total, digest);
  }
}
