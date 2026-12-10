package org.teraschool.organization.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

/**
 * 组织到教务的公开写契约：组织确认教室事实变化后，通知教务给受影响的未来课次建立待调整关联。
 *
 * <p>组织不得直接更新 teaching.lesson 或待调整表。实现必须只追加独立关联，不改写课次状态、时间、教师/教室、
 * 课时或历史；同一课次、教室和原因只保留一条未解除关联。调用方已在同一机构锁和业务事务内复核授权、教室归属 和目标事实，实现仍按传入学校/教室重新限定范围。
 *
 * <p>reason 只使用本契约的稳定业务码；非教室冲突不得传成 ROOM_UNAVAILABLE。
 */
public interface RoomAdjustmentNotice {
  String ROOM_INACTIVE = "ROOM_INACTIVE";
  String ROOM_OUTSIDE_EFFECTIVE_PERIOD = "ROOM_OUTSIDE_EFFECTIVE_PERIOD";
  String ROOM_UNAVAILABLE = "ROOM_UNAVAILABLE";
  String ROOM_CAPACITY_REDUCED = "ROOM_CAPACITY_REDUCED";

  /** 教室启停/有效期变化后，按目标事实给全部受影响未来课次建待调整关联。 */
  void roomLifecycleChanged(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID roomId,
      boolean targetActive,
      LocalDate targetEffectiveFrom,
      LocalDate targetEffectiveTo,
      String reason);

  /** 教室容量降低或首次建立可执行上限后，给当前人数超过目标容量的未来课次建待调整关联。 */
  void roomCapacityChanged(
      UUID tenantId, UUID actorId, UUID schoolId, UUID roomId, int targetCapacity);

  /** 教室临时不可用登记后，给同一教室同时段重叠的未来课次建待调整关联。 */
  void roomUnavailableRegistered(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID roomId,
      UUID blockId,
      LocalDate blockDate,
      LocalTime startsAt,
      LocalTime endsAt);
}
