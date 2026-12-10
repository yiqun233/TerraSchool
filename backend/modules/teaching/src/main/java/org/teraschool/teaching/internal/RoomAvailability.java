package org.teraschool.teaching.internal;

import java.time.LocalDate;

/**
 * 教室在某个业务日期的可用性判断。
 *
 * <p>有效期只按课次业务日期判断，两个日期都包含在内；{@code effectiveFrom} 与 {@code effectiveTo} 同时为空表示长期有效。
 * 本类不读取系统时钟，也不把历史旧值折算成当前日期；调用方必须传入课次/安排的日期。启停（{@code active}）与有效期是
 * 两个正交事实，任一项不满足都返回对应原因，不能因另一项正常而放行。
 *
 * <p>手动建课、批量建课、调课、换教室、换课、补课、发布与自动排课候选共用本类，避免各入口各写一套日期边界。
 */
final class RoomAvailability {
  /** 教室已停用；沿用既有公开业务码，避免现有客户端无法识别。 */
  static final String INACTIVE = "RESOURCE_INACTIVE";

  /** 课次日期落在教室有效期之外；新业务码只用于本段新增的期间事实。 */
  static final String OUTSIDE_PERIOD = "ROOM_OUTSIDE_EFFECTIVE_PERIOD";

  private RoomAvailability() {}

  /** 返回该日期不可用的原因；可用时返回 null。停用优先于期间，便于提示当前启停状态。 */
  static String issue(
      LocalDate date, boolean active, LocalDate effectiveFrom, LocalDate effectiveTo) {
    if (!active) return INACTIVE;
    return outsidePeriod(date, effectiveFrom, effectiveTo) ? OUTSIDE_PERIOD : null;
  }

  /** 首尾日均包含；两列都空表示长期。数据库已用约束禁止只填一列，这里仍按保守口径返回 false。 */
  static boolean inPeriod(LocalDate date, LocalDate effectiveFrom, LocalDate effectiveTo) {
    if (effectiveFrom == null && effectiveTo == null) return true;
    if (effectiveFrom == null || effectiveTo == null) return false;
    return !date.isBefore(effectiveFrom) && !date.isAfter(effectiveTo);
  }

  private static boolean outsidePeriod(
      LocalDate date, LocalDate effectiveFrom, LocalDate effectiveTo) {
    return !inPeriod(date, effectiveFrom, effectiveTo);
  }
}
