package org.teraschool.teaching.api;

import java.util.List;

/**
 * 排课预览：候选课次、可排数量与被跳过的原因分布。
 *
 * <p>roomCapacity 是选中教室的容量快照；null 表示未维护，和已知为 0 的不足区分，只用于整条方案提示， 不改变逐时段冲突原因的优先级。
 */
public record SchedulePreview(
    java.util.UUID classId,
    int total,
    int available,
    int skipped,
    String teacherName,
    String roomName,
    Integer roomCapacity,
    List<ScheduleSlot> slots) {
  public SchedulePreview {
    slots = slots == null ? List.of() : List.copyOf(slots);
  }
}
