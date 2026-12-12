package org.teraschool.teaching.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * 换课：把一名学员从原课次（换出）换到同校同课程的另一个已发布课次（换入）。
 *
 * <p>接口名沿用历史上的“借班补课”，业务口径即旧系统 H_CS_Item_Swap_Student 的换课记录：
 * 一个学员、一个换出课次、一个换入课次、操作人与操作时间；差额只登记财务台账，不动当天结算。
 */
public interface GuestMakeup {
  /**
   * 可换入的课次。
   *
   * @param hours 课次时长，用于价差计算的展示
   * @param capacity 容量上限：班额与教室容量的较小值，未配置为空
   * @param rosterSize 当前在班人数（含借班/换课进来的学员）
   */
  record GuestMakeupLesson(
      UUID lessonId,
      String className,
      String lessonDate,
      String startsAt,
      String endsAt,
      BigDecimal hours,
      Integer capacity,
      int rosterSize) {}

  /**
   * @param overCapacityAllowed 当前账号是否持有该学校的超额换课动作；界面据此提示“满员仍需换入”
   */
  record GuestMakeupOptions(
      List<ClassMemberView> eligibleMembers,
      List<GuestMakeupLesson> lessons,
      boolean overCapacityAllowed) {}

  record ScheduleGuestMakeup(
      UUID requestId, UUID targetLessonId, UUID enrollmentId, String reason) {}

  /**
   * 换课结果。
   *
   * @param hoursDelta 换入课时减换出课时
   * @param amountDelta 差额金额：正数补收、负数退差，0 表示不写台账
   * @param overCapacity 本次是否超额换入
   */
  record GuestMakeupReservation(
      UUID sourceLessonId,
      UUID targetLessonId,
      UUID enrollmentId,
      BigDecimal hoursDelta,
      BigDecimal amountDelta,
      boolean overCapacity) {}

  GuestMakeupOptions options(UUID sourceLessonId);

  GuestMakeupReservation schedule(UUID sourceLessonId, ScheduleGuestMakeup command);
}
