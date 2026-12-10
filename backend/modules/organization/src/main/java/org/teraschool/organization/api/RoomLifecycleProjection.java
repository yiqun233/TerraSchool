package org.teraschool.organization.api;

import java.time.LocalDate;
import java.util.UUID;
import org.teraschool.organization.api.RoomCapacityProjection.FutureLessons;

/**
 * 组织到教务的只读投影：教室目标启停/有效期会影响的未来课次。
 *
 * <p>“未来”与容量影响使用同一口径：日期晚于业务日期，或同一业务日期但尚未结束；只包含 DRAFT/PUBLISHED
 * 课次。目标停用时全部未来课次都受影响；目标仍启用时只返回目标有效期之外的未来课次。业务日期时间由教务实现按 应用业务时区确定，不读取 PostgreSQL 会话时区。
 *
 * <p>依赖方向固定为教务实现、组织聚合；organization 不依赖 teaching，也不直接读教务表。投影只返回定位、状态与版本， 不代替调用方的授权判断。items 最多 200
 * 条，但 digest 必须覆盖全部命中课次；组织侧用 total + digest 生成令牌。
 */
public interface RoomLifecycleProjection {
  FutureLessons futureAffected(
      UUID schoolId,
      UUID roomId,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo);

  /** 贡献来源稳定代码，用于测试和排障。 */
  String source();
}
