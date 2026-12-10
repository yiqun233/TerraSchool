package org.teraschool.organization.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/**
 * 组织到教务的只读投影：某间实体教室按目标容量计算时，未来仍会超容的课次。
 *
 * <p>依赖方向固定为教务实现、组织聚合；organization 不依赖 teaching，也不直接读教务表。调用方必须先在
 * 组织资源维护范围内复核授权和教室归属。投影只返回定位与人数，不代替教务自己的课次权限判断。
 *
 * <p>“未来”指课次尚未结束：日期晚于业务日期，或同一业务日期但结束时间晚于当前业务时刻；只包含草稿和已发布 课次。业务日期时间由教务实现按明确的应用业务时区确定，不依赖 PostgreSQL
 * 会话时区。已完成、已关闭和已取消 课次保留原状，不作为需要调整的排课占用。人数为班级当前有效成员数，不做历史快照回填。
 */
public interface RoomCapacityProjection {
  record FutureLesson(
      UUID lessonId,
      UUID classId,
      String className,
      LocalDate lessonDate,
      LocalTime startsAt,
      LocalTime endsAt,
      String status,
      long memberCount,
      long version) {}

  /**
   * total 为全部命中数；items 最多返回 200 条，避免单间教室异常数据拖垮预览。
   *
   * <p>digest 由投影在同一快照内对全部命中课次的稳定字段计算，不得只覆盖 items；没有命中时为 null。组织侧用 total + digest 生成确认令牌，因此第 200
   * 条之后的版本、人数或状态变化也必须改变 digest。投影实现不得把 明细权限过滤施加到 digest 计算上，权限只影响组织侧对外返回哪些字段。
   */
  record FutureLessons(List<FutureLesson> items, long total, String digest) {
    public FutureLessons {
      items = List.copyOf(items);
    }

    /** 兼容仅返回有界明细的旧实现；新实现必须提供完整摘要。 */
    public FutureLessons(List<FutureLesson> items, long total) {
      this(items, total, null);
    }
  }

  FutureLessons futureOverCapacity(UUID schoolId, UUID roomId, int capacity);

  /** 贡献来源稳定代码，用于测试和排障。 */
  String source();
}
