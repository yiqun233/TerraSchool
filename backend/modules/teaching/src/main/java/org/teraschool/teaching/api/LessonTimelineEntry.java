package org.teraschool.teaching.api;

/**
 * 课次处理轨迹的一条记录：审计事件、考勤、课次消费与更正记录合并后按时间倒序。
 *
 * @param at 发生时间（ISO-8601）
 * @param action 动作（审计动作码或 ATTENDANCE/CONSUMPTION/CORRECTION 等来源标签）
 * @param actor 操作人显示名，系统产生时为空
 * @param detail 中文说明
 */
public record LessonTimelineEntry(String at, String action, String actor, String detail) {}
