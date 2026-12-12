package org.teraschool.teaching.api;

import java.util.UUID;

/**
 * 自动排课规则：在 [startDate, endDate] 内按周几与固定时段生成课次。
 *
 * <p>只表达「每周几、几点到几点、多少课时」；教师与教室可按实体指定（{@code teacherId}/{@code roomId}），
 * 也可以只给名称。给实体时以实体的名称作为快照，并按实体做冲突检测。
 *
 * <p>{@code objective} 是资源选择的优化目标：{@code MAXIMIZE_DAYS}（默认）选可用时段最多的组合；
 * {@code COMPACT} 选覆盖日期跨度最小的组合，让课次更集中。
 */
public record ScheduleRule(
    String startDate,
    String endDate,
    java.util.List<Integer> weekdays,
    String startsAt,
    String endsAt,
    String hours,
    String teacherName,
    String roomName,
    String topic,
    UUID teacherId,
    UUID roomId,
    boolean autoAssignResources,
    String objective) {
  public static final String MAXIMIZE_DAYS = "MAXIMIZE_DAYS";
  public static final String COMPACT = "COMPACT";

  public ScheduleRule {
    weekdays = weekdays == null ? java.util.List.of() : java.util.List.copyOf(weekdays);
  }

  /** 只给实体与自动分配开关时沿用默认优化目标。 */
  public ScheduleRule(
      String startDate,
      String endDate,
      java.util.List<Integer> weekdays,
      String startsAt,
      String endsAt,
      String hours,
      String teacherName,
      String roomName,
      String topic,
      UUID teacherId,
      UUID roomId,
      boolean autoAssignResources) {
    this(
        startDate,
        endDate,
        weekdays,
        startsAt,
        endsAt,
        hours,
        teacherName,
        roomName,
        topic,
        teacherId,
        roomId,
        autoAssignResources,
        MAXIMIZE_DAYS);
  }

  public ScheduleRule(
      String startDate,
      String endDate,
      java.util.List<Integer> weekdays,
      String startsAt,
      String endsAt,
      String hours,
      String teacherName,
      String roomName,
      String topic) {
    this(
        startDate,
        endDate,
        weekdays,
        startsAt,
        endsAt,
        hours,
        teacherName,
        roomName,
        topic,
        null,
        null,
        false,
        MAXIMIZE_DAYS);
  }

  public ScheduleRule(
      String startDate,
      String endDate,
      java.util.List<Integer> weekdays,
      String startsAt,
      String endsAt,
      String hours,
      String teacherName,
      String roomName,
      String topic,
      UUID teacherId,
      UUID roomId) {
    this(
        startDate,
        endDate,
        weekdays,
        startsAt,
        endsAt,
        hours,
        teacherName,
        roomName,
        topic,
        teacherId,
        roomId,
        false,
        MAXIMIZE_DAYS);
  }
}
