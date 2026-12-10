package org.teraschool.teaching.internal;

import java.util.UUID;
import org.jooq.Condition;
import org.jooq.impl.DSL;

/**
 * 教室实体/文本身份的统一口径。
 *
 * <p>双方都有实体 ID 时只比较 ID，避免同名不同教室互相阻断；任一侧缺 ID 的存量文本课次才退回名称比较。
 * 手动与自动排课共用同一条件，调用方只在需要时自行附加“排除当前课次”等上下文条件。
 */
final class RoomIdentity {
  private RoomIdentity() {}

  /** SQL 条件：实体 ID 优先，名称只在任一侧缺 ID 时兜底。 */
  static Condition matches(UUID roomId, String roomName) {
    return DSL.condition(
        "(room_id=? or ((room_id is null or ?::uuid is null) and room_name=?))",
        roomId,
        roomId,
        roomName);
  }

  /** 内存预留使用与 SQL 相同的身份边界。 */
  static boolean same(UUID leftId, String leftName, UUID rightId, String rightName) {
    if (leftId != null && rightId != null) return leftId.equals(rightId);
    return leftName != null && leftName.equals(rightName);
  }
}
